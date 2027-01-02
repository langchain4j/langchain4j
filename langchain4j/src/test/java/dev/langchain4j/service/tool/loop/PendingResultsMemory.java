package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.service.tool.loop.ScriptedModel.USER;
import static java.util.concurrent.CompletableFuture.completedFuture;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

final class PendingResultsMemory implements ChatMemory {
    private final AtomicReference<List<ChatMessage>> history = new AtomicReference<>(List.of(USER));
    final CompletableFuture<Void> savingResults = new CompletableFuture<>();
    final CompletableFuture<Void> save = new CompletableFuture<Void>().orTimeout(5, TimeUnit.SECONDS);

    List<ChatMessage> history() {
        return history.get();
    }

    @Override
    public Object id() {
        return "conversation";
    }

    @Override
    public void add(ChatMessage message) {
        throw new AssertionError("Unexpected add");
    }

    @Override
    public List<ChatMessage> messages() {
        throw new AssertionError("Unexpected messages");
    }

    @Override
    public void clear() {
        throw new AssertionError("Unexpected clear");
    }

    @Override
    public CompletableFuture<List<ChatMessage>> messagesAsync() {
        return completedFuture(history.get());
    }

    @Override
    public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
        history.set(List.copyOf(messages));
        return completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
        if (messages.get(0) instanceof ToolExecutionResultMessage) {
            savingResults.complete(null);
            return save.thenRun(() -> appendToHistory(messages));
        } else {
            appendToHistory(messages);
            return completedFuture(null);
        }
    }

    private void appendToHistory(List<ChatMessage> messages) {
        history.updateAndGet(
                current -> Stream.concat(current.stream(), messages.stream()).toList());
    }
}
