package dev.langchain4j.service;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Exceptions.restoreInterruptIfInterrupted;
import static dev.langchain4j.service.AiServiceParamsUtil.chatRequestParameters;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.guardrail.ChatExecutor;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatExchange;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.memory.ChatMemoryService;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.loop.ToolLoopConfig;
import dev.langchain4j.service.tool.loop.ToolLoopContexts;
import dev.langchain4j.service.tool.loop.ToolLoopExecutionProfile;
import dev.langchain4j.service.tool.loop.ToolLoopModelInvoker;
import dev.langchain4j.service.tool.loop.ToolLoopModelRequest;
import dev.langchain4j.service.tool.loop.ToolLoopObserver;
import dev.langchain4j.service.tool.loop.ToolLoopRequest;
import dev.langchain4j.service.tool.loop.ToolLoopResult;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

final class StreamingToolLoopAdapter {
    private static final ToolLoopObserver NO_REPROMPT_CALLBACKS = new ToolLoopObserver() {};

    private final Preparation preparation;
    private final ToolLoopRequest request;
    private final RepromptMode repromptMode;
    private final boolean hasOutputGuardrails;

    private enum RepromptMode {
        SYNCHRONOUS,
        ASYNC_EXCHANGE,
        REACTIVE
    }

    record RunInputs(ToolLoopModelInvoker invoker, ToolLoopObserver observer, CompletableFuture<?> cancellation) {}

    private StreamingToolLoopAdapter(Preparation preparation, ToolLoopRequest request, RepromptMode repromptMode) {
        this.preparation = preparation;
        this.request = request;
        this.repromptMode = repromptMode;
        this.hasOutputGuardrails = preparation
                .context()
                .guardrailService()
                .hasOutputGuardrails(preparation.parameters().methodKey());
    }

    /**
     * Memory lookup and request preparation can throw. Call inside the error boundary of the stream start.
     */
    static StreamingToolLoopAdapter prepareForTokenStream(
            AiServiceTokenStreamParameters parameters,
            List<ChatMessage> messages,
            InvocationContext invocation,
            ToolLoopConfig config,
            RunInputs runInputs,
            TokenStreamDelivery delivery) {
        var preparation = Preparation.forRun(parameters, messages, invocation, config);
        var builder =
                preparation.prepareRequest(runInputs).executionProfile(ToolLoopExecutionProfile.asyncDecisionsOnly());
        var request = ToolLoopContexts.withStreamingOptions(builder)
                .responseExecutor(delivery.responseExecutor().orElse(null))
                .cleanupExecutor(delivery.cleanupExecutor().orElse(null))
                .afterRegistration(delivery::afterRegistration)
                .dispatchWithoutJoining(true)
                .preserveExceptionIdentity(true)
                .recordEagerResults(true)
                .cancelableAfterCompletion(true)
                .recordsRepromptSource(true)
                .build();
        var mode = !delivery.hasResponseProcessor() && config.toolExecutor().isPresent()
                ? RepromptMode.ASYNC_EXCHANGE
                : RepromptMode.SYNCHRONOUS;
        return new StreamingToolLoopAdapter(preparation, request, mode);
    }

    /**
     * Memory lookup and request preparation can throw. Call inside the error boundary of the subscription.
     */
    static StreamingToolLoopAdapter prepareForPublisher(
            AiServiceTokenStreamParameters parameters,
            List<ChatMessage> messages,
            InvocationContext invocation,
            ToolLoopConfig config,
            RunInputs runInputs) {
        var preparation = Preparation.forRun(parameters, messages, invocation, config);
        var builder = preparation.prepareRequest(runInputs).executionProfile(ToolLoopExecutionProfile.async());
        var request = ToolLoopContexts.withStreamingOptions(builder)
                .afterRegistration(Runnable::run)
                .dispatchWithoutJoining(false)
                .preserveExceptionIdentity(false)
                .recordEagerResults(false)
                .cancelableAfterCompletion(true)
                .recordsRepromptSource(true)
                .build();
        return new StreamingToolLoopAdapter(preparation, request, RepromptMode.REACTIVE);
    }

    boolean hasOutputGuardrails() {
        return hasOutputGuardrails;
    }

    boolean usesAsyncTokenStreamReprompts() {
        return repromptMode == RepromptMode.ASYNC_EXCHANGE;
    }

    boolean hasOutputValidation() {
        return hasOutputGuardrails && preparation.guardrails().isPresent();
    }

    @SuppressWarnings("removal")
    static ToolLoopConfig configuration(AiServiceTokenStreamParameters parameters) {
        var context = parameters.context();
        var config = context.effectiveToolLoopConfig();

        return (parameters.toolExecutor() != null)
                ? config.toBuilder().toolExecutor(parameters.toolExecutor()).build()
                : config;
    }

    private static GuardrailRequestParams guardrailsForRun(
            AiServiceTokenStreamParameters parameters, InvocationContext invocation, GuardrailRequestParams params) {
        return (invocation == parameters.invocationContext())
                ? params
                : params.toBuilder().invocationContext(invocation).build();
    }

    CompletableFuture<ToolLoopResult> runToolLoop() {
        return preparation.context().toolLoopRunner.run(request);
    }

    private record Preparation(
            AiServiceTokenStreamParameters parameters,
            List<ChatMessage> messages,
            InvocationContext invocation,
            ToolLoopConfig config,
            Optional<GuardrailRequestParams> guardrails,
            @Nullable ChatMemory memory) {

        private static Preparation forRun(
                AiServiceTokenStreamParameters parameters,
                List<ChatMessage> messages,
                InvocationContext invocation,
                ToolLoopConfig config) {
            var context = parameters.context();
            var guardrails = Optional.ofNullable(parameters.commonGuardrailParams())
                    .map(params -> guardrailsForRun(parameters, invocation, params));
            var memory = context.hasChatMemory()
                    ? context.chatMemoryService.getOrCreateInvocationChatMemory(invocation)
                    : null;
            return new Preparation(parameters, messages, invocation, config, guardrails, memory);
        }

        private AiServiceContext context() {
            return parameters.context();
        }

        private ToolLoopRequest.Builder prepareRequest(RunInputs runInputs) {
            var builder = toolLoopRequestBuilder()
                    .modelInvoker(runInputs.invoker())
                    .chatMemory(memory)
                    .observer(runInputs.observer())
                    .cancellation(runInputs.cancellation());
            var requestParameters = chatRequestParameters(invocation.methodArguments(), null);
            if (parameters.toolApprovalResponse() != null) {
                builder.resume(parameters.toolApprovalResponse()).parameters(requestParameters);
            } else {
                builder.firstRequest(ChatRequest.builder()
                        .messages(messages)
                        .parameters(requestParameters)
                        .build());
                ToolService.userMessageForModel(context(), invocation, memory).ifPresent(builder::userMessageForModel);
            }
            return builder;
        }

        @SuppressWarnings("removal")
        private ToolLoopRequest.Builder toolLoopRequestBuilder() {
            var context = parameters.context();
            var prepared = parameters.toolServiceContext();
            if (prepared != null) {
                // Framework callers may have built executors and guardrail keys outside this service.
                if (invocation != parameters.invocationContext()) {
                    prepared = prepared.toBuilder().callsOfTheTurn(null).build();
                }
                var params = prepared.guardrailRequestParams()
                        .map(value -> guardrailsForRun(parameters, invocation, value))
                        .or(() -> guardrails)
                        .orElse(null);
                return context.toolService
                        .requestWithPreparedTools(config, invocation, prepared)
                        .guardrailRequestParams(params);
            } else {
                var builder = context.toolService
                        .configureStreamingTools(ToolLoopRequest.builder(config), invocation, messages)
                        .invocationContext(invocation)
                        .guardrailRequestParams(guardrails.orElse(null));
                if (parameters.methodKey() instanceof Method method) {
                    builder.methodKey(DefaultAiServices.methodKey(method));
                } else if (parameters.methodKey() instanceof String key) {
                    builder.methodKey(key);
                }
                parameters
                        .reviewInput()
                        .ifPresent(review -> builder.userMessageForReview(review.userMessage())
                                .retrievedTextsForReview(review.retrievedTexts()));
                return builder;
            }
        }
    }

    CompletableFuture<ChatResponse> startModelCall(
            ToolLoopModelRequest model, Consumer<CompletableFuture<ChatResponse>> start) {
        var response = new CompletableFuture<ChatResponse>();
        startModelCall(model, response, () -> start.accept(response), response::completeExceptionally);
        return response;
    }

    void startModelCall(
            ToolLoopModelRequest model,
            CompletableFuture<ChatResponse> response,
            Runnable start,
            Consumer<Throwable> onError) {
        ToolLoopContexts.startModelCallAfterRegistration(model, () -> {
            if (!request.cancellation().isCancelled() && !response.isDone()) {
                try {
                    CurrentInvocation.runWith(preparation.invocation(), start);
                } catch (VirtualMachineError fatal) {
                    response.completeExceptionally(fatal);
                    throw fatal;
                } catch (Throwable failure) {
                    restoreInterruptIfInterrupted(failure);
                    onError.accept(failure);
                }
            }
        });
    }

    static ChatResponse terminalResponse(ToolLoopResult result) {
        if (result instanceof ToolLoopResult.Completed completed) {
            return completed.aggregateResponse();
        } else if (result instanceof ToolLoopResult.ReturnedImmediately immediate) {
            return immediate.aggregateResponse();
        } else if (result instanceof ToolLoopResult.Suspended suspended) {
            var response = suspended.suspendedResponse();
            return response.toBuilder()
                    .aiMessage(ToolApprovalMarker.mark(response.aiMessage(), suspended.toolApprovalRequest()))
                    .metadata(response.metadata().toBuilder()
                            .tokenUsage(result.aggregateTokenUsage().orElse(null))
                            .build())
                    .build();
        } else {
            throw new UnsupportedFeatureException("Unsupported tool loop result: %s"
                    .formatted(result.getClass().getName()));
        }
    }

    OutputGuardrailRequest buildOutputGuardrailRequest(
            ToolLoopResult.Completed result,
            StreamingChatModel model,
            BiConsumer<ChatRequest, CompletableFuture<ChatResponse>> startReprompt) {
        return OutputGuardrailRequest.builder()
                .responseFromLLM(result.aggregateResponse())
                .chatExecutor(new DeferredReprompt(result, model, startReprompt))
                .requestParams(preparation
                        .guardrails()
                        .orElseThrow(() -> new IllegalStateException("Missing output guardrail parameters"))
                        .toBuilder()
                        .chatMemory(guardrailMemory(result))
                        .build())
                .chatRequest(result.lastChatRequest().or(request::firstRequest).orElse(null))
                .build();
    }

    // Both entry points share the same prepared tools, transformed request and model.
    // An existing custom guardrail can still call the synchronous ChatExecutor methods.
    private record RepromptExecutors(ChatExecutor synchronous, ChatExecutor asynchronous) {
        private RepromptExecutors(ChatExecutor executor) {
            this(executor, executor);
        }
    }

    private final class DeferredReprompt implements ChatExecutor {
        private final ToolLoopResult.Completed result;
        private final StreamingChatModel model;
        private final BiConsumer<ChatRequest, CompletableFuture<ChatResponse>> startReprompt;
        private @Nullable RepromptExecutors executors;

        private DeferredReprompt(
                ToolLoopResult.Completed result,
                StreamingChatModel model,
                BiConsumer<ChatRequest, CompletableFuture<ChatResponse>> startReprompt) {
            this.result = result;
            this.model = model;
            this.startReprompt = startReprompt;
        }

        private synchronized RepromptExecutors executors() {
            if (executors == null) {
                var source = ToolLoopContexts.streamingRepromptSource(request, result, preparation.messages());
                executors = prepareRepromptExecutors(source);
            }
            return executors;
        }

        private RepromptExecutors prepareRepromptExecutors(ToolLoopResult.Completed source) {
            var builder = ChatExecutor.builder(model);
            builder.chatRequest(initialRepromptRequest(source))
                    .invocationContext(preparation.invocation())
                    .eventListenerRegistrar(preparation.config().eventListenerRegistrar());
            var context = preparation.context();
            BiFunction<ChatResponse, List<ChatMessage>, ToolLoopRequest> buildRequest =
                    (response, history) -> repromptBuilder(source, this::invokeFollowUp, response, history)
                            .build();
            return switch (repromptMode) {
                case SYNCHRONOUS ->
                    new RepromptExecutors(ToolAwareRepromptExecutor.wrap(builder.build(), context, buildRequest));
                case REACTIVE ->
                    new RepromptExecutors(ToolAwareRepromptExecutor.wrapAsync(builder.build(), context, buildRequest));
                case ASYNC_EXCHANGE -> {
                    var raw = builder.buildWithAsyncInvoker(this::invokeInitialReprompt);
                    yield new RepromptExecutors(
                            ToolAwareRepromptExecutor.wrap(raw, context, buildRequest),
                            ToolAwareRepromptExecutor.wrapAsync(
                                    raw,
                                    context,
                                    (response, history) -> concurrentRepromptRequest(source, response, history)));
                }
            };
        }

        private ToolLoopRequest concurrentRepromptRequest(
                ToolLoopResult.Completed source, ChatResponse response, List<ChatMessage> history) {
            var builder = repromptBuilder(source, this::invokeFollowUp, response, history);
            return ToolLoopContexts.withStreamingOptions(builder)
                    .dispatchWithoutJoining(true)
                    .build();
        }

        private CompletableFuture<ChatResponse> invokeInitialReprompt(ChatRequest input) {
            var response = new CompletableFuture<ChatResponse>();
            propagateCancellation(request.cancellation(), response);
            if (!response.isDone()) {
                startReprompt.accept(input, response);
            }
            return response;
        }

        private CompletableFuture<ChatResponse> invokeFollowUp(ToolLoopModelRequest input) {
            var response = new CompletableFuture<ChatResponse>();
            propagateCancellation(request.cancellation(), response);
            startModelCall(
                    input,
                    response,
                    () -> startReprompt.accept(input.chatRequest(), response),
                    response::completeExceptionally);
            return response;
        }

        @Override
        public ChatResponse execute() {
            return executors().synchronous().execute();
        }

        @Override
        public ChatResponse execute(List<ChatMessage> history) {
            return executors().synchronous().execute(history);
        }

        @Override
        public ChatExchange exchange(List<ChatMessage> history) {
            return executors().synchronous().exchange(history);
        }

        @Override
        public CompletableFuture<ChatResponse> executeAsync(List<ChatMessage> history) {
            return failOnThrow(() -> executors().asynchronous().executeAsync(history));
        }

        @Override
        public CompletableFuture<ChatExchange> exchangeAsync(List<ChatMessage> history) {
            return failOnThrow(() -> executors().asynchronous().exchangeAsync(history));
        }
    }

    private ChatMemory guardrailMemory(ToolLoopResult.Completed result) {
        var memory = preparation.memory();
        if (memory != null) {
            return ChatMemoryService.unwrap(memory);
        } else {
            var temporary = MessageWindowChatMemory.withMaxMessages(Integer.MAX_VALUE);
            temporary.add(result.messages());
            return temporary;
        }
    }

    private ChatRequest initialRepromptRequest(ToolLoopResult.Completed result) {
        var source = ToolLoopContexts.of(result).orElseThrow();
        return source.firstRequest().orElseGet(() -> {
            var invocation = preparation.invocation();
            var base = request.firstRequest()
                    .orElseGet(() -> ChatRequest.builder()
                            .messages(preparation.messages())
                            .build());
            var input = base.toBuilder()
                    .parameters(chatRequestParameters(invocation.methodArguments(), source.initialToolSpecifications()))
                    .build();
            return CurrentInvocation.callWith(
                    invocation,
                    () -> preparation.config().chatRequestTransformer().transform(input, invocation.chatMemoryId()));
        });
    }

    private ToolLoopRequest.Builder repromptBuilder(
            ToolLoopResult result, ToolLoopModelInvoker invoker, ChatResponse response, List<ChatMessage> history) {
        var config = preparation.config();
        // A synchronous reprompt occupies its processor, which may also be the only tool worker.
        var repromptConfig = ((repromptMode == RepromptMode.SYNCHRONOUS)
                        && config.toolExecutor().isPresent())
                ? config.toBuilder().toolExecutor(null).build()
                : config;
        return ToolLoopContexts.withoutBridgeInputs(request, repromptConfig)
                .firstRequest(null)
                .resume(null)
                .firstResponse(response)
                .messages(history)
                .chatMemory(null)
                .userMessageForModel(null)
                .staticToolResolver(null)
                .dynamicToolProviders(List.of())
                .reusingToolsOf(result)
                .executionProfile(
                        (repromptMode == RepromptMode.REACTIVE)
                                ? ToolLoopExecutionProfile.async()
                                : ToolLoopExecutionProfile.sync())
                .observer(NO_REPROMPT_CALLBACKS)
                .modelInvoker(invoker);
    }
}
