package dev.langchain4j.service;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Exceptions.restoreInterruptIfInterrupted;
import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.Internal;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.internal.HandlerWithoutInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialThinkingContext;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.PartialToolCallContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.observability.api.event.AiServiceStartedEvent;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.loop.ToolLoopConfig;
import dev.langchain4j.service.tool.loop.ToolLoopModelRequest;
import dev.langchain4j.service.tool.loop.ToolLoopObserver;
import dev.langchain4j.service.tool.loop.ToolLoopResult;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Internal
public class AiServiceTokenStream implements TokenStream {

    private static final Logger LOG = LoggerFactory.getLogger(AiServiceTokenStream.class);

    private final List<ChatMessage> messages;

    private final AiServiceTokenStreamParameters parameters;
    private final List<Content> retrievedContents;
    private final AiServiceContext context;
    private final @Nullable StreamingChatModel streamingChatModel;
    private final InvocationContext invocationContext;
    private final Object methodKey;
    private final AtomicBoolean startedBefore = new AtomicBoolean();
    // of the first run, which can be cancelled before it starts
    private final TokenStreamCancellation firstRun = new TokenStreamCancellation();
    // of the run that the last call of start() began, or of the first run before it starts
    private volatile TokenStreamCancellation cancellation = firstRun;

    private Consumer<String> partialResponseHandler;
    private BiConsumer<PartialResponse, PartialResponseContext> partialResponseWithContextHandler;
    private Consumer<PartialThinking> partialThinkingHandler;
    private BiConsumer<PartialThinking, PartialThinkingContext> partialThinkingWithContextHandler;
    private Consumer<PartialToolCall> partialToolCallHandler;
    private BiConsumer<PartialToolCall, PartialToolCallContext> partialToolCallWithContextHandler;
    private Consumer<List<Content>> contentsHandler;
    private Consumer<ChatResponse> intermediateResponseHandler;
    private Consumer<BeforeToolExecution> beforeToolExecutionHandler;
    private Consumer<Object> rawEventHandler;
    private Consumer<ToolExecution> toolExecutionHandler;
    private Consumer<ChatResponse> completeResponseHandler;
    private Consumer<Throwable> errorHandler;
    private Consumer<ToolApprovalRequest> toolApprovalRequestedHandler;
    private Runnable cancelledHandler;
    private final ToolApprovalResponse toolApprovalResponse;

    private int onPartialResponseInvoked;
    private int onPartialResponseWithContextInvoked;
    private int onPartialThinkingInvoked;
    private int onPartialThinkingWithContextInvoked;
    private int onPartialToolCallInvoked;
    private int onPartialToolCallWithContextInvoked;
    private int onIntermediateResponseInvoked;
    private int onCompleteResponseInvoked;
    private int onRetrievedInvoked;
    private int beforeToolExecutionInvoked;
    private int onUnmappedRawEventInvoked;
    private int onToolExecutedInvoked;
    private int onErrorInvoked;
    private int onToolApprovalRequestedInvoked;
    private int onCancelledInvoked;
    private int ignoreErrorsInvoked;

    /**
     * Creates a new instance of {@link AiServiceTokenStream} with the given parameters.
     *
     * @param parameters the parameters for creating the token stream
     */
    @SuppressWarnings("removal")
    public AiServiceTokenStream(AiServiceTokenStreamParameters parameters) {
        ensureNotNull(parameters, "parameters");
        this.messages = copy(ensureNotEmpty(parameters.messages(), "messages"));
        this.parameters = parameters;
        this.retrievedContents = copy(parameters.retrievedContents());
        this.context = ensureNotNull(parameters.context(), "context");
        this.streamingChatModel = parameters.streamingChatModel();
        if (this.streamingChatModel == null) {
            ensureNotNull(this.context.streamingChatModel, "streamingChatModel");
        }
        this.invocationContext = parameters.invocationContext();
        this.methodKey = parameters.methodKey();
        this.toolApprovalResponse = parameters.toolApprovalResponse();
    }

    @Override
    public TokenStream onPartialResponse(Consumer<String> partialResponseHandler) {
        this.partialResponseHandler = partialResponseHandler;
        this.onPartialResponseInvoked++;
        return this;
    }

    @Override
    public TokenStream onPartialResponseWithContext(BiConsumer<PartialResponse, PartialResponseContext> handler) {
        this.partialResponseWithContextHandler = handler;
        this.onPartialResponseWithContextInvoked++;
        return this;
    }

    @Override
    public TokenStream onPartialThinking(Consumer<PartialThinking> partialThinkingHandler) {
        this.partialThinkingHandler = partialThinkingHandler;
        this.onPartialThinkingInvoked++;
        return this;
    }

    @Override
    public TokenStream onPartialThinkingWithContext(BiConsumer<PartialThinking, PartialThinkingContext> handler) {
        this.partialThinkingWithContextHandler = handler;
        this.onPartialThinkingWithContextInvoked++;
        return this;
    }

    @Override
    public TokenStream onPartialToolCall(Consumer<PartialToolCall> partialToolCallHandler) {
        this.partialToolCallHandler = partialToolCallHandler;
        this.onPartialToolCallInvoked++;
        return this;
    }

    @Override
    public TokenStream onPartialToolCallWithContext(BiConsumer<PartialToolCall, PartialToolCallContext> handler) {
        this.partialToolCallWithContextHandler = handler;
        this.onPartialToolCallWithContextInvoked++;
        return this;
    }

    @Override
    public TokenStream onRetrieved(Consumer<List<Content>> contentsHandler) {
        this.contentsHandler = contentsHandler;
        this.onRetrievedInvoked++;
        return this;
    }

    @Override
    public TokenStream onIntermediateResponse(Consumer<ChatResponse> intermediateResponseHandler) {
        this.intermediateResponseHandler = intermediateResponseHandler;
        this.onIntermediateResponseInvoked++;
        return this;
    }

    @Override
    public TokenStream beforeToolExecution(Consumer<BeforeToolExecution> beforeToolExecutionHandler) {
        this.beforeToolExecutionHandler = beforeToolExecutionHandler;
        this.beforeToolExecutionInvoked++;
        return this;
    }

    @Override
    public TokenStream onUnmappedRawEvent(Consumer<Object> rawEventHandler) {
        this.rawEventHandler = rawEventHandler;
        this.onUnmappedRawEventInvoked++;
        return this;
    }

    @Override
    public TokenStream onToolExecuted(Consumer<ToolExecution> toolExecutionHandler) {
        this.toolExecutionHandler = toolExecutionHandler;
        this.onToolExecutedInvoked++;
        return this;
    }

    @Override
    public TokenStream onCompleteResponse(Consumer<ChatResponse> completionHandler) {
        this.completeResponseHandler = completionHandler;
        this.onCompleteResponseInvoked++;
        return this;
    }

    @Override
    @Experimental
    public TokenStream onToolApprovalRequested(Consumer<ToolApprovalRequest> toolApprovalRequestedHandler) {
        this.toolApprovalRequestedHandler = ensureNotNull(toolApprovalRequestedHandler, "toolApprovalRequestedHandler");
        this.onToolApprovalRequestedInvoked++;
        return this;
    }

    @Override
    @Experimental
    public TokenStream onCancelled(Runnable cancelledHandler) {
        this.cancelledHandler = ensureNotNull(cancelledHandler, "cancelledHandler");
        this.onCancelledInvoked++;
        return this;
    }

    @Override
    public TokenStream onError(Consumer<Throwable> errorHandler) {
        this.errorHandler = errorHandler;
        this.onErrorInvoked++;
        return this;
    }

    @Override
    public TokenStream ignoreErrors() {
        this.errorHandler = null;
        this.ignoreErrorsInvoked++;
        return this;
    }

    @Override
    public void start() {
        CurrentInvocation.callWithout(() -> {
            beginInvocation();
            return null;
        });
    }

    @Override
    @Experimental
    public void cancel() {
        cancellation.cancel();
    }

    private StreamingChatModel streamingChatModel() {
        return (streamingChatModel != null) ? streamingChatModel : context.streamingChatModel;
    }

    private void beginInvocation() {
        boolean startedAgain = startedBefore.getAndSet(true);
        InvocationContext runContext = startedAgain ? newRunContext() : invocationContext;
        // each run is cancelled, and ends, on its own: its state is never read back from the field, which another
        // call of start() can have set meanwhile
        TokenStreamCancellation run = startedAgain ? new TokenStreamCancellation() : firstRun;
        if (startedAgain) {
            cancellation = run;
        }
        run.startsOnCurrentThread();
        try {
            prepareInvocation(run, runContext, startedAgain);
        } catch (Throwable t) {
            run.startReturns(t);
            throw t;
        }
        run.startReturns(null);
    }

    private void prepareInvocation(TokenStreamCancellation run, InvocationContext runContext, boolean startedAgain) {
        boolean configured = false;
        try {
            if (startedAgain) {
                fireStartedEvent(runContext);
            }
            var config = StreamingToolLoopAdapter.configuration(parameters);
            validateConfiguration(config);
            configured = true;
            if (startedAgain && (toolApprovalResponse == null) && config.isToolApprovalEnabled()) {
                // the earlier run can have suspended in the same chat memory
                ToolApprovalMarker.ensureNoSuspendedRound(
                        context.chatMemoryService
                                .getOrCreateInvocationChatMemory(runContext)
                                .messages(),
                        runContext.chatMemoryId());
            }
            registerCancellationAndDeliverContents(runContext, run, config);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            if (configured && run.isCancelled()) {
                // cancelled before or while it was prepared: it ends as cancelled, and is not told a failure too
                LOG.debug("Ignored an error that followed the cancellation", t);
                fireCancelledUnlessEnded(run, runContext);
            } else if (fireErrorUnlessEnded(run, runContext, t)) {
                if (!configured || errorHandler == null) {
                    // the handlers are set in a wrong way, or errors are ignored: nothing can take the failure
                    throw t;
                }
                restoreInterruptIfInterrupted(t);
                AiServiceStreamingResponseHandler.notifyError(errorHandler, t, run);
            } else {
                // the run ended before, and the application was told how: for example, a model reported a failure to
                // the handler and then threw it
                throw t;
            }
        }
    }

    /**
     * Ends the run with the failure of start(), unless it has ended already: a cancellation that comes later,
     * for example in a finally block of the caller, then finds nothing to settle or to roll back.
     *
     * @return whether the failure ended the run
     */
    private boolean fireErrorUnlessEnded(TokenStreamCancellation run, InvocationContext runContext, Throwable error) {
        if (run.end()) {
            TerminalEvents.fireError(context.eventListenerRegistrar, runContext, error);
            return true;
        }
        return false;
    }

    private void fireCancelledUnlessEnded(TokenStreamCancellation run, InvocationContext runContext) {
        if (run.end()) {
            try {
                TerminalEvents.fireCancelled(context.eventListenerRegistrar, runContext);
            } finally {
                AiServiceStreamingResponseHandler.notifyCancelled(cancelledHandler);
            }
        }
    }

    private void registerCancellationAndDeliverContents(
            InvocationContext runContext, TokenStreamCancellation run, ToolLoopConfig config) {
        if (!run.registerCancellationHandler(() -> {
            try {
                TerminalEvents.fireCancelled(config.eventListenerRegistrar(), runContext);
            } finally {
                AiServiceStreamingResponseHandler.notifyCancelled(cancelledHandler);
            }
        })) {
            fireCancelledUnlessEnded(run, runContext);
            return;
        }
        if ((toolApprovalResponse == null) && (contentsHandler != null) && !retrievedContents.isEmpty()) {
            contentsHandler.accept(retrievedContents);
        }

        if (!run.isCancelled()) {
            new TokenStreamRun(runContext, run, config).runToolLoop();
        }
    }

    static void logCapturedFatalError(VirtualMachineError fatal) {
        LOG.error("A future captured a fatal error during TokenStream delivery", fatal);
    }

    private final class TokenStreamRun implements ToolLoopObserver {
        private final InvocationContext invocation;
        private final TokenStreamCancellation run;
        private final ToolLoopConfig config;
        private final StreamingToolLoopAdapter adapter;
        private final TokenStreamDelivery delivery;

        @SuppressWarnings("removal")
        private TokenStreamRun(InvocationContext invocation, TokenStreamCancellation run, ToolLoopConfig config) {
            this.invocation = invocation;
            this.run = run;
            this.config = config;
            this.delivery = new TokenStreamDelivery(parameters.completeResponseProcessingExecutor(), invocation);
            this.adapter = StreamingToolLoopAdapter.prepareForTokenStream(
                    parameters,
                    messages,
                    invocation,
                    config,
                    new StreamingToolLoopAdapter.RunInputs(this::invokeModel, this, run.signal()),
                    delivery);
        }

        private void runToolLoop() {
            delivery.receive(() -> adapter.runToolLoop()
                    .whenComplete(this::deliverOutcome));
        }

        private void deliverOutcome(ToolLoopResult result, Throwable failure) {
            if (delivery.hasFatalProcessorFailure()) {
                run.end();
            } else if (!run.isCancelled()) {
                Runnable notify = () -> CurrentInvocation.runWithout(() -> {
                    if (failure != null) {
                        reportFailure(failure);
                    } else {
                        deliverUnlessCanceled(() -> deliverResult(result));
                    }
                });
                try {
                    delivery.deliverOutcome(failure, notify);
                } catch (VirtualMachineError fatal) {
                    // Direct delivery here is inside whenComplete. Its dependent future has no observer.
                    run.end();
                    logCapturedFatalError(fatal);
                } catch (Throwable schedulingFailure) {
                    reportFailure((failure != null) ? failure : schedulingFailure);
                }
            }
        }

        private void deliverUnlessCanceled(Runnable action) {
            if (!run.isCancelled()) {
                try {
                    action.run();
                } catch (VirtualMachineError fatal) {
                    throw fatal;
                } catch (Throwable error) {
                    reportFailure(error);
                }
            }
        }

        private CompletableFuture<ChatResponse> invokeModel(ToolLoopModelRequest model) {
            var current = new AiServiceStreamingResponseHandler(
                    model,
                    run,
                    delivery,
                    adapter.hasOutputGuardrails(),
                    new AiServiceStreamingResponseHandler.Callbacks(
                            partialResponseHandler,
                            partialResponseWithContextHandler,
                            partialThinkingHandler,
                            partialThinkingWithContextHandler,
                            partialToolCallHandler,
                            partialToolCallWithContextHandler,
                            rawEventHandler));
            delivery.startModelCall(current::stopModelCall);
            adapter.startModelCall(
                    model,
                    current.response(),
                    () -> streamingChatModel().chat(model.chatRequest(), HandlerWithoutInvocation.wrap(current)),
                    current::onError);
            return current.response();
        }

        @Override
        public void onIntermediateResponse(ChatResponse response) {
            if (intermediateResponseHandler != null) {
                CurrentInvocation.runWithout(() -> intermediateResponseHandler.accept(response));
            }
        }

        @Override
        public void onBeforeToolExecution(BeforeToolExecution execution) {
            if (beforeToolExecutionHandler != null) {
                CurrentInvocation.runWithout(() -> beforeToolExecutionHandler.accept(execution));
            }
        }

        @Override
        public void onToolExecuted(ToolExecution execution) {
            if (toolExecutionHandler != null) {
                CurrentInvocation.runWithout(() -> toolExecutionHandler.accept(execution));
            }
        }

        private void deliverResult(ToolLoopResult result) {
            if ((result instanceof ToolLoopResult.Completed completed)
                    && (completeResponseHandler != null) && adapter.hasOutputValidation()) {
                var request = adapter.buildOutputGuardrailRequest(
                        completed, streamingChatModel(), this::startRepromptModel);
                if (adapter.usesAsyncTokenStreamReprompts()) {
                    validateAndDeliverResponse(completed, request);
                } else {
                    ChatResponse response = context.guardrailService().executeGuardrails(methodKey, request);
                    deliverTerminalResponse(result, response);
                }
            } else {
                deliverTerminalResponse(result, StreamingToolLoopAdapter.terminalResponse(result));
            }
        }

        private void validateAndDeliverResponse(ToolLoopResult.Completed completed, OutputGuardrailRequest request) {
            // Validate the result type inside the error boundary. A typed whenComplete callback
            // would cast before its body and lose a custom guardrail's incompatible result.
            var service = context.guardrailService();
            CompletableFuture<?> validation = failOnThrow(
                    service,
                    "executeGuardrailsWithAsyncReprompts(Object, OutputGuardrailRequest)",
                    () -> service.executeGuardrailsWithAsyncReprompts(methodKey, request));
            if (!validation.isDone()) {
                propagateCancellation(run.signal(), validation);
            }
            validation.whenComplete((answer, failure) -> {
                try {
                    delivery.afterRegistration(() -> CurrentInvocation.runWithout(
                            () -> finishValidation(completed, answer, failure)));
                } catch (VirtualMachineError fatal) {
                    logCapturedFatalError(fatal);
                }
            });
        }

        private void finishValidation(ToolLoopResult.Completed result, Object answer, Throwable failure) {
            if (failure != null) {
                reportFailure(failure);
            } else {
                deliverUnlessCanceled(() ->
                        deliverTerminalResponse(result, (ChatResponse) ensureNotNull(answer, "guardrail response")));
            }
        }

        private void deliverTerminalResponse(ToolLoopResult result, ChatResponse response) {
            if ((result instanceof ToolLoopResult.Completed)
                    && (completeResponseHandler != null) && adapter.hasOutputGuardrails()) {
                delivery.deliverBufferedResponses();
            }
            if (run.end()) {
                TerminalEvents.fireCompleted(config.eventListenerRegistrar(), invocation, response);
                if (result instanceof ToolLoopResult.Suspended suspended) {
                    toolApprovalRequestedHandler.accept(suspended.toolApprovalRequest());
                } else if (completeResponseHandler != null) {
                    completeResponseHandler.accept(response);
                }
            }
        }

        private void startRepromptModel(ChatRequest input, CompletableFuture<ChatResponse> response) {
            var handler = new StreamingChatResponseHandler() {
                @Override
                public void onCompleteResponse(ChatResponse answer) {
                    response.complete(answer);
                }

                @Override
                public void onError(Throwable failure) {
                    response.completeExceptionally(failure);
                }
            };
            streamingChatModel().chat(input, HandlerWithoutInvocation.wrap(handler));
        }

        private void reportFailure(Throwable failure) {
            delivery.stopPendingModelCall();
            if (run.end()) {
                try {
                    TerminalEvents.fireError(config.eventListenerRegistrar(), invocation, failure);
                } catch (VirtualMachineError fatal) {
                    throw fatal;
                } catch (Throwable listenerFailure) {
                    LOG.error("Failed to fire the error event", listenerFailure);
                }
            }
            if (!run.isCancelled()) {
                if (errorHandler != null) {
                    AiServiceStreamingResponseHandler.notifyError(errorHandler, failure, run);
                } else if (!delivery.hasModelCall() && (toolApprovalResponse == null)) {
                    // A preparation failure still escapes start() when the application ignores model errors.
                    if (!run.keepErrorHandlerFailure(failure)) {
                        LOG.warn("Ignored error", failure);
                    }
                } else {
                    LOG.warn("Ignored error", failure);
                }
            }
        }
    }

    private InvocationContext newRunContext() {
        return invocationContext.toBuilder()
                .invocationId(UUID.randomUUID())
                .timestampNow()
                .build();
    }

    private void fireStartedEvent(InvocationContext runContext) {
        UserMessage userMessage = invocationContext.originalUserMessage() != null
                ? invocationContext.originalUserMessage()
                : UserMessage.findLast(messages).orElse(null);
        if (userMessage == null) {
            return;
        }
        SystemMessage systemMessage =
                !messages.isEmpty() && messages.get(0) instanceof SystemMessage message ? message : null;
        context.eventListenerRegistrar.fireEvent(AiServiceStartedEvent.builder()
                .invocationContext(runContext)
                .systemMessage(systemMessage)
                .userMessage(userMessage)
                .build());
    }

    private void validateConfiguration(ToolLoopConfig config) {
        if (onToolApprovalRequestedInvoked > 1) {
            throw new IllegalConfigurationException(
                    "onToolApprovalRequested can be invoked on TokenStream at most 1 time");
        }
        if (onCancelledInvoked > 1) {
            throw new IllegalConfigurationException("onCancelled can be invoked on TokenStream at most 1 time");
        }
        if ((toolApprovalRequestedHandler == null) && config.isToolApprovalEnabled()) {
            throw new IllegalConfigurationException("The AI Service has a tool call policy or a tool that requires"
                    + " approval, so the invocation can suspend: set onToolApprovalRequested on the TokenStream");
        }
        if (onPartialResponseInvoked + onPartialResponseWithContextInvoked > 1) {
            throw new IllegalConfigurationException("One of [onPartialResponse, onPartialResponseWithContext] "
                    + "can be invoked on TokenStream at most 1 time");
        }
        if (onPartialThinkingInvoked + onPartialThinkingWithContextInvoked > 1) {
            throw new IllegalConfigurationException("One of [onPartialThinking, onPartialThinkingWithContext] "
                    + "can be invoked on TokenStream at most 1 time");
        }
        if (onPartialToolCallInvoked + onPartialToolCallWithContextInvoked > 1) {
            throw new IllegalConfigurationException("One of [onPartialToolCall, onPartialToolCallWithContext] can be "
                    + "invoked on TokenStream at most 1 time");
        }
        if (onIntermediateResponseInvoked > 1) {
            throw new IllegalConfigurationException(
                    "onIntermediateResponse can be invoked on TokenStream at most 1 time");
        }
        if (onCompleteResponseInvoked > 1) {
            throw new IllegalConfigurationException("onCompleteResponse can be invoked on TokenStream at most 1 time");
        }
        if (onRetrievedInvoked > 1) {
            throw new IllegalConfigurationException("onRetrieved can be invoked on TokenStream at most 1 time");
        }
        if (beforeToolExecutionInvoked > 1) {
            throw new IllegalConfigurationException("beforeToolExecution can be invoked on TokenStream at most 1 time");
        }
        if (onUnmappedRawEventInvoked > 1) {
            throw new IllegalConfigurationException("onUnmappedRawEvent can be invoked on TokenStream at most 1 time");
        }
        if (onToolExecutedInvoked > 1) {
            throw new IllegalConfigurationException("onToolExecuted can be invoked on TokenStream at most 1 time");
        }
        if (onErrorInvoked + ignoreErrorsInvoked != 1) {
            throw new IllegalConfigurationException(
                    "One of [onError, ignoreErrors] " + "must be invoked on TokenStream exactly 1 time");
        }
    }
}
