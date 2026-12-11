package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.service.tool.AiServiceTool;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * The policy behind {@link ToolCallPolicy#requireApprovalForSideEffects()}.
 */
final class RequireApprovalForSideEffectsPolicy implements ToolCallPolicy {

    static final RequireApprovalForSideEffectsPolicy INSTANCE = new RequireApprovalForSideEffectsPolicy();

    private static final Set<ToolHint> ALL_HINTS = EnumSet.allOf(ToolHint.class);

    private RequireApprovalForSideEffectsPolicy() {}

    @Override
    public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
        ensureNotNull(request, "request");
        return ToolCallPolicyResult.from(request.toolCalls().stream()
                .map(call -> decide(call.tool()))
                .toList());
    }

    private static ToolCallPolicyDecision decide(@Nullable AiServiceTool tool) {
        if (tool == null) {
            return ToolCallPolicyDecision.allow();
        }
        Set<ToolHint> hints = tool.hints();
        if (hints.contains(ToolHint.READ_ONLY)
                || (hints.contains(ToolHint.NON_DESTRUCTIVE) && hints.contains(ToolHint.CLOSED_WORLD))) {
            return ToolCallPolicyDecision.allow();
        }
        return ToolCallPolicyDecision.requireApproval(RequireApprovalUnlessAllPolicy.approvalReason(ALL_HINTS, hints));
    }

    @Override
    public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
        return failOnThrow(() -> CompletableFuture.completedFuture(decide(request)));
    }

    @Override
    public String toString() {
        return "ToolCallPolicy.requireApprovalForSideEffects()";
    }
}
