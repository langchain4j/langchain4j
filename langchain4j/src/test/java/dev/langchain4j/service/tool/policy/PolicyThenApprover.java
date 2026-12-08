package dev.langchain4j.service.tool.policy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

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
        return merge(
                result,
                ToolCallPolicyUtils.askApprover(
                        approver, request, calls(request, result), positions(result), applicationOnlyCalls(result)));
    }

    public CompletableFuture<Decisions> decideAsync(ToolCallPolicyRequest request) {
        return policy.decideAsync(request)
                .thenCompose(result -> ToolCallPolicyUtils.askApproverAsync(
                                approver, request, calls(request, result), positions(result), applicationOnlyCalls(result))
                        .thenApply(approved -> merge(result, approved)));
    }

    /**
     * The calls of the request with what the policy decided, as the AI Service gives them to the approver when no
     * guardrail blocked a call.
     */
    private static List<ToolCallWithStatus> calls(ToolCallPolicyRequest request, ToolCallPolicyResult result) {
        List<ToolCallWithStatus> calls = new ArrayList<>();
        for (int i = 0; i < result.decisions().size(); i++) {
            ToolCallPolicyDecision decision = result.decisions().get(i);
            ToolExecutionRequest toolExecutionRequest = request.toolCalls().get(i).toolExecutionRequest();
            if (decision.isApprovalRequired() || decision.isApplicationApprovalRequired()) {
                calls.add(PendingToolCall.builder()
                        .toolExecutionRequest(toolExecutionRequest)
                        .approvalRequiredReason(decision.approvalRequiredReason())
                        .build());
            } else if (decision.isDenied()) {
                calls.add(DecidedToolCall.builder()
                        .toolExecutionRequest(toolExecutionRequest)
                        .status(ToolCallWithStatus.Status.DENIED)
                        .toolResultText(decision.toolResultText())
                        .build());
            } else {
                calls.add(DecidedToolCall.builder()
                        .toolExecutionRequest(toolExecutionRequest)
                        .status(ToolCallWithStatus.Status.ALLOWED)
                        .build());
            }
        }
        return calls;
    }

    private static Set<Integer> applicationOnlyCalls(ToolCallPolicyResult result) {
        return IntStream.range(0, result.decisions().size())
                .filter(i -> result.decisions().get(i).isApplicationApprovalRequired())
                .boxed()
                .collect(Collectors.toSet());
    }

    private static List<Integer> positions(ToolCallPolicyResult result) {
        return IntStream.range(0, result.decisions().size()).boxed().toList();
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
            } else if (approverDecision.approvalRequiredReason() != null) {
                decisions.add(ToolCallPolicyDecision.requireApproval(approverDecision.approvalRequiredReason()));
            } else {
                decisions.add(decision);
            }
        }
        return new Decisions(decisions);
    }
}
