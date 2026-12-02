package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import java.util.Arrays;
import java.util.List;

/**
 * What a {@link ToolCallPolicy} returns for one round of tool calls: one {@link ToolCallPolicyDecision} per call, in
 * the same order as {@link ToolCallPolicyRequest#toolExecutionRequests()}.
 *
 * @since 1.25.0
 */
@Experimental
public final class ToolCallPolicyResult {

    private final List<ToolCallPolicyDecision> decisions;

    private ToolCallPolicyResult(List<ToolCallPolicyDecision> decisions) {
        this.decisions = decisions;
    }

    /**
     * Creates a result from the decisions for the calls of a round.
     *
     * @param decisions one decision per call, in the same order as
     *                  {@link ToolCallPolicyRequest#toolExecutionRequests()}; must not be empty or contain
     *                  {@code null}.
     */
    public static ToolCallPolicyResult from(List<ToolCallPolicyDecision> decisions) {
        ensureNotEmpty(decisions, "decisions");
        for (int i = 0; i < decisions.size(); i++) {
            ensureNotNull(decisions.get(i), "decisions[%s] cannot be null", i);
        }
        return new ToolCallPolicyResult(List.copyOf(decisions));
    }

    /**
     * Creates a result from the decisions for the calls of a round.
     *
     * @param decisions one decision per call, in the same order as
     *                  {@link ToolCallPolicyRequest#toolExecutionRequests()}; must not be empty or contain
     *                  {@code null}.
     */
    public static ToolCallPolicyResult from(ToolCallPolicyDecision... decisions) {
        return from(decisions == null ? null : Arrays.asList(decisions));
    }

    /**
     * @return one decision per call, in the same order as {@link ToolCallPolicyRequest#toolExecutionRequests()}. The
     * list cannot be modified.
     */
    public List<ToolCallPolicyDecision> decisions() {
        return decisions;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ToolCallPolicyResult that)) return false;
        return decisions.equals(that.decisions);
    }

    @Override
    public int hashCode() {
        return decisions.hashCode();
    }

    @Override
    public String toString() {
        return "ToolCallPolicyResult{decisions=" + decisions + "}";
    }
}
