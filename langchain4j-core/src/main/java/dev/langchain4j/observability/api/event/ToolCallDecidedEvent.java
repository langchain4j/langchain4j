package dev.langchain4j.observability.api.event;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.observability.event.DefaultToolCallDecidedEvent;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Invoked when it is settled whether a tool call the LLM made runs: a tool call policy allowed or denied it, or the
 * automatic tool call approver or your application approved or rejected a call that had to be approved.
 * <p>
 * Only final decisions are reported here. Each step that decides about a call (the policy, the automatic tool call
 * approver, your application) fires one event: this event when it settles the call, a {@link ToolCallEscalatedEvent}
 * when it passes the call on to the next (a policy that requires approval, an approver that escalates the call). So the
 * two events give an audit log the whole route of a call: none, one or two escalations, then the final decision.
 * <p>
 * A call that must be approved gets its event only once it is approved or rejected, when your application resumes
 * the suspended invocation. The suspension itself ends the invocation with an {@link AiServiceCompletedEvent}, whose result is
 * the suspended result (a {@code Result} whose {@code toolApprovalRequest()} is set, or, for streaming, the LLM response
 * with the calls); the resume is a new invocation, with its own {@link AiServiceStartedEvent}. A denied or rejected
 * call does not run, so no {@link ToolExecutedEvent} follows for it.
 * <p>
 * The calls of a round that suspends which the policy allowed or denied, or the approver approved or rejected, get
 * their event in the suspended invocation, when they are decided; an allowed or approved call then runs in the resume
 * (its {@link ToolExecutedEvent} comes there), or never, if the invocation is not resumed. If its tool changed in the
 * meantime (it comes from another source, or is gone, or, for an allowed call, it requires approval now), it does not
 * run: a second event, with {@link Outcome#DENIED} by {@link DecidedBy#POLICY}, reports that in the resume. An event
 * means that the call was decided, not that it ran: {@link ToolExecutedEvent} reports the calls that ran.
 * <p>
 * For audits, it says who decided ({@link #decidedBy()}) and carries the {@link #attributes()} of the decision that
 * settled the call: what your application, the approver or the policy put on it, for example who approved the call
 * and when.
 * <p>
 * Like {@link ToolExecutedEvent}, it can be invoked multiple times within a single AI Service invocation.
 *
 * @since 1.25.0
 */
@Experimental
public interface ToolCallDecidedEvent extends AiServiceEvent {

    /**
     * Gets the {@link ToolExecutionRequest} of the tool call that was decided, with its arguments as the tool input
     * guardrails left them.
     */
    ToolExecutionRequest toolExecutionRequest();

    /**
     * Returns what was decided.
     */
    Outcome outcome();

    /**
     * Returns the text the LLM gets as the tool result of the call, instead of running it.
     *
     * @return the tool result text of a {@link Outcome#DENIED} or {@link Outcome#REJECTED} call; {@code null} for an
     * {@link Outcome#ALLOWED} or {@link Outcome#APPROVED} call.
     */
    @Nullable
    String toolResultText();

    /**
     * Returns why the call had to be approved. It went to whoever approved the call and was never sent to the LLM.
     * It is the reason given by the tool call policy ({@code ToolCallPolicyDecision.requireApproval(reason)} or
     * {@code ToolCallPolicyDecision.requireApplicationApproval(reason)}), or,
     * when the tool call approver escalated the call with a reason ({@code ToolCallApproverDecision.escalate(reason)}),
     * the reason of the approver, which replaces the one of the policy.
     *
     * @return for an {@link Outcome#APPROVED} or {@link Outcome#REJECTED} call decided by
     * {@link DecidedBy#APPLICATION}, the reason that was shown to your application; {@code null} when nobody gave one,
     * and for a call decided by the policy or the approver, whose reason is in the {@link ToolCallEscalatedEvent}.
     */
    @Nullable
    String approvalRequiredReason();

    /**
     * Returns who decided: the tool call policy, the automatic tool call approver, or your application when it resumed
     * the suspended invocation.
     */
    DecidedBy decidedBy();

    /**
     * Returns the attributes of the decision that settled the call: those of the tool call policy's decision
     * ({@code ToolCallPolicyDecision.withAttributes(...)}) for {@link DecidedBy#POLICY}, of the approver's decision
     * ({@code ToolCallApproverDecision.withAttributes(...)}) for {@link DecidedBy#APPROVER}, or of your application's
     * decision ({@code ToolApprovalDecision.withAttributes(...)}) for {@link DecidedBy#APPLICATION}. The attributes a
     * policy put on a decision that required approval are not kept while the invocation waits.
     *
     * @return the attributes; empty when the decision has none.
     */
    Map<String, Object> attributes();

    /**
     * Creates a new builder instance for constructing a {@link ToolCallDecidedEvent}.
     */
    static ToolCallDecidedEventBuilder builder() {
        return new ToolCallDecidedEventBuilder();
    }

    @Override
    default Class<ToolCallDecidedEvent> eventClass() {
        return ToolCallDecidedEvent.class;
    }

    @Override
    default ToolCallDecidedEventBuilder toBuilder() {
        return new ToolCallDecidedEventBuilder(this);
    }

    /**
     * What was decided about a tool call.
     *
     * @since 1.25.0
     */
    @Experimental
    enum Outcome {

        /**
         * The tool call policy allowed the call: it runs without approval.
         */
        ALLOWED,

        /**
         * The tool call policy denied the call: it does not run, and the LLM gets the policy's tool result text as the
         * tool result. Also reported in a resume for a call that the policy allowed or the approver approved in the
         * suspended invocation, when its tool changed since: it does not run, and the LLM gets a text saying so.
         */
        DENIED,

        /**
         * The call was approved: it runs. Either your application approved it when the invocation resumed, or the
         * automatic tool call approver approved it on behalf of a person, without asking your application (for example
         * a model-based approver).
         */
        APPROVED,

        /**
         * The call was rejected: it does not run, and the LLM gets the rejection's tool result text as the tool
         * result. Either your application rejected it when the invocation resumed, or the automatic tool call approver
         * rejected it on behalf of a person.
         */
        REJECTED
    }

    /**
     * Who decided about a tool call.
     *
     * @since 1.25.0
     */
    @Experimental
    enum DecidedBy {

        /**
         * The tool call policy of the AI Service, during the invocation: it allowed or denied the call. Also a call
         * that was allowed or approved but does not run in the resume, because its tool changed since.
         */
        POLICY,

        /**
         * The tool call approver of the AI Service, during the invocation: it approved or rejected the call on behalf
         * of a person.
         */
        APPROVER,

        /**
         * Your application, when it resumed the suspended invocation: it approved or rejected the call.
         */
        APPLICATION
    }

    /**
     * Builds a {@link ToolCallDecidedEvent}.
     *
     * @since 1.25.0
     */
    @Experimental
    class ToolCallDecidedEventBuilder extends Builder<ToolCallDecidedEvent> {

        private ToolExecutionRequest toolExecutionRequest;
        private Outcome outcome;
        private @Nullable String toolResultText;
        private @Nullable String approvalRequiredReason;
        private DecidedBy decidedBy;
        private @Nullable Map<String, Object> attributes;

        protected ToolCallDecidedEventBuilder() {}

        /**
         * Creates a builder initialized from an existing {@link ToolCallDecidedEvent}.
         */
        protected ToolCallDecidedEventBuilder(ToolCallDecidedEvent src) {
            super(src);
            toolExecutionRequest(src.toolExecutionRequest());
            outcome(src.outcome());
            toolResultText(src.toolResultText());
            approvalRequiredReason(src.approvalRequiredReason());
            decidedBy(src.decidedBy());
            attributes(src.attributes());
        }

        /**
         * Sets the tool call that was decided. Required.
         */
        public ToolCallDecidedEventBuilder toolExecutionRequest(ToolExecutionRequest toolExecutionRequest) {
            this.toolExecutionRequest = toolExecutionRequest;
            return this;
        }

        /**
         * Sets what was decided. Required.
         */
        public ToolCallDecidedEventBuilder outcome(Outcome outcome) {
            this.outcome = outcome;
            return this;
        }

        /**
         * Sets the text the LLM gets as the tool result of the call, instead of running it, or {@code null} for a
         * call that runs.
         */
        public ToolCallDecidedEventBuilder toolResultText(@Nullable String toolResultText) {
            this.toolResultText = toolResultText;
            return this;
        }

        /**
         * Sets why the call had to be approved, or {@code null} when the policy gave none or the call did not need
         * approval.
         */
        public ToolCallDecidedEventBuilder approvalRequiredReason(@Nullable String approvalRequiredReason) {
            this.approvalRequiredReason = approvalRequiredReason;
            return this;
        }

        /**
         * Sets who decided. Required.
         */
        public ToolCallDecidedEventBuilder decidedBy(DecidedBy decidedBy) {
            this.decidedBy = decidedBy;
            return this;
        }

        /**
         * Sets the attributes of the decision that settled the call; {@code null} means none.
         */
        public ToolCallDecidedEventBuilder attributes(@Nullable Map<String, Object> attributes) {
            this.attributes = attributes;
            return this;
        }

        public ToolExecutionRequest toolExecutionRequest() {
            return toolExecutionRequest;
        }

        public Outcome outcome() {
            return outcome;
        }

        /**
         * @return the tool result text of a denied or rejected call; {@code null} otherwise.
         */
        public @Nullable String toolResultText() {
            return toolResultText;
        }

        /**
         * @return why the call had to be approved, for a call decided by your application; {@code null} otherwise.
         */
        public @Nullable String approvalRequiredReason() {
            return approvalRequiredReason;
        }

        public DecidedBy decidedBy() {
            return decidedBy;
        }

        public @Nullable Map<String, Object> attributes() {
            return attributes;
        }

        @Override
        public ToolCallDecidedEventBuilder invocationContext(InvocationContext invocationContext) {
            return (ToolCallDecidedEventBuilder) super.invocationContext(invocationContext);
        }

        /**
         * Builds a {@link ToolCallDecidedEvent}.
         *
         * @throws IllegalArgumentException if {@code invocationContext}, {@code toolExecutionRequest},
         *                                  {@code outcome} or {@code decidedBy} is not set.
         */
        public ToolCallDecidedEvent build() {
            return new DefaultToolCallDecidedEvent(this);
        }
    }
}
