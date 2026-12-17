package dev.langchain4j.service;

import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;
import dev.langchain4j.Internal;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.guardrail.ChatExecutor;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.ChatExchange;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.ToolServiceResult;
import dev.langchain4j.service.tool.loop.ToolLoopExecutionProfile;
import dev.langchain4j.service.tool.loop.ToolLoopModelInvoker;
import dev.langchain4j.service.tool.loop.ToolLoopRequest;
import dev.langchain4j.service.tool.loop.ToolLoopResult;
import org.jspecify.annotations.Nullable;

/**
 * Builds the {@link ChatExecutor} handed to output guardrails on a {@code reprompt()}.
 * <p>
 * Output guardrails must only ever see a final textual response, never an intermediate tool-only
 * {@link dev.langchain4j.data.message.AiMessage}. So when the reprompted model call requests tools, this executor
 * fully resolves them through the shared tool loop before returning, instead of handing
 * the raw response straight to the next guardrail.
 * <p>
 * The same logic is used by every AI Service mode; they differ only in the model invoker used to perform each
 * model call: {@link #wrap} drives the synchronous tool loop (a {@code ChatModel} for the synchronous path, a
 * blocking {@code StreamingChatModel} call for the {@code TokenStream} path), while {@link #wrapAsync} drives the
 * asynchronous tool loop (a {@code ChatModel.chatAsync} for the {@code CompletableFuture} path, a non-blocking
 * {@code StreamingChatModel} call for the reactive {@code Flow.Publisher} path).
 */
@Internal
final class ToolAwareRepromptExecutor {

    private ToolAwareRepromptExecutor() {}

    /**
     * The last request of the tool loop and the response it ended with.
     */
    private static ChatExchange toolLoopExchange(ChatExchange initial, ToolLoopResult result) {
        var request = result.lastChatRequest().orElse(initial.request());
        if (result instanceof ToolLoopResult.Completed completed) {
            return new ChatExchange(request, completed.aggregateResponse());
        } else if (result instanceof ToolLoopResult.ReturnedImmediately immediate) {
            return new ChatExchange(request, immediate.aggregateResponse());
        } else if (result instanceof ToolLoopResult.Suspended) {
            throw new UnsupportedFeatureException("The LLM called a tool that requires approval while an output"
                    + " guardrail reprompted it. A reprompt cannot suspend the invocation, so the invocation fails"
                    + " instead of running the call without approval");
        } else {
            throw new UnsupportedFeatureException(
                    "Unsupported tool loop result: %s".formatted(result.getClass().getName()));
        }
    }

    private static ToolLoopRequest reusingOrFallbackRepromptRequest(
            @Nullable ToolServiceResult previousResult,
            ChatResponse response,
            List<ChatMessage> messages,
            Supplier<ToolLoopRequest> fallback) {
        // Reuse keeps the original execution profile and invoker, including the future's cancellation wiring.
        return Optional.ofNullable(previousResult)
                .flatMap(result -> result.buildRepromptRequest(response, messages))
                .orElseGet(fallback);
    }

    // Streaming adapters and older overrides have no runner result to reuse.
    private static ToolLoopRequest firstResponseRepromptRequest(
            AiServiceContext context,
            ChatRequestParameters parameters,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            ToolLoopExecutionProfile profile,
            ToolLoopModelInvoker invoker,
            ChatResponse response,
            List<ChatMessage> messages) {
        return context.toolService.requestWithPreparedTools(context, invocationContext, toolServiceContext)
                .executionProfile(profile)
                .modelInvoker(invoker)
                .parameters(parameters)
                .firstResponse(response)
                .messages(messages)
                .build();
    }

    /**
     * Synchronous tool-aware wrapper: {@link ChatExecutor#execute(List)} resolves any reprompt-requested tools
     * through the synchronous tool loop. Used by the synchronous and {@code TokenStream} output-guardrail paths.
     * Reuses the runner state of {@code previousResult} when it has any.
     * Otherwise it starts from {@code toolServiceContext}.
     */
    static ChatExecutor wrap(
            ChatExecutor rawChatExecutor,
            AiServiceContext context,
            @Nullable ToolServiceResult previousResult,
            ChatRequestParameters parameters,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            Function<ChatRequest, ChatResponse> chatModelInvoker) {
        return new ChatExecutor() {
            @Override
            public ChatResponse execute() {
                return rawChatExecutor.execute();
            }

            @Override
            public ChatResponse execute(List<ChatMessage> chatMessages) {
                return exchange(chatMessages).response();
            }

            @Override
            public ChatExchange exchange(List<ChatMessage> chatMessages) {
                ChatExchange initial = rawChatExecutor.exchange(chatMessages);

                if (!initial.response().aiMessage().hasToolExecutionRequests()) {
                    return initial;
                }

                var request = reusingOrFallbackRepromptRequest(
                        previousResult,
                        initial.response(),
                        chatMessages,
                        () -> firstResponseRepromptRequest(
                                context,
                                parameters,
                                invocationContext,
                                toolServiceContext,
                                ToolLoopExecutionProfile.sync(),
                                model -> CompletableFuture.completedFuture(
                                        chatModelInvoker.apply(model.chatRequest())),
                                initial.response(),
                                chatMessages));
                return toolLoopExchange(initial, ToolService.runToolLoopSync(context, request));
            }
        };
    }

    /**
     * Non-blocking tool-aware wrapper: {@link ChatExecutor#executeAsync(List)} resolves any reprompt-requested
     * tools through the asynchronous tool loop, so the guardrail still only ever sees a final textual response,
     * without blocking the delivery thread. Used by the {@code CompletableFuture} and reactive output-guardrail
     * paths; {@code asyncChatModelInvoker} performs each model call (a {@code ChatModel.chatAsync} for the former,
     * a non-blocking {@code StreamingChatModel} call for the latter).
     * Reuses the runner state of {@code previousResult} when it has any.
     * Otherwise it starts from {@code toolServiceContext}.
     */
    static ChatExecutor wrapAsync(
            ChatExecutor rawChatExecutor,
            AiServiceContext context,
            @Nullable ToolServiceResult previousResult,
            ChatRequestParameters parameters,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            Function<ChatRequest, CompletableFuture<ChatResponse>> asyncChatModelInvoker) {
        return new ChatExecutor() {
            @Override
            public ChatResponse execute() {
                return rawChatExecutor.execute();
            }

            @Override
            public ChatResponse execute(List<ChatMessage> chatMessages) {
                return rawChatExecutor.execute(chatMessages);
            }

            @Override
            public CompletableFuture<ChatResponse> executeAsync(List<ChatMessage> chatMessages) {
                CompletableFuture<ChatExchange> exchange = exchangeAsync(chatMessages);
                CompletableFuture<ChatResponse> response = exchange.thenApply(ChatExchange::response);
                propagateCancellation(response, exchange);
                return response;
            }

            @Override
            public CompletableFuture<ChatExchange> exchangeAsync(List<ChatMessage> chatMessages) {
                CompletableFuture<ChatExchange> initialExchange = rawChatExecutor.exchangeAsync(chatMessages);
                CompletableFuture<ChatExchange> exchange = initialExchange.thenCompose(initial -> {
                    if (!initial.response().aiMessage().hasToolExecutionRequests()) {
                        return CompletableFuture.completedFuture(initial);
                    }
                    var request = reusingOrFallbackRepromptRequest(
                            previousResult,
                            initial.response(),
                            chatMessages,
                            () -> firstResponseRepromptRequest(
                                    context,
                                    parameters,
                                    invocationContext,
                                    toolServiceContext,
                                    ToolLoopExecutionProfile.async(),
                                    model -> asyncChatModelInvoker.apply(model.chatRequest()),
                                    initial.response(),
                                    chatMessages));
                    return context.toolLoopRunner
                            .run(request)
                            .thenApply(result -> toolLoopExchange(initial, result));
                });
                propagateCancellation(exchange, initialExchange);
                return exchange;
            }
        };
    }
}
