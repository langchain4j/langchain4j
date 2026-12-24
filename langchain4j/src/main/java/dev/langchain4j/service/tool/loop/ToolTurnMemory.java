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
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// One settlement owns this view. Each repair or compensation read selects the original turn
// again. Its subsequent write preserves the rest of that snapshot, including later turns.
final class ToolTurnMemory implements ChatMemory {
    private static final Logger log = LoggerFactory.getLogger(ToolTurnMemory.class);
    private final ChatMemory memory;
    private final List<ChatMessage> preceding;
    private final int turnStart;
    private final List<ChatMessage> turn;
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
        // While waiting for a follow-up, preceding already contains the reply and its results.
        this.turn = Stream.concat(preceding.subList(turnStart, preceding.size()).stream(), reply.stream())
                .toList();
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
        // A shifted window can still equal the old prefix when the user repeats a turn.
        if (!preceding.isEmpty()) {
            var original = uniquePosition(messages, turn.get(0));
            if (original.isPresent()) {
                return findVerifiedTurnAt(messages, original.orElseThrow());
            }
        }
        var lastReply = IntStream.range(0, turn.size())
                .filter(i -> turn.get(i) instanceof AiMessage)
                .max();
        if (lastReply.isPresent()) {
            var offset = lastReply.orElseThrow();
            var position = uniquePosition(messages, turn.get(offset));
            if (position.isPresent()) {
                var index = position.orElseThrow();
                // A small window may retain only the reply, with no user message left.
                if (reply.isPresent() && messages.subList(0, index).stream().noneMatch(UserMessage.class::isInstance)) {
                    return Optional.of(snapshotAt(messages, 0, index));
                }
                return findVerifiedTurnAt(messages, index - offset);
            }
        }
        return findCopiedTurn(messages);
    }

    private boolean matchesTurnAt(List<ChatMessage> messages, int from) {
        return (from >= 0)
                && (from + turn.size() <= messages.size())
                && messages.subList(from, from + turn.size()).equals(turn);
    }

    private Optional<Snapshot> findVerifiedTurnAt(List<ChatMessage> messages, int from) {
        if (matchesTurnAt(messages, from)) {
            return Optional.of(snapshotAt(messages, from, from + preceding.size() - turnStart));
        } else {
            return Optional.empty();
        }
    }

    private Optional<Snapshot> findCopiedTurn(List<ChatMessage> messages) {
        if (preceding.isEmpty()) {
            return Optional.empty();
        }
        // Eviction can move the turn earlier. An identical later append cannot be the original.
        var candidates = IntStream.rangeClosed(0, Math.min(turnStart, messages.size() - turn.size()))
                .filter(i -> matchesTurnAt(messages, i))
                .limit(2)
                .toArray();
        if ((candidates.length == 1) && matchesRetainedHistory(messages, candidates[0])) {
            var from = candidates[0];
            return Optional.of(snapshotAt(messages, from, from + preceding.size() - turnStart));
        } else {
            return Optional.empty();
        }
    }

    private boolean matchesRetainedHistory(List<ChatMessage> messages, int from) {
        // A failed write can leave the entire original history without the expected reply.
        if ((messages.size() >= preceding.size())
                && messages.subList(0, preceding.size()).equals(preceding)) {
            return from == turnStart;
        }
        if (from == turnStart) {
            return false;
        }
        int start = (messages.get(0) instanceof SystemMessage) ? 1 : 0;
        if ((start == 1) && !messages.get(0).equals(preceding.get(0))) {
            return false;
        }
        int retained = from - start;
        return (retained >= 0)
                && messages.subList(start, from).equals(preceding.subList(turnStart - retained, turnStart));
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
