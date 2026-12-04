package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * The policy behind {@link ToolCallPolicy#limitCalls(String, int)} and
 * {@link ToolCallPolicy#limitCalls(String, int, String)}.
 */
final class LimitCallsPolicy implements ToolCallPolicy, NamesTools {

    private final String toolName;
    private final int maxCalls;
    private final String toolResultText;

    LimitCallsPolicy(String toolName, int maxCalls, String toolResultText) {
        this.toolName = ensureNotBlank(toolName, "toolName");
        this.maxCalls = ensureGreaterThanZero(maxCalls, "maxCalls");
        this.toolResultText = ensureNotBlank(toolResultText, "toolResultText");
    }

    @Override
    public Set<String> toolNames() {
        return Set.of(toolName);
    }

    static String defaultToolResultText(String toolName, int maxCalls) {
        return "The tool '%s' was not called: it can be called at most %s time%s per user message."
                .formatted(toolName, maxCalls, maxCalls == 1 ? "" : "s");
    }

    @Override
    public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
        ensureNotNull(request, "request");
        int calls = earlierCallsInThisTurn(request);
        List<ToolCallPolicyDecision> decisions = new ArrayList<>();
        for (RequestedToolCall call : request.toolCalls()) {
            if (!toolName.equals(call.toolName())) {
                decisions.add(ToolCallPolicyDecision.allow());
            } else {
                calls++;
                decisions.add(calls > maxCalls
                        ? ToolCallPolicyDecision.deny(toolResultText)
                        : ToolCallPolicyDecision.allow());
            }
        }
        return ToolCallPolicyResult.from(decisions);
    }

    /**
     * The calls of the tool the LLM made since the last user message, before the current LLM response: as the tool loop
     * saw them, or as the chat memory holds them, whichever has more (the memory window may have evicted some, and the
     * calls before a suspension are known only to the memory). Every call counts, also one that was denied or rejected.
     */
    private int earlierCallsInThisTurn(ToolCallPolicyRequest request) {
        int inMemory = callsOfTheTool(ToolCallPolicyUtils.callsSinceTheUserMessage(request.messages()));
        List<ToolExecutionRequest> seenByTheLoop = request.callsOfTheTurn();
        return seenByTheLoop == null ? inMemory : Math.max(inMemory, callsOfTheTool(seenByTheLoop));
    }

    private int callsOfTheTool(List<ToolExecutionRequest> calls) {
        return (int) calls.stream().filter(call -> toolName.equals(call.name())).count();
    }

    @Override
    public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
        return failOnThrow(() -> CompletableFuture.completedFuture(decide(request)));
    }

    @Override
    public boolean canRequireApproval() {
        return false;
    }

    @Override
    public String toString() {
        return "ToolCallPolicy.limitCalls(" + toolName + ", " + maxCalls + ")";
    }
}
