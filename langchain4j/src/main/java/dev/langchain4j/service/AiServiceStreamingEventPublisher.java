package dev.langchain4j.service;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Exceptions.runtime;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.service.AiServiceParamsUtil.chatRequestParameters;
import static dev.langchain4j.service.tool.ToolService.shouldReturnImmediately;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.exception.ResponseTruncatedException;
import dev.langchain4j.guardrail.ChatExecutor;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.invocation.CapturedContextSupport;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.UsageBudgets;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.StreamingChatModelHelper;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatModelStreamingEvent;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.RawStreamingEvent;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.AiServiceStreamingEvent.AfterToolExecutionEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.BeforeToolExecutionEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.CompleteToolCallEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.FinalResponseEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.IntermediateResponseEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.PartialResponseEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.PartialThinkingEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.PartialToolCallEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.RawEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.RetrievedContentsEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.ToolApprovalRequestedEvent;
import dev.langchain4j.service.memory.ChatMemoryService;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutionRound;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallWithStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import mutiny.zero.BackpressureStrategy;
import mutiny.zero.Tube;
import mutiny.zero.TubeConfiguration;
import mutiny.zero.ZeroPublisher;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A cold, non-blocking reactive stream for an AI Service method that returns a
 * {@link Flow.Publisher} of {@link AiServiceStreamingEvent}s.
 * <p>
 * It consumes the model's reactive {@link dev.langchain4j.model.chat.StreamingChatModel#chat(ChatRequest)}
 * publisher round by round, mapping each low-level {@link ChatModelStreamingEvent} to the corresponding high-level
 * {@link AiServiceStreamingEvent} as it arrives ({@link PartialThinkingEvent}, {@link PartialResponseEvent},
 * {@link PartialToolCallEvent}, {@link CompleteToolCallEvent}). When a round requests tools, each tool is started
 * <b>eagerly</b>, while the round is still streaming: once the {@link CompleteToolCallEvent} of the next tool call is
 * emitted, or, for the last tool call, once the round's response is complete and was not cut off by the output token
 * limit - executed without blocking via
 * {@link dev.langchain4j.service.tool.ToolExecutor#executeAsync(ToolExecutionRequest, InvocationContext)}
 * (emitting {@link BeforeToolExecutionEvent} and {@link AfterToolExecutionEvent} as they happen) - and the round's
 * {@link ChatResponse} is emitted as an {@link IntermediateResponseEvent} once the round's stream completes, after
 * which the next round's publisher is subscribed to. Exactly one {@link FinalResponseEvent} carrying the final
 * answer is emitted last, followed by {@code onComplete}. If RAG content was retrieved, a single
 * {@link RetrievedContentsEvent} is emitted first.
 * <p>
 * <b>Output guardrails.</b> When the AI Service method has output guardrails configured, the final answer may be
 * rewritten by a guardrail, so the streamed partial chunks are not authoritative. In that case no
 * {@link PartialResponseEvent} is emitted for the final answer; only the (possibly rewritten)
 * {@link FinalResponseEvent} carries it. Consumers must therefore rely on {@link FinalResponseEvent} for the
 * answer whenever output guardrails may be present, rather than concatenating {@link PartialResponseEvent}s.
 * <p>
 * <b>Event ordering.</b> Because tools start eagerly, before the round's stream completes (a latency
 * optimization: a tool overlaps the streaming of the round's remaining tokens and of any later tool calls), a
 * round's {@link BeforeToolExecutionEvent} / {@link AfterToolExecutionEvent} may be emitted <i>before</i> that
 * round's {@link IntermediateResponseEvent}. Treat {@link IntermediateResponseEvent} as a per-round marker
 * carrying the assembled model {@link ChatResponse}, <b>not</b> as a barrier that all of the round's
 * tool-execution events follow. This is the one ordering difference from the handler-based
 * {@link AiServiceTokenStream}/{@link TokenStream}, whose intermediate-response callback always precedes that
 * round's tool callbacks. Otherwise the semantics mirror that handler-based stream: events from every round are
 * surfaced in order, and no thread is ever blocked or pinned while a model response or a tool result is in flight.
 * <p>
 * <b>Back-pressure.</b> The model's streaming response is consumed with unbounded demand and its events are
 * relayed to the subscriber through a <b>bounded</b> buffer ({@value #DEFAULT_BUFFER_SIZE} entries by default,
 * overridable per AI Service via {@code AiServices.streamingBufferSize(int)}). The model stream <i>could</i> be
 * throttled — its subscription demand maps to TCP / HTTP-2 flow control (see {@code onSubscribe}) — but we
 * deliberately request unbounded: throttling the socket cannot slow token <i>generation</i> (already produced and
 * billed server-side) and only risks an idle-timeout reset of the in-flight response, so the sole thing it would
 * protect is heap — which the bounded buffer already guards. Consequently a subscriber that consumes slower than
 * the model produces and overflows the buffer terminates with an {@link IllegalStateException} rather than
 * dropping events (which would corrupt the assembled response) or buffering unbounded (which risks
 * {@link OutOfMemoryError}).
 * Consumers must therefore not block in {@code onNext}; offload heavy per-event work. If a slow-but-correct
 * consumer trips the buffer on a long response, raise it via {@code AiServices.streamingBufferSize(int)}
 * (or set it to {@link Integer#MAX_VALUE} for an effectively unbounded buffer, accepting the OOM risk).
 * <p>
 * <b>Cancellation.</b> Cancelling the {@link Flow.Subscription} stops the interaction: the in-flight model
 * call is cancelled (for providers whose reactive stream supports it, this aborts the underlying HTTP
 * request), no further round is started, and no more events — including the terminal
 * {@link AiServiceStreamingEvent.FinalResponseEvent} and {@code onComplete}/{@code onError} — are emitted. A
 * tool execution that has <b>already started</b> is <b>not</b> interrupted: it runs to completion and its
 * result is discarded (Java cannot safely interrupt arbitrary tool code; this is a deliberate best-effort
 * contract, consistent with the {@code CompletableFuture} path).
 *
 * @since 1.20.0
 */
@Internal
public class AiServiceStreamingEventPublisher implements Flow.Publisher<AiServiceStreamingEvent> {

    /**
     * Default size of the bounded back-pressure buffer (see the class-level "Back-pressure" note), used when an AI
     * Service does not override it via {@code AiServices.streamingBufferSize(int)}.
     */
    public static final int DEFAULT_BUFFER_SIZE = 16384;

    private static final Logger LOG = LoggerFactory.getLogger(AiServiceStreamingEventPublisher.class);

    private final List<ChatMessage> messages;
    private final ToolServiceContext toolServiceContext;
    private final List<Content> retrievedContents;
    private final AiServiceContext context;
    private final @Nullable StreamingChatModel streamingChatModel;
    private final InvocationContext invocationContext;
    private final GuardrailRequestParams commonGuardrailParams;
    private final Object methodKey;
    private final ToolApprovalResponse toolApprovalResponse;

    private final Flow.Publisher<AiServiceStreamingEvent> delegate;

    public AiServiceStreamingEventPublisher(AiServiceTokenStreamParameters parameters, int bufferSize) {
        ensureNotNull(parameters, "parameters");
        this.messages = copy(ensureNotEmpty(parameters.messages(), "messages"));
        this.toolServiceContext = parameters.toolServiceContext();
        this.retrievedContents = copy(parameters.retrievedContents());
        this.context = ensureNotNull(parameters.context(), "context");
        this.streamingChatModel = parameters.streamingChatModel();
        if (this.streamingChatModel == null) {
            ensureNotNull(this.context.streamingChatModel, "streamingChatModel");
        }
        this.invocationContext = parameters.invocationContext();
        this.commonGuardrailParams = parameters.commonGuardrailParams();
        this.methodKey = parameters.methodKey();
        this.toolApprovalResponse = parameters.toolApprovalResponse();

        TubeConfiguration config = new TubeConfiguration()
                .withBackpressureStrategy(BackpressureStrategy.BUFFER)
                .withBufferSize(bufferSize);
        this.delegate = ZeroPublisher.create(config, tube -> new Loop(tube).start());
    }

    private StreamingChatModel streamingChatModel() {
        return streamingChatModel != null ? streamingChatModel : context.streamingChatModel;
    }

    @Override
    public void subscribe(Flow.Subscriber<? super AiServiceStreamingEvent> subscriber) {
        delegate.subscribe(subscriber);
    }

    /**
     * Maps a rich {@link AiServiceStreamingEvent} stream to a text-only {@link String} stream. Used to satisfy AI
     * Service methods that return a {@code Publisher<String>} (or a {@code Flux<String>}/{@code Multi<String>} via a
     * {@link dev.langchain4j.spi.services.PublisherAdapter}). The concatenation of all emitted strings equals the
     * final answer.
     * <p>
     * When there are <b>no output guardrails</b>, the text of each {@link PartialResponseEvent} is emitted as it
     * streams (true token-by-token streaming) and every other event is dropped.
     * <p>
     * When there <b>are output guardrails</b>, an output guardrail may rewrite the final answer, so the individual
     * partial chunks are no longer authoritative. In that case only the (possibly rewritten) text of the single
     * {@link FinalResponseEvent} is emitted. This loses no streaming granularity in practice: with output guardrails
     * the rich event stream does not emit {@link PartialResponseEvent}s at all (they cannot be reconciled with a
     * possibly-rewritten final answer), so the whole answer would arrive at the very end regardless.
     * <p>
     * The event stream is drained with unbounded demand into a bounded buffer rather than mapped with demand-passing
     * operators (such as mutiny-zero's {@code Select}/{@code Transform}). The last event of a round-trip is always a
     * {@link FinalResponseEvent}, which contributes no string when there are no output guardrails: a demand-passing
     * filter would only replenish upstream demand upon <i>receiving</i> that event, so once the subscriber has taken
     * the last string and stops requesting, the trailing event - and the {@code onComplete} behind it - would never
     * be delivered and the stream would hang.
     *
     * @param events             the rich event stream to adapt
     * @param hasOutputGuardrails whether the AI Service method has output guardrails configured
     * @param bufferSize         the back-pressure buffer size
     */
    public static Flow.Publisher<String> toTextPublisher(
            Flow.Publisher<AiServiceStreamingEvent> events, boolean hasOutputGuardrails, int bufferSize) {
        TubeConfiguration config = new TubeConfiguration()
                .withBackpressureStrategy(BackpressureStrategy.BUFFER)
                .withBufferSize(bufferSize);
        return ZeroPublisher.create(
                config,
                tube -> events.subscribe(new Flow.Subscriber<>() {

                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        if (tube.cancelled()) {
                            subscription.cancel();
                            return;
                        }
                        tube.whenTerminates(subscription::cancel);
                        subscription.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(AiServiceStreamingEvent event) {
                        if (tube.cancelled()) {
                            return;
                        }
                        if (hasOutputGuardrails) {
                            if (event instanceof FinalResponseEvent finalResponseEvent) {
                                String text = finalResponseEvent
                                        .chatResponse()
                                        .aiMessage()
                                        .text();
                                if (text != null) {
                                    tube.send(text);
                                }
                            }
                        } else if (event instanceof PartialResponseEvent partialResponseEvent) {
                            tube.send(partialResponseEvent.partialResponse().text());
                        }
                    }

                    @Override
                    public void onError(Throwable error) {
                        if (!tube.cancelled()) {
                            tube.fail(error);
                        }
                    }

                    @Override
                    public void onComplete() {
                        if (!tube.cancelled()) {
                            tube.complete();
                        }
                    }
                }));
    }

    /**
     * Holds the per-subscription state of one AI Service invocation. A fresh instance is created on each
     * {@code subscribe()} (the publisher is cold).
     */
    private final class Loop {

        private final Tube<AiServiceStreamingEvent> tube;
        private final ChatMemory temporaryMemory;
        private final AtomicReference<Flow.Subscription> modelSubscription = new AtomicReference<>();
        private final AtomicReference<InflightRound> inflightRound = new AtomicReference<>();
        private final AtomicReference<StartedRound> startedRoundTools = new AtomicReference<>();
        private final CompletableFuture<Void> cancellation = new CompletableFuture<>();
        private final AtomicReference<CompletableFuture<?>> guardrailsFuture = new AtomicReference<>();
        private final AtomicReference<CompletableFuture<?>> toolResultsPersistence = new AtomicReference<>();

        // the suspended LLM response whose round this invocation resumes, once its suspension is off: a failure or a
        // cancellation stores the results of its calls that have none, once
        private volatile @Nullable AiMessage resumedReply;
        private final AtomicBoolean missingResultsStored = new AtomicBoolean();
        // the requests of the round whose tools are collected for compensation but whose results are not saved yet
        private volatile @Nullable List<ToolExecutionRequest> unsavedRoundRequests;
        private final List<ToolService.CompensableToolExecution> compensableExecutions =
                context.toolService.newCompensableExecutionsAccumulator();
        private final boolean hasOutputGuardrails = context.guardrailService().hasOutputGuardrails(methodKey);
        private ChatExecutor chatExecutor;
        private final Executor toolExecutor =
                CapturedContextSupport.restoringIn(context.toolService.effectiveToolExecutor(), invocationContext);
        private TokenUsage tokenUsage = new TokenUsage();
        private int roundTripsLeft = context.toolService.maxToolCallingRoundTrips();

        private Loop(Tube<AiServiceStreamingEvent> tube) {
            this.tube = tube;
            this.temporaryMemory = initTemporaryMemory();
        }

        private void start() {
            tube.whenTerminates(() -> {
                Flow.Subscription subscription = modelSubscription.get();
                if (subscription != null) {
                    subscription.cancel();
                }
                CompletableFuture<?> guardrails = guardrailsFuture.get();
                if (guardrails != null) {
                    guardrails.cancel(true);
                }
            });
            tube.whenCancelled(() -> {
                cancellation.cancel(true);
                Object[] claimed = underAccumulatorLock(() -> {
                    InflightRound round = inflightRound.getAndSet(null);
                    StartedRound started = round == null ? startedRoundTools.getAndSet(null) : null;
                    return new Object[] {round, started};
                });
                InflightRound round = (InflightRound) claimed[0];
                StartedRound startedRound = (StartedRound) claimed[1];
                if (round != null) {
                    round.outcome()
                            .whenComplete((outcome, error) -> compensateCanceledRound(outcome)
                                    .whenComplete((ignored, compensationError) -> storeMissingResultsAfterCancel()));
                } else if (startedRound != null && !startedRound.tools().isEmpty()) {
                    // the tools registered for the round may not have started in the round yet, so they are waited
                    // for before the round is settled
                    CompletableFuture.allOf(startedRound.tools().values().stream()
                                    .map(StartedCall::future)
                                    .toArray(CompletableFuture[]::new))
                            .handle((ignored, ignoredError) -> null)
                            .thenCompose(ignored -> startedRound.round().completeAsync())
                            .whenComplete((outcome, error) -> compensateCanceledRound(outcome)
                                    .whenComplete((ignored, compensationError) -> storeMissingResultsAfterCancel()));
                } else {
                    CompletableFuture<?> persistence = toolResultsPersistence.get();
                    if (persistence != null) {
                        persistence.whenComplete((ignored, error) -> doCancellationCompensation(null)
                                .whenComplete((done, compensationError) -> storeMissingResultsAfterCancel()));
                    } else {
                        doCancellationCompensation(null)
                                .whenComplete((done, compensationError) -> storeMissingResultsAfterCancel());
                    }
                }
            });

            try {
                if (retrievedContents != null && !retrievedContents.isEmpty()) {
                    tube.send(new RetrievedContentsEvent(retrievedContents, invocationContext));
                }

                List<ToolSpecification> effectiveTools =
                        toolServiceContext != null ? toolServiceContext.effectiveTools() : null;
                ChatRequestParameters parameters =
                        chatRequestParameters(invocationContext.methodArguments(), effectiveTools);
                ChatRequest chatRequest = CurrentInvocation.callWith(
                        invocationContext,
                        () -> context.chatRequestTransformer.apply(
                                ChatRequest.builder()
                                        .messages(messages)
                                        .parameters(parameters)
                                        .build(),
                                invocationContext.chatMemoryId()));

                chatExecutor = ChatExecutor.builder(streamingChatModel())
                        .chatRequest(chatRequest)
                        .invocationContext(invocationContext)
                        .eventListenerRegistrar(context.eventListenerRegistrar)
                        .build();

                if (toolApprovalResponse != null) {
                    // a resumed invocation starts with the suspended tool calls, not with a model call
                    resume(chatRequest, toolServiceContext, parameters);
                    return;
                }

                fireRequestIssuedEvent(chatRequest);

                startRound(chatRequest, toolServiceContext, parameters);
            } catch (Throwable error) {
                fail(error);
            }
        }

        private void startRound(
                ChatRequest chatRequest, ToolServiceContext currentToolContext, ChatRequestParameters parameters) {

            if (tube.cancelled()) {
                return;
            }

            Map<Integer, StartedCall> startedTools = new ConcurrentHashMap<>();
            // a tool call policy decides about all calls of the response at once: no tool starts before it is complete
            boolean decidesToolCalls = (currentToolContext != null)
                    && context.toolService.toolCallPolicy(currentToolContext).isPresent();
            StartedRound startedRound = new StartedRound(
                    context.toolService.startRound(
                            currentToolContext, invocationContext, context.eventListenerRegistrar, cancellation),
                    startedTools,
                    new AtomicReference<>());
            underAccumulatorLock(() -> {
                startedRoundTools.set(startedRound);
                return null;
            });

            CurrentInvocation.callWith(
                            invocationContext, () -> streamingChatModel().chat(chatRequest))
                    .subscribe(new Flow.Subscriber<>() {

                        private ChatResponse roundResponse;

                        @Override
                        public void onSubscribe(Flow.Subscription subscription) {
                            modelSubscription.set(subscription);
                            if (tube.cancelled()) {
                                subscription.cancel();
                                return;
                            }
                            subscription.request(Long.MAX_VALUE);
                        }

                        @Override
                        public void onNext(ChatModelStreamingEvent event) {
                            handleNext(event);
                        }

                        private void handleNext(ChatModelStreamingEvent event) {
                            if (tube.cancelled()) {
                                return;
                            }
                            if (event instanceof CompleteResponse completeResponse) {
                                this.roundResponse = completeResponse.chatResponse();
                            } else if (event instanceof PartialResponse partialResponse) {
                                if (!hasOutputGuardrails) {
                                    tube.send(new PartialResponseEvent(partialResponse, invocationContext));
                                }
                            } else if (event instanceof PartialThinking partialThinking) {
                                tube.send(new PartialThinkingEvent(partialThinking, invocationContext));
                            } else if (event instanceof PartialToolCall partialToolCall) {
                                tube.send(new PartialToolCallEvent(partialToolCall, invocationContext));
                            } else if (event instanceof CompleteToolCall completeToolCall) {
                                tube.send(new CompleteToolCallEvent(completeToolCall, invocationContext));
                                if (decidesToolCalls) {
                                    return;
                                }
                                // the latest announced call may have been cut off by the output token limit: it starts
                                // once
                                // the next call is announced, or once the response shows that it was not cut off
                                CompleteToolCall previous =
                                        startedRound.heldBackCall().getAndSet(completeToolCall);
                                if (previous != null) {
                                    startEagerly(previous, startedRound);
                                }
                            } else if (event instanceof RawStreamingEvent rawStreamingEvent) {
                                tube.send(new RawEvent(rawStreamingEvent, invocationContext));
                            }
                        }

                        @Override
                        public void onError(Throwable error) {
                            fail(error);
                        }

                        @Override
                        public void onComplete() {
                            if (tube.cancelled()) {
                                return;
                            }
                            try {
                                processRound(chatRequest, currentToolContext, parameters, roundResponse, startedRound);
                            } catch (Throwable error) {
                                fail(error);
                            }
                        }
                    });
        }

        // the request whose response is being processed; rounds run one after another
        private volatile ChatRequest lastChatRequest;

        private void processRound(
                ChatRequest chatRequest,
                ToolServiceContext currentToolContext,
                ChatRequestParameters parameters,
                ChatResponse chatResponse,
                StartedRound startedRound) {

            fireResponseReceivedEvent(chatRequest, chatResponse);
            lastChatRequest = chatRequest;

            AiMessage aiMessage = chatResponse.aiMessage();

            if (aiMessage.hasToolExecutionRequests() && roundTripsLeft-- == 0) {
                throw runtime(
                        "Something is wrong, exceeded %s tool calling round trips (maxToolCallingRoundTrips)",
                        context.toolService.maxToolCallingRoundTrips());
            }

            ResponseTruncatedException truncatedToolCalls = ToolService.truncatedToolCallsError(
                    chatResponse, !startedRound.tools().isEmpty());
            if (truncatedToolCalls != null) {
                if (startedRound.tools().isEmpty()) {
                    throw truncatedToolCalls;
                }
                failTruncatedRound(startedRound, truncatedToolCalls);
                return;
            }
            CompleteToolCall heldBackCall = startedRound.heldBackCall().getAndSet(null);
            if (heldBackCall != null) {
                startEagerly(heldBackCall, startedRound);
            }

            Optional<ToolCallPolicy> policy = aiMessage.hasToolExecutionRequests()
                    ? context.toolService.toolCallPolicy(currentToolContext)
                    : Optional.empty();
            if (policy.isPresent()) {
                decideThenContinue(
                        chatRequest, currentToolContext, parameters, chatResponse, startedRound, policy.get());
                return;
            }

            getMemory().addAsync(List.of(aiMessage)).whenComplete((ignored, error) -> {
                if (error != null) {
                    fail(error);
                    return;
                }
                if (tube.cancelled()) {
                    return;
                }
                try {
                    afterAiMessageAdded(currentToolContext, parameters, chatResponse, aiMessage, startedRound);
                } catch (Throwable t) {
                    fail(t);
                }
            });
        }

        /**
         * Fails the stream with {@code error} once the tools that started while the response streamed have ended,
         * after they are settled: see {@link ToolService#settleTruncatedRoundAsync}. The round is registered first, so
         * that a cancel from now on waits for these tools and rolls them back, as after any other cancellation.
         */
        private void failTruncatedRound(StartedRound startedRound, ResponseTruncatedException error) {
            CompletableFuture<ToolExecutionRound.Outcome> outcomeFuture = new CompletableFuture<>();
            InflightRound round = new InflightRound(outcomeFuture);
            boolean promoted = underAccumulatorLock(() -> {
                if (tube.cancelled()) {
                    return false;
                }
                inflightRound.set(round);
                startedRoundTools.set(null);
                return true;
            });
            if (!promoted) {
                return; // cancelled before: the cancel settles the calls that had started
            }
            // the tools registered for the round may not have started in the round yet, so they are waited for first
            CompletableFuture.allOf(startedRound.tools().values().stream()
                            .map(StartedCall::future)
                            .toArray(CompletableFuture[]::new))
                    .handle((ignored, ignoredError) -> null)
                    .thenCompose(ignored -> startedRound.round().completeAsync())
                    .whenComplete((outcome, roundError) -> {
                        if (roundError != null) {
                            outcomeFuture.completeExceptionally(roundError);
                        } else {
                            outcomeFuture.complete(outcome);
                        }
                    });

            outcomeFuture.whenComplete((outcome, roundError) -> {
                try {
                    if (roundError != null) {
                        error.addSuppressed(unwrapCompletionException(roundError));
                        fail(error);
                        return;
                    }
                    boolean won = underAccumulatorLock(() -> {
                        if (!inflightRound.compareAndSet(round, null)) {
                            return false;
                        }
                        unsavedRoundRequests = outcome.requests();
                        return true;
                    });
                    if (!won) {
                        return; // the cancel path claimed the round; it compensates
                    }
                    if (tube.cancelled()) {
                        doCancellationCompensation(outcome);
                        return;
                    }
                    context.toolService
                            .settleTruncatedRoundAsync(
                                    startedRound.round(),
                                    outcome,
                                    error,
                                    compensableExecutions,
                                    getMemory(),
                                    messages,
                                    tube::send)
                            .whenComplete((ignored, settleError) -> {
                                if (settleError != null) {
                                    Throwable cause = unwrapCompletionException(settleError);
                                    if (cause != error) {
                                        error.addSuppressed(cause);
                                    }
                                }
                                if (tube.cancelled()) {
                                    doCancellationCompensation(null);
                                    return;
                                }
                                fail(error);
                            });
                } catch (Throwable t) {
                    fail(t);
                }
            });
        }

        /**
         * Decides about the calls of a response with a tool call policy before the response is stored, so that a
         * suspended response is stored with its mark: then the stream ends with a {@link ToolApprovalRequestedEvent};
         * otherwise the round runs as decided. A failure fails the stream without storing the response, since its
         * calls would have no results.
         */
        private void decideThenContinue(
                ChatRequest chatRequest,
                ToolServiceContext currentToolContext,
                ChatRequestParameters parameters,
                ChatResponse chatResponse,
                StartedRound startedRound,
                ToolCallPolicy policy) {
            AiMessage aiMessage = chatResponse.aiMessage();
            // the policy gets the conversation of the chat memory, as in the other modes
            getMemory()
                    .messagesAsync()
                    .thenCompose(history -> {
                        CompletableFuture<List<ToolCallWithStatus>> decision = context.toolService.decideRoundAsync(
                                startedRound.round(),
                                policy,
                                aiMessage,
                                history,
                                currentToolContext,
                                invocationContext,
                                context.eventListenerRegistrar);
                        propagateCancellation(cancellation, decision);
                        return decision;
                    })
                    .whenComplete((decidedCalls, decisionError) -> {
                        try {
                            continueAfterDecision(
                                    currentToolContext,
                                    parameters,
                                    chatResponse,
                                    startedRound,
                                    decidedCalls,
                                    decisionError);
                        } catch (Throwable t) {
                            fail(t);
                        }
                    });
        }

        private void continueAfterDecision(
                ToolServiceContext currentToolContext,
                ChatRequestParameters parameters,
                ChatResponse chatResponse,
                StartedRound startedRound,
                List<ToolCallWithStatus> decidedCalls,
                Throwable decisionError) {
            AiMessage aiMessage = chatResponse.aiMessage();
            if (tube.cancelled()) {
                return;
            }
            if (decisionError != null) {
                ToolService.fireEventsOfFailedRound(
                        invocationContext, startedRound.round(), context.eventListenerRegistrar);
                // no call of the round ran; the compensable tools of the earlier rounds are rolled back, as in the
                // other modes
                Throwable cause = unwrapCompletionException(decisionError);
                context.toolService
                        .startRound(currentToolContext, invocationContext, context.eventListenerRegistrar, cancellation)
                        .completeAsync()
                        .thenCompose(noCalls -> context.toolService.compensateCollectedRoundAsync(
                                noCalls,
                                List.of(),
                                compensableExecutions,
                                true,
                                getMemory(),
                                messages,
                                invocationContext,
                                context.eventListenerRegistrar,
                                tube::send,
                                cause))
                        .whenComplete((ignored, compensationError) -> {
                            if (compensationError != null) {
                                cause.addSuppressed(unwrapCompletionException(compensationError));
                            }
                            fail(cause);
                        });
                return;
            }
            Optional<ToolApprovalRequest> suspension =
                    ToolService.toolApprovalRequest(decidedCalls, currentToolContext);
            AiMessage stored = suspension
                    .map(suspended -> ToolApprovalMarker.mark(aiMessage, suspended))
                    .orElse(aiMessage);
            getMemory().addAsync(List.of(stored)).whenComplete((ignored, storeError) -> {
                if (storeError != null) {
                    fail(storeError);
                    return;
                }
                if (tube.cancelled()) {
                    if (suspension.isPresent()) {
                        // cancelled while the suspension was stored: nobody gets its request, so the calls get a
                        // result that says so, and nothing waits for approval
                        ToolApprovalMarker.storeMissingResultsAsync(getMemory(), stored)
                                .whenComplete((ignoredResults, resultsError) -> {
                                    if (resultsError != null) {
                                        LOG.warn(
                                                "Failed to store the results of the calls of a cancelled invocation",
                                                unwrapCompletionException(resultsError));
                                    }
                                });
                    }
                    return;
                }
                try {
                    if (suspension.isPresent()) {
                        tube.send(new IntermediateResponseEvent(chatResponse, invocationContext));
                        completeWithToolApprovalRequested(buildFinalResponse(chatResponse, stored), suspension.get());
                    } else {
                        afterAiMessageAdded(currentToolContext, parameters, chatResponse, aiMessage, startedRound);
                    }
                } catch (Throwable t) {
                    fail(t);
                }
            });
        }

        /**
         * Resumes a suspended invocation: checks that the conversation still ends with the round the response answers,
         * then runs it as decided and approved, and continues as after a response of the model.
         */
        private void resume(
                ChatRequest chatRequest, ToolServiceContext currentToolContext, ChatRequestParameters parameters) {
            context.toolService
                    .startResumeAsync(toolApprovalResponse, invocationContext.chatMemoryId(), getMemory(), history -> {
                        if (tube.cancelled()) {
                            // the suspension stays: nothing ran, it can still be resumed
                            throw new CancellationException();
                        }
                        return currentToolContext;
                    })
                    .whenComplete((start, error) -> {
                        if (error != null) {
                            fail(error); // nothing is reported when the stream was cancelled
                            return;
                        }
                        AiMessage suspendedAiMessage = start.suspendedAiMessage();
                        resumedReply = suspendedAiMessage;
                        if (tube.cancelled()) {
                            storeMissingResultsAfterCancel();
                            return;
                        }
                        try {
                            StartedRound startedRound = new StartedRound(
                                    context.toolService.startRound(
                                            currentToolContext,
                                            invocationContext,
                                            context.eventListenerRegistrar,
                                            cancellation),
                                    Map.of(),
                                    new AtomicReference<>());
                            underAccumulatorLock(() -> {
                                startedRoundTools.set(startedRound);
                                return null;
                            });
                            context.toolService.applyApprovals(
                                    startedRound.round(),
                                    suspendedAiMessage.toolExecutionRequests(),
                                    toolApprovalResponse,
                                    invocationContext,
                                    context.eventListenerRegistrar);
                            lastChatRequest = chatRequest;
                            roundTripsLeft--;
                            resumingSuspendedResponse = true;
                            afterAiMessageAdded(
                                    currentToolContext,
                                    parameters,
                                    ChatResponse.builder()
                                            .aiMessage(suspendedAiMessage)
                                            .build(),
                                    suspendedAiMessage,
                                    startedRound);
                        } catch (Throwable t) {
                            fail(t);
                        }
                    });
        }

        // the suspended response that is resumed was reported by the suspended invocation: no IntermediateResponseEvent
        private volatile boolean resumingSuspendedResponse;

        private void afterAiMessageAdded(
                ToolServiceContext currentToolContext,
                ChatRequestParameters parameters,
                ChatResponse chatResponse,
                AiMessage aiMessage,
                StartedRound startedRound) {

            if (!aiMessage.hasToolExecutionRequests() && startedRound.tools().isEmpty()) {
                emitFinalResponse(chatResponse, aiMessage, currentToolContext, parameters);
                return;
            }

            if (resumingSuspendedResponse) {
                resumingSuspendedResponse = false;
            } else if (aiMessage.hasToolExecutionRequests()) {
                tube.send(new IntermediateResponseEvent(chatResponse, invocationContext));
            }

            var toolRequests = aiMessage.toolExecutionRequests();
            var positionError = AiServiceStreamingResponseHandler.unknownToolCallPosition(
                            startedRound.tools().keySet(), toolRequests.size())
                    .orElse(null);

            // the round is registered before the calls that were not started yet start, so that a cancel from now on
            // waits for them and rolls them back
            CompletableFuture<ToolExecutionRound.Outcome> toolResultsFuture = new CompletableFuture<>();
            InflightRound round = new InflightRound(toolResultsFuture);
            boolean promoted = underAccumulatorLock(() -> {
                if (tube.cancelled()) {
                    return false;
                }
                inflightRound.set(round);
                startedRoundTools.set(null);
                return true;
            });
            if (!promoted) {
                return; // cancelled before these calls started: the cancel settles the calls that had started
            }
            failOnThrow(() -> (positionError != null)
                            ? startedRound.round().completeAsync()
                            : completeStartedRound(toolRequests, startedRound))
                    .whenComplete((outcome, error) -> {
                        if (error != null) {
                            toolResultsFuture.completeExceptionally(error);
                        } else {
                            toolResultsFuture.complete(outcome);
                        }
                    });

            toolResultsFuture.whenComplete((outcome, error) -> {
                // anything that throws here (collecting the round for compensation included) must end the stream:
                // whenComplete would drop it, and the subscriber would wait forever
                try {
                    if (error != null) {
                        fail(error);
                        return;
                    }
                    boolean won = underAccumulatorLock(() -> {
                        if (!inflightRound.compareAndSet(round, null)) {
                            return false;
                        }
                        unsavedRoundRequests = outcome.requests();
                        if (compensableExecutions != null) {
                            context.toolService.collectCompensableRound(
                                    outcome, compensableExecutions, invocationContext);
                        }
                        return true;
                    });
                    if (!won) {
                        return; // the cancel path claimed the round; it compensates
                    }
                    if (tube.cancelled()) {
                        doCancellationCompensation(null); // this round is already collected above
                        return;
                    }
                    Throwable firstError = (positionError != null)
                            ? positionError
                            : outcome.firstError().orElse(null);
                    afterToolsExecuted(
                            chatResponse,
                            aiMessage,
                            currentToolContext,
                            parameters,
                            outcome,
                            firstError,
                            positionError == null);
                } catch (Throwable t) {
                    fail(t);
                }
            });
        }

        /**
         * Runs {@code action} while holding the compensable-executions accumulator monitor, so the inflight-round
         * handoff and the round's collection are ordered with the cancel path (which reads the handoff under the same
         * monitor). When compensation is disabled the accumulator is {@code null}; there is then nothing to order, so
         * the action runs without a lock.
         */
        private <T> T underAccumulatorLock(java.util.function.Supplier<T> action) {
            if (compensableExecutions == null) {
                return action.get();
            }
            synchronized (compensableExecutions) {
                return action.get();
            }
        }

        /**
         * Rolls back the compensable tools on cancellation. Safe to call more than once and from either the cancel
         * signal or a racing round completion: {@code compensateOnCancellationAsync} snapshots-and-clears the shared
         * accumulator under its monitor, so each compensable tool is rolled back exactly once (the first caller to
         * snapshot it wins; later calls see an empty accumulator). Only round-data-bearing calls collect a round, and
         * those are mutually exclusive via {@code inflightRound}, so no round is collected twice. The results of the
         * round passed here, or else of the round in {@code unsavedRoundRequests}, are not in the chat memory, so they
         * are not searched for there. Stream events are not delivered after a cancel, so only the observability
         * {@code ToolCompensatedEvent} fires here. A failure is logged, as the invocation was cancelled and there is
         * nobody to report it to.
         */
        private CompletableFuture<Void> doCancellationCompensation(ToolExecutionRound.@Nullable Outcome currentRound) {
            return context.toolService
                    .compensateOnCancellationAsync(
                            currentRound,
                            (currentRound != null) ? currentRound.requests() : unsavedRoundRequests,
                            compensableExecutions,
                            getMemory(),
                            null,
                            invocationContext,
                            context.eventListenerRegistrar)
                    .whenComplete((ignored, error) -> {
                        if (error != null) {
                            LOG.warn(
                                    "Failed to roll back the tools after the invocation was cancelled",
                                    unwrapCompletionException(error));
                        }
                    });
        }

        private CompletableFuture<Void> compensateCanceledRound(ToolExecutionRound.Outcome outcome) {
            return doCancellationCompensation(outcome);
        }

        /**
         * Once nothing of a cancelled resume runs any more: stores the results of the calls of the resumed LLM response
         * that have none. A failure is logged, as the invocation was cancelled and there is nobody to report it to.
         */
        private void storeMissingResultsAfterCancel() {
            AiMessage resumedAiMessage = resumedReply;
            if (resumedAiMessage == null || !missingResultsStored.compareAndSet(false, true)) {
                return;
            }
            ToolApprovalMarker.storeMissingResultsAsync(getMemory(), resumedAiMessage)
                    .whenComplete((ignored, error) -> {
                        if (error != null) {
                            LOG.warn(
                                    "Failed to store the results of the tool calls that the cancelled resume did not"
                                            + " complete",
                                    unwrapCompletionException(error));
                        }
                    });
        }

        private record InflightRound(CompletableFuture<ToolExecutionRound.Outcome> outcome) {}

        /**
         * The round of a model response, and the tools started for it as their {@code CompleteToolCall} arrived, by
         * the position of their tool call in the response.
         */
        private record StartedRound(
                ToolExecutionRound round,
                Map<Integer, StartedCall> tools,
                AtomicReference<CompleteToolCall> heldBackCall) {}

        /**
         * Starts the tool of an announced call without waiting for it. It is registered before it starts, so that a
         * cancellation waits for it, also when the executor runs it inline; a position announced twice is started once.
         */
        private void startEagerly(CompleteToolCall completeToolCall, StartedRound startedRound) {
            ToolExecutionRequest toolRequest = completeToolCall.toolExecutionRequest();
            int index = completeToolCall.index();
            CompletableFuture<Void> start = new CompletableFuture<>();
            CompletableFuture<ToolExecutionResult> startedTool = start.thenCompose(ignored -> startedRound
                    .round()
                    .startTool(
                            index,
                            toolRequest,
                            this::emitBeforeToolExecution,
                            this::emitAfterToolExecution,
                            toolExecutor));
            boolean registered = underAccumulatorLock(() -> {
                boolean isCurrentRound = !tube.cancelled() && (startedRoundTools.get() == startedRound);
                return isCurrentRound
                        && startedRound.tools().putIfAbsent(index, new StartedCall(index, toolRequest, startedTool))
                                == null;
            });
            if (registered) {
                start.complete(null);
            }
        }

        /** A tool started for the call announced at {@code index}, which is the position the round executes it at. */
        private record StartedCall(
                int index, ToolExecutionRequest request, CompletableFuture<ToolExecutionResult> future) {}

        /**
         * Completes the round of {@code toolRequests} once the tools that were already started eagerly (while the round
         * was streaming) have ended, reporting them in request order, with the requests of the final response, which
         * the chat memory keeps. When every call was announced, the calls are matched to the final response in the
         * order of their announced positions, which then do not need to start from 0. Otherwise, any requested tool
         * that was not started eagerly (e.g. a provider emitted no matching CompleteToolCall, or a tool call policy
         * decided about the calls first) is started now, at its own position. The caller has already checked the
         * announced positions.
         * <p>
         * A tool call is handled by its position in the response, never by its request: the same call is not always
         * {@link Object#equals(Object) equal} on both sides (some providers rebuild the request for the final
         * response, re-serializing the arguments JSON with a different key order or spacing), and a model that sends
         * no tool call ids can make the same call twice, which is two calls.
         */
        private CompletableFuture<ToolExecutionRound.Outcome> completeStartedRound(
                List<ToolExecutionRequest> toolRequests, StartedRound startedRound) {
            Map<Integer, StartedCall> startedTools = startedRound.tools();
            if (startedTools.size() == toolRequests.size()) {
                return startedRound.round().completeAsync(toolRequests);
            }
            for (int i = 0; i < toolRequests.size(); i++) {
                if (!startedTools.containsKey(i)) {
                    startedRound
                            .round()
                            .startTool(
                                    i,
                                    toolRequests.get(i),
                                    this::emitBeforeToolExecution,
                                    this::emitAfterToolExecution,
                                    toolExecutor);
                }
            }
            return startedRound.round().completeAsync(toolRequests);
        }

        private void afterToolsExecuted(
                ChatResponse chatResponse,
                AiMessage aiMessage,
                ToolServiceContext currentToolContext,
                ChatRequestParameters parameters,
                ToolExecutionRound.Outcome round,
                @Nullable Throwable firstError,
                boolean callsMatchResponse) {

            ToolService.ToolResultsOutcome outcome = (firstError == null)
                    ? context.toolService.processToolResults(
                            context, round, new ArrayList<>(), invocationContext, currentToolContext)
                    : context.toolService.processToolResultsOfFailedRound(
                            context, round, new ArrayList<>(), invocationContext, currentToolContext, firstError);

            ChatMemory memory = getMemory();
            CompletableFuture<Void> compensated = context.toolService.compensateCollectedRoundAsync(
                    round,
                    outcome.resultMessages(),
                    compensableExecutions,
                    (firstError != null) || outcome.anyToolErrored(),
                    memory,
                    messages,
                    invocationContext,
                    context.eventListenerRegistrar,
                    tube::send,
                    firstError);

            compensated.whenComplete((ignoredCompensation, compensationError) -> {
                if (tube.cancelled()) {
                    doCancellationCompensation(null);
                    return;
                }
                // The default asynchronous ToolExecutionErrorHandler rethrows a tool execution error. The tools that
                // succeeded have now been compensated (a failed compensating action is already attached to the tool
                // error as suppressed); fail the stream with the tool error, attaching any compensation-infra failure
                // (e.g. a failing memory rewrite) as suppressed so the root cause is not masked. The round's results
                // are saved first, so that no tool call in the chat memory is left without a result. When there was
                // no tool error, surface the compensation failure directly.
                if (firstError != null) {
                    Throwable compensationCause = unwrapCompletionException(compensationError);
                    if (compensationCause != null && compensationCause != firstError) {
                        firstError.addSuppressed(compensationCause);
                    }
                    if (!callsMatchResponse) {
                        // the calls of the round cannot be matched to the calls of the response: no result is saved
                        fail(firstError);
                        return;
                    }
                    // published before the save starts, so that a cancel arriving from now on waits for it
                    CompletableFuture<Void> saved = new CompletableFuture<>();
                    boolean alreadyCancelled = underAccumulatorLock(() -> {
                        if (tube.cancelled()) {
                            return true;
                        }
                        toolResultsPersistence.set(saved);
                        return false;
                    });
                    if (alreadyCancelled) {
                        doCancellationCompensation(null);
                        return;
                    }
                    context.toolService
                            .saveResultsOfFailedRoundAsync(
                                    memory,
                                    round,
                                    outcome.resultMessages(),
                                    currentToolContext.toolExecutors(),
                                    firstError)
                            .whenComplete((ignored, neverFails) -> {
                                saved.complete(null);
                                fail(firstError);
                            });
                    return;
                }
                if (compensationError != null) {
                    fail(compensationError);
                    return;
                }

                // published before the persist starts, so that a cancel arriving from now on rolls back only after it
                CompletableFuture<Void> persisted = new CompletableFuture<>();
                boolean alreadyCancelled = underAccumulatorLock(() -> {
                    if (tube.cancelled()) {
                        return true;
                    }
                    toolResultsPersistence.set(persisted);
                    return false;
                });
                if (alreadyCancelled) {
                    doCancellationCompensation(null);
                    return;
                }

                context.toolService
                        .persistToolResultsAndResolveMessages(
                                context,
                                getMemory(),
                                null,
                                outcome.resultMessages(),
                                invocationContext,
                                () -> unsavedRoundRequests = null)
                        .whenComplete((ignoredMessages, persistenceError) -> persisted.complete(null))
                        .thenAccept(nextMessages -> {
                            if (tube.cancelled()) {
                                return;
                            }
                            if (shouldReturnImmediately(outcome.anyToolErrored(), outcome.returnBehaviors())) {
                                completeWithFinalResponse(buildFinalResponse(chatResponse, aiMessage));
                                return;
                            }

                            tokenUsage = TokenUsage.sum(
                                    tokenUsage, chatResponse.metadata().tokenUsage());

                            ToolService.NextChatRequest next = context.toolService.prepareNextChatRequest(
                                    context,
                                    invocationContext.chatMemoryId(),
                                    nextMessages,
                                    invocationContext,
                                    currentToolContext,
                                    ToolService.resultsOf(round),
                                    parameters);

                            startRound(next.chatRequest(), next.toolServiceContext(), next.parameters());
                        })
                        .exceptionally(error -> {
                            fail(error);
                            return null;
                        });
            });
        }

        private void emitFinalResponse(
                ChatResponse chatResponse,
                AiMessage aiMessage,
                ToolServiceContext currentToolContext,
                ChatRequestParameters parameters) {
            ChatResponse finalChatResponse = buildFinalResponse(chatResponse, aiMessage);

            if (!hasOutputGuardrails || commonGuardrailParams == null) {
                completeWithFinalResponse(finalChatResponse);
                return;
            }

            GuardrailRequestParams guardrailParams = commonGuardrailParams.toBuilder()
                    .chatMemory(ChatMemoryService.unwrap(getMemory()))
                    .build();

            ChatExecutor toolAwareRepromptExecutor = ToolAwareRepromptExecutor.wrapAsync(
                    chatExecutor,
                    context,
                    invocationContext.chatMemoryId(),
                    parameters,
                    invocationContext,
                    currentToolContext,
                    request -> StreamingChatModelHelper.chatAsync(streamingChatModel(), request));
            OutputGuardrailRequest request = OutputGuardrailRequest.builder()
                    .responseFromLLM(finalChatResponse)
                    .chatExecutor(toolAwareRepromptExecutor)
                    .requestParams(guardrailParams)
                    .chatRequest(lastChatRequest)
                    .build();

            CompletableFuture<ChatResponse> guarded =
                    context.guardrailService().executeGuardrailsAsync(methodKey, request);
            guardrailsFuture.set(guarded);
            guarded.whenComplete((guardedResponse, error) -> {
                if (error != null) {
                    fail(error);
                    return;
                }
                if (tube.cancelled()) {
                    return;
                }
                try {
                    completeWithFinalResponse(guardedResponse);
                } catch (Throwable t) {
                    fail(t);
                }
            });
        }

        private ChatResponse buildFinalResponse(ChatResponse chatResponse, AiMessage aiMessage) {
            return ChatResponse.builder()
                    .aiMessage(aiMessage)
                    .metadata(chatResponse.metadata().toBuilder()
                            .tokenUsage(tokenUsage.add(chatResponse.metadata().tokenUsage()))
                            .build())
                    .build();
        }

        /**
         * Ends a suspended stream. Listeners get the suspended response, with its mark and the token usage of the whole
         * invocation, as the result of the invocation.
         */
        private void completeWithToolApprovalRequested(ChatResponse suspendedResponse, ToolApprovalRequest request) {
            fireInvocationComplete(suspendedResponse);
            tube.send(new ToolApprovalRequestedEvent(request, invocationContext));
            tube.complete();
        }

        private void completeWithFinalResponse(ChatResponse finalChatResponse) {
            fireInvocationComplete(finalChatResponse);
            tube.send(new FinalResponseEvent(finalChatResponse, invocationContext));
            tube.complete();
        }

        private void fail(Throwable error) {
            if (tube.cancelled()) {
                return;
            }
            Throwable cause = unwrapCompletionException(error);
            AiMessage resumedAiMessage = resumedReply;
            if (resumedAiMessage == null || !missingResultsStored.compareAndSet(false, true)) {
                fireErrorReceived(cause);
                tube.fail(cause);
                return;
            }
            // the suspension is off: no call of the resumed LLM response may stay without a result
            CompletableFuture<Void> stored;
            try {
                stored = ToolApprovalMarker.storeMissingResultsAsync(getMemory(), resumedAiMessage);
            } catch (RuntimeException e) {
                stored = CompletableFuture.failedFuture(e);
            }
            stored.whenComplete((ignored, storeError) -> {
                if (storeError != null) {
                    cause.addSuppressed(unwrapCompletionException(storeError));
                }
                fireErrorReceived(cause);
                tube.fail(cause);
            });
        }

        private ChatMemory initTemporaryMemory() {
            ChatMemory chatMemory = MessageWindowChatMemory.withMaxMessages(Integer.MAX_VALUE);
            if (!context.hasChatMemory()) {
                chatMemory.add(messages);
            }
            return chatMemory;
        }

        private ChatMemory getMemory() {
            return context.hasChatMemory()
                    ? context.chatMemoryService.getOrCreateInvocationChatMemory(invocationContext)
                    : temporaryMemory;
        }

        private void emitBeforeToolExecution(BeforeToolExecution beforeToolExecution) {
            tube.send(new BeforeToolExecutionEvent(beforeToolExecution, invocationContext));
        }

        private void emitAfterToolExecution(ToolExecution toolExecution) {
            tube.send(new AfterToolExecutionEvent(toolExecution, invocationContext));
        }

        private void fireRequestIssuedEvent(ChatRequest chatRequest) {
            UsageBudgets.beforeModelRequest(invocationContext);
            context.eventListenerRegistrar.fireEvent(AiServiceRequestIssuedEvent.builder()
                    .invocationContext(invocationContext)
                    .request(chatRequest)
                    .build());
        }

        private void fireResponseReceivedEvent(ChatRequest chatRequest, ChatResponse chatResponse) {
            UsageBudgets.afterModelResponse(invocationContext, chatResponse == null ? null : chatResponse.tokenUsage());
            context.eventListenerRegistrar.fireEvent(AiServiceResponseReceivedEvent.builder()
                    .invocationContext(invocationContext)
                    .request(chatRequest)
                    .response(chatResponse)
                    .build());
        }

        private void fireInvocationComplete(ChatResponse finalChatResponse) {
            TerminalEvents.fireCompleted(context.eventListenerRegistrar, invocationContext, finalChatResponse);
        }

        private void fireErrorReceived(Throwable error) {
            TerminalEvents.fireError(context.eventListenerRegistrar, invocationContext, error);
        }
    }
}
