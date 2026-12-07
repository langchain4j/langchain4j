package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.ToolArgumentsParser.argumentsAsReadOnlyMap;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.exception.ToolArgumentsException;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One tool call of an LLM response that suspended an AI Service invocation, with what will happen to it when the
 * invocation resumes. It is part of a {@link ToolApprovalRequest}.
 * <p>
 * A suspended LLM response can contain calls that wait for approval next to calls that were already decided. None of
 * them has run yet: they all run (or not) when the invocation resumes. Each call has an {@link #outcome()}:
 * <ul>
 *     <li>{@link Outcome#ALLOWED}: the tool call policy allowed the call (or did not decide about it, as for a call
 *     of a tool search). It runs at resume.</li>
 *     <li>{@link Outcome#APPROVED}: the {@link ToolCallApprover} approved the call on behalf of a person. It runs
 *     at resume.</li>
 *     <li>{@link Outcome#DENIED}: the tool call policy denied the call. It does not run; the LLM gets
 *     {@link #toolResultText()} as the tool result of the call.</li>
 *     <li>{@link Outcome#REJECTED}: the {@link ToolCallApprover} rejected the call on behalf of a person. It does not
 *     run; the LLM gets {@link #toolResultText()} as the tool result of the call.</li>
 *     <li>{@link Outcome#BLOCKED_BY_GUARDRAIL}: a tool input guardrail blocked the call. It does not run; the LLM gets
 *     {@link #toolResultText()} as an error result.</li>
 *     <li>{@link Outcome#APPROVAL_REQUIRED}: the call waits for your application's decision, see
 *     {@link ToolApprovalRequest#toolCallsRequiringApproval()}. {@link #approvalRequiredReason()} may say why.</li>
 * </ul>
 * <p>
 * AI Services create it for you. Build one yourself with {@link #builder()}, for example to test the code that shows
 * pending calls to a user.
 *
 * @since 1.25.0
 */
@Experimental
public final class PendingToolCall {

    private final ToolExecutionRequest toolExecutionRequest;
    private final Outcome outcome;
    private final @Nullable String toolResultText;
    private final @Nullable String approvalRequiredReason;
    private final @Nullable String toolSource;

    private PendingToolCall(Builder builder) {
        this.toolExecutionRequest = ensureNotNull(builder.toolExecutionRequest, "toolExecutionRequest");
        this.outcome = ensureNotNull(builder.outcome, "outcome");
        this.toolResultText = validateResultText(builder.toolResultText, outcome);
        this.approvalRequiredReason = validateApprovalRequiredReason(builder.approvalRequiredReason, outcome);
        this.toolSource = builder.toolSource;
    }

    /**
     * Where the tool of the call came from when the invocation was suspended (see {@code ToolApprovalMarker.toolSourceId}),
     * so that a resume runs the call with the tool that was approved; {@code null} when not known.
     */
    @Nullable
    String toolSource() {
        return toolSource;
    }

    private static @Nullable String validateResultText(@Nullable String toolResultText, Outcome outcome) {
        return switch (outcome) {
            case DENIED, REJECTED ->
                ensureNotBlank(toolResultText, "toolResultText cannot be null or blank when outcome is %s", outcome);
            case BLOCKED_BY_GUARDRAIL ->
                ensureNotNull(toolResultText, "toolResultText cannot be null when outcome is %s", outcome);
            case ALLOWED, APPROVED, APPROVAL_REQUIRED -> {
                if (toolResultText != null) {
                    throw new IllegalArgumentException("toolResultText must be null when outcome is " + outcome);
                }
                yield null;
            }
        };
    }

    private static @Nullable String validateApprovalRequiredReason(@Nullable String approvalRequiredReason, Outcome outcome) {
        if (approvalRequiredReason == null) {
            return null;
        }
        if (outcome != Outcome.APPROVAL_REQUIRED) {
            throw new IllegalArgumentException("approvalRequiredReason must be null when outcome is " + outcome);
        }
        return ensureNotBlank(approvalRequiredReason, "approvalRequiredReason");
    }

    /**
     * Returns the tool call as it will run if it runs: the arguments are the ones the tool input guardrails left (a
     * guardrail may have rewritten them).
     */
    public ToolExecutionRequest toolExecutionRequest() {
        return toolExecutionRequest;
    }

    /**
     * Returns the name of the tool the LLM wants to call.
     */
    public String toolName() {
        return toolExecutionRequest.name();
    }

    /**
     * Returns the arguments of the call as a JSON string, the ones the call will run with: the tool input guardrails may
     * have rewritten the ones the LLM wrote. They come from the LLM and are <b>untrusted</b>.
     *
     * @return the arguments, or {@code null} when the call has none (see {@link #toolArgumentsAsMap()}, which gives an empty
     * map for them).
     */
    public @Nullable String toolArguments() {
        return toolExecutionRequest.arguments();
    }

    /**
     * Parses {@link #toolArguments()} into a read-only map, for example to show them to the person who approves the call.
     * <p>
     * It parses the same way as the AI Service does for a local {@code @Tool} method: no arguments, blank arguments and
     * the JSON literal {@code null} give an empty map; surrounding quotes, escaped quotes and trailing commas are fixed
     * when the strict parse fails. Nested objects are maps, nested arrays are lists, and JSON {@code null} values are kept
     * as {@code null} map values. Number types depend on the JSON codec. The map is parsed on every call.
     *
     * @return the parsed arguments, never {@code null}.
     * @throws ToolArgumentsException if the arguments are not a valid JSON object (malformed JSON or a non-object
     *                                root). The LLM can write such arguments; {@link #toolArguments()} gives them as they
     *                                are.
     */
    public Map<String, Object> toolArgumentsAsMap() {
        return argumentsAsReadOnlyMap(toolArguments());
    }

    /**
     * Returns what will happen to the call when the invocation resumes.
     */
    public Outcome outcome() {
        return outcome;
    }

    /**
     * Returns the text the LLM gets as the tool result of the call, instead of running it.
     *
     * @return for a {@link Outcome#DENIED} call, the tool call policy's text; for a {@link Outcome#REJECTED} call,
     * the approver's text; for a {@link Outcome#BLOCKED_BY_GUARDRAIL} call, the guardrail's failure message;
     * {@code null} for the other outcomes.
     */
    public @Nullable String toolResultText() {
        return toolResultText;
    }

    /**
     * Returns why the call must be approved. It is meant for whoever approves the call and is never sent to the LLM.
     * It is the reason of the tool call policy, or, when the tool call approver escalated the call with a reason, the
     * reason of the approver, which replaces the one of the policy.
     *
     * @return for an {@link Outcome#APPROVAL_REQUIRED} call, its reason; {@code null} if neither the policy nor the
     * approver gave one, and for the other outcomes.
     */
    public @Nullable String approvalRequiredReason() {
        return approvalRequiredReason;
    }

    /**
     * Creates a builder for a {@link PendingToolCall}.
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof PendingToolCall that)) return false;
        return toolExecutionRequest.equals(that.toolExecutionRequest)
                && outcome == that.outcome
                && Objects.equals(toolResultText, that.toolResultText)
                && Objects.equals(approvalRequiredReason, that.approvalRequiredReason)
                && Objects.equals(toolSource, that.toolSource);
    }

    @Override
    public int hashCode() {
        return Objects.hash(toolExecutionRequest, outcome, toolResultText, approvalRequiredReason, toolSource);
    }

    @Override
    public String toString() {
        return "PendingToolCall{toolExecutionRequest=" + toolExecutionRequest
                + ", outcome=" + outcome
                + ", toolResultText=" + (toolResultText == null ? null : "\"" + toolResultText + "\"")
                + ", approvalRequiredReason=" + (approvalRequiredReason == null ? null : "\"" + approvalRequiredReason + "\"")
                + "}";
    }

    /**
     * What will happen to a {@link PendingToolCall} when the suspended invocation resumes.
     *
     * @since 1.25.0
     */
    @Experimental
    public enum Outcome {

        /**
         * The tool call policy allowed the call, or did not decide about it (as for a call of a tool search): it runs
         * when the invocation resumes.
         */
        ALLOWED,

        /**
         * The {@link ToolCallApprover} approved the call on behalf of a person
         * ({@link ToolCallApproverDecision#approve()}): it runs when the invocation resumes.
         */
        APPROVED,

        /**
         * The tool call policy denied the call: it does not run, and the LLM gets the policy's
         * {@link PendingToolCall#toolResultText() tool result text} as the tool result.
         */
        DENIED,

        /**
         * The {@link ToolCallApprover} rejected the call on behalf of a person
         * ({@link ToolCallApproverDecision#reject(String)}): it does not run, and the LLM gets the approver's
         * {@link PendingToolCall#toolResultText() tool result text} as the tool result.
         */
        REJECTED,

        /**
         * A tool input guardrail blocked the call: it does not run, and the LLM gets the guardrail's failure message
         * ({@link PendingToolCall#toolResultText()}) as an error result.
         */
        BLOCKED_BY_GUARDRAIL,

        /**
         * The call must be approved: your application approves or rejects it when it resumes the invocation. A
         * {@link ToolCallApprover} may have decided about it first, unless the policy left the call to your application
         * alone ({@link ToolCallPolicyDecision#requireApplicationApproval()}).
         */
        APPROVAL_REQUIRED
    }

    /**
     * Builds a {@link PendingToolCall}.
     *
     * @since 1.25.0
     */
    @Experimental
    public static final class Builder {

        private ToolExecutionRequest toolExecutionRequest;
        private Outcome outcome;
        private String toolResultText;
        private String approvalRequiredReason;
        private String toolSource;

        private Builder() {}

        Builder toolSource(@Nullable String toolSource) {
            this.toolSource = toolSource;
            return this;
        }

        /**
         * Sets the tool call. Required.
         */
        public Builder toolExecutionRequest(ToolExecutionRequest toolExecutionRequest) {
            this.toolExecutionRequest = toolExecutionRequest;
            return this;
        }

        /**
         * Sets what will happen to the call. Required.
         */
        public Builder outcome(Outcome outcome) {
            this.outcome = outcome;
            return this;
        }

        /**
         * Sets the text the LLM gets as the tool result of the call, instead of running it. Required (not blank) for {@link Outcome#DENIED} and
         * {@link Outcome#REJECTED}, required (not {@code null}) for {@link Outcome#BLOCKED_BY_GUARDRAIL}, and must not
         * be set for the other outcomes.
         */
        public Builder toolResultText(@Nullable String toolResultText) {
            this.toolResultText = toolResultText;
            return this;
        }

        /**
         * Sets why the call must be approved. Optional for {@link Outcome#APPROVAL_REQUIRED} (not blank when set), and
         * must not be set for the other outcomes.
         */
        public Builder approvalRequiredReason(@Nullable String approvalRequiredReason) {
            this.approvalRequiredReason = approvalRequiredReason;
            return this;
        }

        /**
         * Builds the pending tool call.
         *
         * @throws IllegalArgumentException if {@code toolExecutionRequest} or {@code outcome} is not set, or if
         *                                  {@code toolResultText} or {@code approvalRequiredReason} does not fit the outcome.
         */
        public PendingToolCall build() {
            return new PendingToolCall(this);
        }
    }
}
