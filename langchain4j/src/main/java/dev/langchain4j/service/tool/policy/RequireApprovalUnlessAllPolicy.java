package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureNoNullElements;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.service.tool.AiServiceTool;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * The policy behind {@link ToolCallPolicy#requireApprovalUnlessAll(ToolHint...)}.
 */
final class RequireApprovalUnlessAllPolicy implements ToolCallPolicy {

    private final Set<ToolHint> requiredHints;

    RequireApprovalUnlessAllPolicy(ToolHint... requiredHints) {
        ensureNotEmpty(requiredHints, "hints");
        ensureNoNullElements(requiredHints, "hints");
        this.requiredHints = Collections.unmodifiableSet(EnumSet.copyOf(Arrays.asList(requiredHints)));
    }

    @Override
    public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
        ensureNotNull(request, "request");
        return ToolCallPolicyResult.from(
                request.toolCalls().stream().map(call -> decide(call.tool())).toList());
    }

    private ToolCallPolicyDecision decide(@Nullable AiServiceTool tool) {
        if (tool == null || tool.hints().containsAll(requiredHints)) {
            return ToolCallPolicyDecision.allow();
        }
        return ToolCallPolicyDecision.requireApproval(approvalReason(requiredHints, tool.hints()));
    }

    /**
     * Says what the tool may do because it does not have some of the wanted hints, for example
     * "The tool may change data (no READ_ONLY hint) and may reach the outside world (no CLOSED_WORLD hint)."
     */
    static String approvalReason(Set<ToolHint> wantedHints, Set<ToolHint> hints) {
        Set<ToolHint> missingHints = EnumSet.copyOf(wantedHints);
        missingHints.removeAll(hints);
        List<String> risks = missingHints.stream()
                .map(hint -> "may " + risk(hint) + " (no " + hint + " hint)")
                .toList();
        String lastRisk = risks.get(risks.size() - 1);
        String allRisks = risks.size() == 1
                ? lastRisk
                : String.join(", ", risks.subList(0, risks.size() - 1)) + " and " + lastRisk;
        return "The tool " + allRisks + ".";
    }

    private static String risk(ToolHint missingHint) {
        return switch (missingHint) {
            case READ_ONLY -> "change data";
            case NON_DESTRUCTIVE -> "delete or overwrite data";
            case CLOSED_WORLD -> "reach the outside world";
            case IDEMPOTENT -> "have more effect when called again";
            default -> "do what the " + missingHint + " hint rules out";
        };
    }

    @Override
    public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
        return failOnThrow(() -> CompletableFuture.completedFuture(decide(request)));
    }

    @Override
    public String toString() {
        return "ToolCallPolicy.requireApprovalUnlessAll(" + requiredHints + ")";
    }
}
