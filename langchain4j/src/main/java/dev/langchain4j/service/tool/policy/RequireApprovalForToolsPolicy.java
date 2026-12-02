package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * The policy behind {@link ToolCallPolicy#requireApprovalFor(String...)}.
 */
final class RequireApprovalForToolsPolicy implements ToolCallPolicy {

    private final Set<String> toolNames;

    RequireApprovalForToolsPolicy(String... toolNames) {
        ensureNotEmpty(toolNames, "toolNames");
        Set<String> names = new LinkedHashSet<>();
        for (int i = 0; i < toolNames.length; i++) {
            names.add(ensureNotBlank(toolNames[i], "toolNames[%s] cannot be null or blank", i));
        }
        this.toolNames = Collections.unmodifiableSet(names);
    }

    @Override
    public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
        ensureNotNull(request, "request");
        List<ToolCallPolicyDecision> decisions = request.toolExecutionRequests().stream()
                .map(this::decide)
                .toList();
        return ToolCallPolicyResult.from(decisions);
    }

    private ToolCallPolicyDecision decide(ToolExecutionRequest toolExecutionRequest) {
        return toolNames.contains(toolExecutionRequest.name())
                ? ToolCallPolicyDecision.requireApproval()
                : ToolCallPolicyDecision.allow();
    }

    @Override
    public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
        return failOnThrow(() -> CompletableFuture.completedFuture(decide(request)));
    }

    @Override
    public String toString() {
        return "ToolCallPolicy.requireApprovalFor(" + toolNames + ")";
    }
}
