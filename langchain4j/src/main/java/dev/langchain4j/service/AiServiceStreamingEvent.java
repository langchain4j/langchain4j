package dev.langchain4j.service;

import java.util.function.Consumer;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.RawStreamingEvent;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * An event emitted by the reactive stream of a non-blocking streaming AI Service — that is, an AI Service method
 * declared to return a {@link java.util.concurrent.Flow.Publisher} of {@code AiServiceStreamingEvent}.
 * <p>
 * This is a <b>high-level</b>, AI-Service-scoped vocabulary, deliberately distinct from the low-level,
 * per-LLM-call {@link dev.langchain4j.model.chat.response.ChatModelStreamingEvent} emitted by
 * {@link dev.langchain4j.model.chat.StreamingChatModel#chat(dev.langchain4j.model.chat.request.ChatRequest)}.
 * It covers a whole agentic interaction: the token-level chunks of every round, the tool-execution lifecycle,
 * the distinction between an intermediate (tool-calling) round and the final answer, and retrieved RAG content.
 * It mirrors everything the handler-based {@link TokenStream} surfaces today.
 * <p>
 * Every event carries the {@link InvocationContext} of the AI Service invocation that produced it.
 * <p>
 * The model can request additional tools in its complete response. Every call announced through
 * {@link CompleteToolCallEvent} must have a matching position in that response. Otherwise the stream
 * fails with an {@link IllegalStateException} identifying the position, even if a policy deferred execution.
 * Cancellation can still roll back tools while a final response or approval request is buffered.
 * Once the subscriber receives that event, canceling from its callback leaves the result or approval intact.
 * <p>
 * <b>Threading — do not block in {@code onNext}.</b> Events are delivered on whichever thread produced them:
 * the model's transport I/O worker for the token-level events, or the thread that completed a tool call for the
 * tool-execution events. None of those belong to the subscriber, and blocking or doing heavy work in
 * {@code onNext} stalls the interaction and, under concurrency, degrades throughput for every in-flight call —
 * offload such work to your own {@link java.util.concurrent.Executor}. The stream relays events through a
 * bounded buffer, so a subscriber that falls far enough behind terminates with an {@link IllegalStateException}
 * rather than buffering without limit; the size is configurable via {@code AiServices.streamingBufferSize(int)}.
 * <p>
 * The set is intentionally <b>not sealed</b>: new event types may be introduced over time. Consumers must
 * therefore handle unrecognized subtypes gracefully (e.g. a {@code default} branch in a type switch) rather
 * than assume the listing below is exhaustive. Each event is a nested class (so it stays discoverable from this
 * one entry point and namespaced against similarly-named types elsewhere, e.g. the observability
 * {@code ToolCompensatedEvent}); an existing event grows non-breakingly by adding an accessor (and, if needed, an
 * overloaded constructor that keeps the old one) — deliberately classes rather than records, whose canonical
 * constructor and deconstruction patterns could not evolve without breaking callers.
 *
 * @since 1.20.0
 */
@Experimental
public interface AiServiceStreamingEvent {

    /**
     * The {@link InvocationContext} of the AI Service invocation that produced this event.
     */
    InvocationContext invocationContext();

    /**
     * Base class holding the {@link InvocationContext} common to every event.
     */
    abstract class AbstractEvent implements AiServiceStreamingEvent {

        private final InvocationContext invocationContext;

        protected AbstractEvent(InvocationContext invocationContext) {
            this.invocationContext = ensureNotNull(invocationContext, "invocationContext");
        }

        @Override
        public InvocationContext invocationContext() {
            return invocationContext;
        }
    }

    /**
     * A chunk of the model's textual response, as it streams. Corresponds to
     * {@link TokenStream#onPartialResponse}.
     */
    final class PartialResponseEvent extends AbstractEvent {

        private final PartialResponse partialResponse;

        public PartialResponseEvent(PartialResponse partialResponse, InvocationContext invocationContext) {
            super(invocationContext);
            this.partialResponse = partialResponse;
        }

        public PartialResponse partialResponse() {
            return partialResponse;
        }
    }

    /**
     * A chunk of the model's thinking/reasoning, as it streams. Corresponds to
     * {@link TokenStream#onPartialThinking}.
     */
    final class PartialThinkingEvent extends AbstractEvent {

        private final PartialThinking partialThinking;

        public PartialThinkingEvent(PartialThinking partialThinking, InvocationContext invocationContext) {
            super(invocationContext);
            this.partialThinking = partialThinking;
        }

        public PartialThinking partialThinking() {
            return partialThinking;
        }
    }

    /**
     * A chunk of a tool call's arguments, as they stream. Corresponds to {@link TokenStream#onPartialToolCall}.
     */
    final class PartialToolCallEvent extends AbstractEvent {

        private final PartialToolCall partialToolCall;

        public PartialToolCallEvent(PartialToolCall partialToolCall, InvocationContext invocationContext) {
            super(invocationContext);
            this.partialToolCall = partialToolCall;
        }

        public PartialToolCall partialToolCall() {
            return partialToolCall;
        }
    }

    /**
     * A fully assembled tool call requested by the model (before it is executed).
     */
    final class CompleteToolCallEvent extends AbstractEvent {

        private final CompleteToolCall completeToolCall;

        public CompleteToolCallEvent(CompleteToolCall completeToolCall, InvocationContext invocationContext) {
            super(invocationContext);
            this.completeToolCall = completeToolCall;
        }

        public CompleteToolCall completeToolCall() {
            return completeToolCall;
        }
    }

    /**
     * A provider-specific raw event, relayed as-is from the model's reactive stream. Provider-specific and
     * unstable; consumers that do not recognize a given raw event should ignore it.
     */
    final class RawEvent extends AbstractEvent {

        private final RawStreamingEvent rawStreamingEvent;

        public RawEvent(RawStreamingEvent rawStreamingEvent, InvocationContext invocationContext) {
            super(invocationContext);
            this.rawStreamingEvent = rawStreamingEvent;
        }

        public RawStreamingEvent rawStreamingEvent() {
            return rawStreamingEvent;
        }
    }

    /**
     * The content retrieved by RAG for this interaction, emitted once before the first response chunk.
     * Corresponds to {@link TokenStream#onRetrieved}.
     */
    final class RetrievedContentsEvent extends AbstractEvent {

        private final List<Content> contents;

        public RetrievedContentsEvent(List<Content> contents, InvocationContext invocationContext) {
            super(invocationContext);
            this.contents = contents;
        }

        public List<Content> contents() {
            return contents;
        }
    }

    /**
     * A {@link ChatResponse} of an intermediate (tool-calling) round — i.e. not the final answer.
     * Corresponds to {@link TokenStream#onIntermediateResponse}.
     */
    final class IntermediateResponseEvent extends AbstractEvent {

        private final ChatResponse chatResponse;

        public IntermediateResponseEvent(ChatResponse chatResponse, InvocationContext invocationContext) {
            super(invocationContext);
            this.chatResponse = chatResponse;
        }

        public ChatResponse chatResponse() {
            return chatResponse;
        }
    }

    /**
     * Signals that a tool is about to be executed. Corresponds to {@link TokenStream#beforeToolExecution}.
     */
    final class BeforeToolExecutionEvent extends AbstractEvent {

        private final BeforeToolExecution beforeToolExecution;

        public BeforeToolExecutionEvent(BeforeToolExecution beforeToolExecution, InvocationContext invocationContext) {
            super(invocationContext);
            this.beforeToolExecution = beforeToolExecution;
        }

        public BeforeToolExecution beforeToolExecution() {
            return beforeToolExecution;
        }
    }

    /**
     * Signals that a tool has finished executing, carrying its request and result. A tool that failed is reported
     * here too, with {@code toolExecution().hasFailed() == true}. Corresponds to {@link TokenStream#onToolExecuted}.
     */
    final class AfterToolExecutionEvent extends AbstractEvent {

        private final ToolExecution toolExecution;

        public AfterToolExecutionEvent(ToolExecution toolExecution, InvocationContext invocationContext) {
            super(invocationContext);
            this.toolExecution = toolExecution;
        }

        public ToolExecution toolExecution() {
            return toolExecution;
        }
    }

    /**
     * Signals that the compensating action of a successfully-executed tool has run to roll the tool back - because
     * another tool failed. It carries the {@link ToolExecution} that was rolled back (its request and its result from
     * before the rollback, after the tool guardrails and without the note of an input rewrite, as in the
     * {@code ToolExecutedEvent} of the call) and the {@link CompensationReason}. It is also emitted when the compensating action failed:
     * then {@link #compensationError()} returns its error, and the effects of the tool may still be in place.
     * <p>
     * Note: this event is <b>not</b> emitted on cancellation. Cancelling the subscription also cancels the stream,
     * and the Reactive Streams contract forbids delivering further events after a cancel; a rollback triggered by
     * cancellation is instead observable through the {@code ToolCompensatedEvent} observability listener.
     */
    final class ToolCompensatedEvent extends AbstractEvent {

        private final ToolExecution toolExecution;
        private final CompensationReason reason;
        private final @Nullable Throwable compensationError;
        private final boolean compensationErrorReported;

        /**
         * @deprecated Use {@link #ToolCompensatedEvent(ToolExecution, CompensationReason, Throwable, InvocationContext)}
         * instead, which reports whether the compensating action failed. {@link #compensationError()} of an event
         * created with this constructor throws an {@link UnsupportedOperationException}. This constructor will be
         * removed in a future release, no earlier than six months after the 1.25.0 release.
         */
        @Deprecated(since = "1.25.0", forRemoval = true)
        public ToolCompensatedEvent(
                ToolExecution toolExecution, CompensationReason reason, InvocationContext invocationContext) {
            super(invocationContext);
            this.toolExecution = toolExecution;
            this.reason = reason;
            this.compensationError = null;
            this.compensationErrorReported = false;
        }

        /**
         * @param compensationError the error of the compensating action, or {@code null} when the tool was rolled
         *                          back successfully
         * @since 1.25.0
         */
        public ToolCompensatedEvent(
                ToolExecution toolExecution,
                CompensationReason reason,
                @Nullable Throwable compensationError,
                InvocationContext invocationContext) {
            super(invocationContext);
            this.toolExecution = toolExecution;
            this.reason = reason;
            this.compensationError = compensationError;
            this.compensationErrorReported = true;
        }

        public ToolExecution toolExecution() {
            return toolExecution;
        }

        public CompensationReason reason() {
            return reason;
        }

        /**
         * Returns the error of the compensating action, when it failed: the exception the compensating method threw,
         * or the error its returned asynchronous result (for example a {@code CompletableFuture}) completed with. When
         * this is not {@code null}, the tool could not be rolled back, and its effects may still be in place.
         *
         * @return the error of the compensating action, or {@code null} when the tool was rolled back successfully
         * @throws UnsupportedOperationException if this event was created with the deprecated constructor that does
         *                                       not report it
         * @since 1.25.0
         */
        public @Nullable Throwable compensationError() {
            if (!compensationErrorReported) {
                throw new UnsupportedOperationException(
                        "This ToolCompensatedEvent was created with a deprecated constructor that does not report "
                                + "whether the compensating action failed");
            }
            return compensationError;
        }
    }

    /**
     * The final {@link ChatResponse} of the interaction — the answer. Exactly one is emitted, last, right
     * before the stream completes, unless the invocation suspends because a tool call requires approval: then a
     * {@link ToolApprovalRequestedEvent} is emitted last instead. Corresponds to {@link TokenStream#onCompleteResponse}.
     */
    final class FinalResponseEvent extends AbstractEvent {

        private final ChatResponse chatResponse;

        public FinalResponseEvent(ChatResponse chatResponse, InvocationContext invocationContext) {
            super(invocationContext);
            this.chatResponse = chatResponse;
        }

        public ChatResponse chatResponse() {
            return chatResponse;
        }
    }

    /**
     * The invocation suspended because a tool call the LLM made requires approval (see
     * {@link AiServices#toolCallPolicy(ToolCallPolicy)}): no tool call of that LLM response ran. It is emitted last,
     * instead of a {@link FinalResponseEvent}, right before the stream completes. Let your application approve or reject
     * the calls of {@link #toolApprovalRequest()}, then continue the conversation with the resume method of the AI
     * Service, which takes the {@link ToolApprovalResponse}. Corresponds to
     * {@link TokenStream#onToolApprovalRequested(Consumer)}.
     *
     * @since 1.25.0
     */
    @Experimental
    final class ToolApprovalRequestedEvent extends AbstractEvent {

        private final ToolApprovalRequest toolApprovalRequest;
        private final @Nullable ChatResponse suspendedResponse;

        /**
         * @param toolApprovalRequest the tool calls that wait for approval; must not be {@code null}.
         * @param invocationContext   the context of the invocation that suspended.
         */
        public ToolApprovalRequestedEvent(ToolApprovalRequest toolApprovalRequest, InvocationContext invocationContext) {
            this(toolApprovalRequest, invocationContext, null);
        }

        ToolApprovalRequestedEvent(
                ToolApprovalRequest toolApprovalRequest,
                InvocationContext invocationContext,
                @Nullable ChatResponse suspendedResponse) {
            super(invocationContext);
            this.toolApprovalRequest = ensureNotNull(toolApprovalRequest, "toolApprovalRequest");
            this.suspendedResponse = suspendedResponse;
        }

        Optional<ChatResponse> suspendedResponse() {
            return Optional.ofNullable(suspendedResponse);
        }

        /**
         * Returns the tool calls that wait for approval.
         *
         * @return the tool calls that wait for approval, never {@code null}.
         */
        public ToolApprovalRequest toolApprovalRequest() {
            return toolApprovalRequest;
        }
    }
}
