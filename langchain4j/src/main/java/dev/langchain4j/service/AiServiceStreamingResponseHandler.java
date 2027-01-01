package dev.langchain4j.service;

import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.internal.Exceptions.restoreInterruptIfInterrupted;
import static dev.langchain4j.internal.Exceptions.runtime;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.service.AiServiceParamsUtil.chatRequestParameters;
import static java.util.Comparator.comparingInt;

import dev.langchain4j.service.tool.policy.ToolCallWithStatus;
import java.util.Optional;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.exception.ResponseTruncatedException;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.ChatExecutor;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.internal.HandlerWithoutInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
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
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
import dev.langchain4j.service.guardrail.GuardedToolExecution;
import dev.langchain4j.service.memory.ChatMemoryService;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionRound;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolService.CompensableToolExecution;
import dev.langchain4j.service.tool.ToolServiceContext;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Stream;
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
    private final @Nullable StreamingChatModel streamingChatModel;
    private final InvocationContext invocationContext;
    // the cancellation of the run, shared with the handlers of its other rounds
    private final TokenStreamCancellation run;
    // the decision of the tool call policy about the calls of the response, cancelled when the invocation is
    private volatile @Nullable CompletableFuture<?> pendingDecision;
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
    private final Consumer<ToolApprovalRequest> toolApprovalRequestedHandler;
    private final @Nullable Runnable cancelledHandler;
    /**
     * Whether a tool call policy decides about the calls of this round: then no tool starts before the response is
     * complete, since the policy decides about all calls of the response at once.
     */
    private final boolean decidesToolCalls;
    /**
     * Whether the response processed is a suspended LLM response that is resumed: it is in the chat memory already, and
     * its calls were decided.
     */
    private volatile boolean resumed;

    // the suspended LLM response whose round this invocation resumes, once its suspension is off: a failure stores the
    // results of its calls that have none
    private volatile @Nullable AiMessage resumedReply;

    private final Consumer<Throwable> errorHandler;

    private final ChatMemory temporaryMemory;
    private final TokenUsage tokenUsage;

    private final ToolServiceContext toolServiceContext;
    private final Executor toolExecutor;
    private final Executor completeResponseProcessingExecutor;
    // the handle of a model that gives none: the run can still be cancelled with it, but the model call goes on
    private static final StreamingHandle CANCELLATION_UNSUPPORTED = new CancellationUnsupportedStreamingHandle();

    private final Queue<StartedTool> startedTools = new ConcurrentLinkedQueue<>();
    private volatile @Nullable CompleteToolCall heldBackCall;
    private final Set<Integer> announcedPositions = ConcurrentHashMap.newKeySet();
    private final ToolExecutionRound toolRound;
    private final @Nullable List<CompensableToolExecution> compensableExecutions;

    // Written under the monitor of cancellationLock, which also serializes the handoff of startedTools.
    // Set when the run is cancelled while this round is the one in progress (see TokenStreamCancellation).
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

    /**
     * A tool started for the call announced at {@code index} in the response of the model, which is the position the
     * round executes it at.
     */
    private record StartedTool(
            int index, ToolExecutionRequest request, CompletableFuture<GuardedToolExecution> execution) {}

    AiServiceStreamingResponseHandler(
            ChatRequest chatRequest,
            ChatExecutor chatExecutor,
            AiServiceContext context,
            @Nullable StreamingChatModel streamingChatModel,
            InvocationContext invocationContext,
            TokenStreamCancellation run,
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
            Consumer<ToolApprovalRequest> toolApprovalRequestedHandler,
            @Nullable Runnable cancelledHandler,
            Consumer<Throwable> errorHandler,
            ChatMemory temporaryMemory,
            TokenUsage tokenUsage,
            ToolServiceContext toolServiceContext,
            int toolCallingRoundTripsLeft,
            Executor toolExecutor,
            Executor completeResponseProcessingExecutor,
            GuardrailRequestParams commonGuardrailParams,
            Object methodKey,
            @Nullable List<CompensableToolExecution> compensableExecutions) {
        this.chatRequest = ensureNotNull(chatRequest, "chatRequest");
        this.chatExecutor = ensureNotNull(chatExecutor, "chatExecutor");
        this.context = ensureNotNull(context, "context");
        this.streamingChatModel = streamingChatModel;
        this.invocationContext = ensureNotNull(invocationContext, "invocationContext");
        this.run = ensureNotNull(run, "run");
        this.methodKey = methodKey;

        this.partialResponseHandler = partialResponseHandler;
        this.partialResponseWithContextHandler = partialResponseWithContextHandler;
        this.partialThinkingHandler = partialThinkingHandler;
        this.partialThinkingWithContextHandler = partialThinkingWithContextHandler;
        this.partialToolCallHandler = partialToolCallHandler;
        this.partialToolCallWithContextHandler = partialToolCallWithContextHandler;
        this.intermediateResponseHandler = intermediateResponseHandler;
        this.completeResponseHandler = completeResponseHandler;
        this.toolApprovalRequestedHandler = toolApprovalRequestedHandler;
        this.cancelledHandler = cancelledHandler;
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
        this.decidesToolCalls = (toolServiceContext != null)
                && context.toolService.toolCallPolicy(toolServiceContext).isPresent();
        this.toolExecutor = toolExecutor;
        this.completeResponseProcessingExecutor = completeResponseProcessingExecutor;

        this.hasOutputGuardrails = context.guardrailService().hasOutputGuardrails(methodKey);

        this.toolCallingRoundTripsLeft = toolCallingRoundTripsLeft;
        this.compensableExecutions = compensableExecutions;
    }

    @Override
    public void onPartialResponse(String partialResponse) {
        if (run.isCancelled()) {
            return; // nothing is delivered once the run is cancelled
        }
        // If we're using output guardrails, then buffer the partial response until the guardrails have completed
        if (hasOutputGuardrails) {
            responseBuffer.add(partialResponse);
        } else if (partialResponseHandler != null) {
            partialResponseHandler.accept(partialResponse);
        } else if (partialResponseWithContextHandler != null) {
            PartialResponseContext context = new PartialResponseContext(observeCancellation(CANCELLATION_UNSUPPORTED));
            partialResponseWithContextHandler.accept(new PartialResponse(partialResponse), context);
        }
    }

    @Override
    public void onPartialResponse(PartialResponse partialResponse, PartialResponseContext context) {
        if (!run.keepModelHandle(context.streamingHandle())) {
            return;
        }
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
        if (run.isCancelled()) {
            return;
        }
        if (partialThinkingHandler != null) {
            partialThinkingHandler.accept(partialThinking);
        } else if (partialThinkingWithContextHandler != null) {
            PartialThinkingContext context = new PartialThinkingContext(observeCancellation(CANCELLATION_UNSUPPORTED));
            partialThinkingWithContextHandler.accept(partialThinking, context);
        }
    }

    @Override
    public void onPartialThinking(PartialThinking partialThinking, PartialThinkingContext context) {
        if (!run.keepModelHandle(context.streamingHandle())) {
            return;
        }
        if (partialThinkingHandler != null) {
            partialThinkingHandler.accept(partialThinking);
        } else if (partialThinkingWithContextHandler != null) {
            partialThinkingWithContextHandler.accept(
                    partialThinking, new PartialThinkingContext(observeCancellation(context.streamingHandle())));
        }
    }

    @Override
    public void onPartialToolCall(PartialToolCall partialToolCall) {
        if (run.isCancelled()) {
            return;
        }
        if (partialToolCallHandler != null) {
            partialToolCallHandler.accept(partialToolCall);
        } else if (partialToolCallWithContextHandler != null) {
            PartialToolCallContext context = new PartialToolCallContext(observeCancellation(CANCELLATION_UNSUPPORTED));
            partialToolCallWithContextHandler.accept(partialToolCall, context);
        }
    }

    @Override
    public void onPartialToolCall(PartialToolCall partialToolCall, PartialToolCallContext context) {
        if (!run.keepModelHandle(context.streamingHandle())) {
            return;
        }
        if (partialToolCallHandler != null) {
            partialToolCallHandler.accept(partialToolCall);
        } else if (partialToolCallWithContextHandler != null) {
            partialToolCallWithContextHandler.accept(
                    partialToolCall, new PartialToolCallContext(observeCancellation(context.streamingHandle())));
        }
    }

    @Override
    public void onCompleteToolCall(CompleteToolCall completeToolCall) {
        if ((toolExecutor != null) && !decidesToolCalls) {
            // the latest announced call may have been cut off by the output token limit: it starts once the next call
            // is announced, or once the response shows that it was not cut off
            CompleteToolCall previous = heldBackCall;
            heldBackCall = completeToolCall;
            if (previous != null) {
                startConcurrently(previous.index(), previous.toolExecutionRequest());
            }
        }
    }

    private void startHeldBackCall() {
        CompleteToolCall held = heldBackCall;
        if (held != null) {
            heldBackCall = null;
            startConcurrently(held.index(), held.toolExecutionRequest());
        }
    }

    /**
     * Starts the call at a position of the response on the tool executor, without waiting for it. A position that
     * was already started is not started again.
     */
    private StreamingChatModel streamingChatModel() {
        return streamingChatModel != null ? streamingChatModel : context.streamingChatModel;
    }

    private void startConcurrently(int index, ToolExecutionRequest toolRequest) {
        if (!announcedPositions.add(index)) {
            return; // a position announced twice is started once
        }
        // registered before it starts, so that a cancellation waits for it, also when the executor runs it inline
        CompletableFuture<Void> start = new CompletableFuture<>();
        CompletableFuture<GuardedToolExecution> execution = new CompletableFuture<>();
        // relayed by hand instead of composed, so that the call keeps the exception it failed with, which a dependent
        // stage would wrap in a CompletionException
        start.thenRun(() -> {
            try {
                startTool(index, toolRequest).whenComplete((result, error) -> {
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
        StartedTool startedTool = new StartedTool(index, toolRequest, execution);
        boolean registered;
        synchronized (cancellationLock) {
            registered = !roundCancelled();
            if (registered) {
                startedTools.add(startedTool);
            }
        }
        if (registered) {
            start.complete(null);
        } else {
            // the call gets a result that says it did not start, where the results of the cancelled round are saved
            toolRound.skipOnCancellation(index, toolRequest);
            execution.completeExceptionally(new CancellationException());
            startedTools.add(startedTool);
        }
    }

    private CompletableFuture<GuardedToolExecution> startTool(int index, ToolExecutionRequest toolRequest) {
        return toolRound.executeToolAsync(
                index, toolRequest, beforeToolExecutionHandler, toolExecutionHandler, toolExecutor);
    }

    @Override
    public void onUnmappedRawEvent(Object rawEvent) {
        if ((rawEventHandler != null) && !run.isCancelled()) {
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
            // the run, not only the model call of this handle: the handle of an earlier round cancels it too
            run.cancel();
        }

        @Override
        public boolean isCancelled() {
            return delegate.isCancelled() || run.isCancelled();
        }
    }

    /**
     * Settles this round when the run is cancelled while this round is the one in progress: no tool call starts any
     * more, the listeners and the application are told, the tools that ran are rolled back, and a decision that the
     * tool call policy has not taken yet is cancelled. Called once, by {@link TokenStreamCancellation#cancel()}.
     */
    void cancelRound() {
        // before the listeners, so that no tool call starts while they run
        List<StartedTool> toRollBack = stopStartingTools();
        try {
            try {
                TerminalEvents.fireCancelled(context.eventListenerRegistrar, invocationContext);
            } finally {
                notifyCancelled(cancelledHandler);
            }
        } finally {
            rollBackOnCancellation(toRollBack);
            CompletableFuture<?> decision = pendingDecision;
            if (decision != null) {
                decision.cancel(true);
            }
        }
    }

    /**
     * Tells the application that the run ended as cancelled, which is the only thing it is told from then on. Like
     * the error handler, a handler that throws an {@link Exception} is logged.
     */
    static void notifyCancelled(@Nullable Runnable cancelledHandler) {
        if (cancelledHandler != null) {
            try {
                // like the other callbacks: a cancellation can come from a tool, which runs as part of the invocation
                CurrentInvocation.runWithout(cancelledHandler);
            } catch (Exception e) {
                LOG.error("The handler of the cancellation failed", e);
            }
        }
    }

    /**
     * Ends the invocation with its result, and tells whether it did. It does not when the invocation was cancelled
     * while the result was prepared: an invocation ends once, for the listeners and for the application, so the caller
     * delivers the result to the application only when this returns {@code true}, and otherwise treats the round as
     * cancelled (see {@link #rollBackAfterCancellation()}).
     */
    private <T> boolean fireInvocationComplete(T result) {
        if (run.end()) {
            TerminalEvents.fireCompleted(context.eventListenerRegistrar, invocationContext, result);
            return true;
        }
        return false;
    }

    /**
     * Rolls back when the invocation was cancelled while this round was about to complete it, after its processing
     * claimed the response: like a cancellation at any other point, it rolls back the tools that ran.
     */
    private void rollBackAfterCancellation() {
        if (run.isCancelled()) {
            compensateOnCancellation(null, null);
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

    /**
     * Ends the invocation with a failure, and tells whether it did. It does not when the invocation had ended before:
     * as completed (the failure is then one of what followed the completion, a callback of the application for
     * example), or as cancelled.
     */
    private boolean fireErrorReceived(Throwable error) {
        if (run.end()) {
            TerminalEvents.fireError(context.eventListenerRegistrar, invocationContext, error);
            return true;
        }
        return false;
    }

    @Override
    public void onCompleteResponse(ChatResponse chatResponse) {
        run.modelCallEnded();
        dispatchCompleteResponse(chatResponse, true);
    }

    private void dispatchCompleteResponse(ChatResponse chatResponse, boolean fromModel) {
        if (completeResponseProcessingExecutor == null) {
            try {
                processCompleteResponse(chatResponse, fromModel);
            } catch (Error e) {
                onError(e); // a model implementation might not catch an Error, so the stream would never end
            }
            return;
        }
        try {
            completeResponseProcessingExecutor.execute(() -> {
                try {
                    processCompleteResponse(chatResponse, fromModel);
                } catch (Throwable t) {
                    onError(t);
                }
            });
        } catch (Exception e) {
            onError(e);
        }
    }

    /**
     * Resumes a suspended invocation: checks that the conversation still ends with the suspended round the response answers
     * (a stream started again finds it resumed already), runs the round as decided and approved, then continues as
     * after a response of the model. A failure goes to the error handler.
     */
    void resume(ToolApprovalResponse response) {
        AiMessage suspendedAiMessage;
        try {
            suspendedAiMessage = context.toolService
                    .startResume(response, invocationContext.chatMemoryId(), getMemory(), messages -> toolServiceContext)
                    .suspendedAiMessage();
            resumedReply = suspendedAiMessage;
            context.toolService.applyApprovals(
                    toolRound,
                    suspendedAiMessage.toolExecutionRequests(),
                    response,
                    invocationContext,
                    context.eventListenerRegistrar);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            onError(t);
            return;
        }
        resumed = true;
        try {
            onCompleteResponse(ChatResponse.builder().aiMessage(suspendedAiMessage).build());
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            onError(t); // runs on the thread of start(), where no model reports the failure
        }
    }

    void completeWithoutGeneration() {
        ChatResponse response = ChatResponse.builder()
                .aiMessage(AiMessage.from(context.emptyRetrievalResponse))
                .tokenUsage(new TokenUsage(0, 0))
                .finishReason(FinishReason.OTHER)
                .build();
        try {
            dispatchCompleteResponse(response, false);
        } catch (RuntimeException error) {
            onError(error);
        }
    }

    private void processCompleteResponse(ChatResponse chatResponse, boolean fromModel) {
        boolean claimed;
        synchronized (cancellationLock) {
            claimed = !cancelled;
            responseClaimed = claimed;
        }
        if (!claimed) {
            // the cancellation settled this round, nothing is delivered
            AiMessage resumedAiMessage = resumedReply;
            if (resumedAiMessage != null) {
                // cancelled before the resumed round ran, with its suspension off already: no call of the resumed LLM
                // response may stay without a result
                storeMissingResultsAfterCancellation(resumedAiMessage);
            }
            return;
        }

        if (!resumed && fromModel) {
            fireResponseReceivedEvent(chatResponse);
        }
        AiMessage aiMessage = chatResponse.aiMessage();

        if (aiMessage.hasToolExecutionRequests() && toolCallingRoundTripsLeft-- == 0) {
            throw runtime(
                    "Something is wrong, exceeded %s tool calling round trips (maxToolCallingRoundTrips)",
                    context.toolService.maxToolCallingRoundTrips());
        }

        if (!resumed) {
            ResponseTruncatedException truncatedToolCalls =
                    ToolService.truncatedToolCallsError(chatResponse, !startedTools.isEmpty());
            if (truncatedToolCalls != null) {
                if (startedTools.isEmpty()) {
                    throw truncatedToolCalls;
                }
                CompletableFuture<?> ended = CompletableFuture.allOf(startedTools.stream()
                                .map(StartedTool::execution)
                                .toArray(CompletableFuture<?>[]::new))
                        .handle((ignored, ignoredError) -> null);
                continueProcessing(ended, () -> failTruncatedRound(truncatedToolCalls));
                return;
            }
            startHeldBackCall();
        }

        boolean decided = resumed;
        if (!resumed) {
            Optional<ToolCallPolicy> policy = (decidesToolCalls && aiMessage.hasToolExecutionRequests())
                    ? context.toolService.toolCallPolicy(toolServiceContext)
                    : Optional.empty();
            if (policy.isPresent()) {
                // decided before the LLM response is stored, so that a suspended LLM response is stored with its mark;
                // without blocking, as in every non-blocking mode
                CompletableFuture<List<ToolCallWithStatus>> decision = context.toolService.decideRoundAsync(
                        toolRound,
                        policy.get(),
                        aiMessage,
                        getMemory().messages(),
                        toolServiceContext,
                        invocationContext,
                        context.eventListenerRegistrar);
                pendingDecision = decision;
                if (run.isCancelled()) {
                    decision.cancel(true); // cancelled before the decision started
                }
                BiConsumer<List<ToolCallWithStatus>, Throwable> continuation = (decidedCalls, error) -> {
                    try {
                        continueAfterDecision(chatResponse, aiMessage, decidedCalls, error);
                    } catch (Throwable t) {
                        onError(t);
                    }
                };
                if (decision.isDone() || completeResponseProcessingExecutor == null) {
                    decision.whenComplete(continuation);
                } else {
                    // the rest of the response is processed where it would have been without a policy
                    decision.whenCompleteAsync(continuation, command -> {
                        try {
                            completeResponseProcessingExecutor.execute(command);
                        } catch (RuntimeException e) {
                            onError(e);
                        }
                    });
                }
                return;
            }
            addToMemory(aiMessage);
        }

        processToolCallsOrComplete(chatResponse, aiMessage, decided);
    }

    /**
     * Fails the invocation with {@code error} once the tools that started while the response streamed have ended,
     * after they are settled: see {@link ToolService#settleTruncatedRoundAsync}. When the invocation was cancelled in
     * the meantime, they are rolled back as after any other cancellation, and nothing is delivered.
     */
    private void failTruncatedRound(ResponseTruncatedException error) {
        ToolExecutionRound.Outcome round = toolRound.completeAsync().join();
        if (roundCancelled()) {
            compensateOnCancellation(round, round.requests());
            return;
        }
        try {
            context.toolService
                    .settleTruncatedRoundAsync(
                            toolRound, round, error, compensableExecutions, getMemory(), null, null)
                    .join();
        } catch (CompletionException settleFailure) {
            Throwable cause = unwrapCompletionException(settleFailure);
            if (cause != error) {
                error.addSuppressed(cause);
            }
        }
        if (rolledBackOnCancellation()) {
            return;
        }
        throw error;
    }

    /**
     * After the policy decided about the calls of the response: suspends, fails the round, or runs the calls.
     */
    private void continueAfterDecision(
            ChatResponse chatResponse, AiMessage aiMessage, List<ToolCallWithStatus> decidedCalls, Throwable error) {
        if (run.isCancelled()) {
            // only a cancel ends the invocation while the policy decides: nothing may wait for approval, and the
            // tools of the earlier rounds are rolled back, as after a cancel at any other point (each one once)
            compensateOnCancellation(null, null);
            return;
        }
        if (error != null) {
            Throwable cause = unwrapCompletionException(error);
            if (cause instanceof VirtualMachineError virtualMachineError) {
                throw virtualMachineError;
            }
            RuntimeException failure =
                    cause instanceof RuntimeException runtimeException ? runtimeException : new RuntimeException(cause);
            // the undecided LLM response is not stored: its calls would have no results
            failRoundBeforeRethrow(List.of(), failure);
            throw failure;
        }
        Optional<ToolApprovalRequest> suspension = ToolService.toolApprovalRequest(decidedCalls, toolServiceContext);
        if (suspension.isPresent()) {
            AiMessage marked = ToolApprovalMarker.mark(aiMessage, suspension.get());
            addToMemory(marked);
            if (intermediateResponseHandler != null) {
                intermediateResponseHandler.accept(chatResponse);
            }
            // listeners get the suspended response, with its mark and the token usage of the whole invocation
            if (!fireInvocationComplete(finalResponse(chatResponse, marked))) {
                // cancelled while the suspension was stored: nobody gets its request, so its calls get a result that
                // says so, and nothing waits for approval
                storeMissingResultsAfterCancellation(marked);
                rollBackAfterCancellation();
                return;
            }
            toolApprovalRequestedHandler.accept(suspension.get());
            return;
        }
        addToMemory(aiMessage);
        processToolCallsOrComplete(chatResponse, aiMessage, true);
    }

    /**
     * Runs the calls of the response and continues the loop, or completes with the response if it has no calls.
     */
    private void processToolCallsOrComplete(ChatResponse chatResponse, AiMessage aiMessage, boolean decided) {
        // a call announced while the response streamed makes it a round, also when the response has no calls
        if (aiMessage.hasToolExecutionRequests() || !startedTools.isEmpty()) {

            if (aiMessage.hasToolExecutionRequests() && (intermediateResponseHandler != null) && !resumed) {
                intermediateResponseHandler.accept(chatResponse);
            }

            if ((toolExecutor != null) && decided) {
                // nothing was started while the response streamed: the calls had to be decided first. This thread does
                // not wait for them, so that they can also run on the executor that processes the response: the round
                // goes on once they all ended
                List<ToolExecutionRequest> calls = aiMessage.toolExecutionRequests();
                for (int i = 0; i < calls.size(); i++) {
                    startConcurrently(i, calls.get(i));
                }
                CompletableFuture<?> ended = CompletableFuture.allOf(startedTools.stream()
                                .map(StartedTool::execution)
                                .toArray(CompletableFuture<?>[]::new))
                        .handle((ignored, ignoredError) -> null);
                continueProcessing(ended, () -> runToolCalls(chatResponse, aiMessage));
                return;
            }
            runToolCalls(chatResponse, aiMessage);
        } else {
            complete(chatResponse, aiMessage);
        }
    }

    /**
     * Runs {@code action} once {@code stage} completed, on the {@code completeResponseProcessingExecutor} when it is
     * set, as the rest of the response would have been processed there. Anything {@code action} throws goes to
     * {@link #onError(Throwable)}.
     */
    private void continueProcessing(CompletableFuture<?> stage, Runnable action) {
        BiConsumer<Object, Throwable> continuation = (ignored, ignoredError) -> {
            try {
                action.run();
            } catch (Throwable t) {
                onError(t);
            }
        };
        if (stage.isDone() || completeResponseProcessingExecutor == null) {
            stage.whenComplete(continuation);
        } else {
            stage.whenCompleteAsync(continuation, command -> {
                try {
                    completeResponseProcessingExecutor.execute(command);
                } catch (RuntimeException e) {
                    onError(e);
                }
            });
        }
    }

    /**
     * Runs the calls of the response, or waits for the ones that were started, then continues the loop.
     */
    private void runToolCalls(ChatResponse chatResponse, AiMessage aiMessage) {
        List<ToolExecutionRequest> calls = aiMessage.toolExecutionRequests();
        if (toolExecutor != null) {
            // The round records the failure of every call (ToolExecutionRound#executeToolAsync), and reports each
            // one with its own ToolExecutedEvent (ToolExecutionRound#failBeforeRethrow). Only the first failure, in
            // the order of the calls, is rethrown; the others are not attached to it.
            Optional<IllegalStateException> positionError = startCallsNotAnnounced(calls);
            Throwable firstError = positionError.orElse(null);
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
                // asked once the call has ended, so that a cancellation that skips it while this waits is seen; a
                // skipped call ran nothing and reported nothing, so it is not a call of the round
                if (!toolRound.skippedOnCancellation().contains(startedTool.index())) {
                    firstError = (firstError != null) ? firstError : failure;
                }
            }
            if (firstError != null) {
                RuntimeException errorToRethrow =
                        (firstError instanceof RuntimeException re) ? re : new RuntimeException(firstError);
                // the calls of the round cannot be matched to the calls of the response when a position is unknown
                failRoundBeforeRethrow(positionError.isPresent() ? List.of() : calls, errorToRethrow);
                throw errorToRethrow;
            }
        } else {
            for (int i = 0; i < calls.size(); i++) {
                if (roundCancelled()) {
                    // a tool that has not started does not start any more: its call gets a result that says so,
                    // where the results of the cancelled round are saved
                    toolRound.skipOnCancellation(i, calls.get(i));
                    continue;
                }
                try {
                    execute(i, calls.get(i));
                } catch (VirtualMachineError e) {
                    throw e;
                } catch (RuntimeException | Error e) {
                    failRoundBeforeRethrow(calls, e);
                    throw e;
                }
            }
        }

        ToolExecutionRound.Outcome round = toolRound.complete();
        var toolResults = ToolService.resultsOf(round);

        ToolService.ToolResultsOutcome outcome = context.toolService.processToolResults(
                context, round, new ArrayList<>(), invocationContext, toolServiceContext);

        if (roundCancelled()) {
            // saved first, so that no tool call in the chat memory is left without a result, including the calls that
            // the cancellation kept from starting
            int saved = 0;
            try {
                ChatMemory memory = getMemory();
                Set<Integer> skippedPositions = toolRound.skippedOnCancellation();
                // in the order of the LLM: some providers match the results to the tool calls by position
                Iterator<ToolExecutionResultMessage> results = outcome.resultMessages().iterator();
                List<StartedTool> inOrder = startedTools.stream()
                        .sorted(comparingInt(StartedTool::index))
                        .toList();
                for (StartedTool startedTool : inOrder) {
                    if (skippedPositions.contains(startedTool.index())) {
                        memory.add(ToolService.cancelledResultMessage(startedTool.request()));
                    } else {
                        memory.add(results.next());
                        saved++;
                    }
                }
                // the calls executed one after the other, which are not in startedTools
                while (results.hasNext()) {
                    memory.add(results.next());
                    saved++;
                }
                if (toolExecutor == null) {
                    // and the ones after them, which the cancellation kept from starting
                    skippedPositions.stream()
                            .sorted()
                            .forEach(position -> memory.add(ToolService.cancelledResultMessage(calls.get(position))));
                }
            } catch (RuntimeException e) {
                // nothing is delivered once the run is cancelled, a failure included: there is nobody to report it to
                LOG.warn("Failed to save the results of the tool calls of a cancelled invocation", e);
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
            if (!fireInvocationComplete(finalChatResponse)) {
                rollBackAfterCancellation();
                return;
            }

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

        var handler = new AiServiceStreamingResponseHandler(
                next.chatRequest(),
                chatExecutor,
                context,
                streamingChatModel,
                invocationContext,
                run,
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
                toolApprovalRequestedHandler,
                cancelledHandler,
                errorHandler,
                temporaryMemory,
                TokenUsage.sum(tokenUsage, chatResponse.metadata().tokenUsage()),
                next.toolServiceContext(),
                toolCallingRoundTripsLeft,
                toolExecutor,
                completeResponseProcessingExecutor,
                commonGuardrailParams,
                methodKey,
                compensableExecutions);

        if (!run.startRound(handler)) {
            // cancelled: the request of the next round is not sent
            compensateOnCancellation(null, null);
            return;
        }

        CurrentInvocation.runWith(invocationContext, () -> streamingChatModel().chat(next.chatRequest(), HandlerWithoutInvocation.wrap(handler)));
    }

    /**
     * Completes the invocation with a response that has no tool calls, after its output guardrails.
     */
    private void complete(ChatResponse chatResponse, AiMessage aiMessage) {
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
                    heldBackPartialResponses().forEach(partialResponseHandler::accept);
                } else if (partialResponseWithContextHandler != null) {
                    PartialResponseContext partialResponseContext =
                            new PartialResponseContext(observeCancellation(CANCELLATION_UNSUPPORTED));
                    heldBackPartialResponses()
                            .forEach(s -> partialResponseWithContextHandler.accept(
                                    new PartialResponse(s), partialResponseContext));
                }
                responseBuffer.clear();
            }

            if (fireInvocationComplete(finalChatResponse)) {
                completeResponseHandler.accept(finalChatResponse);
            } else {
                // cancelled while the final answer was processed: it is not delivered
                rollBackAfterCancellation();
            }
        } else if (!fireInvocationComplete(finalChatResponse)) {
            rollBackAfterCancellation();
        }
    }

    /**
     * The partial responses that were held back while the output guardrails ran, up to a cancellation: nothing is
     * delivered once the run is cancelled.
     */
    private Stream<String> heldBackPartialResponses() {
        return responseBuffer.stream().takeWhile(ignored -> !run.isCancelled());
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
        streamingChatModel().chat(request, new StreamingChatResponseHandler() {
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
        CompletableFuture.allOf(drained.stream().map(StartedTool::execution).toArray(CompletableFuture<?>[]::new))
                .handle((ignored, ignoredError) -> null)
                .thenCompose(ignored -> toolRound.completeAsync())
                .whenComplete((round, error) -> runRollback(
                        () -> compensateOnCancellation(round, (round != null) ? round.requests() : null)));
    }

    /**
     * Whether this round is cancelled, also when the run was cancelled and the cancellation has not settled this round
     * yet: it settles it only once the model call is cancelled.
     */
    private boolean roundCancelled() {
        return cancelled || run.isCancelled();
    }

    /**
     * Rolls back when the invocation was cancelled after this processing claimed the response, once the results of
     * its round are saved. The round is not passed on: {@code compensateIfNeeded} already collected its compensable
     * tools, or already rolled them back when one of its tools failed.
     */
    private boolean rolledBackOnCancellation() {
        if (!roundCancelled()) {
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

    /**
     * Starts the calls of the response whose CompleteToolCall did not arrive, each at its position, so that the round
     * is complete. When every call was announced, nothing is started: the calls are then matched to the response in
     * the order of their announced positions, which do not need to start from 0.
     *
     * @return the failure of the round when a call was announced at a position that the response does not have
     */
    private Optional<IllegalStateException> startCallsNotAnnounced(List<ToolExecutionRequest> calls) {
        var positionError = unknownToolCallPosition(announcedPositions, calls.size());
        if (positionError.isEmpty() && (announcedPositions.size() != calls.size())) {
            for (int i = 0; i < calls.size(); i++) {
                if (announcedPositions.add(i)) {
                    startedTools.add(new StartedTool(i, calls.get(i), startTool(i, calls.get(i))));
                }
            }
        }
        return positionError;
    }

    static Optional<IllegalStateException> unknownToolCallPosition(Set<Integer> announcedPositions, int calls) {
        // A fully announced round is correlated in position order, even if numbering starts above zero.
        return (announcedPositions.size() == calls)
                ? Optional.empty()
                : announcedPositions.stream()
                        .filter(index -> (index < 0) || (index >= calls))
                        .findFirst()
                        .map(position ->
                                new IllegalStateException(("The streaming model announced a tool call at position %s, "
                                                + "but its response has %s tool calls, of which %s were announced. The position of a "
                                                + "CompleteToolCall is the position of the tool call in the response, starting from 0.")
                                        .formatted(position, calls, announcedPositions.size())));
    }

    private void failRoundBeforeRethrow(List<ToolExecutionRequest> callsInHistory, Throwable errorToRethrow) {
        toolRound.failBeforeRethrow(callsInHistory, errorToRethrow, compensableExecutions, getMemory(), null);
    }

    private GuardedToolExecution execute(int index, ToolExecutionRequest toolRequest) {
        return toolRound.executeTool(index, toolRequest, beforeToolExecutionHandler, toolExecutionHandler);
    }

    /**
     * Stores a result for each call of an LLM response in the chat memory that has none and will get none, because
     * the invocation was cancelled: the response of a resume whose round did not run, or of a suspension that nobody
     * was told about.
     */
    private void storeMissingResultsAfterCancellation(AiMessage aiMessage) {
        CancellationException cancellation = new CancellationException();
        ToolApprovalMarker.storeMissingResults(getMemory(), aiMessage, cancellation);
        if (cancellation.getSuppressed().length > 0) {
            // the invocation was cancelled: there is nobody to report it to
            LOG.warn(
                    "Failed to store the results of the tool calls of an invocation that was cancelled",
                    cancellation.getSuppressed()[0]);
        }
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
        AiMessage resumedAiMessage = resumedReply;
        if (resumedAiMessage != null) {
            // the suspension is off: no call of the resumed LLM response may stay without a result
            ToolApprovalMarker.storeMissingResults(getMemory(), resumedAiMessage, error);
        }
        boolean endedTheRun = true; // it did when a listener of its event throws
        try {
            endedTheRun = fireErrorReceived(error);
        } catch (Exception e) {
            LOG.error("Failed to fire the error event", e);
        }
        // asked only once the failure could not end the run, so that a cancellation that comes at the same time as
        // the failure either wins, and the failure is dropped here, or finds the run ended, and does nothing
        if (!endedTheRun && run.isCancelled()) {
            // nothing is delivered once the run is cancelled, a failure included: some models report the call that
            // was cancelled as a failure
            LOG.debug("Ignored an error that followed the cancellation", error);
            return;
        }
        if (errorHandler != null) {
            notifyError(errorHandler, error, run);
        } else {
            LOG.warn("Ignored error", error);
        }
    }

    /**
     * Tells the application about the failure that ends the run. What the handler throws on the thread that runs
     * {@link TokenStream#start()}, before it returns, is thrown from {@link TokenStream#start()}; what it throws later or
     * on another thread is logged.
     */
    static void notifyError(Consumer<Throwable> errorHandler, Throwable error, TokenStreamCancellation run) {
        try {
            errorHandler.accept(error);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable thrown) {
            restoreInterruptIfInterrupted(thrown);
            if (!run.keepErrorHandlerFailure(thrown)) {
                LOG.error("While handling the following error...", error);
                LOG.error("...the following error happened", thrown);
            }
        }
    }
}
