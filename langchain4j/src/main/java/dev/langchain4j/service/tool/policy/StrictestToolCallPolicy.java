package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyUtils.ensureValid;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * The policy behind {@link ToolCallPolicy#strictest(ToolCallPolicy...)}.
 */
final class StrictestToolCallPolicy implements ToolCallPolicy, NamesTools {

    private final List<ToolCallPolicy> policies;

    StrictestToolCallPolicy(ToolCallPolicy... policies) {
        ensureNotEmpty(policies, "policies");
        for (int i = 0; i < policies.length; i++) {
            ensureNotNull(policies[i], "policies[%s] cannot be null", i);
        }
        this.policies = List.of(policies);
    }

    List<ToolCallPolicy> policies() {
        return policies;
    }

    @Override
    public Set<String> toolNames() {
        Set<String> names = new LinkedHashSet<>();
        policies.forEach(policy -> names.addAll(ToolCallPolicyUtils.namedTools(policy)));
        return names;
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
        List<CompletableFuture<ToolCallPolicyResult>> decisions = new ArrayList<>(policies.size());
        List<CompletableFuture<ToolCallPolicyResult>> futures = new ArrayList<>(policies.size());
        for (ToolCallPolicy policy : policies) {
            CompletableFuture<ToolCallPolicyResult> decision =
                    failOnThrow(policy, "decideAsync(ToolCallPolicyRequest)", () -> policy.decideAsync(request));
            decisions.add(decision);
            futures.add(decision.thenApply(result -> ensureValid(result, policy, "decideAsync", request)));
        }
        CompletableFuture<ToolCallPolicyResult> combined = CompletableFuture.allOf(
                        futures.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> combine(futures.stream().map(CompletableFuture::join).toList(), request));
        decisions.forEach(decision -> propagateCancellation(combined, decision));
        return combined;
    }

    private static ToolCallPolicyResult combine(List<ToolCallPolicyResult> results, ToolCallPolicyRequest request) {
        int callCount = request.toolCalls().size();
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
     * Deny, then require approval by the application only, then require approval, then allow.
     */
    private static int strictness(ToolCallPolicyDecision decision) {
        if (decision.isDenied()) {
            return 3;
        }
        if (decision.isApplicationApprovalRequired()) {
            return 2;
        }
        return decision.isApprovalRequired() ? 1 : 0;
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
