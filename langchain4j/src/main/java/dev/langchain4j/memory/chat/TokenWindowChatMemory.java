package dev.langchain4j.memory.chat;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.TokenCountEstimator;
import dev.langchain4j.service.memory.ChatMemoryService;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedList;
import java.util.List;
import java.util.ListIterator;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * This chat memory operates as a sliding window whose size is controlled by a {@link #maxTokensProvider}.
 * It retains as many of the most recent messages as can fit into the window.
 * If there isn't enough space for a new message, the oldest one (or multiple) is evicted.
 * Messages are indivisible. If a message doesn't fit, it is evicted completely.
 * <p>
 * The maximum number of tokens can be supplied either statically or dynamically
 * via the {@code maxTokensProvider}. When supplied dynamically, the effective
 * window size may change at runtime, and the sliding-window behavior always
 * respects the latest value returned by the provider.
 * <p>
 * The rules for {@link SystemMessage}:
 * <ul>
 * <li>Once added, a {@code SystemMessage} is always retained, it cannot be removed.</li>
 * <li>Only one {@code SystemMessage} can be held at a time.</li>
 * <li>If a new {@code SystemMessage} with the same content is added, it is ignored.</li>
 * <li>If a new {@code SystemMessage} with different content is added, the previous {@code SystemMessage} is removed.
 * Unless {@link TokenWindowChatMemory.Builder#alwaysKeepSystemMessageFirst(Boolean)} is set to {@code true},
 * the new {@code SystemMessage} is added to the end of the message list.</li>
 * </ul>
 * If an {@link AiMessage} containing {@link ToolExecutionRequest}(s) is evicted,
 * the following orphan {@link ToolExecutionResultMessage}(s) are also automatically evicted
 * to avoid problems with some LLM providers (such as OpenAI)
 * that prohibit sending orphan {@code ToolExecutionResultMessage}(s) in the request.
 * <p>
 * Optionally (see {@link Builder#clearOldToolResults(int)}), when the window is exceeded, the text of older
 * {@link ToolExecutionResultMessage}s is first replaced with a short placeholder, keeping the most recent ones
 * intact. The messages themselves stay, so tool calls and their results remain paired. Messages are evicted
 * only if clearing old tool results does not free enough space.
 * <p>
 * The state of chat memory is stored in {@link ChatMemoryStore} ({@link SingleSlotChatMemoryStore} is used by default).
 */
public class TokenWindowChatMemory implements ChatMemory {

    /**
     * The text that replaces an old tool result when {@link Builder#clearOldToolResults(int)} is enabled
     * and no custom placeholder is configured.
     */
    public static final String DEFAULT_CLEARED_TOOL_RESULT_PLACEHOLDER = "[old tool result cleared]";

    private final Object id;
    private final Function<Object, Integer> maxTokensProvider;
    private final TokenCountEstimator tokenCountEstimator;
    private final ChatMemoryStore store;
    private final boolean alwaysKeepSystemMessageFirst;
    private final Integer toolResultsToKeep;
    private final String clearedToolResultPlaceholder;
    private final Set<String> toolsExcludedFromClearing;

    private TokenWindowChatMemory(Builder builder) {
        this.id = ensureNotNull(builder.id, "id");
        this.maxTokensProvider = ensureNotNull(builder.maxTokensProvider, "maxTokensProvider");
        ensureGreaterThanZero(this.maxTokensProvider.apply(id), "maxTokens");
        this.tokenCountEstimator = ensureNotNull(builder.tokenCountEstimator, "tokenCountEstimator");
        this.store = ensureNotNull(builder.store(), "store");
        this.alwaysKeepSystemMessageFirst = getOrDefault(builder.alwaysKeepSystemMessageFirst, false);
        this.toolResultsToKeep = builder.toolResultsToKeep;
        if (this.toolResultsToKeep != null && this.toolResultsToKeep < 0) {
            throw new IllegalArgumentException("toolResultsToKeep must be 0 or greater, but is: " + toolResultsToKeep);
        }
        this.clearedToolResultPlaceholder = ensureNotBlank(
                getOrDefault(builder.clearedToolResultPlaceholder, DEFAULT_CLEARED_TOOL_RESULT_PLACEHOLDER),
                "clearedToolResultPlaceholder");
        this.toolsExcludedFromClearing = copy(builder.toolsExcludedFromClearing);
    }

    @Override
    public Object id() {
        return id;
    }

    @Override
    public void add(ChatMessage message) {
        List<ChatMessage> messages = messages();
        if (appendMessage(messages, message)) {
            store.updateMessages(id, messages);
        }
    }

    @Override
    public CompletableFuture<Void> addAsync(List<ChatMessage> messagesToAdd) {
        return storedMessagesAsync().thenCompose(stored -> {
            List<ChatMessage> messages = windowed(stored);
            boolean changed = false;
            for (ChatMessage message : messagesToAdd) {
                changed |= appendMessage(messages, message);
            }
            if (changed) {
                return updateStoredMessagesAsync(messages);
            }
            return CompletableFuture.completedFuture(null);
        });
    }

    /**
     * Appends {@code message} to {@code messages} applying the sliding-window and {@link SystemMessage} rules.
     *
     * @return {@code true} if the messages were modified and should be persisted, {@code false} if the message was
     *         ignored (a {@code SystemMessage} identical to the existing one).
     */
    private boolean appendMessage(List<ChatMessage> messages, ChatMessage message) {
        if (message instanceof SystemMessage) {
            Optional<SystemMessage> maybeSystemMessage = SystemMessage.findFirst(messages);
            if (maybeSystemMessage.isPresent()) {
                if (maybeSystemMessage.get().equals(message)) {
                    return false; // do not add the same system message
                } else {
                    messages.remove(maybeSystemMessage.get()); // need to replace existing system message
                }
            }
        }

        if (message instanceof SystemMessage && this.alwaysKeepSystemMessageFirst) {
            messages.add(0, message);
        } else {
            messages.add(message);
        }

        Integer maxTokens = maxTokensProvider.apply(id);
        ensureGreaterThanZero(maxTokens, "maxTokens");
        ensureCapacity(messages, maxTokens);

        return true;
    }

    @Override
    public void set(Iterable<ChatMessage> iter) {
        if (iter instanceof List) {
            set((List<ChatMessage>) iter);
        } else {
            List<ChatMessage> list = new ArrayList<>();
            iter.forEach(list::add);
            set(list);
        }
    }

    private void set(List<ChatMessage> messages) {
        Integer maxTokens = maxTokensProvider.apply(id);
        ensureGreaterThanZero(maxTokens, "maxTokens");
        messages = new ArrayList<>(messages);
        ensureCapacity(messages, maxTokens);
        store.updateMessages(id, messages);
    }

    @Override
    public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
        return failOnThrow(() -> {
            Integer maxTokens = maxTokensProvider.apply(id);
            ensureGreaterThanZero(maxTokens, "maxTokens");
            List<ChatMessage> windowed = new ArrayList<>(messages);
            ensureCapacity(windowed, maxTokens);
            return updateStoredMessagesAsync(windowed);
        });
    }

    @Override
    public List<ChatMessage> messages() {
        return windowed(store.getMessages(id));
    }

    @Override
    public CompletableFuture<List<ChatMessage>> messagesAsync() {
        return storedMessagesAsync().thenApply(this::windowed);
    }

    private CompletableFuture<List<ChatMessage>> storedMessagesAsync() {
        return failOnThrow(store, "getMessagesAsync(Object)", () -> store.getMessagesAsync(id));
    }

    private CompletableFuture<Void> updateStoredMessagesAsync(List<ChatMessage> messages) {
        return failOnThrow(store, "updateMessagesAsync(Object, List)", () -> store.updateMessagesAsync(id, messages));
    }

    private List<ChatMessage> windowed(List<ChatMessage> stored) {
        Integer maxTokens = maxTokensProvider.apply(id);
        ensureGreaterThanZero(maxTokens, "maxTokens");
        List<ChatMessage> messages = new LinkedList<>(stored);
        ensureCapacity(messages, maxTokens);
        return messages;
    }

    private void ensureCapacity(List<ChatMessage> messages, int maxTokens) {

        if (messages.isEmpty()) {
            return;
        }

        TokenCountEstimator estimator = tokenCountEstimator;
        int currentTokenCount = estimator.estimateTokenCountInMessages(messages);
        if (currentTokenCount > maxTokens && toolResultsToKeep != null) {
            currentTokenCount = clearOldToolResults(messages, maxTokens, currentTokenCount);
        }
        while (currentTokenCount > maxTokens && !messages.isEmpty()) {

            int messageToEvictIndex = 0;
            if (messages.get(0) instanceof SystemMessage) {
                if (messages.size() == 1) {
                    return;
                }
                messageToEvictIndex = 1;
            }

            ChatMessage evictedMessage = messages.remove(messageToEvictIndex);
            int tokenCountOfEvictedMessage = estimator.estimateTokenCountInMessage(evictedMessage);
            currentTokenCount -= tokenCountOfEvictedMessage;

            if (evictedMessage instanceof AiMessage aiMessage && aiMessage.hasToolExecutionRequests()) {
                while (messages.size() > messageToEvictIndex
                        && messages.get(messageToEvictIndex) instanceof ToolExecutionResultMessage) {
                    // Some LLMs (e.g. OpenAI) prohibit ToolExecutionResultMessage(s) without corresponding AiMessage,
                    // so we have to automatically evict orphan ToolExecutionResultMessage(s) if AiMessage was evicted
                    ChatMessage orphanToolExecutionResultMessage = messages.remove(messageToEvictIndex);
                    currentTokenCount -= estimator.estimateTokenCountInMessage(orphanToolExecutionResultMessage);
                }
            }
        }
    }

    /**
     * Replaces the text of the oldest {@link ToolExecutionResultMessage}s with {@link #clearedToolResultPlaceholder},
     * oldest first, until the messages fit into {@code maxTokens}.
     * The most recent {@link #toolResultsToKeep} tool results, results of excluded tools
     * and results that are already cleared are left untouched.
     *
     * @return the token count after clearing
     */
    private int clearOldToolResults(List<ChatMessage> messages, int maxTokens, int currentTokenCount) {
        int toolResultCount = 0;
        for (ChatMessage message : messages) {
            if (message instanceof ToolExecutionResultMessage) {
                toolResultCount++;
            }
        }
        int clearable = toolResultCount - toolResultsToKeep;

        ListIterator<ChatMessage> iterator = messages.listIterator();
        while (iterator.hasNext() && clearable > 0 && currentTokenCount > maxTokens) {
            if (!(iterator.next() instanceof ToolExecutionResultMessage toolResult)) {
                continue;
            }
            clearable--;
            if (toolsExcludedFromClearing.contains(toolResult.toolName()) || isCleared(toolResult)) {
                continue;
            }
            ToolExecutionResultMessage cleared = ToolExecutionResultMessage.builder()
                    .id(toolResult.id())
                    .toolName(toolResult.toolName())
                    .text(clearedToolResultPlaceholder)
                    .isError(toolResult.isError())
                    .attributes(toolResult.attributes())
                    .build();
            iterator.set(cleared);
            currentTokenCount -= tokenCountEstimator.estimateTokenCountInMessage(toolResult);
            currentTokenCount += tokenCountEstimator.estimateTokenCountInMessage(cleared);
        }
        return currentTokenCount;
    }

    private boolean isCleared(ToolExecutionResultMessage toolResult) {
        return toolResult.hasSingleText() && clearedToolResultPlaceholder.equals(toolResult.text());
    }

    @Override
    public void clear() {
        store.deleteMessages(id);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private Object id = ChatMemoryService.DEFAULT;
        private Function<Object, Integer> maxTokensProvider;
        private TokenCountEstimator tokenCountEstimator;
        private ChatMemoryStore store;
        private Boolean alwaysKeepSystemMessageFirst;
        private Integer toolResultsToKeep;
        private String clearedToolResultPlaceholder;
        private Set<String> toolsExcludedFromClearing;

        /**
         * @param id The ID of the {@link ChatMemory}.
         *           If not provided, a "default" will be used.
         * @return builder
         */
        public Builder id(Object id) {
            this.id = id;
            return this;
        }

        /**
         * @param maxTokens The maximum number of tokens to retain.
         *                  Chat memory will retain as many of the most recent messages as can fit into {@code maxTokens}.
         *                  Messages are indivisible. If an old message doesn't fit, it is evicted completely.
         * @param tokenCountEstimator A {@link TokenCountEstimator} responsible for counting tokens in the messages.
         * @return builder
         */
        public Builder maxTokens(Integer maxTokens, TokenCountEstimator tokenCountEstimator) {
            this.maxTokensProvider = (id) -> maxTokens;
            this.tokenCountEstimator = tokenCountEstimator;
            return this;
        }

        /**
         * @param maxTokensProvider A provider that returns the maximum number of tokens to retain.
         *                          The value returned by this provider may change dynamically at runtime.
         *                          Chat memory will always respect the latest value supplied by the provider.
         *                          Messages are indivisible; if an old message doesn't fit under
         *                          the current limit, it is evicted completely.
         * @param tokenCountEstimator A {@link TokenCountEstimator} responsible for counting tokens in the messages.
         * @return builder
         */
        public Builder dynamicMaxTokens(
                Function<Object, Integer> maxTokensProvider, TokenCountEstimator tokenCountEstimator) {
            this.maxTokensProvider = maxTokensProvider;
            this.tokenCountEstimator = tokenCountEstimator;
            return this;
        }

        /**
         * @param store The chat memory store responsible for storing the chat memory state.
         *              If not provided, an {@link SingleSlotChatMemoryStore} will be used.
         * @return builder
         */
        public Builder chatMemoryStore(ChatMemoryStore store) {
            this.store = store;
            return this;
        }

        private ChatMemoryStore store() {
            return store != null ? store : new SingleSlotChatMemoryStore(id);
        }

        /**
         * Specifies whether the system message is always stored at position 0 in the messages list.
         */
        public Builder alwaysKeepSystemMessageFirst(Boolean alwaysKeepSystemMessageFirst) {
            this.alwaysKeepSystemMessageFirst = alwaysKeepSystemMessageFirst;
            return this;
        }

        /**
         * Enables clearing of old tool results. When the messages no longer fit into the window,
         * the text of the oldest {@link ToolExecutionResultMessage}s is replaced with a short placeholder
         * (see {@link #clearedToolResultPlaceholder(String)}) before any message is evicted.
         * The messages stay in place, so each tool call keeps its result.
         * Whole messages are evicted only if clearing does not free enough space.
         * <p>
         * Disabled by default.
         *
         * @param toolResultsToKeep how many of the most recent tool results are never cleared. Must be 0 or greater.
         * @return builder
         */
        public Builder clearOldToolResults(int toolResultsToKeep) {
            this.toolResultsToKeep = toolResultsToKeep;
            return this;
        }

        /**
         * @param clearedToolResultPlaceholder The text that replaces a cleared tool result.
         *                                     Default: {@link #DEFAULT_CLEARED_TOOL_RESULT_PLACEHOLDER}.
         *                                     Used only when {@link #clearOldToolResults(int)} is enabled.
         * @return builder
         */
        public Builder clearedToolResultPlaceholder(String clearedToolResultPlaceholder) {
            this.clearedToolResultPlaceholder = clearedToolResultPlaceholder;
            return this;
        }

        /**
         * @param toolNames Names of tools whose results are never cleared.
         *                  Used only when {@link #clearOldToolResults(int)} is enabled.
         * @return builder
         */
        public Builder toolsExcludedFromClearing(Collection<String> toolNames) {
            this.toolsExcludedFromClearing = toolNames == null ? null : Set.copyOf(toolNames);
            return this;
        }

        public TokenWindowChatMemory build() {
            return new TokenWindowChatMemory(this);
        }
    }

    public static TokenWindowChatMemory withMaxTokens(int maxTokens, TokenCountEstimator tokenCountEstimator) {
        return builder().maxTokens(maxTokens, tokenCountEstimator).build();
    }
}
