package dev.langchain4j.service.tool;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The {@link ToolExecutionRound.Outcome} of a {@link ToolExecutionRound}, which also carries what the compensation of
 * the round needs.
 *
 * @param calls the calls as they were executed, in the order of the LLM, with their results
 * @param error the first failure of a call, in the order of the LLM, or {@code null}
 */
record DefaultToolExecutionRoundOutcome(List<ToolExecutionRoundCall> calls, Throwable error)
        implements ToolExecutionRound.Outcome {

    DefaultToolExecutionRoundOutcome {
        calls = List.copyOf(calls);
    }

    @Override
    public List<ToolExecutionRequest> requests() {
        return calls.stream().map(ToolExecutionRoundCall::request).toList();
    }

    @Override
    public Map<ToolExecutionRequest, ToolExecutionResult> results() {
        Map<ToolExecutionRequest, ToolExecutionResult> results = new LinkedHashMap<>();
        for (ToolExecutionRoundCall call : calls) {
            results.putIfAbsent(call.request(), call.result());
        }
        return results;
    }

    @Override
    public Optional<Throwable> firstError() {
        return Optional.ofNullable(error);
    }
}
