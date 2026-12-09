package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;

import dev.langchain4j.Experimental;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * What a {@link ToolCallApprover} decides about one tool call that must be approved: the call is approved (it runs),
 * rejected (it does not run, and the LLM gets a text as its result), or escalated (a person decides: the AI Service
 * suspends and hands the call to your application).
 * <p>
 * Create it with {@link #approve()}, {@link #reject(String)}, {@link #escalate()} or {@link #escalate(String)}.
 * Approve and reject mean the same as in your application's {@link ToolApprovalDecision}; the
 * {@code ToolCallDecidedEvent} tells them apart by who decided.
 * <p>
 * Calls with the same id, name and arguments in one LLM response cannot be told apart: the strictest decision about
 * any of them applies to all of them.
 *
 * @since 1.25.0
 */
@Experimental
public final class ToolCallApproverDecision {

    private static final ToolCallApproverDecision APPROVE =
            new ToolCallApproverDecision(Kind.APPROVE, null, null, null);
    private static final ToolCallApproverDecision ESCALATE =
            new ToolCallApproverDecision(Kind.ESCALATE, null, null, null);

    private enum Kind {
        APPROVE,
        REJECT,
        ESCALATE
    }

    private final Kind kind;
    private final @Nullable String toolResultText;
    private final @Nullable String approvalRequiredReason;
    private final Map<String, Object> attributes;

    private ToolCallApproverDecision(
            Kind kind,
            @Nullable String toolResultText,
            @Nullable String approvalRequiredReason,
            @Nullable Map<String, Object> attributes) {
        this.kind = kind;
        this.toolResultText = toolResultText;
        this.approvalRequiredReason = approvalRequiredReason;
        this.attributes = copy(attributes);
    }

    /**
     * The call is approved on behalf of a person: it runs without suspending.
     */
    public static ToolCallApproverDecision approve() {
        return APPROVE;
    }

    /**
     * The call is rejected on behalf of a person: it does not run. The LLM gets {@code toolResultText} as the tool
     * result of the call, instead of running it (a normal result, not an error).
     *
     * @param toolResultText the text the LLM gets as the tool result of the call, instead of running it; must not be
     *                       blank. Do not put anything in it that the LLM must not see.
     */
    public static ToolCallApproverDecision reject(String toolResultText) {
        return new ToolCallApproverDecision(Kind.REJECT, ensureNotBlank(toolResultText, "toolResultText"), null, null);
    }

    /**
     * A person decides: the AI Service suspends and hands the call to your application, with the approval reason the
     * tool call policy gave, if any.
     */
    public static ToolCallApproverDecision escalate() {
        return ESCALATE;
    }

    /**
     * A person decides, for the given reason: the AI Service suspends and hands the call to your application, with this
     * reason instead of the one the tool call policy gave.
     *
     * @param approvalRequiredReason why a person must decide; must not be blank. It goes to whoever approves the call and is
     *                       never sent to the LLM.
     */
    public static ToolCallApproverDecision escalate(String approvalRequiredReason) {
        return new ToolCallApproverDecision(
                Kind.ESCALATE, null, ensureNotBlank(approvalRequiredReason, "approvalRequiredReason"), null);
    }

    /**
     * @return {@code true} if the call is approved.
     */
    public boolean isApproved() {
        return kind == Kind.APPROVE;
    }

    /**
     * @return {@code true} if the call is rejected.
     */
    public boolean isRejected() {
        return kind == Kind.REJECT;
    }

    /**
     * @return {@code true} if a person decides about the call.
     */
    public boolean isEscalated() {
        return kind == Kind.ESCALATE;
    }

    /**
     * @return for a decision made with {@link #reject(String)}, the text the LLM gets as the tool result of the call,
     * instead of running it; {@code null} for an approved call, and for an escalated call.
     */
    public @Nullable String toolResultText() {
        return toolResultText;
    }

    /**
     * @return for a decision made with {@link #escalate(String)}, why a person must decide; {@code null} for an
     * approved or a rejected call, and for a decision made with {@link #escalate()}, which gives no reason.
     */
    public @Nullable String approvalRequiredReason() {
        return approvalRequiredReason;
    }

    /**
     * @return the attributes of this decision (see {@link #withAttributes(Map)}); empty when it has none.
     */
    public Map<String, Object> attributes() {
        return attributes;
    }

    /**
     * Returns the same decision with the given attributes instead of the current ones, for audits: for example a
     * model's probability. The {@code ToolCallDecidedEvent} of an approved or rejected call carries them, and the
     * {@code ToolCallEscalatedEvent} of an escalated call.
     *
     * @param attributes the attributes; {@code null} means none. They are never sent to the LLM.
     * @return a new decision.
     */
    public ToolCallApproverDecision withAttributes(@Nullable Map<String, Object> attributes) {
        return new ToolCallApproverDecision(kind, toolResultText, approvalRequiredReason, attributes);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ToolCallApproverDecision that)) return false;
        return kind == that.kind
                && Objects.equals(toolResultText, that.toolResultText)
                && Objects.equals(approvalRequiredReason, that.approvalRequiredReason)
                && attributes.equals(that.attributes);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, toolResultText, approvalRequiredReason, attributes);
    }

    @Override
    public String toString() {
        String decision = switch (kind) {
            case APPROVE -> "ToolCallApproverDecision.approve()";
            case REJECT -> "ToolCallApproverDecision.reject(\"" + toolResultText + "\")";
            case ESCALATE ->
                approvalRequiredReason == null
                        ? "ToolCallApproverDecision.escalate()"
                        : "ToolCallApproverDecision.escalate(\"" + approvalRequiredReason + "\")";
        };
        return attributes.isEmpty() ? decision : decision + ".withAttributes(" + attributes + ")";
    }
}
