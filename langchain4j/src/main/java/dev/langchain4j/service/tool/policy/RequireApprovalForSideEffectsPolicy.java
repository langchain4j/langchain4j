package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.service.tool.AiServiceTool;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * The policy behind {@link ToolCallPolicy#requireApprovalForSideEffects()}.
 */
final class RequireApprovalForSideEffectsPolicy implements ToolCallPolicy {

    static final RequireApprovalForSideEffectsPolicy INSTANCE = new RequireApprovalForSideEffectsPolicy();

    private static final Set<ToolHint> RULE_HINTS = Collections.unmodifiableSet(
            EnumSet.of(ToolHint.READ_ONLY, ToolHint.NON_DESTRUCTIVE, ToolHint.CLOSED_WORLD));

    private RequireApprovalForSideEffectsPolicy() {}

    @Override
    public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
        ensureNotNull(request, "request");
        return ToolCallPolicyResult.from(request.toolCalls().stream()
                .map(call -> decide(call.tool()))
                .toList());
    }

    private static ToolCallPolicyDecision decide(@Nullable AiServiceTool tool) {
        if (tool == null || !hasSideEffectsToApprove(tool)) {
            return ToolCallPolicyDecision.allow();
        }
        return ToolCallPolicyDecision.requireApproval(
                RequireApprovalUnlessAllPolicy.approvalReason(RULE_HINTS, tool.hints()));
    }

    static boolean hasSideEffectsToApprove(AiServiceTool tool) {
        Set<ToolHint> hints = ensureNotNull(tool, "tool").hints();
        return !hints.contains(ToolHint.READ_ONLY)
                && !(hints.contains(ToolHint.NON_DESTRUCTIVE) && hints.contains(ToolHint.CLOSED_WORLD));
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
