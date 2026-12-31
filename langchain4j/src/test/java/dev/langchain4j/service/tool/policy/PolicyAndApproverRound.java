package dev.langchain4j.service.tool.policy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.service.guardrail.GuardedToolExecution;
import dev.langchain4j.service.guardrail.GuardedToolInput;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolServiceContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

/**
 * A round of tool calls decided by a policy and an approver, as an AI Service decides it (with
 * {@link ToolRoundDecider}): the approver decides about the calls the policy requires approval for. The calls of the
 * LLM response that the {@link ToolCallPolicyRequest} does not hold were blocked by an input guardrail.
 * <p>
 * Each decision is what the round gives the call: a {@link ToolCallApproverDecision} when the approver approved or
 * rejected it, otherwise a {@link ToolCallPolicyDecision} (a call left to a person requires approval for the reason it
 * waits with). The decisions are in the order of {@link ToolCallPolicyRequest#toolCalls()}.
 */
public final class PolicyAndApproverRound {

    public record Decisions(List<Object> decisions) {}

    private final ToolCallPolicy policy;
    private final ToolCallApprover approver;

    public PolicyAndApproverRound(ToolCallPolicy policy, ToolCallApprover approver) {
        this.policy = policy;
        this.approver = approver;
    }

    public Decisions decide(ToolCallPolicyRequest request) {
        List<Integer> positions = positions(request);
        List<ToolCallWithStatus> calls =
                decider(request).decide(request.aiMessage(), request.messages(), inputs(request, positions), (p, c) -> {});
        return decisions(calls, positions);
    }

    public CompletableFuture<Decisions> decideAsync(ToolCallPolicyRequest request) {
        List<Integer> positions = positions(request);
        return decider(request)
                .decideAsync(request.aiMessage(), request.messages(), inputs(request, positions), (p, c) -> {})
                .thenApply(calls -> decisions(calls, positions));
    }

    private ToolRoundDecider decider(ToolCallPolicyRequest request) {
        Map<String, AiServiceTool> tools = new LinkedHashMap<>();
        for (ToolExecutionRequest call : request.aiMessage().toolExecutionRequests()) {
            AiServiceTool tool = request.toolByName(call.name());
            if (tool != null) {
                tools.put(call.name(), tool);
            }
        }
        ToolServiceContext context = ToolServiceContext.builder()
                .tools(tools)
                .userMessageForReview(request.userMessageForReview())
                .retrievedTextsForReview(request.retrievedTextsForReview())
                .callsOfTheTurn(request.callsOfTheTurn())
                .build();
        return new ToolRoundDecider(
                policy, approver, true, policy, call -> false, context, request.invocationContext(), null);
    }

    /**
     * Where each call of the request is in the LLM response.
     */
    private static List<Integer> positions(ToolCallPolicyRequest request) {
        if (request.positionsInAiMessage() != null) {
            return request.positionsInAiMessage();
        }
        int llmCalls = request.aiMessage().toolExecutionRequests().size();
        if (request.toolCalls().size() != llmCalls) {
            throw new IllegalArgumentException(
                    "Give the positions of the calls in the LLM response when an input guardrail blocked a call");
        }
        return IntStream.range(0, llmCalls).boxed().toList();
    }

    private static List<GuardedToolInput> inputs(ToolCallPolicyRequest request, List<Integer> positions) {
        List<ToolExecutionRequest> llmCalls = request.aiMessage().toolExecutionRequests();
        List<GuardedToolInput> inputs = new ArrayList<>();
        for (int position = 0; position < llmCalls.size(); position++) {
            int asked = positions.indexOf(position);
            inputs.add(
                    asked >= 0
                            ? GuardedToolInput.passed(request.toolCalls().get(asked).toolExecutionRequest())
                            : GuardedToolInput.rejected(GuardedToolExecution.builder()
                                    .toolExecutionRequest(llmCalls.get(position))
                                    .result(ToolExecutionResult.builder()
                                            .isError(true)
                                            .resultText("Blocked by a guardrail.")
                                            .build())
                                    .build()));
        }
        return inputs;
    }

    private static Decisions decisions(List<ToolCallWithStatus> calls, List<Integer> positions) {
        List<Object> decisions = new ArrayList<>();
        for (int position : positions) {
            ToolCallWithStatus call = calls.get(position);
            if (call instanceof PendingToolCall pending) {
                decisions.add(
                        pending.approvalRequiredReason() == null
                                ? ToolCallPolicyDecision.requireApproval()
                                : ToolCallPolicyDecision.requireApproval(pending.approvalRequiredReason()));
                continue;
            }
            DecidedToolCall decided = (DecidedToolCall) call;
            decisions.add(
                    switch (decided.status()) {
                        case APPROVED -> ToolCallApproverDecision.approve();
                        case REJECTED -> ToolCallApproverDecision.reject(decided.toolResultText());
                        case ALLOWED -> ToolCallPolicyDecision.allow();
                        case DENIED -> ToolCallPolicyDecision.deny(decided.toolResultText());
                        default -> throw new IllegalStateException("Unexpected status of an asked call: " + call);
                    });
        }
        return new Decisions(decisions);
    }
}
