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
    private final @Nullable String resultText;
    private final Map<String, Object> attributes;

    private ToolApprovalDecision(
            boolean approved, @Nullable String resultText, @Nullable Map<String, Object> attributes) {
        this.approved = approved;
        this.resultText = resultText;
        this.attributes = copy(attributes);
    }

    /**
     * The call is approved: it runs.
     */
    public static ToolApprovalDecision approve() {
        return APPROVE;
    }

    /**
     * The call is rejected: it does not run. The LLM gets {@code resultText} as the tool's result (a normal result,
     * not an error), so it can react, for example by asking the user what to do instead.
     *
     * @param resultText the text the LLM gets as the result of this call, instead of the tool's result; must not be
     *                   blank. Do not put anything in it that the LLM must not see.
     */
    public static ToolApprovalDecision reject(String resultText) {
        return new ToolApprovalDecision(false, ensureNotBlank(resultText, "resultText"), Map.of());
    }

    /**
     * @return {@code true} if the call is approved, {@code false} if it is rejected.
     */
    public boolean isApproved() {
        return approved;
    }

    /**
     * @return for a rejected call, the text the LLM gets as the result of the call; {@code null} if the call is
     * approved.
     */
    public @Nullable String resultText() {
        return resultText;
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
        return new ToolApprovalDecision(approved, resultText, attributes);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ToolApprovalDecision that)) return false;
        return approved == that.approved
                && Objects.equals(resultText, that.resultText)
                && attributes.equals(that.attributes);
    }

    @Override
    public int hashCode() {
        return Objects.hash(approved, resultText, attributes);
    }

    @Override
    public String toString() {
        String decision =
                approved ? "ToolApprovalDecision.approve()" : "ToolApprovalDecision.reject(\"" + resultText + "\")";
        return attributes.isEmpty() ? decision : decision + ".withAttributes(" + attributes + ")";
    }
}
