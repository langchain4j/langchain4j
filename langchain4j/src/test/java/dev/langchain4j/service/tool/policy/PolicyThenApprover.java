package dev.langchain4j.service.tool.policy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * A policy followed by an approver, as an AI Service runs them in a round: the approver decides about the calls the
 * policy requires approval for. Each decision is what the AI Service records for the call: a
 * {@link ToolCallApproverDecision} when the approver approved or rejected it, otherwise a
 * {@link ToolCallPolicyDecision} (an escalation with a reason is the policy's decision with the approver's reason).
 */
public final class PolicyThenApprover {

    public record Decisions(List<Object> decisions) {}

    private final ToolCallPolicy policy;
    private final ToolCallApprover approver;

    public PolicyThenApprover(ToolCallPolicy policy, ToolCallApprover approver) {
        this.policy = policy;
        this.approver = approver;
    }

    public Decisions decide(ToolCallPolicyRequest request) {
        ToolCallPolicyResult result = policy.decide(request);
        return merge(result, ToolCallPolicyUtils.askApprover(approver, request, result));
    }

    public CompletableFuture<Decisions> decideAsync(ToolCallPolicyRequest request) {
        return policy.decideAsync(request)
                .thenCompose(result -> ToolCallPolicyUtils.askApproverAsync(approver, request, result)
                        .thenApply(approved -> merge(result, approved)));
    }

    private static Decisions merge(ToolCallPolicyResult result, Map<Integer, ToolCallApproverDecision> approved) {
        List<Object> decisions = new ArrayList<>();
        for (int i = 0; i < result.decisions().size(); i++) {
            ToolCallPolicyDecision decision = result.decisions().get(i);
            ToolCallApproverDecision approverDecision = approved.get(i);
            if (approverDecision == null) {
                decisions.add(decision);
            } else if (approverDecision.isApproved() || approverDecision.isRejected()) {
                decisions.add(approverDecision);
            } else if (approverDecision.approvalReason() != null) {
                decisions.add(ToolCallPolicyDecision.requireApproval(approverDecision.approvalReason()));
            } else {
                decisions.add(decision);
            }
        }
        return new Decisions(decisions);
    }
}
