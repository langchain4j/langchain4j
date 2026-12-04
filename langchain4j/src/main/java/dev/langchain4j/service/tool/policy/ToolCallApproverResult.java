package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import java.util.Arrays;
import java.util.List;

/**
 * What a {@link ToolCallApprover} returns for the calls of one LLM response that must be approved: one
 * {@link ToolCallApproverDecision} per call, in the same order as {@link ToolCallApproverRequest#toolCallsRequiringApproval()}.
 *
 * @since 1.25.0
 */
@Experimental
public final class ToolCallApproverResult {

    private final List<ToolCallApproverDecision> decisions;

    private ToolCallApproverResult(List<ToolCallApproverDecision> decisions) {
        this.decisions = decisions;
    }

    /**
     * Creates a result from the decisions.
     *
     * @param decisions one decision per call, in the same order as
     *                  {@link ToolCallApproverRequest#toolCallsRequiringApproval()}; must not be empty or contain
     *                  {@code null}.
     */
    public static ToolCallApproverResult from(List<ToolCallApproverDecision> decisions) {
        ensureNotEmpty(decisions, "decisions");
        for (int i = 0; i < decisions.size(); i++) {
            ensureNotNull(decisions.get(i), "decisions[%s] cannot be null", i);
        }
        return new ToolCallApproverResult(List.copyOf(decisions));
    }

    /**
     * Creates a result from the decisions.
     *
     * @param decisions one decision per call, in the same order as
     *                  {@link ToolCallApproverRequest#toolCallsRequiringApproval()}; must not be empty or contain
     *                  {@code null}.
     */
    public static ToolCallApproverResult from(ToolCallApproverDecision... decisions) {
        return from(decisions == null ? null : Arrays.asList(decisions));
    }

    /**
     * @return one decision per call, in the same order as {@link ToolCallApproverRequest#toolCallsRequiringApproval()}. The
     * list cannot be modified.
     */
    public List<ToolCallApproverDecision> decisions() {
        return decisions;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ToolCallApproverResult that)) return false;
        return decisions.equals(that.decisions);
    }

    @Override
    public int hashCode() {
        return decisions.hashCode();
    }

    @Override
    public String toString() {
        return "ToolCallApproverResult{decisions=" + decisions + "}";
    }
}
