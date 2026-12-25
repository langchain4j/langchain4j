package dev.langchain4j.guardrail;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Internal;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.internal.AsyncNotSupported;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.UsageBudgets;
import dev.langchain4j.model.chat.ChatExchange;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Abstract base class for chat executors that provides a common structure and shared functionality
 * for implementing the {@link ChatExecutor} interface.
 *
 * This class encapsulates a {@link ChatRequest} and allows subclasses to define how
 * the request should be processed by implementing the {@code execute(ChatRequest)} method.
 *
 * Subclasses are expected to be immutable and should provide specific implementations for
 * executing chat requests, typically using particular chat models or processing strategies.
 *
 * Responsibilities:
 * - Stores a {@link ChatRequest} object which can be used to build specific chat requests.
 * - Provides standard implementations for executing a chat request with a list of messages
 *   or without any additional input.
 * - Defines an abstract method {@code execute(ChatRequest)} for subclasses to implement
 *   specific execution logic.
 */
@Internal
abstract class AbstractChatExecutor implements ChatExecutor {
    protected final ChatRequest chatRequest;
    protected final InvocationContext invocationContext;
    protected final AiServiceListenerRegistrar eventListenerRegistrar;

    protected AbstractChatExecutor(AbstractBuilder<?> builder) {
        this.chatRequest = ensureNotNull(builder.chatRequest, "chatRequest");
        this.invocationContext = ensureNotNull(builder.invocationContext, "invocationContext");
        this.eventListenerRegistrar = builder.eventListenerRegistrar;
    }

    @Override
    public ChatResponse execute(List<ChatMessage> chatMessages) {
        return exchange(chatMessages).response();
    }

    @Override
    public ChatExchange exchange(List<ChatMessage> chatMessages) {
        var newChatRequest = this.chatRequest.toBuilder().messages(chatMessages).build();
        ChatResponse chatResponse = executeInternal(newChatRequest);
        fireResponseReceivedEvent(newChatRequest, chatResponse);
        return new ChatExchange(newChatRequest, chatResponse);
    }

    @Override
    public CompletableFuture<ChatExchange> exchangeAsync(List<ChatMessage> chatMessages) {
        return failOnThrow(() -> {
            var newChatRequest =
                    this.chatRequest.toBuilder().messages(chatMessages).build();
            return ChatExchanges.exchangeAsync(newChatRequest, executeAndFireResponseReceivedAsync(newChatRequest));
        });
    }

    @Override
    public ChatResponse execute() {
        return executeInternal(this.chatRequest);
    }

    protected void fireRequestIssuedEvent(ChatRequest chatRequest) {
        if (this.eventListenerRegistrar != null) {
            this.eventListenerRegistrar.fireEvent(AiServiceRequestIssuedEvent.builder()
                    .invocationContext(this.invocationContext)
                    .request(chatRequest)
                    .build());
        }
    }

    private void fireResponseReceivedEvent(ChatRequest chatRequest, ChatResponse chatResponse) {
        UsageBudgets.afterModelResponse(
                this.invocationContext, chatResponse == null ? null : chatResponse.tokenUsage());
        if (this.eventListenerRegistrar != null) {
            this.eventListenerRegistrar.fireEvent(AiServiceResponseReceivedEvent.builder()
                    .invocationContext(this.invocationContext)
                    .request(chatRequest)
                    .response(chatResponse)
                    .build());
        }
    }

    private ChatResponse executeInternal(ChatRequest chatRequest) {
        UsageBudgets.beforeModelRequest(this.invocationContext);
        fireRequestIssuedEvent(chatRequest);
        return execute(chatRequest);
    }

    @Override
    public CompletableFuture<ChatResponse> executeAsync(List<ChatMessage> chatMessages) {
        return failOnThrow(() -> {
            var newChatRequest =
                    this.chatRequest.toBuilder().messages(chatMessages).build();
            return executeAndFireResponseReceivedAsync(newChatRequest);
        });
    }

    private CompletableFuture<ChatResponse> executeAndFireResponseReceivedAsync(ChatRequest chatRequest) {
        CompletableFuture<ChatResponse> response = executeInternalAsync(chatRequest);
        CompletableFuture<ChatResponse> responseAfterEvent = response.thenApply(chatResponse -> {
            fireResponseReceivedEvent(chatRequest, chatResponse);
            return chatResponse;
        });
        propagateCancellation(responseAfterEvent, response);
        return responseAfterEvent;
    }

    @Override
    public CompletableFuture<ChatResponse> executeAsync() {
        return executeInternalAsync(this.chatRequest);
    }

    private CompletableFuture<ChatResponse> executeInternalAsync(ChatRequest chatRequest) {
        return failOnThrow(this, "executeAsync(ChatRequest)", () -> {
            UsageBudgets.beforeModelRequest(this.invocationContext);
            fireRequestIssuedEvent(chatRequest);
            return executeAsync(chatRequest);
        });
    }

    /**
     * Executes a given chat request and returns the corresponding chat response.
     *
     * @param chatRequest the chat request to process, containing the input messages and any necessary configurations
     * @return the chat response generated as a result of processing the given chat request
     */
    protected abstract ChatResponse execute(ChatRequest chatRequest);

    /**
     * Non-blocking counterpart of {@link #execute(ChatRequest)}.
     * <p>
     * The default implementation returns a failed future carrying {@link AsyncNotSupportedException}; subclasses that support
     * non-blocking execution should override it (consistent with {@code ChatModel#doChatAsync} and
     * {@code HttpClient#executeAsync}).
     *
     * @param chatRequest the chat request to process, containing the input messages and any necessary configurations
     * @return a {@link CompletableFuture} that completes with the chat response
     */
    protected CompletableFuture<ChatResponse> executeAsync(ChatRequest chatRequest) {
        return AsyncNotSupported.failedFuture(getClass(), "executeAsync");
    }
}
