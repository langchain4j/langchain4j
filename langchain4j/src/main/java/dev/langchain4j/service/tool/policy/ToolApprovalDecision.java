package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;

import dev.langchain4j.Experimental;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Your application's decision about one tool call that had to be approved: the call is approved (it runs) or rejected
 * (it does not run, and the LLM gets a text as its result).
 * <p>
 * Create it with {@link #approve()} or {@link #reject(String)}. For audits, add what your application knows with
 * {@link #withAttributes(Map)}, for example who approved and when:
 * <pre>{@code
 * ToolApprovalDecision.approve().withAttributes(Map.of("approvedBy", userId, "approvedAt", clickTime));
 * }</pre>
 * The {@code ToolCallDecidedEvent} of the call carries them.
 *
 * @since 1.25.0
 */
@Experimental
public final class ToolApprovalDecision {

    private static final ToolApprovalDecision APPROVE = new ToolApprovalDecision(true, null, Map.of());

    private final boolean approved;
    private final @Nullable String toolResultText;
    private final Map<String, Object> attributes;

    private ToolApprovalDecision(
            boolean approved, @Nullable String toolResultText, @Nullable Map<String, Object> attributes) {
        this.approved = approved;
        this.toolResultText = toolResultText;
        this.attributes = copy(attributes);
    }

    /**
     * The call is approved: it runs.
     */
    public static ToolApprovalDecision approve() {
        return APPROVE;
    }

    /**
     * The call is rejected: it does not run. The LLM gets {@code toolResultText} as the tool
     * result of the call, instead of running it (a normal result, not an error), so it can react, for example by
     * asking the user what to do instead.
     *
     * @param toolResultText the text the LLM gets as the tool result of the call, instead of running it; must not be
     *                       blank. Do not put anything in it that the LLM must not see.
     */
    public static ToolApprovalDecision reject(String toolResultText) {
        return new ToolApprovalDecision(false, ensureNotBlank(toolResultText, "toolResultText"), Map.of());
    }

    /**
     * @return {@code true} if the call is approved, {@code false} if it is rejected.
     */
    public boolean isApproved() {
        return approved;
    }

    /**
     * @return for a decision made with {@link #reject(String)}, the text the LLM gets as the tool result of the call,
     * instead of running it; {@code null} for an approved call.
     */
    public @Nullable String toolResultText() {
        return toolResultText;
    }

    /**
     * @return the attributes of this decision (see {@link #withAttributes(Map)}); empty when it has none.
     */
    public Map<String, Object> attributes() {
        return attributes;
    }

    /**
     * Returns the same decision with the given attributes instead of the current ones, for audits: for example who
     * approved the call, when, or the ticket it belongs to. The {@code ToolCallDecidedEvent} of the call carries them.
     *
     * @param attributes the attributes; {@code null} means none. They are never sent to the LLM.
     * @return a new decision.
     */
    public ToolApprovalDecision withAttributes(@Nullable Map<String, Object> attributes) {
        return new ToolApprovalDecision(approved, toolResultText, attributes);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ToolApprovalDecision that)) return false;
        return approved == that.approved
                && Objects.equals(toolResultText, that.toolResultText)
                && attributes.equals(that.attributes);
    }

    @Override
    public int hashCode() {
        return Objects.hash(approved, toolResultText, attributes);
    }

    @Override
    public String toString() {
        String decision =
                approved ? "ToolApprovalDecision.approve()" : "ToolApprovalDecision.reject(\"" + toolResultText + "\")";
        return attributes.isEmpty() ? decision : decision + ".withAttributes(" + attributes + ")";
    }
}
