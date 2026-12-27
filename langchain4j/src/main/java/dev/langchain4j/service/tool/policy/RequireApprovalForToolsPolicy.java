package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * The policy behind {@link ToolCallPolicy#requireApprovalFor(String...)} and
 * {@link ToolCallPolicy#requireApplicationApprovalFor(String...)}.
 */
final class RequireApprovalForToolsPolicy implements ToolCallPolicy, NamesTools {

    private final Set<String> toolNames;
    private final boolean applicationOnly;

    RequireApprovalForToolsPolicy(boolean applicationOnly, String... toolNames) {
        ensureNotEmpty(toolNames, "toolNames");
        Set<String> names = new LinkedHashSet<>();
        for (int i = 0; i < toolNames.length; i++) {
            names.add(ensureNotBlank(toolNames[i], "toolNames[%s] cannot be null or blank", i));
        }
        this.toolNames = Collections.unmodifiableSet(names);
        this.applicationOnly = applicationOnly;
    }

    @Override
    public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
        ensureNotNull(request, "request");
        List<ToolCallPolicyDecision> decisions = request.toolCalls().stream()
                .map(this::decide)
                .toList();
        return ToolCallPolicyResult.from(decisions);
    }

    private ToolCallPolicyDecision decide(RequestedToolCall call) {
        if (!toolNames.contains(call.toolName())) {
            return ToolCallPolicyDecision.allow();
        }
        return applicationOnly
                ? ToolCallPolicyDecision.requireApplicationApproval()
                : ToolCallPolicyDecision.requireApproval();
    }

    @Override
    public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
        return failOnThrow(() -> CompletableFuture.completedFuture(decide(request)));
    }

    @Override
    public Set<String> toolNames() {
        return toolNames;
    }

    boolean applicationOnly() {
        return applicationOnly;
    }

    @Override
    public String toString() {
        return (applicationOnly ? "ToolCallPolicy.requireApplicationApprovalFor(" : "ToolCallPolicy.requireApprovalFor(")
                + toolNames + ")";
    }
}
