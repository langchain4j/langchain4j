package dev.langchain4j.service;

import static dev.langchain4j.internal.Exceptions.runtime;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.service.AiServiceParamsUtil.chatRequestParameters;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.ChatExecutor;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.internal.HandlerWithoutInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialThinkingContext;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.PartialToolCallContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
import dev.langchain4j.service.guardrail.GuardedToolExecution;
import dev.langchain4j.service.memory.ChatMemoryService;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutionRound;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolService.CompensableToolExecution;
import dev.langchain4j.service.tool.ToolServiceContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Handles response from a language model for AI Service that is streamed token-by-token. Handles both regular (text)
 * responses and responses with the request to execute one or multiple tools.
 */
@Internal
class AiServiceStreamingResponseHandler implements StreamingChatResponseHandler {

    private static final Logger LOG = LoggerFactory.getLogger(AiServiceStreamingResponseHandler.class);

    private final ChatExecutor chatExecutor;
    private final ChatRequest chatRequest;
    private final AiServiceContext context;
    private final InvocationContext invocationContext;
    private final AtomicBoolean terminated = new AtomicBoolean();
    private volatile ObservedStreamingHandle observedStreamingHandle;
    private final GuardrailRequestParams commonGuardrailParams;
    private final Object methodKey;

    private final Consumer<String> partialResponseHandler;
    private final BiConsumer<PartialResponse, PartialResponseContext> partialResponseWithContextHandler;
    private final Consumer<PartialThinking> partialThinkingHandler;
    private final BiConsumer<PartialThinking, PartialThinkingContext> partialThinkingWithContextHandler;
    private final Consumer<PartialToolCall> partialToolCallHandler;
    private final BiConsumer<PartialToolCall, PartialToolCallContext> partialToolCallWithContextHandler;
    private final Consumer<BeforeToolExecution> beforeToolExecutionHandler;
    private final Consumer<Object> rawEventHandler;
    private final Consumer<ToolExecution> toolExecutionHandler;
    private final Consumer<ChatResponse> intermediateResponseHandler;
    private final Consumer<ChatResponse> completeResponseHandler;

    private final Consumer<Throwable> errorHandler;

    private final ChatMemory temporaryMemory;
    private final TokenUsage tokenUsage;

    private final ToolServiceContext toolServiceContext;
    private final ToolArgumentsErrorHandler toolArgumentsErrorHandler;
    private final ToolExecutionErrorHandler toolExecutionErrorHandler;
    private final Executor toolExecutor;
    private final Executor completeResponseProcessingExecutor;
    private final Queue<StartedTool> startedTools = new ConcurrentLinkedQueue<>();
    private final ToolExecutionRound toolRound;
    private final @Nullable List<CompensableToolExecution> compensableExecutions;

    // Written under the monitor of cancellationLock, which also serializes the handoff of startedTools.
    // A cancellation rolls back the tools of this round itself, unless the response of the round was claimed first by
    // its processing, which then runs the tools that started to the end, saves their results and rolls them back, or
    // delivers the final answer.
    private final Object cancellationLock = new Object();
    private volatile boolean cancelled;
    private boolean responseClaimed;

    // Canceled, never completed, when the invocation is cancelled: the round then starts no tool any more, so a call
    // still waiting for a thread of the tool executor does not run.
    private final CompletableFuture<Void> cancellation = new CompletableFuture<>();

    private final List<String> responseBuffer = new ArrayList<>();
    private final boolean hasOutputGuardrails;

    private int toolCallingRoundTripsLeft;

    private record StartedTool(ToolExecutionRequest request, CompletableFuture<GuardedToolExecution> execution) {}

    AiServiceStreamingResponseHandler(
            ChatRequest chatRequest,
            ChatExecutor chatExecutor,
            AiServiceContext context,
            InvocationContext invocationContext,
            Consumer<String> partialResponseHandler,
            BiConsumer<PartialResponse, PartialResponseContext> partialResponseWithContextHandler,
            Consumer<PartialThinking> partialThinkingHandler,
            BiConsumer<PartialThinking, PartialThinkingContext> partialThinkingWithContextHandler,
            Consumer<PartialToolCall> partialToolCallHandler,
            BiConsumer<PartialToolCall, PartialToolCallContext> partialToolCallWithContextHandler,
            Consumer<BeforeToolExecution> beforeToolExecutionHandler,
            Consumer<Object> rawEventHandler,
            Consumer<ToolExecution> toolExecutionHandler,
            Consumer<ChatResponse> intermediateResponseHandler,
            Consumer<ChatResponse> completeResponseHandler,
            Consumer<Throwable> errorHandler,
            ChatMemory temporaryMemory,
            TokenUsage tokenUsage,
            ToolServiceContext toolServiceContext,
            int toolCallingRoundTripsLeft,
            ToolArgumentsErrorHandler toolArgumentsErrorHandler,
            ToolExecutionErrorHandler toolExecutionErrorHandler,
            Executor toolExecutor,
            Executor completeResponseProcessingExecutor,
            GuardrailRequestParams commonGuardrailParams,
            Object methodKey,
            @Nullable List<CompensableToolExecution> compensableExecutions) {
        this.chatRequest = ensureNotNull(chatRequest, "chatRequest");
        this.chatExecutor = ensureNotNull(chatExecutor, "chatExecutor");
        this.context = ensureNotNull(context, "context");
        this.invocationContext = ensureNotNull(invocationContext, "invocationContext");
        this.methodKey = methodKey;

        this.partialResponseHandler = partialResponseHandler;
        this.partialResponseWithContextHandler = partialResponseWithContextHandler;
        this.partialThinkingHandler = partialThinkingHandler;
        this.partialThinkingWithContextHandler = partialThinkingWithContextHandler;
        this.partialToolCallHandler = partialToolCallHandler;
        this.partialToolCallWithContextHandler = partialToolCallWithContextHandler;
        this.intermediateResponseHandler = intermediateResponseHandler;
        this.completeResponseHandler = completeResponseHandler;
        this.beforeToolExecutionHandler = beforeToolExecutionHandler;
        this.rawEventHandler = rawEventHandler;
        this.toolExecutionHandler = toolExecutionHandler;
        this.errorHandler = errorHandler;

        this.temporaryMemory = temporaryMemory;
        this.tokenUsage = tokenUsage;
        this.commonGuardrailParams = commonGuardrailParams;

        this.toolServiceContext = toolServiceContext;
        this.toolRound = context.toolService.startRound(
                toolServiceContext, invocationContext, context.eventListenerRegistrar, cancellation);
        this.toolArgumentsErrorHandler = ensureNotNull(toolArgumentsErrorHandler, "toolArgumentsErrorHandler");
        this.toolExecutionErrorHandler = ensureNotNull(toolExecutionErrorHandler, "toolExecutionErrorHandler");
        this.toolExecutor = toolExecutor;
        this.completeResponseProcessingExecutor = completeResponseProcessingExecutor;

        this.hasOutputGuardrails = context.guardrailService().hasOutputGuardrails(methodKey);

        this.toolCallingRoundTripsLeft = toolCallingRoundTripsLeft;
        this.compensableExecutions = compensableExecutions;
    }

    @Override
    public void onPartialResponse(String partialResponse) {
        // If we're using output guardrails, then buffer the partial response until the guardrails have completed
        if (hasOutputGuardrails) {
            responseBuffer.add(partialResponse);
        } else if (partialResponseHandler != null) {
            partialResponseHandler.accept(partialResponse);
        } else if (partialResponseWithContextHandler != null) {
            PartialResponseContext context = new PartialResponseContext(new CancellationUnsupportedStreamingHandle());
            partialResponseWithContextHandler.accept(new PartialResponse(partialResponse), context);
        }
    }

    @Override
    public void onPartialResponse(PartialResponse partialResponse, PartialResponseContext context) {
        // If we're using output guardrails, then buffer the partial response until the guardrails have completed
        if (hasOutputGuardrails) {
            responseBuffer.add(partialResponse.text());
        } else if (partialResponseHandler != null) {
            partialResponseHandler.accept(partialResponse.text());
        } else if (partialResponseWithContextHandler != null) {
            partialResponseWithContextHandler.accept(
                    partialResponse, new PartialResponseContext(observeCancellation(context.streamingHandle())));
        }
    }

    @Override
    public void onPartialThinking(PartialThinking partialThinking) {
        if (partialThinkingHandler != null) {
            partialThinkingHandler.accept(partialThinking);
        } else if (partialThinkingWithContextHandler != null) {
            PartialThinkingContext context = new PartialThinkingContext(new CancellationUnsupportedStreamingHandle());
            partialThinkingWithContextHandler.accept(partialThinking, context);
        }
    }

    @Override
    public void onPartialThinking(PartialThinking partialThinking, PartialThinkingContext context) {
        if (partialThinkingHandler != null) {
            partialThinkingHandler.accept(partialThinking);
        } else if (partialThinkingWithContextHandler != null) {
            partialThinkingWithContextHandler.accept(
                    partialThinking, new PartialThinkingContext(observeCancellation(context.streamingHandle())));
        }
    }

    @Override
    public void onPartialToolCall(PartialToolCall partialToolCall) {
        if (partialToolCallHandler != null) {
            partialToolCallHandler.accept(partialToolCall);
        } else if (partialToolCallWithContextHandler != null) {
            PartialToolCallContext context = new PartialToolCallContext(new CancellationUnsupportedStreamingHandle());
            partialToolCallWithContextHandler.accept(partialToolCall, context);
        }
    }

    @Override
    public void onPartialToolCall(PartialToolCall partialToolCall, PartialToolCallContext context) {
        if (partialToolCallHandler != null) {
            partialToolCallHandler.accept(partialToolCall);
        } else if (partialToolCallWithContextHandler != null) {
            partialToolCallWithContextHandler.accept(
                    partialToolCall, new PartialToolCallContext(observeCancellation(context.streamingHandle())));
        }
    }

    @Override
    public void onCompleteToolCall(CompleteToolCall completeToolCall) {
        if (toolExecutor != null) {
            ToolExecutionRequest toolRequest = completeToolCall.toolExecutionRequest();
            // registered before it starts, so that a cancellation waits for it, also when the executor runs it inline
            CompletableFuture<Void> start = new CompletableFuture<>();
            CompletableFuture<GuardedToolExecution> execution = new CompletableFuture<>();
            // relayed by hand instead of composed, so that the call keeps the exception it failed with, which a
            // dependent stage would wrap in a CompletionException
            start.thenRun(() -> {
                try {
                    startTool(toolRequest).whenComplete((result, error) -> {
                        if (error != null) {
                            execution.completeExceptionally(error);
                        } else {
                            execution.complete(result);
                        }
                    });
                } catch (Throwable failure) {
                    execution.completeExceptionally(failure);
                }
            });
            StartedTool startedTool = new StartedTool(toolRequest, execution);
            boolean registered;
            synchronized (cancellationLock) {
                registered = !cancelled;
                if (registered) {
                    startedTools.add(startedTool);
                }
            }
            if (registered) {
                start.complete(null);
            }
        }
    }

    private CompletableFuture<GuardedToolExecution> startTool(ToolExecutionRequest toolRequest) {
        return toolRound.executeToolAsync(toolRequest, beforeToolExecutionHandler, toolExecutionHandler, toolExecutor);
    }

    @Override
    public void onUnmappedRawEvent(Object rawEvent) {
        if (rawEventHandler != null) {
            rawEventHandler.accept(rawEvent);
        }
    }

    private StreamingHandle observeCancellation(StreamingHandle streamingHandle) {
        ObservedStreamingHandle observed = this.observedStreamingHandle;
        if (observed == null || observed.delegate != streamingHandle) {
            observed = new ObservedStreamingHandle(streamingHandle);
            this.observedStreamingHandle = observed;
        }
        return observed;
    }

    private class ObservedStreamingHandle implements StreamingHandle {

        private final StreamingHandle delegate;

        ObservedStreamingHandle(StreamingHandle delegate) {
            this.delegate = delegate;
        }

        @Override
        public void cancel() {
            delegate.cancel();
            if (terminated.compareAndSet(false, true)) {
                // before the listeners, so that no tool call starts while they run
                List<StartedTool> toRollBack = stopStartingTools();
                try {
                    TerminalEvents.fireCancelled(context.eventListenerRegistrar, invocationContext);
                } finally {
                    rollBackOnCancellation(toRollBack);
                }
            }
        }

        @Override
        public boolean isCancelled() {
            return delegate.isCancelled();
        }
    }

    private <T> void fireInvocationComplete(T result) {
        if (terminated.compareAndSet(false, true)) {
            TerminalEvents.fireCompleted(context.eventListenerRegistrar, invocationContext, result);
        }
    }

    private void fireResponseReceivedEvent(ChatResponse chatResponse) {
        context.eventListenerRegistrar.fireEvent(AiServiceResponseReceivedEvent.builder()
                .invocationContext(invocationContext)
                .request(chatRequest)
                .response(chatResponse)
                .build());
    }

    private void fireRequestIssuedEvent(ChatRequest chatRequest) {
        context.eventListenerRegistrar.fireEvent(AiServiceRequestIssuedEvent.builder()
                .invocationContext(invocationContext)
                .request(chatRequest)
                .build());
    }

    private void fireErrorReceived(Throwable error) {
        if (terminated.compareAndSet(false, true)) {
            TerminalEvents.fireError(context.eventListenerRegistrar, invocationContext, error);
        }
    }

    @Override
    public void onCompleteResponse(ChatResponse chatResponse) {
        if (completeResponseProcessingExecutor == null) {
            try {
                processCompleteResponse(chatResponse);
            } catch (Error e) {
                onError(e); // a model implementation might not catch an Error, so the stream would never end
            }
            return;
        }
        try {
            completeResponseProcessingExecutor.execute(() -> {
                try {
                    processCompleteResponse(chatResponse);
                } catch (Throwable t) {
                    onError(t);
                }
            });
        } catch (Exception e) {
            onError(e);
        }
    }

    private void processCompleteResponse(ChatResponse chatResponse) {
        synchronized (cancellationLock) {
            if (cancelled) {
                return; // the cancellation settled this round, nothing is delivered
            }
            responseClaimed = true;
        }

        fireResponseReceivedEvent(chatResponse);
        AiMessage aiMessage = chatResponse.aiMessage();

        if (aiMessage.hasToolExecutionRequests() && toolCallingRoundTripsLeft-- == 0) {
            throw runtime(
                    "Something is wrong, exceeded %s tool calling round trips (maxToolCallingRoundTrips)",
                    context.toolService.maxToolCallingRoundTrips());
        }

        addToMemory(aiMessage);

        if (aiMessage.hasToolExecutionRequests()) {

            if (intermediateResponseHandler != null) {
                intermediateResponseHandler.accept(chatResponse);
            }

            // the calls as they were started: the final response can reformat their JSON arguments
            List<ToolExecutionRequest> calls = aiMessage.toolExecutionRequests();
            // the calls that did not start because the invocation was cancelled, in the order of the LLM
            List<ToolExecutionRequest> skippedCalls = List.of();
            // every call of the response, skipped or not, in the order of the LLM
            List<ToolExecutionRequest> responseCalls = calls;
            if (toolExecutor != null) {
                calls = new ArrayList<>();
                skippedCalls = new ArrayList<>();
                responseCalls = startedTools.stream().map(StartedTool::request).toList();
                // The round records the failure of every call (ToolExecutionRound#executeToolAsync), and reports each
                // one with its own ToolExecutedEvent (ToolExecutionRound#failBeforeRethrow). Only the first failure, in
                // the order of the calls, is rethrown; the others are not attached to it.
                Throwable firstError = null;
                for (StartedTool startedTool : startedTools) {
                    Throwable failure;
                    try {
                        // the failure as the call threw it: get() would unwrap a CompletionException the tool threw
                        failure = startedTool
                                .execution()
                                .handle((ignored, error) -> error)
                                .get();
                        if (failure instanceof VirtualMachineError vmError) {
                            throw vmError;
                        }
                    } catch (ExecutionException e) {
                        failure = e.getCause();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    // asked once the call has ended, so that a cancellation that skips it while this waits is seen
                    if (toolRound.skippedOnCancellation().contains(startedTool.request())) {
                        // it ran nothing and reported nothing, so it is not a call of the round: only the chat
                        // memory still needs a result for it
                        skippedCalls.add(startedTool.request());
                        continue;
                    }
                    calls.add(startedTool.request());
                    firstError = (firstError != null) ? firstError : failure;
                }
                if (firstError != null) {
                    RuntimeException errorToRethrow =
                            (firstError instanceof RuntimeException re) ? re : new RuntimeException(firstError);
                    failRoundBeforeRethrow(calls, errorToRethrow);
                    throw errorToRethrow;
                }
            } else {
                for (ToolExecutionRequest toolRequest : calls) {
                    try {
                        execute(toolRequest);
                    } catch (VirtualMachineError e) {
                        throw e;
                    } catch (RuntimeException | Error e) {
                        failRoundBeforeRethrow(calls, e);
                        throw e;
                    }
                }
            }

            ToolExecutionRound.Outcome round = toolRound.complete(calls);
            Map<ToolExecutionRequest, ToolExecutionResult> toolResults = round.results();

            ToolService.ToolResultsOutcome outcome = context.toolService.processToolResults(
                    context, round, new ArrayList<>(), invocationContext, toolServiceContext);

            if (cancelled) {
                // saved first, so that no tool call in the chat memory is left without a result, including the
                // calls that the cancellation kept from starting
                int saved = 0;
                try {
                    ChatMemory memory = getMemory();
                    // in the order of the LLM: some providers match the results to the tool calls by position
                    List<ToolExecutionResultMessage> resultMessages = outcome.resultMessages();
                    for (ToolExecutionRequest startedCall : responseCalls) {
                        if (skippedCalls.contains(startedCall)) {
                            memory.add(ToolService.cancelledResultMessage(startedCall));
                        } else {
                            memory.add(resultMessages.get(saved));
                            saved++;
                        }
                    }
                } finally {
                    List<ToolExecutionRequest> requests = round.requests();
                    compensateOnCancellation(round, requests.subList(saved, requests.size()));
                }
                return;
            }

            context.toolService.compensateIfNeeded(
                    round,
                    outcome.resultMessages(),
                    compensableExecutions,
                    outcome.anyToolErrored(),
                    getMemory(),
                    List.of(),
                    invocationContext,
                    context.eventListenerRegistrar);

            List<ChatMessage> nextMessages = context.toolService.persistToolResultsAndResolveMessagesSync(
                    context, getMemory(), null, outcome.resultMessages(), invocationContext);

            if (rolledBackOnCancellation()) {
                return;
            }

            if (ToolService.shouldReturnImmediately(outcome.anyToolErrored(), outcome.returnBehaviors())) {
                ChatResponse finalChatResponse = finalResponse(chatResponse, aiMessage);
                fireInvocationComplete(finalChatResponse);

                if (completeResponseHandler != null) {
                    completeResponseHandler.accept(finalChatResponse);
                }
                return;
            }

            ChatRequestParameters parameters =
                    chatRequestParameters(invocationContext.methodArguments(), toolServiceContext.effectiveTools());
            ToolService.NextChatRequest next = context.toolService.prepareNextChatRequest(
                    context,
                    invocationContext.chatMemoryId(),
                    nextMessages,
                    invocationContext,
                    toolServiceContext,
                    toolResults,
                    parameters);

            if (rolledBackOnCancellation()) {
                return;
            }

            var handler = new AiServiceStreamingResponseHandler(
                    next.chatRequest(),
                    chatExecutor,
                    context,
                    invocationContext,
                    partialResponseHandler,
                    partialResponseWithContextHandler,
                    partialThinkingHandler,
                    partialThinkingWithContextHandler,
                    partialToolCallHandler,
                    partialToolCallWithContextHandler,
                    beforeToolExecutionHandler,
                    rawEventHandler,
                    toolExecutionHandler,
                    intermediateResponseHandler,
                    completeResponseHandler,
                    errorHandler,
                    temporaryMemory,
                    TokenUsage.sum(tokenUsage, chatResponse.metadata().tokenUsage()),
                    next.toolServiceContext(),
                    toolCallingRoundTripsLeft,
                    toolArgumentsErrorHandler,
                    toolExecutionErrorHandler,
                    toolExecutor,
                    completeResponseProcessingExecutor,
                    commonGuardrailParams,
                    methodKey,
                    compensableExecutions);

            CurrentInvocation.runWith(invocationContext, () -> context.streamingChatModel.chat(next.chatRequest(), HandlerWithoutInvocation.wrap(handler)));
        } else {
            ChatResponse finalChatResponse = finalResponse(chatResponse, aiMessage);

            if (completeResponseHandler != null) {
                // Invoke output guardrails
                if (hasOutputGuardrails) {
                    if (commonGuardrailParams != null) {
                        var newCommonParams = commonGuardrailParams.toBuilder()
                                .chatMemory(ChatMemoryService.unwrap(getMemory()))
                                .build();

                        var outputGuardrailParams = OutputGuardrailRequest.builder()
                                .responseFromLLM(finalChatResponse)
                                .chatExecutor(ToolAwareRepromptExecutor.wrap(
                                        chatExecutor,
                                        context,
                                        invocationContext.chatMemoryId(),
                                        chatRequest.parameters(),
                                        invocationContext,
                                        toolServiceContext,
                                        this::executeSynchronously))
                                .requestParams(newCommonParams)
                                .chatRequest(chatRequest)
                                .build();

                        finalChatResponse =
                                context.guardrailService().executeGuardrails(methodKey, outputGuardrailParams);
                    }

                    // If we have output guardrails, we should process all of the partial responses first before
                    // completing
                    if (partialResponseHandler != null) {
                        responseBuffer.forEach(partialResponseHandler::accept);
                    } else if (partialResponseWithContextHandler != null) {
                        PartialResponseContext partialResponseContext =
                                new PartialResponseContext(new CancellationUnsupportedStreamingHandle());
                        responseBuffer.forEach(s -> partialResponseWithContextHandler.accept(
                                new PartialResponse(s), partialResponseContext));
                    }
                    responseBuffer.clear();
                }

                fireInvocationComplete(finalChatResponse);
                completeResponseHandler.accept(finalChatResponse);
            } else {
                fireInvocationComplete(finalChatResponse);
            }
        }
    }

    /**
     * Performs a single, blocking model call against the configured
     * {@link dev.langchain4j.model.chat.StreamingChatModel}, exposing it as a plain synchronous call so that
     * {@code executeInferenceAndToolsLoop} can drive the tool loop on a streaming-only AI Service. This is
     * intentionally a raw model call and does not fire request/response events — those are fired by
     * {@code executeInferenceAndToolsLoop} itself, mirroring the synchronous path.
     */
    private ChatResponse executeSynchronously(ChatRequest request) {
        CompletableFuture<ChatResponse> future = new CompletableFuture<>();
        context.streamingChatModel.chat(request, new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {
                future.complete(completeResponse);
            }

            @Override
            public void onError(Throwable error) {
                future.completeExceptionally(error);
            }
        });
        try {
            return future.get();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    private ChatResponse finalResponse(ChatResponse completeResponse, AiMessage aiMessage) {
        TokenUsage totalTokenUsage =
                TokenUsage.sum(tokenUsage, completeResponse.metadata().tokenUsage());
        return ChatResponse.builder()
                .aiMessage(aiMessage)
                .metadata(completeResponse.metadata().toBuilder()
                        .tokenUsage(totalTokenUsage)
                        .build())
                .build();
    }

    /**
     * Marks this round as cancelled, the way the non-blocking modes do: a tool call that has not started does not
     * start any more, whether it was announced after the cancellation or is still waiting for a thread of the tool
     * executor. A tool that has started is never interrupted.
     *
     * @return the tools of this round that had already started, to roll back once they have ended, or {@code null}
     * when there is nothing to roll back here: compensation is disabled, or the processing of the response claimed it
     * first, and then it runs the tools that started to the end, saves their results and then rolls back, or delivers
     * the final answer
     */
    private @Nullable List<StartedTool> stopStartingTools() {
        List<StartedTool> drained = null;
        synchronized (cancellationLock) {
            cancelled = true;
            if (!responseClaimed && (compensableExecutions != null)) {
                drained = new ArrayList<>(startedTools);
            }
        }
        // after the flag, so that a call announced concurrently is either registered or skipped, never both
        cancellation.cancel(false);
        return drained;
    }

    /**
     * Rolls back the compensable tools on cancellation: once the {@code drained} tools of this round have ended, every
     * compensable tool that succeeded, in this round and in the earlier ones, is rolled back. The thread that cancels
     * does not wait for the running tools: the rollback runs on the {@code completeResponseProcessingExecutor} when it
     * is set, otherwise on the thread that cancels (when no tool is running) or on the one that finishes the last
     * running tool. A failure is logged, as the invocation was cancelled and there is nobody to report it to.
     *
     * @param drained what {@link #stopStartingTools()} returned
     */
    private void rollBackOnCancellation(@Nullable List<StartedTool> drained) {
        if (drained == null) {
            return;
        }
        List<ToolExecutionRequest> calls = drained.stream().map(StartedTool::request).toList();
        CompletableFuture.allOf(drained.stream().map(StartedTool::execution).toArray(CompletableFuture<?>[]::new))
                .handle((ignored, ignoredError) -> null)
                .thenCompose(ignored -> toolRound.completeAsync(calls))
                .whenComplete((round, error) -> runRollback(
                        () -> compensateOnCancellation(round, (round != null) ? round.requests() : null)));
    }

    /**
     * Rolls back when the invocation was cancelled after this processing claimed the response, once the results of
     * its round are saved. The round is not passed on: {@code compensateIfNeeded} already collected its compensable
     * tools, or already rolled them back when one of its tools failed.
     */
    private boolean rolledBackOnCancellation() {
        if (!cancelled) {
            return false;
        }
        compensateOnCancellation(null, null);
        return true;
    }

    private void runRollback(Runnable rollback) {
        if (completeResponseProcessingExecutor == null) {
            rollback.run();
            return;
        }
        try {
            completeResponseProcessingExecutor.execute(rollback);
        } catch (RuntimeException rejected) {
            rollback.run();
        }
    }

    /**
     * @param currentRound    the drained round, or {@code null} when there is none or it was already collected
     * @param unsavedRequests the requests of the round whose results are not in the chat memory, or {@code null}
     */
    private void compensateOnCancellation(
            ToolExecutionRound.@Nullable Outcome currentRound, @Nullable List<ToolExecutionRequest> unsavedRequests) {
        try {
            context.toolService.compensateOnCancellation(
                    currentRound,
                    unsavedRequests,
                    compensableExecutions,
                    getMemory(),
                    invocationContext,
                    context.eventListenerRegistrar);
        } catch (RuntimeException e) {
            LOG.warn("Failed to roll back the tools after the invocation was cancelled", e);
        }
    }

    private void failRoundBeforeRethrow(List<ToolExecutionRequest> calls, Throwable errorToRethrow) {
        toolRound.failBeforeRethrow(calls, errorToRethrow, compensableExecutions, getMemory(), null);
    }

    private GuardedToolExecution execute(ToolExecutionRequest toolRequest) {
        return toolRound.executeTool(toolRequest, beforeToolExecutionHandler, toolExecutionHandler);
    }

    private ChatMemory getMemory() {
        return getMemory(invocationContext.chatMemoryId());
    }

    private ChatMemory getMemory(Object memId) {
        return context.hasChatMemory()
                ? context.chatMemoryService.getOrCreateInvocationChatMemory(invocationContext)
                : temporaryMemory;
    }

    private void addToMemory(ChatMessage chatMessage) {
        getMemory().add(chatMessage);
    }

    @Override
    public void onError(Throwable error) {
        try {
            fireErrorReceived(error);
        } catch (Exception e) {
            LOG.error("Failed to fire the error event", e);
        }
        if (errorHandler != null) {
            try {
                errorHandler.accept(error);
            } catch (Exception e) {
                LOG.error("While handling the following error...", error);
                LOG.error("...the following error happened", e);
            }
        } else {
            LOG.warn("Ignored error", error);
        }
    }
}
