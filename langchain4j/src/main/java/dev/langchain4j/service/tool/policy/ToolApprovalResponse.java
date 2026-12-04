package dev.langchain4j.service.tool.policy;

import dev.langchain4j.Experimental;
import java.util.List;
import java.util.function.Function;

/**
 * Your application's decisions about a {@link ToolApprovalRequest}: one {@link ToolApprovalDecision} per call that
 * must be approved. Pass it to the AI Service to resume the suspended invocation.
 * <p>
 * Create it from the request with {@link ToolApprovalRequest#decide(Function)},
 * {@link ToolApprovalRequest#approveAll()} or {@link ToolApprovalRequest#rejectAll(String)}.
 *
 * @since 1.25.0
 */
@Experimental
public final class ToolApprovalResponse {

    private final ToolApprovalRequest toolApprovalRequest;
    private final List<ToolApprovalDecision> decisions;

    ToolApprovalResponse(ToolApprovalRequest toolApprovalRequest, List<ToolApprovalDecision> decisions) {
        this.toolApprovalRequest = toolApprovalRequest;
        this.decisions = List.copyOf(decisions);
    }

    /**
     * Returns the request these decisions belong to.
     */
    public ToolApprovalRequest toolApprovalRequest() {
        return toolApprovalRequest;
    }

    /**
     * Returns the decisions, one per call of {@link ToolApprovalRequest#toolCallsRequiringApproval()}, in the same order.
     *
     * @return the decisions; the list cannot be modified.
     */
    public List<ToolApprovalDecision> decisions() {
        return decisions;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ToolApprovalResponse that)) return false;
        return toolApprovalRequest.equals(that.toolApprovalRequest) && decisions.equals(that.decisions);
    }

    @Override
    public int hashCode() {
        return 31 * toolApprovalRequest.hashCode() + decisions.hashCode();
    }

    @Override
    public String toString() {
        return "ToolApprovalResponse{toolApprovalRequest=" + toolApprovalRequest + ", decisions=" + decisions + "}";
    }
}
