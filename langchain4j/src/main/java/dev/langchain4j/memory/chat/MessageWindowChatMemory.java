package dev.langchain4j.memory.chat;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.service.memory.ChatMemoryService;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * This chat memory operates as a sliding window whose size is controlled by a {@link #maxMessagesProvider}.
 * It retains as many of the most recent messages as can fit into the window.
 * If there isn't enough space for a new message, the oldest one is evicted.
 * <p>
 * The maximum number of messages can be provided either statically or dynamically
 * through the {@code maxMessagesProvider}. When supplied dynamically, the effective
 * window size can change at runtime, and the sliding-window behavior always respects
 * the most recent value returned by the provider.
 * <p>
 * The rules for {@link SystemMessage}:
 * <ul>
 * <li>Once added, a {@code SystemMessage} is always retained, it cannot be removed.</li>
 * <li>Only one {@code SystemMessage} can be held at a time.</li>
 * <li>If a new {@code SystemMessage} with the same content is added, it is ignored.</li>
 * <li>If a new {@code SystemMessage} with different content is added, the previous {@code SystemMessage} is removed.
 * Unless {@link Builder#alwaysKeepSystemMessageFirst(Boolean)} is set to {@code true},
 * the new {@code SystemMessage} is added to the end of the message list.</li>
 * </ul>
 * If an {@link AiMessage} containing {@link ToolExecutionRequest}(s) is evicted,
 * the following orphan {@link ToolExecutionResultMessage}(s) are also automatically evicted
 * to avoid problems with some LLM providers (such as OpenAI)
 * that prohibit sending orphan {@code ToolExecutionResultMessage}(s) in the request.
 * <p>
 * The state of chat memory is stored in {@link ChatMemoryStore} ({@link SingleSlotChatMemoryStore} is used by default).
 */
public class MessageWindowChatMemory implements ChatMemory {

    private final Object id;
    private final Function<Object, Integer> maxMessagesProvider;
    private final ChatMemoryStore store;
    private final boolean alwaysKeepSystemMessageFirst;
    private final ToolResultCompactor toolResultCompactor;

    private MessageWindowChatMemory(Builder builder) {
        this.id = ensureNotNull(builder.id, "id");
        this.maxMessagesProvider = ensureNotNull(builder.maxMessagesProvider, "maxMessagesProvider");
        ensureGreaterThanZero(this.maxMessagesProvider.apply(this.id), "maxMessages");
        this.store = ensureNotNull(builder.store(), "store");
        this.alwaysKeepSystemMessageFirst = getOrDefault(builder.alwaysKeepSystemMessageFirst, false);
        this.toolResultCompactor = builder.toolResultCompactor;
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
            Optional<SystemMessage> systemMessage = SystemMessage.findFirst(messages);
            if (systemMessage.isPresent()) {
                if (systemMessage.get().equals(message)) {
                    return false; // do not add the same system message
                } else {
                    messages.remove(systemMessage.get()); // need to replace existing system message
                }
            }
        }

        if (message instanceof SystemMessage && this.alwaysKeepSystemMessageFirst) {
            messages.add(0, message);
        } else {
            messages.add(message);
        }

        if (toolResultCompactor != null) {
            toolResultCompactor.compact(messages);
        }

        Integer maxMessages = this.maxMessagesProvider.apply(this.id);
        ensureGreaterThanZero(maxMessages, "maxMessages");
        ensureCapacity(messages, maxMessages);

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
        Integer maxMessages = this.maxMessagesProvider.apply(this.id);
        ensureGreaterThanZero(maxMessages, "maxMessages");
        messages = new ArrayList<>(messages);
        ensureCapacity(messages, maxMessages);
        store.updateMessages(id, messages);
    }

    @Override
    public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
        return failOnThrow(() -> {
            Integer maxMessages = this.maxMessagesProvider.apply(this.id);
            ensureGreaterThanZero(maxMessages, "maxMessages");
            List<ChatMessage> windowed = new ArrayList<>(messages);
            ensureCapacity(windowed, maxMessages);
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
        Integer maxMessages = this.maxMessagesProvider.apply(this.id);
        ensureGreaterThanZero(maxMessages, "maxMessages");
        List<ChatMessage> messages = new LinkedList<>(stored);
        if (toolResultCompactor != null) {
            toolResultCompactor.compact(messages);
        }
        ensureCapacity(messages, maxMessages);
        return messages;
    }

    private static void ensureCapacity(List<ChatMessage> messages, int maxMessages) {
        while (messages.size() > maxMessages) {

            int messageToEvictIndex = 0;
            if (messages.get(0) instanceof SystemMessage) {
                messageToEvictIndex = 1;
            }

            ChatMessage evictedMessage = messages.remove(messageToEvictIndex);
            if (evictedMessage instanceof AiMessage aiMessage && aiMessage.hasToolExecutionRequests()) {
                while (messages.size() > messageToEvictIndex
                        && messages.get(messageToEvictIndex) instanceof ToolExecutionResultMessage) {
                    // Some LLMs (e.g. OpenAI) prohibit ToolExecutionResultMessage(s) without corresponding AiMessage,
                    // so we have to automatically evict orphan ToolExecutionResultMessage(s) if AiMessage was evicted
                    messages.remove(messageToEvictIndex);
                }
            }
        }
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
        private Function<Object, Integer> maxMessagesProvider;
        private ChatMemoryStore store;
        private Boolean alwaysKeepSystemMessageFirst;
        private ToolResultCompactor toolResultCompactor;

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
         * @param maxMessages The maximum number of messages to retain.
         *                    If there isn't enough space for a new message, the oldest one is evicted.
         * @return builder
         */
        public Builder maxMessages(Integer maxMessages) {
            this.maxMessagesProvider = (id) -> maxMessages;
            return this;
        }

        /**
         * @param maxMessagesProvider A provider that provides the maximum number of messages to retain.
         *                                   The returned value may change dynamically at runtime.
         *                                   If there isn't enough space for a new message under the current limit,
         *                                   the oldest one is evicted.
         * @return builder
         */
        public Builder dynamicMaxMessages(Function<Object, Integer> maxMessagesProvider) {
            this.maxMessagesProvider = maxMessagesProvider;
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
         * @param toolResultCompactor An optional {@link ToolResultCompactor} that clears old tool
         *                            execution results before the eviction strategy removes whole messages.
         *                            If not provided, tool results are evicted like any other message.
         * @return builder
         * @since 1.27.0
         */
        @dev.langchain4j.Experimental
        public Builder toolResultCompactor(ToolResultCompactor toolResultCompactor) {
            this.toolResultCompactor = toolResultCompactor;
            return this;
        }

        public MessageWindowChatMemory build() {
            return new MessageWindowChatMemory(this);
        }
    }

    public static MessageWindowChatMemory withMaxMessages(int maxMessages) {
        return builder().maxMessages(maxMessages).build();
    }
}
