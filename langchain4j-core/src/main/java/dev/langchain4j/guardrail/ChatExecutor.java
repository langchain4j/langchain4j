package dev.langchain4j.guardrail;

import dev.langchain4j.Experimental;
import dev.langchain4j.Internal;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.internal.AsyncNotSupported;
import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.ChatExchange;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.AiServiceEvent;
import dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
import dev.langchain4j.observability.api.listener.AiServiceListener;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Generic executor interface that defines a chat interaction
 * <p>
 * When built with an event listener registrar, the built-in executors fire an
 * {@link AiServiceRequestIssuedEvent} for every request they send. They fire
 * an {@link AiServiceResponseReceivedEvent} only for the methods that take
 * chat messages (used for output guardrail reprompts): for {@link #execute()} and {@link #executeAsync()}, the caller
 * fires it.
 */
public interface ChatExecutor {

    /**
     * Execute a chat request
     * @return The response
     */
    ChatResponse execute();

    /**
     * Executes a chat request using the provided chat messages
     * @param chatMessages The chat messages containing the context of the conversation.
     *                     It provides the history of messages required for proper interaction with the chat model
     * @return A response object containing the AI's response and additional metadata.
     */
    ChatResponse execute(List<ChatMessage> chatMessages);

    /**
     * Non-blocking counterpart of {@link #execute()}.
     * <p>
     * The default implementation returns a failed future carrying {@link AsyncNotSupportedException}; the built-in executors override it to
     * call the model without blocking (via the async/reactive model APIs). Used by output-guardrail reprompts on the
     * non-blocking AI Service paths. Consistent with {@code ChatModel#doChatAsync} and the other async defaults, a
     * blocking executor is not silently run on the calling thread.
     * <p>
     * An implementation must not throw and must not return {@code null}: every failure completes the returned future
     * exceptionally.
     *
     * @return a {@link CompletableFuture} that completes with the response
     * @since 1.20.0
     */
    @Experimental
    default CompletableFuture<ChatResponse> executeAsync() {
        return AsyncNotSupported.failedFuture(getClass(), "executeAsync");
    }

    /**
     * Non-blocking counterpart of {@link #execute(List)}.
     * <p>
     * The default implementation returns a failed future carrying {@link AsyncNotSupportedException}; the built-in executors override it to
     * call the model without blocking (via the async/reactive model APIs). Used by output-guardrail reprompts on the
     * non-blocking AI Service paths. Consistent with {@code ChatModel#doChatAsync} and the other async defaults, a
     * blocking executor is not silently run on the calling thread.
     * <p>
     * An implementation must not throw and must not return {@code null}: every failure, including an invalid argument,
     * completes the returned future exceptionally.
     *
     * @param chatMessages The chat messages containing the context of the conversation.
     * @return a {@link CompletableFuture} that completes with the response
     * @since 1.20.0
     */
    @Experimental
    default CompletableFuture<ChatResponse> executeAsync(List<ChatMessage> chatMessages) {
        return AsyncNotSupported.failedFuture(getClass(), "executeAsync");
    }

    /**
     * Like {@link #execute(List)}, but also returns the request that produced the response. When the response is the
     * result of a tool-calling loop, the request is the last one sent to the model, with the tool calls and tool
     * results of all rounds.
     * <p>
     * The default implementation calls {@link #execute(List)} and returns {@code null} as the request, because the
     * request that the executor sent is not known.
     *
     * @param chatMessages The chat messages containing the context of the conversation.
     * @return the response and the request that produced it; {@link ChatExchange#request()} is {@code null} when the
     *         request is not known
     * @since 1.23.0
     */
    @Experimental
    default ChatExchange exchange(List<ChatMessage> chatMessages) {
        return new ChatExchange(null, execute(chatMessages));
    }

    /**
     * Non-blocking counterpart of {@link #exchange(List)}.
     * <p>
     * The default implementation calls {@link #executeAsync(List)}. The {@link ChatExchange#request()} of its result is
     * {@code null}, because the request that the executor sent is not known.
     * <p>
     * An implementation must not throw and must not return a {@code null} future: every failure, including an invalid
     * argument, completes the returned future exceptionally.
     *
     * @param chatMessages The chat messages containing the context of the conversation.
     * @return a {@link CompletableFuture} that completes with the request and the response
     * @since 1.23.0
     */
    @Experimental
    default CompletableFuture<ChatExchange> exchangeAsync(List<ChatMessage> chatMessages) {
        return failOnThrow(() -> ChatExchanges.exchangeAsync(null, executeAsync(chatMessages)));
    }

    /**
     * Creates a new {@link SynchronousBuilder} instance for constructing {@link ChatExecutor} objects
     * that perform synchronous chat requests.
     *
     * @return A new {@link SynchronousBuilder} instance to configure and build a {@link ChatExecutor}.
     */
    static SynchronousBuilder builder(ChatModel chatModel) {
        return new SynchronousBuilder(chatModel);
    }

    /**
     * Creates a new {@link StreamingToSynchronousBuilder} instance for constructing {@link ChatExecutor} objects
     * that perform streaming chat requests.
     *
     * @return A new {@link StreamingToSynchronousBuilder} instance to configure and build a {@link ChatExecutor}.
     */
    static StreamingToSynchronousBuilder builder(StreamingChatModel streamingChatModel) {
        return new StreamingToSynchronousBuilder(streamingChatModel);
    }

    /**
     * An abstract base-builder class for constructing instances of {@link ChatExecutor}.
     *
     * This class provides a fluent API for setting required components, such as
     * {@link ChatRequest}, and defines a contract for building {@link ChatExecutor}
     * instances. Subclasses should implement the {@code build()} method to ensure
     * proper construction of the target chat executor object.
     *
     * @param <T> the type of the builder subclass for enabling fluent method chaining
     */
    abstract class AbstractBuilder<T extends AbstractBuilder<T>> {
        protected ChatRequest chatRequest;
        protected InvocationContext invocationContext;
        protected AiServiceListenerRegistrar eventListenerRegistrar;

        protected AbstractBuilder() {}

        /**
         * Sets the {@link ChatRequest} instance for the synchronousBuilder.
         * The {@link ChatRequest} encapsulates the input messages and parameters required
         * to generate a response from the chat model.
         *
         * @param chatRequest the {@link ChatRequest} containing the input messages and parameters
         * @return the updated SynchronousBuilder instance
         */
        public AbstractBuilder<T> chatRequest(ChatRequest chatRequest) {
            this.chatRequest = chatRequest;
            return this;
        }

        /**
         * Sets the {@link InvocationContext} instance for the builder.
         * The {@link InvocationContext} provides contextual information
         * that can be used during the execution of the chat request.
         *
         * @param invocationContext the {@link InvocationContext} containing contextual information
         * @return the updated builder instance of type {@code T} for method chaining
         */
        public AbstractBuilder<T> invocationContext(InvocationContext invocationContext) {
            this.invocationContext = invocationContext;
            return this;
        }

        /**
         * Sets the {@link AiServiceListenerRegistrar} instance for the builder.
         * The {@link AiServiceListenerRegistrar} facilitates the registration and
         * management of {@link AiServiceListener}s, allowing the builder to
         * configure event listeners for handling {@link AiServiceEvent}s.
         *
         * @param eventListenerRegistrar the {@link AiServiceListenerRegistrar} to use for managing event listeners
         * @return the updated builder instance of type {@code T} for method chaining
         */
        public AbstractBuilder<T> eventListenerRegistrar(AiServiceListenerRegistrar eventListenerRegistrar) {
            this.eventListenerRegistrar = eventListenerRegistrar;
            return this;
        }

        /**
         * Constructs and returns an instance of {@link ChatExecutor}.
         * Ensures that all required parameters have been appropriately set
         * before building the {@link ChatExecutor}.
         *
         * @return a fully constructed {@link ChatExecutor} instance
         */
        public abstract ChatExecutor build();
    }

    /**
     * SynchronousBuilder for constructing instances of {@link ChatExecutor}.
     *
     * This synchronousBuilder provides a fluent API for setting required components
     * like {@link ChatRequest}, and for building an instance of the {@link ChatExecutor}.
     */
    class SynchronousBuilder extends AbstractBuilder<SynchronousBuilder> {
        protected final ChatModel chatModel;

        protected SynchronousBuilder(ChatModel chatModel) {
            this.chatModel = ensureNotNull(chatModel, "chatModel");
        }

        /**
         * Constructs and returns an instance of {@link ChatExecutor}.
         * Ensures that all required parameters have been appropriately set
         * before building the {@link ChatExecutor}.
         *
         * @return a fully constructed {@link ChatExecutor} instance
         */
        public ChatExecutor build() {
            return new DirectChatExecutor(this);
        }
    }

    /**
     * StreamingToSynchronousBuilder for constructing instances of {@link ChatExecutor}.
     *
     * This streaming build provides a fluent API for setting required components
     * like {@link ChatRequest}, and for building an instance of the {@link ChatExecutor}
     * that simulates streaming.
     */
    class StreamingToSynchronousBuilder extends AbstractBuilder<StreamingToSynchronousBuilder> {
        protected final StreamingChatModel streamingChatModel;
        protected Consumer<Throwable> errorHandler;

        protected StreamingToSynchronousBuilder(StreamingChatModel streamingChatModel) {
            this.streamingChatModel = ensureNotNull(streamingChatModel, "streamingChatModel");
        }

        /**
         * Sets a custom error handler to manage exceptions or errors that occur during the execution.
         * <p>
         * The error handler is called first; then {@link ChatExecutor#execute()} fails with the same error, and the
         * future returned by {@link ChatExecutor#executeAsync()} completes exceptionally with it. So a caller that also
         * handles the thrown error or the failed future sees the error twice. An error that the model reports after
         * the complete response goes to the error handler only: {@link ChatExecutor#execute()} returns the response.
         *
         * @param errorHandler a {@link Consumer} of {@link Throwable} that processes the error
         * @return the current {@link StreamingToSynchronousBuilder} instance for method chaining
         */
        public StreamingToSynchronousBuilder errorHandler(Consumer<Throwable> errorHandler) {
            this.errorHandler = errorHandler;
            return this;
        }

        /**
         * Constructs and returns an instance of {@link ChatExecutor}.
         * Ensures that all required parameters have been appropriately set
         * before building the {@link ChatExecutor}.
         *
         * @return a fully constructed {@link ChatExecutor} instance
         */
        public ChatExecutor build() {
            return new StreamingToSynchronousChatExecutor(this);
        }

        /**
         * Builds a chat executor whose asynchronous calls use the supplied invocation function.
         * TokenStream can then use handler-based models without requiring a reactive publisher.
         * The function owns asynchronous error delivery. Synchronous calls still use the streaming model.
         *
         * @param invoker submits the prepared request and returns its complete response
         * @return the configured chat executor
         * @since 1.26.0
         */
        @Internal
        public ChatExecutor buildWithAsyncInvoker(Function<ChatRequest, CompletableFuture<ChatResponse>> invoker) {
            return new StreamingToSynchronousChatExecutor(this, ensureNotNull(invoker, "invoker"));
        }
    }
}
