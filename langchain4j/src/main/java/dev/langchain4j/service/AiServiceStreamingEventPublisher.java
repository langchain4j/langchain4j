package dev.langchain4j.service;

import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import dev.langchain4j.Internal;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.StreamingChatModelHelper;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatModelStreamingEvent;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.RawStreamingEvent;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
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
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.CompensatedToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.loop.ToolLoopConfig;
import dev.langchain4j.service.tool.loop.ToolLoopModelRequest;
import dev.langchain4j.service.tool.loop.ToolLoopObserver;
import dev.langchain4j.service.tool.loop.ToolLoopResult;
import dev.langchain4j.service.tool.loop.ToolRoundGatekeeper;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import mutiny.zero.BackpressureStrategy;
import mutiny.zero.Tube;
import mutiny.zero.TubeConfiguration;
import mutiny.zero.ZeroPublisher;
import org.jspecify.annotations.Nullable;

/**
 * A cold, non-blocking reactive stream for an AI Service method that returns a
 * {@link Flow.Publisher} of {@link AiServiceStreamingEvent}s.
 * <p>
 * It consumes the model's reactive {@link dev.langchain4j.model.chat.StreamingChatModel#chat(ChatRequest)}
 * publisher round by round, mapping each low-level {@link ChatModelStreamingEvent} to the corresponding high-level
 * {@link AiServiceStreamingEvent} as it arrives ({@link PartialThinkingEvent}, {@link PartialResponseEvent},
 * {@link PartialToolCallEvent}, {@link CompleteToolCallEvent}). After the publisher emits a
 * {@link CompleteToolCallEvent} for a new position, the runner can start the previous eligible call.
 * It holds the last call until the full response arrives because the output token limit can still cut it off.
 * A tool call policy defers all calls until the full response. A custom {@link ToolRoundGatekeeper}
 * can defer individual calls. An over-budget response fails at completion without starting any tools.
 * Unannounced calls run after the full response arrives. The round's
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
 * <b>Event ordering.</b> An eager tool can run while the model streams the remaining tokens and tool calls.
 * The publisher may therefore emit {@link BeforeToolExecutionEvent} and {@link AfterToolExecutionEvent} before that
 * round's {@link IntermediateResponseEvent}. Treat {@link IntermediateResponseEvent} as a per-round marker
 * carrying the assembled model {@link ChatResponse}, <b>not</b> as a barrier that all of the round's
 * tool-execution events follow. TokenStream can likewise start tools eagerly when a tool executor is configured.
 * Events from every round are surfaced in order, and no thread is ever blocked or pinned while a model response
 * or a tool result is in flight.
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
 * {@link OutOfMemoryError}). Overflow cancels the active tool loop, including any pending model call.
 * Already started tools finish and are eligible for cancellation rollback.
 * Consumers must therefore not block in {@code onNext}; offload heavy per-event work. If a slow-but-correct
 * consumer trips the buffer on a long response, raise it via {@code AiServices.streamingBufferSize(int)}
 * (or set it to {@link Integer#MAX_VALUE} for an effectively unbounded buffer, accepting the OOM risk).
 * <p>
 * <b>Cancellation.</b> Canceling the {@link Flow.Subscription} stops the interaction: the in-flight model
 * call is canceled (for providers whose reactive stream supports it, this aborts the underlying HTTP
 * request), no further round is started, and no more events — including the terminal
 * {@link AiServiceStreamingEvent.FinalResponseEvent} and {@code onComplete}/{@code onError} — are emitted. A
 * tool that has already started runs to completion. Cleanup tries to store results for recorded calls
 * before rollback. If cancellation interrupts output validation, it stores an explanation in place of
 * the unvalidated result. If cleanup cannot identify the canceled turn, it skips the memory update.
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

    private final List<ChatMessage> messages;
    private final AiServiceTokenStreamParameters parameters;
    private final List<Content> retrievedContents;
    private final AiServiceContext context;
    private final @Nullable StreamingChatModel streamingChatModel;
    private final InvocationContext invocationContext;
    private final Object methodKey;

    private final TubeConfiguration buffer;

    @SuppressWarnings("removal")
    public AiServiceStreamingEventPublisher(AiServiceTokenStreamParameters parameters, int bufferSize) {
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

        this.buffer = new TubeConfiguration()
                .withBackpressureStrategy(BackpressureStrategy.BUFFER)
                .withBufferSize(bufferSize);
    }

    private StreamingChatModel streamingChatModel() {
        return (streamingChatModel != null) ? streamingChatModel : context.streamingChatModel;
    }

    @Override
    public void subscribe(Flow.Subscriber<? super AiServiceStreamingEvent> subscriber) {
        var delivery = new DeliverySubscriber(ensureNotNull(subscriber, "subscriber"));
        ZeroPublisher.create(buffer, delivery::startSubscription)
                .subscribe(delivery);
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
        return ZeroPublisher.create(config, tube -> events.subscribe(new Flow.Subscriber<>() {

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
                        String text = finalResponseEvent.chatResponse().aiMessage().text();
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

    private final class DeliverySubscriber implements Flow.Subscriber<AiServiceStreamingEvent> {
        private final Flow.Subscriber<? super AiServiceStreamingEvent> subscriber;
        // Cancellation stops the run. Normal completion reserves terminal delivery for the
        // runner's failure or, with null, for the answer or approval reaching the subscriber.
        private final CompletableFuture<Throwable> cancellation = new CompletableFuture<>();
        private final AtomicReference<Flow.Subscription> modelSubscription = new AtomicReference<>();
        private final AtomicReference<CompletableFuture<?>> guardrailsFuture = new AtomicReference<>();
        private volatile AiServiceListenerRegistrar registrar;
        private volatile Flow.Subscription subscription;

        private DeliverySubscriber(Flow.Subscriber<? super AiServiceStreamingEvent> subscriber) {
            this.subscriber = subscriber;
        }

        private void startSubscription(Tube<AiServiceStreamingEvent> tube) {
            tube.whenCancelled(() -> cancellation.cancel(true));
            tube.whenTerminates(this::stopActiveWork);
            try {
                var config = StreamingToolLoopAdapter.configuration(parameters);
                registrar = config.eventListenerRegistrar();
                new PublisherRun(tube, this, config).start();
            } catch (Throwable error) {
                fail(tube, error);
            }
        }

        private void stopActiveWork() {
            var model = modelSubscription.getAndSet(null);
            if (model != null) {
                model.cancel();
            }
            var guardrails = guardrailsFuture.getAndSet(null);
            if (guardrails != null) {
                guardrails.cancel(true);
            }
        }

        private void fail(Tube<AiServiceStreamingEvent> tube, Throwable error) {
            var cause = unwrapCompletionException(error);
            if (!tube.cancelled() && cancellation.complete(cause)) {
                try {
                    fireError(cause);
                } finally {
                    tube.fail(cause);
                }
            }
        }

        private void fireError(Throwable cause) {
            // Configuration or invalid demand can fail before the subscription captures its registrar.
            TerminalEvents.fireError(
                    (registrar != null) ? registrar : context.eventListenerRegistrar, invocationContext, cause);
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscriber.onSubscribe(subscription);
        }

        @Override
        public void onNext(AiServiceStreamingEvent event) {
            // Sending to the tube may only enqueue the event. Cancellation can still win
            // until the subscriber actually receives the answer or approval request.
            if ((event instanceof FinalResponseEvent) || (event instanceof ToolApprovalRequestedEvent)) {
                if (!cancellation.complete(null)) {
                    return;
                }
                var response = (event instanceof FinalResponseEvent answer)
                        ? answer.chatResponse()
                        : ((ToolApprovalRequestedEvent) event).suspendedResponse().orElseThrow();
                try {
                    TerminalEvents.fireCompleted(registrar, invocationContext, response);
                } catch (VirtualMachineError fatal) {
                    throw fatal;
                } catch (Throwable failure) {
                    // The tube may already have queued onComplete behind this event.
                    subscription.cancel();
                    subscriber.onError(failure);
                    return;
                }
            }
            subscriber.onNext(event);
        }

        @Override
        public void onError(Throwable failure) {
            // Buffer overflow terminates the tube without invoking whenCancelled. Stop dispatch
            // before returning to the observer that sent the event.
            if (cancellation.cancel(true)) {
                try {
                    // The tube only runs its termination hook if onError returns normally.
                    stopActiveWork();
                    fireError(failure);
                } finally {
                    subscriber.onError(failure);
                }
            } else {
                // The tube can fail independently while a listener is receiving the runner error.
                var primary = cancellation.getNow(null);
                subscriber.onError((primary != null) ? primary : failure);
            }
        }

        @Override
        public void onComplete() {
            subscriber.onComplete();
        }
    }

    private final class PublisherRun implements ToolLoopObserver {
        private final Tube<AiServiceStreamingEvent> tube;
        private final DeliverySubscriber deliverySubscriber;
        private final StreamingToolLoopAdapter adapter;

        private PublisherRun(
                Tube<AiServiceStreamingEvent> tube, DeliverySubscriber deliverySubscriber, ToolLoopConfig config) {
            this.tube = tube;
            this.deliverySubscriber = deliverySubscriber;
            this.adapter = StreamingToolLoopAdapter.prepareForPublisher(
                    parameters,
                    messages,
                    invocationContext,
                    config,
                    new StreamingToolLoopAdapter.RunInputs(this::invokeModel, this, deliverySubscriber.cancellation));
        }

        private void start() {
            if ((retrievedContents != null) && !retrievedContents.isEmpty()) {
                tube.send(new RetrievedContentsEvent(retrievedContents, invocationContext));
            }
            if (!tube.cancelled()) {
                adapter.runToolLoop()
                        .thenAccept(this::deliverResult)
                        .whenComplete((ignored, error) -> {
                            if (error != null) {
                                deliverySubscriber.fail(tube, error);
                            }
                        });
            }
        }

        private CompletableFuture<ChatResponse> invokeModel(ToolLoopModelRequest model) {
            return adapter.startModelCall(model, response -> subscribeToModel(model, response));
        }

        private void subscribeToModel(ToolLoopModelRequest model, CompletableFuture<ChatResponse> response) {
            var publisher = streamingChatModel().chat(model.chatRequest());
            Flow.Subscriber<ChatModelStreamingEvent> subscriber = new Flow.Subscriber<>() {
                private ChatResponse roundResponse;

                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    deliverySubscriber.modelSubscription.set(subscription);
                    if (tube.cancelled()) {
                        deliverySubscriber.stopActiveWork();
                        return;
                    }
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(ChatModelStreamingEvent event) {
                    if (tube.cancelled()) {
                        return;
                    }
                    if (event instanceof CompleteResponse completeResponse) {
                        this.roundResponse = completeResponse.chatResponse();
                    } else if (event instanceof PartialResponse partialResponse) {
                        if (!adapter.hasOutputGuardrails()) {
                            tube.send(new PartialResponseEvent(partialResponse, invocationContext));
                        }
                    } else if (event instanceof PartialThinking partialThinking) {
                        tube.send(new PartialThinkingEvent(partialThinking, invocationContext));
                    } else if (event instanceof PartialToolCall partialToolCall) {
                        tube.send(new PartialToolCallEvent(partialToolCall, invocationContext));
                    } else if (event instanceof CompleteToolCall completeToolCall) {
                        tube.send(new CompleteToolCallEvent(completeToolCall, invocationContext));
                        if (!tube.cancelled()) {
                            model.announce(completeToolCall.index(), completeToolCall.toolExecutionRequest());
                        }
                    } else if (event instanceof RawStreamingEvent rawStreamingEvent) {
                        tube.send(new RawEvent(rawStreamingEvent, invocationContext));
                    }
                }

                @Override
                public void onError(Throwable error) {
                    response.completeExceptionally(error);
                }

                @Override
                public void onComplete() {
                    if (roundResponse != null) {
                        response.complete(roundResponse);
                    } else {
                        response.completeExceptionally(new IllegalStateException(
                                "The streaming model completed without emitting a CompleteResponse"));
                    }
                }
            };
            CurrentInvocation.runWithout(() -> publisher.subscribe(subscriber));
        }

        @Override
        public void onBeforeToolExecution(BeforeToolExecution execution) {
            if (!tube.cancelled()) {
                tube.send(new BeforeToolExecutionEvent(execution, invocationContext));
            }
        }

        @Override
        public void onToolExecuted(ToolExecution execution) {
            if (!tube.cancelled()) {
                tube.send(new AfterToolExecutionEvent(execution, invocationContext));
            }
        }

        @Override
        public void onIntermediateResponse(ChatResponse response) {
            if (!tube.cancelled()) {
                tube.send(new IntermediateResponseEvent(response, invocationContext));
            }
        }

        @Override
        public void onToolCompensated(CompensatedToolExecution execution) {
            if (!tube.cancelled()) {
                tube.send(new AiServiceStreamingEvent.ToolCompensatedEvent(
                        execution.toolExecution(),
                        execution.reason(),
                        execution.compensationError().orElse(null),
                        invocationContext));
            }
        }

        private void deliverResult(ToolLoopResult result) {
            if (tube.cancelled()) {
                return;
            }
            if (result instanceof ToolLoopResult.Suspended suspended) {
                completeWithToolApprovalRequested(
                        StreamingToolLoopAdapter.terminalResponse(result), suspended.toolApprovalRequest());
            } else if ((result instanceof ToolLoopResult.Completed completed)
                    && adapter.hasOutputValidation()) {
                validateOutput(completed);
            } else {
                completeWithFinalResponse(StreamingToolLoopAdapter.terminalResponse(result));
            }
        }

        private void startRepromptModel(ChatRequest input, CompletableFuture<ChatResponse> response) {
            var call = StreamingChatModelHelper.chatAsync(streamingChatModel(), input);
            propagateCancellation(response, call);
            call.whenComplete((answer, error) -> {
                if (error != null) {
                    response.completeExceptionally(error);
                } else {
                    response.complete(answer);
                }
            });
        }

        private void validateOutput(ToolLoopResult.Completed completed) {
            var request = adapter.buildOutputGuardrailRequest(
                    completed, streamingChatModel(), this::startRepromptModel);
            CompletableFuture<?> guarded =
                    context.guardrailService().executeGuardrailsAsync(methodKey, request);
            deliverySubscriber.guardrailsFuture.set(guarded);
            if (tube.cancelled()) {
                deliverySubscriber.stopActiveWork();
            }
            guarded.whenComplete((guardedResponse, error) -> {
                if (error != null) {
                    deliverySubscriber.fail(tube, error);
                    return;
                }
                if (tube.cancelled()) {
                    return;
                }
                try {
                    completeWithFinalResponse((ChatResponse) ensureNotNull(guardedResponse, "guardrail response"));
                } catch (Throwable t) {
                    deliverySubscriber.fail(tube, t);
                }
            });
        }

        private void completeWithToolApprovalRequested(ChatResponse suspendedResponse, ToolApprovalRequest request) {
            tube.send(new ToolApprovalRequestedEvent(request, invocationContext, suspendedResponse));
            tube.complete();
        }

        private void completeWithFinalResponse(ChatResponse finalChatResponse) {
            tube.send(new FinalResponseEvent(finalChatResponse, invocationContext));
            tube.complete();
        }
    }
}
