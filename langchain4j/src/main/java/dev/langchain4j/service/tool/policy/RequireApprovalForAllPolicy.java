package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import java.util.Collections;
import java.util.concurrent.CompletableFuture;

/**
 * The policy behind {@link ToolCallPolicy#requireApprovalForAll()}.
 */
final class RequireApprovalForAllPolicy implements ToolCallPolicy {

    static final RequireApprovalForAllPolicy INSTANCE = new RequireApprovalForAllPolicy();

    private RequireApprovalForAllPolicy() {}

    @Override
    public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
        ensureNotNull(request, "request");
        return ToolCallPolicyResult.from(Collections.nCopies(
                request.toolExecutionRequests().size(), ToolCallPolicyDecision.requireApproval()));
    }

    @Override
    public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
        return failOnThrow(() -> CompletableFuture.completedFuture(decide(request)));
    }

    @Override
    public String toString() {
        return "ToolCallPolicy.requireApprovalForAll()";
    }
}
