package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/**
 * The policy behind {@link ToolCallPolicy#forEachCall(BiFunction)}.
 */
final class PerCallPolicy implements ToolCallPolicy {

    private final BiFunction<? super ToolExecutionRequest, ? super ToolCallPolicyRequest, ? extends ToolCallPolicyDecision> decision;

    PerCallPolicy(BiFunction<? super ToolExecutionRequest, ? super ToolCallPolicyRequest, ? extends ToolCallPolicyDecision> decision) {
        this.decision = ensureNotNull(decision, "decision");
    }

    @Override
    public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
        ensureNotNull(request, "request");
        List<ToolCallPolicyDecision> decisions = new ArrayList<>();
        for (ToolExecutionRequest call : request.toolExecutionRequests()) {
            ToolCallPolicyDecision decided = decision.apply(call, request);
            if (decided == null) {
                throw new IllegalStateException("The function of ToolCallPolicy.forEachCall(...) returned null for "
                        + call.name() + ": return ToolCallPolicyDecision.allow() or another decision instead");
            }
            decisions.add(decided);
        }
        return ToolCallPolicyResult.from(decisions);
    }

    @Override
    public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
        return failOnThrow(() -> CompletableFuture.completedFuture(decide(request)));
    }

    @Override
    public String toString() {
        return "ToolCallPolicy.forEachCall(" + decision + ")";
    }
}
