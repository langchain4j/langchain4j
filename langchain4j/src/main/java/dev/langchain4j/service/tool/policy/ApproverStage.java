package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;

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
            ToolCallApprover approver,
            ToolCallPolicyRequest policyRequest,
            List<PendingToolCall> toolCalls,
            List<@Nullable Integer> positionsInPolicyRequest) {
        ToolCallApproverRequest approverRequest = approverRequest(policyRequest, toolCalls, positionsInPolicyRequest);
        return approverRequest == null
                ? Map.of()
                : byPosition(approver, approverRequest, toolCalls, approver.decide(approverRequest), "decide");
    }

    /**
     * Cancelling the returned future cancels the pending decision of the approver.
     */
    static CompletableFuture<Map<Integer, ToolCallApproverDecision>> decideAsync(
            ToolCallApprover approver,
            ToolCallPolicyRequest policyRequest,
            List<PendingToolCall> toolCalls,
            List<@Nullable Integer> positionsInPolicyRequest) {
        return failOnThrow(() -> {
            ToolCallApproverRequest approverRequest =
                    approverRequest(policyRequest, toolCalls, positionsInPolicyRequest);
            if (approverRequest == null) {
                return CompletableFuture.completedFuture(Map.of());
            }
            CompletableFuture<ToolCallApproverResult> approved = failOnThrow(
                    approver, "decideAsync(ToolCallApproverRequest)", () -> approver.decideAsync(approverRequest));
            CompletableFuture<Map<Integer, ToolCallApproverDecision>> decided = approved.thenApply(
                    result -> byPosition(approver, approverRequest, toolCalls, result, "decideAsync"));
            propagateCancellation(decided, approved);
            return decided;
        });
    }

    private static @Nullable ToolCallApproverRequest approverRequest(
            ToolCallPolicyRequest policyRequest,
            List<PendingToolCall> toolCalls,
            List<@Nullable Integer> positionsInPolicyRequest) {
        boolean anyToApprove =
                toolCalls.stream().anyMatch(call -> call.outcome() == PendingToolCall.Outcome.APPROVAL_REQUIRED);
        return anyToApprove ? ToolCallApproverRequest.from(policyRequest, toolCalls, positionsInPolicyRequest) : null;
    }

    /**
     * What the approver decided, by the position of the call in {@code toolCalls}.
     */
    private static Map<Integer, ToolCallApproverDecision> byPosition(
            ToolCallApprover approver,
            ToolCallApproverRequest approverRequest,
            List<PendingToolCall> toolCalls,
            @Nullable ToolCallApproverResult approved,
            String method) {
        int expected = approverRequest.toolCallsRequiringApproval().size();
        if (approved == null) {
            throw new IllegalStateException(approver.getClass().getName() + "." + method
                    + "(ToolCallApproverRequest) returned a null result");
        }
        if (approved.decisions().size() != expected) {
            throw new IllegalStateException("%s.%s(ToolCallApproverRequest) returned %s decisions for %s tool calls"
                    .formatted(approver.getClass().getName(), method, approved.decisions().size(), expected));
        }
        Map<Integer, ToolCallApproverDecision> decisions = new LinkedHashMap<>();
        int decision = 0;
        for (int i = 0; i < toolCalls.size(); i++) {
            if (toolCalls.get(i).outcome() == PendingToolCall.Outcome.APPROVAL_REQUIRED) {
                decisions.put(i, approved.decisions().get(decision++));
            }
        }
        return decisions;
    }
}
