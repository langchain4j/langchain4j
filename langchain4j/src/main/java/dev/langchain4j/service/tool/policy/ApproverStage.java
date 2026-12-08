package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
            List<ToolCallWithStatus> toolCalls,
            List<@Nullable Integer> positionsInPolicyRequest,
            Set<Integer> applicationOnlyCalls) {
        ToolCallApproverRequest approverRequest =
                approverRequest(policyRequest, toolCalls, positionsInPolicyRequest, applicationOnlyCalls);
        return approverRequest == null
                ? Map.of()
                : byPosition(
                        approver,
                        approverRequest,
                        toolCalls,
                        applicationOnlyCalls,
                        approver.decide(approverRequest),
                        "decide");
    }

    /**
     * Cancelling the returned future cancels the pending decision of the approver.
     */
    static CompletableFuture<Map<Integer, ToolCallApproverDecision>> decideAsync(
            ToolCallApprover approver,
            ToolCallPolicyRequest policyRequest,
            List<ToolCallWithStatus> toolCalls,
            List<@Nullable Integer> positionsInPolicyRequest,
            Set<Integer> applicationOnlyCalls) {
        return failOnThrow(() -> {
            ToolCallApproverRequest approverRequest =
                    approverRequest(policyRequest, toolCalls, positionsInPolicyRequest, applicationOnlyCalls);
            if (approverRequest == null) {
                return CompletableFuture.completedFuture(Map.of());
            }
            CompletableFuture<ToolCallApproverResult> approved = failOnThrow(
                    approver, "decideAsync(ToolCallApproverRequest)", () -> approver.decideAsync(approverRequest));
            CompletableFuture<Map<Integer, ToolCallApproverDecision>> decided = approved.thenApply(
                    result -> byPosition(
                            approver, approverRequest, toolCalls, applicationOnlyCalls, result, "decideAsync"));
            propagateCancellation(decided, approved);
            return decided;
        });
    }

    private static @Nullable ToolCallApproverRequest approverRequest(
            ToolCallPolicyRequest policyRequest,
            List<ToolCallWithStatus> toolCalls,
            List<@Nullable Integer> positionsInPolicyRequest,
            Set<Integer> applicationOnlyCalls) {
        boolean anyToApprove = false;
        for (int i = 0; i < toolCalls.size(); i++) {
            anyToApprove |= isDecidedByApprover(toolCalls, i, applicationOnlyCalls);
        }
        return anyToApprove
                ? ToolCallApproverRequest.from(
                        policyRequest, toolCalls, positionsInPolicyRequest, applicationOnlyCalls)
                : null;
    }

    private static boolean isDecidedByApprover(
            List<ToolCallWithStatus> toolCalls, int position, Set<Integer> applicationOnlyCalls) {
        return toolCalls.get(position) instanceof PendingToolCall
                && !applicationOnlyCalls.contains(position);
    }

    /**
     * What the approver decided, by the position of the call in {@code toolCalls}.
     */
    private static Map<Integer, ToolCallApproverDecision> byPosition(
            ToolCallApprover approver,
            ToolCallApproverRequest approverRequest,
            List<ToolCallWithStatus> toolCalls,
            Set<Integer> applicationOnlyCalls,
            @Nullable ToolCallApproverResult approved,
            String method) {
        int expected = approverRequest.pendingToolCalls().size();
        if (approved == null) {
            throw new IllegalStateException(approver.getClass().getName() + "." + method
                    + "(ToolCallApproverRequest) returned a null result");
        }
        if (approved.decisions().size() != expected) {
            throw new IllegalStateException(("%s.%s(ToolCallApproverRequest) returned %s decisions for %s tool calls: return"
                            + " one decision for each call of ToolCallApproverRequest.pendingToolCalls(), in that order,"
                            + " and none for any other call")
                    .formatted(approver.getClass().getName(), method, approved.decisions().size(), expected));
        }
        Map<Integer, ToolCallApproverDecision> decisions = new LinkedHashMap<>();
        int decision = 0;
        for (int i = 0; i < toolCalls.size(); i++) {
            if (isDecidedByApprover(toolCalls, i, applicationOnlyCalls)) {
                decisions.put(i, approved.decisions().get(decision++));
            }
        }
        return decisions;
    }
}
