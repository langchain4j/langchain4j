package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/**
 * The approver behind {@link ToolCallApprover#forEachToolCall(BiFunction)}.
 */
final class PerCallApprover implements ToolCallApprover {

    private final BiFunction<
                    ? super PendingToolCall, ? super ToolCallApproverRequest, ? extends ToolCallApproverDecision>
            decision;

    PerCallApprover(
            BiFunction<? super PendingToolCall, ? super ToolCallApproverRequest, ? extends ToolCallApproverDecision>
                    decision) {
        this.decision = ensureNotNull(decision, "decision");
    }

    @Override
    public ToolCallApproverResult decide(ToolCallApproverRequest request) {
        ensureNotNull(request, "request");
        List<ToolCallApproverDecision> decisions = new ArrayList<>();
        for (PendingToolCall call : request.toolCallsRequiringApproval()) {
            ToolCallApproverDecision decided = decision.apply(call, request);
            if (decided == null) {
                throw new IllegalStateException("The function of ToolCallApprover.forEachToolCall(...) returned null for "
                        + call.toolName() + ": return ToolCallApproverDecision.escalate() or another decision instead");
            }
            decisions.add(decided);
        }
        return ToolCallApproverResult.from(decisions);
    }

    @Override
    public CompletableFuture<ToolCallApproverResult> decideAsync(ToolCallApproverRequest request) {
        return failOnThrow(() -> CompletableFuture.completedFuture(decide(request)));
    }

    @Override
    public String toString() {
        return "ToolCallApprover.forEachToolCall(" + decision + ")";
    }
}
