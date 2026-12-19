package dev.langchain4j.memory.chat;

import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * A {@link ChatMemory} wrapper that clears the contents of older {@link ToolExecutionResultMessage}s
 * before eviction, reducing token usage while keeping tool call / result pairs valid for providers
 * that require them (such as OpenAI).
 * <p>
 * In a long tool loop, tool results (search hits, file contents, API payloads) take most of the context.
 * Standard eviction strategies remove whole messages oldest-first, so the user's initial request and
 * early conversational turns are lost before bulky old tool results. This wrapper replaces the text of
 * older tool results with a short placeholder, freeing tokens without breaking the message structure.
 * <p>
 * Example:
 * <pre>{@code
 * ChatMemory memory = ToolResultClearingChatMemory.builder()
 *         .delegate(TokenWindowChatMemory.builder()
 *                 .maxTokens(4000, tokenCountEstimator)
 *                 .build())
 *         .keepLastResults(3)
 *         .build();
 * }</pre>
 *
 * @since 1.21.0
 * @see TokenWindowChatMemory
 */
@Experimental
public class ToolResultClearingChatMemory implements ChatMemory {

    static final String DEFAULT_PLACEHOLDER = "[tool result cleared]";

    private final ChatMemory delegate;
    private final int keepLastResults;
    private final String placeholder;
    private final Set<String> excludeTools;

    private ToolResultClearingChatMemory(Builder builder) {
        this.delegate = ensureNotNull(builder.delegate, "delegate");
        this.keepLastResults = ensureGreaterThanZero(
                getOrDefault(builder.keepLastResults, 3), "keepLastResults");
        this.placeholder = getOrDefault(builder.placeholder, DEFAULT_PLACEHOLDER);
        this.excludeTools = builder.excludeTools != null
                ? Collections.unmodifiableSet(new HashSet<>(builder.excludeTools))
                : Collections.emptySet();
    }

    @Override
    public Object id() {
        return delegate.id();
    }

    @Override
    public void add(ChatMessage message) {
        delegate.add(message);
    }

    @Override
    public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
        return delegate.addAsync(messages);
    }

    @Override
    public void set(Iterable<ChatMessage> messages) {
        delegate.set(messages);
    }

    @Override
    public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
        return delegate.setAsync(messages);
    }

    @Override
    public List<ChatMessage> messages() {
        return clearOldToolResults(delegate.messages());
    }

    @Override
    public CompletableFuture<List<ChatMessage>> messagesAsync() {
        return delegate.messagesAsync().thenApply(this::clearOldToolResults);
    }

    @Override
    public void clear() {
        delegate.clear();
    }

    List<ChatMessage> clearOldToolResults(List<ChatMessage> messages) {
        int toolResultCount = 0;
        for (ChatMessage msg : messages) {
            if (msg instanceof ToolExecutionResultMessage toolResult
                    && !excludeTools.contains(toolResult.toolName())) {
                toolResultCount++;
            }
        }

        if (toolResultCount <= keepLastResults) {
            return messages;
        }

        List<ChatMessage> result = new ArrayList<>(messages.size());
        int clearableCount = toolResultCount - keepLastResults;
        int cleared = 0;

        for (ChatMessage msg : messages) {
            if (msg instanceof ToolExecutionResultMessage toolResult
                    && !excludeTools.contains(toolResult.toolName())
                    && cleared < clearableCount) {
                result.add(ToolExecutionResultMessage.builder()
                        .id(toolResult.id())
                        .toolName(toolResult.toolName())
                        .text(placeholder)
                        .isError(toolResult.isError())
                        .build());
                cleared++;
            } else {
                result.add(msg);
            }
        }

        return result;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private ChatMemory delegate;
        private Integer keepLastResults;
        private String placeholder;
        private Set<String> excludeTools;

        /**
         * The underlying {@link ChatMemory} to wrap.
         */
        public Builder delegate(ChatMemory delegate) {
            this.delegate = delegate;
            return this;
        }

        /**
         * The number of most recent tool results to keep intact (default: 3).
         */
        public Builder keepLastResults(int keepLastResults) {
            this.keepLastResults = keepLastResults;
            return this;
        }

        /**
         * The placeholder text to replace cleared tool results with (default: "[tool result cleared]").
         */
        public Builder placeholder(String placeholder) {
            this.placeholder = placeholder;
            return this;
        }

        /**
         * Tool names whose results should never be cleared.
         */
        public Builder excludeTools(Set<String> excludeTools) {
            this.excludeTools = excludeTools;
            return this;
        }

        public ToolResultClearingChatMemory build() {
            return new ToolResultClearingChatMemory(this);
        }
    }
}
