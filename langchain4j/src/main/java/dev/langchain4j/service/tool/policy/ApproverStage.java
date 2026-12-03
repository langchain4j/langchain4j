package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyUtils.ensureValid;

import dev.langchain4j.internal.CurrentInvocation;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * The tool call policy of an AI Service followed by its {@link ToolCallApprover}: the approver decides about the calls
 * the policy requires approval for, and what it decides is recorded in the decisions of the round, so that the AI
 * Service runs, skips or suspends for each call.
 */
final class ApproverStage implements ToolCallPolicy {

    private final ToolCallPolicy policy;
    private final ToolCallApprover approver;

    ApproverStage(ToolCallPolicy policy, ToolCallApprover approver) {
        this.policy = ensureNotNull(policy, "policy");
        this.approver = ensureNotNull(approver, "approver");
    }

    @Override
    public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
        ToolCallPolicyResult result = ensureValid(policy.decide(request), policy, "decide", request);
        ToolCallApproverRequest approverRequest = approverRequest(request, result);
        return approverRequest == null
                ? result
                : merge(result, approverRequest, approver.decide(approverRequest), "decide");
    }

    @Override
    public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
        CompletableFuture<ToolCallPolicyResult> decided = new CompletableFuture<>();
        CompletableFuture<ToolCallPolicyResult> policyResult = failOnThrow(() -> policy.decideAsync(request));
        propagateCancellation(decided, policyResult);
        policyResult
                .thenApply(result -> ensureValid(result, policy, "decideAsync", request))
                .thenCompose(result -> {
                    ToolCallApproverRequest approverRequest = approverRequest(request, result);
                    if (approverRequest == null || decided.isDone()) {
                        return CompletableFuture.completedFuture(result);
                    }
                    // possibly on the thread that completed the policy: the approver still sees this invocation
                    CompletableFuture<ToolCallApproverResult> approved = failOnThrow(() -> CurrentInvocation.callWith(
                            approverRequest.invocationContext(), () -> approver.decideAsync(approverRequest)));
                    propagateCancellation(decided, approved);
                    return approved.thenApply(answer -> merge(result, approverRequest, answer, "decideAsync"));
                })
                .whenComplete((result, error) -> {
                    if (error != null) {
                        decided.completeExceptionally(error);
                    } else {
                        decided.complete(result);
                    }
                });
        return decided;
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

    private ToolCallPolicyResult merge(
            ToolCallPolicyResult result,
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
        List<ToolCallPolicyDecision> decisions = new ArrayList<>(result.decisions());
        for (int i = 0; i < positions.size(); i++) {
            int position = positions.get(i);
            ToolCallApproverDecision decision = approved.decisions().get(i);
            if (decision.isApproved()) {
                decisions.set(position, ToolCallPolicyDecision.approvedByApprover(decision.attributes()));
            } else if (decision.isRejected()) {
                decisions.set(
                        position,
                        ToolCallPolicyDecision.rejectedByApprover(decision.resultText(), decision.attributes()));
            } else if (decision.approvalReason() != null) {
                decisions.set(position, ToolCallPolicyDecision.requireApproval(decision.approvalReason()));
            }
        }
        return ToolCallPolicyResult.from(decisions);
    }

    @Override
    public boolean canRequireApproval() {
        return policy.canRequireApproval();
    }

    @Override
    public String toString() {
        return policy + ", then " + approver;
    }
}
