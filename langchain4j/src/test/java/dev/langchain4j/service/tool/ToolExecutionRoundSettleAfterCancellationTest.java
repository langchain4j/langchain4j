package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A call that did not start because the round was canceled is not reported. The calls that were reported must still be
 * paired with their own stored request and result when a failed round is settled.
 */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolExecutionRoundSettleAfterCancellationTest {

    interface Assistant {}

    private static ToolExecutionRequest call(String id, String name) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name(name)
                .arguments("{}")
                .build();
    }

    private static AiServiceTool tool(String name) {
        return AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name(name).build())
                .toolExecutor((request, memoryId) -> "result-" + name)
                .build();
    }

    @Test
    void a_skipped_call_does_not_shift_the_requests_of_the_calls_that_ran() {
        var first = tool("first");
        var second = tool("second");
        var guardrails = ToolGuardrailService.builder(Assistant.class).build();
        var context = ToolServiceContext.builder()
                .effectiveTools(List.of(first.toolSpecification(), second.toolSpecification()))
                .toolExecutors(Map.of("first", first.toolExecutor(), "second", second.toolExecutor()))
                .tools(Map.of("first", first, "second", second))
                .methodKey("Assistant#chat")
                .toolGuardrailService(guardrails)
                .toolGuardrailKeys(Map.of("first", guardrails.bind(first), "second", guardrails.bind(second)))
                .build();
        var cancellation = new CompletableFuture<Void>();
        var round = new ToolService().startRound(context, InvocationContext.builder().build(), null, cancellation);
        var stored = List.of(call("1", "first"), call("2", "second"));
        var queued = new ArrayList<Runnable>();

        // The first call waits in the queue of its executor, the second one runs at once.
        round.executeToolAsync(0, stored.get(0), null, null, queued::add);
        round.executeToolAsync(1, stored.get(1), null, null, Runnable::run);
        cancellation.cancel(false);
        queued.forEach(Runnable::run);
        var outcome = round.settleFailedCalls(stored, List.of(0, 1), null);

        assertThat(round.skippedOnCancellation()).containsExactly(0);
        assertThat(ToolExecutionRound.callsOf(outcome))
                .singleElement()
                .satisfies(reported -> {
                    assertThat(reported.request().id()).isEqualTo("2");
                    assertThat(reported.request().name()).isEqualTo("second");
                    assertThat(reported.result().resultText()).isEqualTo("result-second");
                });
    }
}
