package dev.langchain4j.service;

import static dev.langchain4j.internal.Exceptions.restoreInterruptIfInterrupted;
import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.service.AiServiceParamsUtil.chatRequestParameters;

import dev.langchain4j.Experimental;
import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.ChatExecutor;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.internal.HandlerWithoutInvocation;
import dev.langchain4j.invocation.CapturedContextSupport;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialThinkingContext;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.PartialToolCallContext;
import dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent;
import dev.langchain4j.observability.api.event.AiServiceStartedEvent;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.memory.ChatMemoryService;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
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

    private final ToolServiceContext toolServiceContext;
    private final Executor toolExecutor;
    private final Executor completeResponseProcessingExecutor;

    private final List<Content> retrievedContents;
    private final AiServiceContext context;
    private final @Nullable StreamingChatModel streamingChatModel;
    private final InvocationContext invocationContext;
    private final ChatMemory chatMemory;
    private final GuardrailRequestParams commonGuardrailParams;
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
    public AiServiceTokenStream(AiServiceTokenStreamParameters parameters) {
        ensureNotNull(parameters, "parameters");
        this.messages = copy(ensureNotEmpty(parameters.messages(), "messages"));
        this.toolServiceContext = parameters.toolServiceContext();
        this.toolExecutor =
                CapturedContextSupport.restoringIn(parameters.toolExecutor(), parameters.invocationContext());
        this.completeResponseProcessingExecutor = CapturedContextSupport.restoringIn(
                parameters.completeResponseProcessingExecutor(), parameters.invocationContext());
        this.retrievedContents = copy(parameters.retrievedContents());
        this.context = ensureNotNull(parameters.context(), "context");
        this.streamingChatModel = parameters.streamingChatModel();
        if (this.streamingChatModel == null) {
            ensureNotNull(this.context.streamingChatModel, "streamingChatModel");
        }
        this.invocationContext = parameters.invocationContext();
        this.chatMemory = parameters.chatMemory();
        this.commonGuardrailParams = parameters.commonGuardrailParams();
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
            startRun();
            return null;
        });
    }

    @Override
    @Experimental
    public void cancel() {
        cancellation.cancel();
    }

    private StreamingChatModel streamingChatModel() {
        return streamingChatModel != null ? streamingChatModel : context.streamingChatModel;
    }

    private void startRun() {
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
            startRun(run, runContext, startedAgain);
        } catch (Throwable t) {
            run.startReturns(t);
            throw t;
        }
        run.startReturns(null);
    }

    private void startRun(TokenStreamCancellation run, InvocationContext runContext, boolean startedAgain) {
        boolean configured = false;
        try {
            if (startedAgain) {
                fireStartedEvent(runContext);
            }
            validateConfiguration();
            configured = true;
            if (startedAgain && toolApprovalResponse == null && context.toolService.isToolApprovalEnabled()) {
                // the earlier run can have suspended in the same chat memory
                ToolApprovalMarker.ensureNoSuspendedRound(
                        context.chatMemoryService
                                .getOrCreateInvocationChatMemory(runContext)
                                .messages(),
                        runContext.chatMemoryId());
            }
            start(runContext, run);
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

    private void start(InvocationContext runContext, TokenStreamCancellation run) {
        if (run.isCancelled()) {
            // cancelled before it started: nothing is prepared, and the model is not called
            fireCancelledUnlessEnded(run, runContext);
            return;
        }

        List<ToolSpecification> effectiveTools =
                toolServiceContext != null ? toolServiceContext.effectiveTools() : null;

        ChatRequest chatRequest = CurrentInvocation.callWith(
                runContext,
                () -> context.chatRequestTransformer.apply(
                        ChatRequest.builder()
                                .messages(messages)
                                .parameters(chatRequestParameters(runContext.methodArguments(), effectiveTools))
                                .build(),
                        runContext.chatMemoryId()));

        ChatExecutor chatExecutor = ChatExecutor.builder(streamingChatModel())
                .chatRequest(chatRequest)
                .invocationContext(runContext)
                .eventListenerRegistrar(context.eventListenerRegistrar)
                .build();

        var handler = new AiServiceStreamingResponseHandler(
                chatRequest,
                chatExecutor,
                context,
                streamingChatModel,
                runContext,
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
                resolveMemory(runContext),
                null,
                toolServiceContext(runContext),
                context.toolService.maxToolCallingRoundTrips(),
                toolExecutor,
                completeResponseProcessingExecutor,
                guardrailParams(runContext),
                methodKey,
                context.toolService.newCompensableExecutionsAccumulator());

        if (!run.startRound(handler)) {
            // cancelled while it was prepared
            fireCancelledUnlessEnded(run, runContext);
            return;
        }

        if (toolApprovalResponse != null) {
            // a resumed invocation starts with the suspended tool calls, not with a model call
            CurrentInvocation.runWith(runContext, () -> handler.resume(toolApprovalResponse));
            return;
        }

        if (contentsHandler != null && !retrievedContents.isEmpty()) {
            contentsHandler.accept(retrievedContents);
        }

        if (run.isCancelled()) {
            return; // cancelled from onRetrieved: the round settled the cancellation, and the model is not called
        }

        context.eventListenerRegistrar.fireEvent(AiServiceRequestIssuedEvent.builder()
                .invocationContext(runContext)
                .request(chatRequest)
                .build());

        if (run.isCancelled()) {
            return; // cancelled by a listener of the request
        }

        CurrentInvocation.runWith(
                runContext, () -> streamingChatModel().chat(chatRequest, HandlerWithoutInvocation.wrap(handler)));
    }

    /**
     * The tool context of a run: a run started again has its own invocation context, which the parameters of its tool
     * guardrails must carry too. A context that carries no guardrail parameters (one a framework built) gets the
     * common guardrail parameters of the invocation, so its tool guardrails see the same context as the AI service
     * guardrails.
     */
    private ToolServiceContext toolServiceContext(InvocationContext runContext) {
        ToolServiceContext runToolServiceContext = sharedToolServiceContext(runContext);
        // a run started again counts its own tool calls
        return (runContext == invocationContext
                        || runToolServiceContext == null
                        || runToolServiceContext instanceof ToolServiceContext.Empty)
                ? runToolServiceContext
                : runToolServiceContext.toBuilder().callsOfTheTurn(null).build();
    }

    private ToolServiceContext sharedToolServiceContext(InvocationContext runContext) {
        return Optional.ofNullable(toolServiceContext)
                .filter(context -> !(context instanceof ToolServiceContext.Empty))
                .map(context -> context.guardrailRequestParams()
                        .map(params -> (runContext == invocationContext)
                                ? context
                                : context.toBuilder()
                                        .guardrailRequestParams(params.toBuilder()
                                                .invocationContext(runContext)
                                                .build())
                                        .build())
                        .or(() -> Optional.ofNullable(guardrailParams(runContext))
                                .map(params -> context.toBuilder()
                                        .guardrailRequestParams(params)
                                        .build()))
                        .orElse(context))
                .orElse(toolServiceContext);
    }

    private GuardrailRequestParams guardrailParams(InvocationContext runContext) {
        if (commonGuardrailParams == null || runContext == invocationContext) {
            return commonGuardrailParams;
        }
        return commonGuardrailParams.toBuilder().invocationContext(runContext).build();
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

    private void validateConfiguration() {
        if (onToolApprovalRequestedInvoked > 1) {
            throw new IllegalConfigurationException(
                    "onToolApprovalRequested can be invoked on TokenStream at most 1 time");
        }
        if (onCancelledInvoked > 1) {
            throw new IllegalConfigurationException("onCancelled can be invoked on TokenStream at most 1 time");
        }
        if (toolApprovalRequestedHandler == null && context.toolService.isToolApprovalEnabled()) {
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

    /**
     * Returns the chat memory of the run: the one resolved at the start of the invocation for the first run, so that
     * it is not resolved again if it is evicted meanwhile, and a new one for a later run, which is a new invocation.
     */
    private ChatMemory resolveMemory(InvocationContext runContext) {
        if (!context.hasChatMemory()) {
            var temporaryMemory = MessageWindowChatMemory.withMaxMessages(Integer.MAX_VALUE);
            temporaryMemory.add(messages);
            return temporaryMemory;
        }
        if (chatMemory != null && runContext == invocationContext) {
            return ChatMemoryService.withInvocationContext(chatMemory, runContext);
        }
        return context.chatMemoryService.getOrCreateInvocationChatMemory(runContext);
    }
}
