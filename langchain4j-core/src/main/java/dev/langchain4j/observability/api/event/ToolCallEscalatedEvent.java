package dev.langchain4j.observability.api.event;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.observability.event.DefaultToolCallEscalatedEvent;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Invoked when a tool call the LLM made is escalated: it is not settled yet, and the next to decide about it is the
 * automatic tool call approver of the AI Service, or, when there is none or it escalates the call too, your
 * application.
 * <p>
 * A call is escalated in two cases: the tool call policy requires approval for it (also the built-in requirement of a
 * tool marked with {@code @Tool(requiresApproval = true)}), or the automatic tool call approver escalates it, to have
 * a person decide. The final decision about the call is reported later by a {@link ToolCallDecidedEvent}.
 * <p>
 * Each step that decides about a call (the policy, the automatic tool call approver, your application) fires one
 * event: this event when it passes the call on to the next, a {@link ToolCallDecidedEvent} when it settles the call. So
 * the two events give an audit log the whole route of a call: none, one or two escalations, then the final decision.
 * For example: the policy required approval, the approver escalated the call, and your application approved it.
 * <p>
 * Like {@link ToolCallDecidedEvent}, it can be invoked multiple times within a single AI Service invocation, and it is
 * invoked in the invocation that suspends, when the call is escalated. An event means that the call was escalated, not
 * that it ran: {@link ToolExecutedEvent} reports the calls that ran.
 *
 * @since 1.25.0
 */
@Experimental
public interface ToolCallEscalatedEvent extends AiServiceEvent {

    /**
     * Gets the {@link ToolExecutionRequest} of the tool call that was escalated, with its arguments as the tool input
     * guardrails left them.
     */
    ToolExecutionRequest toolExecutionRequest();

    /**
     * Returns who escalated the call: the tool call policy, or the tool call approver.
     */
    EscalatedBy escalatedBy();

    /**
     * Returns why the call must be approved, as given by whoever escalated it. It goes to whoever approves the call
     * and is never sent to the LLM.
     *
     * @return for {@link EscalatedBy#POLICY}, the reason given by the tool call policy
     * ({@code ToolCallPolicyDecision.requireApproval(reason)} or
     * {@code ToolCallPolicyDecision.requireApplicationApproval(reason)}); for {@link EscalatedBy#APPROVER}, the reason given by
     * the tool call approver ({@code ToolCallApproverDecision.escalate(reason)}); {@code null} when whoever escalated
     * the call gave none.
     */
    @Nullable
    String approvalRequiredReason();

    /**
     * Returns the attributes of the decision that escalated the call: those of the tool call policy's decision
     * ({@code ToolCallPolicyDecision.withAttributes(...)}) for {@link EscalatedBy#POLICY}, or of the approver's
     * decision ({@code ToolCallApproverDecision.withAttributes(...)}) for {@link EscalatedBy#APPROVER}.
     *
     * @return the attributes; empty when the decision has none.
     */
    Map<String, Object> attributes();

    /**
     * Creates a new builder instance for constructing a {@link ToolCallEscalatedEvent}.
     */
    static ToolCallEscalatedEventBuilder builder() {
        return new ToolCallEscalatedEventBuilder();
    }

    @Override
    default Class<ToolCallEscalatedEvent> eventClass() {
        return ToolCallEscalatedEvent.class;
    }

    @Override
    default ToolCallEscalatedEventBuilder toBuilder() {
        return new ToolCallEscalatedEventBuilder(this);
    }

    /**
     * Who escalated a tool call.
     *
     * @since 1.25.0
     */
    @Experimental
    enum EscalatedBy {

        /**
         * The tool call policy of the AI Service required approval for the call. A call of a tool marked with
         * {@code @Tool(requiresApproval = true)} is also reported as {@code POLICY}, even when the AI Service has no tool
         * call policy configured: the AI Service adds the requirement of such a tool to its policy.
         */
        POLICY,

        /**
         * The automatic tool call approver of the AI Service escalated the call, to have a person decide.
         */
        APPROVER
    }

    /**
     * Builds a {@link ToolCallEscalatedEvent}.
     *
     * @since 1.25.0
     */
    @Experimental
    class ToolCallEscalatedEventBuilder extends Builder<ToolCallEscalatedEvent> {

        private ToolExecutionRequest toolExecutionRequest;
        private EscalatedBy escalatedBy;
        private @Nullable String approvalRequiredReason;
        private @Nullable Map<String, Object> attributes;

        protected ToolCallEscalatedEventBuilder() {}

        /**
         * Creates a builder initialized from an existing {@link ToolCallEscalatedEvent}.
         */
        protected ToolCallEscalatedEventBuilder(ToolCallEscalatedEvent src) {
            super(src);
            toolExecutionRequest(src.toolExecutionRequest());
            escalatedBy(src.escalatedBy());
            approvalRequiredReason(src.approvalRequiredReason());
            attributes(src.attributes());
        }

        /**
         * Sets the tool call that was escalated. Required.
         */
        public ToolCallEscalatedEventBuilder toolExecutionRequest(ToolExecutionRequest toolExecutionRequest) {
            this.toolExecutionRequest = toolExecutionRequest;
            return this;
        }

        /**
         * Sets who escalated the call. Required.
         */
        public ToolCallEscalatedEventBuilder escalatedBy(EscalatedBy escalatedBy) {
            this.escalatedBy = escalatedBy;
            return this;
        }

        /**
         * Sets why the call must be approved, or {@code null} when whoever escalated the call gave no reason.
         */
        public ToolCallEscalatedEventBuilder approvalRequiredReason(@Nullable String approvalRequiredReason) {
            this.approvalRequiredReason = approvalRequiredReason;
            return this;
        }

        /**
         * Sets the attributes of the decision that escalated the call; {@code null} means none.
         */
        public ToolCallEscalatedEventBuilder attributes(@Nullable Map<String, Object> attributes) {
            this.attributes = attributes;
            return this;
        }

        public ToolExecutionRequest toolExecutionRequest() {
            return toolExecutionRequest;
        }

        public EscalatedBy escalatedBy() {
            return escalatedBy;
        }

        /**
         * @return why the call must be approved; {@code null} when whoever escalated the call gave no reason.
         */
        public @Nullable String approvalRequiredReason() {
            return approvalRequiredReason;
        }

        public @Nullable Map<String, Object> attributes() {
            return attributes;
        }

        @Override
        public ToolCallEscalatedEventBuilder invocationContext(InvocationContext invocationContext) {
            return (ToolCallEscalatedEventBuilder) super.invocationContext(invocationContext);
        }

        /**
         * Builds a {@link ToolCallEscalatedEvent}.
         *
         * @throws IllegalArgumentException if {@code invocationContext}, {@code toolExecutionRequest} or
         *                                  {@code escalatedBy} is not set.
         */
        public ToolCallEscalatedEvent build() {
            return new DefaultToolCallEscalatedEvent(this);
        }
    }
}
