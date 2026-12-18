package dev.langchain4j.service.tool.loop;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// One settlement owns this view. Each repair or compensation read selects the original turn
// again. Its subsequent write preserves the rest of that snapshot, including later turns.
final class ToolTurnMemory implements ChatMemory {
    private static final Logger log = LoggerFactory.getLogger(ToolTurnMemory.class);
    private final ChatMemory memory;
    private final List<ChatMessage> preceding;
    private final int turnStart;
    private final Optional<AiMessage> reply;
    private Optional<Snapshot> snapshot = Optional.empty();

    ToolTurnMemory(ChatMemory memory, List<ChatMessage> preceding, Optional<AiMessage> reply) {
        this.reply = reply;
        this.memory = memory;
        this.preceding = preceding;
        this.turnStart = IntStream.range(0, preceding.size())
                .filter(i -> preceding.get(i) instanceof UserMessage)
                .max()
                .orElse(0);
    }

    OptionalInt storedReplyPosition() {
        if (snapshot.isEmpty()) {
            return OptionalInt.empty();
        }
        var current = snapshot.orElseThrow();
        if ((current.replyIndex() < current.to())
                && reply.filter(current.messages().get(current.replyIndex())::equals)
                        .isPresent()) {
            return OptionalInt.of(current.replyIndex() - current.from());
        } else {
            return OptionalInt.empty();
        }
    }

    private Optional<Snapshot> findSnapshot(List<ChatMessage> messages) {
        // A persistent store returns copies. The original prefix distinguishes identical
        // prompts, replies and results in turns before and after this one.
        if (!preceding.isEmpty()
                && (messages.size() >= preceding.size())
                && messages.subList(0, preceding.size()).equals(preceding)) {
            return Optional.of(snapshotAt(messages, turnStart, preceding.size()));
        }
        // A rolling window can evict the prefix. Prefer an unambiguous reference when available.
        if (!preceding.isEmpty()) {
            var original = uniquePosition(messages, preceding.get(turnStart));
            if (original.isPresent()) {
                int from = original.orElseThrow();
                return Optional.of(snapshotAt(messages, from, from + preceding.size() - turnStart));
            }
        }
        if ((turnStart > 0) && reply.isPresent()) {
            var retained = findRetainedTurn(messages, reply.orElseThrow());
            if (retained.isPresent()) {
                return retained;
            }
        }
        // A small window may retain only the reply, with no user message left.
        if (reply.isPresent()) {
            var position = uniquePosition(messages, reply.orElseThrow());
            if (position.isPresent()
                    && messages.subList(0, position.orElseThrow()).stream().noneMatch(UserMessage.class::isInstance)) {
                return Optional.of(snapshotAt(messages, 0, position.orElseThrow()));
            }
        }
        return Optional.empty();
    }

    private Optional<Snapshot> findRetainedTurn(List<ChatMessage> messages, AiMessage expected) {
        // Match the complete current turn through its reply, never just an equal user prompt.
        var turn = preceding.subList(turnStart, preceding.size());
        var candidates = IntStream.range(0, messages.size() - turn.size())
                .filter(i -> expected.equals(messages.get(i + turn.size())))
                .filter(i -> messages.subList(i, i + turn.size()).equals(turn))
                .limit(2)
                .toArray();
        if ((candidates.length != 1) || !(turn.get(0) instanceof UserMessage)) {
            return Optional.empty();
        }
        int from = candidates[0];
        int start = (!messages.isEmpty() && (messages.get(0) instanceof SystemMessage)) ? 1 : 0;
        if ((start == 1) && !messages.get(0).equals(preceding.get(0))) {
            return Optional.empty();
        }
        int retained = from - start;
        if ((retained >= 0)
                && (retained < turnStart)
                && messages.subList(start, from).equals(preceding.subList(turnStart - retained, turnStart))) {
            return Optional.of(snapshotAt(messages, from, from + turn.size()));
        }
        return Optional.empty();
    }

    private static OptionalInt uniquePosition(List<ChatMessage> messages, ChatMessage original) {
        var candidates = IntStream.range(0, messages.size())
                .filter(i -> messages.get(i) == original)
                .limit(2)
                .toArray();
        return (candidates.length == 1) ? OptionalInt.of(candidates[0]) : OptionalInt.empty();
    }

    private List<ChatMessage> selectTurn(List<ChatMessage> messages) {
        snapshot = findSnapshot(messages);
        if (snapshot.isEmpty()) {
            log.warn("Cannot identify the canceled turn in chat memory. Leaving memory unchanged");
            return List.of();
        }
        var current = snapshot.orElseThrow();
        return current.messages().subList(current.from(), current.to());
    }

    private static Snapshot snapshotAt(List<ChatMessage> messages, int from, int replyIndex) {
        int to = IntStream.range(from + 1, messages.size())
                .filter(i -> messages.get(i) instanceof UserMessage)
                .findFirst()
                .orElse(messages.size());
        return new Snapshot(List.copyOf(messages), from, to, replyIndex);
    }

    private record Snapshot(List<ChatMessage> messages, int from, int to, int replyIndex) {
        private List<ChatMessage> replaceTurn(Iterable<ChatMessage> turn) {
            var result = new ArrayList<>(messages.subList(0, from));
            turn.forEach(result::add);
            result.addAll(messages.subList(to, messages.size()));
            return result;
        }

        private boolean hasLaterTurn() {
            return to < messages.size();
        }

        private List<ChatMessage> appendResults(List<ChatMessage> results) {
            var updated = new ArrayList<>(messages);
            updated.addAll(to, results);
            return updated;
        }
    }

    @Override
    public Object id() {
        return memory.id();
    }

    @Override
    public List<ChatMessage> messages() {
        return selectTurn(memory.messages());
    }

    @Override
    public CompletableFuture<List<ChatMessage>> messagesAsync() {
        return memory.messagesAsync().thenApply(this::selectTurn);
    }

    @Override
    public void set(Iterable<ChatMessage> messages) {
        snapshot.ifPresent(current -> memory.set(current.replaceTurn(messages)));
    }

    @Override
    public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
        return snapshot.map(current -> memory.setAsync(current.replaceTurn(messages)))
                .orElseGet(() -> CompletableFuture.completedFuture(null));
    }

    @Override
    public void add(ChatMessage message) {
        var current = snapshot.orElseThrow();
        if (current.hasLaterTurn()) {
            var updated = current.appendResults(List.of(message));
            memory.set(updated);
            snapshot = Optional.of(new Snapshot(updated, current.from(), current.to() + 1, current.replyIndex()));
        } else {
            memory.add(message);
        }
    }

    @Override
    public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
        var current = snapshot.orElseThrow();
        if (current.hasLaterTurn()) {
            return memory.setAsync(current.appendResults(messages));
        } else {
            return memory.addAsync(messages);
        }
    }

    @Override
    public void clear() {
        throw new UnsupportedOperationException("Tool settlement cannot clear chat memory");
    }
}
