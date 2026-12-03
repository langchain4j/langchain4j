package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyUtils.ensureValid;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * The policy behind {@link ToolCallPolicy#strictest(ToolCallPolicy...)}.
 */
final class StrictestToolCallPolicy implements ToolCallPolicy {

    private final List<ToolCallPolicy> policies;

    StrictestToolCallPolicy(ToolCallPolicy... policies) {
        ensureNotEmpty(policies, "policies");
        for (int i = 0; i < policies.length; i++) {
            ensureNotNull(policies[i], "policies[%s] cannot be null", i);
        }
        this.policies = List.of(policies);
    }

    @Override
    public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
        ensureNotNull(request, "request");
        List<ToolCallPolicyResult> results = new ArrayList<>(policies.size());
        for (ToolCallPolicy policy : policies) {
            results.add(ensureValid(policy.decide(request), policy, "decide", request));
        }
        return combine(results, request);
    }

    @Override
    public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
        if (request == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("request cannot be null"));
        }
        List<CompletableFuture<ToolCallPolicyResult>> futures = new ArrayList<>(policies.size());
        for (ToolCallPolicy policy : policies) {
            futures.add(failOnThrow(policy, "decideAsync(ToolCallPolicyRequest)", () -> policy.decideAsync(request))
                    .thenApply(result -> ensureValid(result, policy, "decideAsync", request)));
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> combine(futures.stream().map(CompletableFuture::join).toList(), request));
    }

    private static ToolCallPolicyResult combine(List<ToolCallPolicyResult> results, ToolCallPolicyRequest request) {
        int callCount = request.toolExecutionRequests().size();
        List<ToolCallPolicyDecision> strictest = new ArrayList<>(callCount);
        for (int call = 0; call < callCount; call++) {
            ToolCallPolicyDecision strictestForCall = null;
            for (ToolCallPolicyResult result : results) {
                ToolCallPolicyDecision decision = result.decisions().get(call);
                if (strictestForCall == null || strictness(decision) > strictness(strictestForCall)) {
                    strictestForCall = decision;
                }
            }
            strictest.add(strictestForCall);
        }
        return ToolCallPolicyResult.from(strictest);
    }

    /**
     * Deny, then require approval, then approve, then allow: an approval says more than an allow (it also approves a
     * tool that requires approval), so it wins over an allow.
     */
    private static int strictness(ToolCallPolicyDecision decision) {
        if (decision.isDenied()) {
            return 3;
        }
        if (decision.isApprovalRequired()) {
            return 2;
        }
        return decision.isApproved() ? 1 : 0;
    }

    @Override
    public boolean canRequireApproval() {
        return policies.stream().anyMatch(ToolCallPolicy::canRequireApproval);
    }

    @Override
    public String toString() {
        return "ToolCallPolicy.strictest(" + policies + ")";
    }
}
