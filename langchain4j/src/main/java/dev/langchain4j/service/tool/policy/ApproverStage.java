package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * The step of a round after the tool call policy: the {@link ToolCallApprover} of the AI Service decides about the
 * calls the policy requires approval for.
 */
final class ApproverStage {

    private ApproverStage() {}

    static Map<Integer, ToolCallApproverDecision> decide(
            ToolCallApprover approver, ToolCallPolicyRequest request, ToolCallPolicyResult policyResult) {
        ToolCallApproverRequest approverRequest = approverRequest(request, policyResult);
        return approverRequest == null
                ? Map.of()
                : byPosition(approver, approverRequest, approver.decide(approverRequest), "decide");
    }

    /**
     * Cancelling the returned future cancels the pending decision of the approver.
     */
    static CompletableFuture<Map<Integer, ToolCallApproverDecision>> decideAsync(
            ToolCallApprover approver, ToolCallPolicyRequest request, ToolCallPolicyResult policyResult) {
        return failOnThrow(() -> {
            ToolCallApproverRequest approverRequest = approverRequest(request, policyResult);
            if (approverRequest == null) {
                return CompletableFuture.completedFuture(Map.of());
            }
            CompletableFuture<ToolCallApproverResult> approved = failOnThrow(
                    approver, "decideAsync(ToolCallApproverRequest)", () -> approver.decideAsync(approverRequest));
            CompletableFuture<Map<Integer, ToolCallApproverDecision>> decided =
                    approved.thenApply(result -> byPosition(approver, approverRequest, result, "decideAsync"));
            propagateCancellation(decided, approved);
            return decided;
        });
    }

    private static @Nullable ToolCallApproverRequest approverRequest(
            ToolCallPolicyRequest request, ToolCallPolicyResult result) {
        List<PendingToolCall> calls = new ArrayList<>();
        boolean anyToApprove = false;
        for (int i = 0; i < result.decisions().size(); i++) {
            ToolCallPolicyDecision decision = result.decisions().get(i);
            PendingToolCall.Builder call =
                    PendingToolCall.builder().toolExecutionRequest(request.toolCalls().get(i).toolExecutionRequest());
            if (decision.isApprovalRequired()) {
                call.outcome(PendingToolCall.Outcome.APPROVAL_REQUIRED).approvalReason(decision.approvalReason());
                anyToApprove = true;
            } else if (decision.isDenied()) {
                call.outcome(PendingToolCall.Outcome.DENIED).resultText(decision.resultText());
            } else {
                call.outcome(PendingToolCall.Outcome.ALLOWED);
            }
            calls.add(call.build());
        }
        return anyToApprove ? ToolCallApproverRequest.from(request, calls) : null;
    }

    private static Map<Integer, ToolCallApproverDecision> byPosition(
            ToolCallApprover approver,
            ToolCallApproverRequest approverRequest,
            @Nullable ToolCallApproverResult approved,
            String method) {
        List<Integer> positions = approverRequest.positionsToApprove();
        if (approved == null) {
            throw new IllegalStateException(approver.getClass().getName() + "." + method
                    + "(ToolCallApproverRequest) returned a null result");
        }
        if (approved.decisions().size() != positions.size()) {
            throw new IllegalStateException("%s.%s(ToolCallApproverRequest) returned %s decisions for %s tool calls"
                    .formatted(approver.getClass().getName(), method, approved.decisions().size(), positions.size()));
        }
        Map<Integer, ToolCallApproverDecision> decisions = new LinkedHashMap<>();
        for (int i = 0; i < positions.size(); i++) {
            decisions.put(positions.get(i), approved.decisions().get(i));
        }
        return decisions;
    }
}
