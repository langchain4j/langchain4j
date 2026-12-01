package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Two calls of one round that are {@link Object#equals(Object) equal} - as a model that sends no tool call ids makes
 * them - are two calls: each keeps its own execution and its own result.
 */
class ToolExecutionRoundEqualCallsTest {

    private static final InvocationContext INVOCATION =
            InvocationContext.builder().build();
    private static final String TOOL = "search";

    /** A tool that returns a different result on every call, so a collapsed call is visible. */
    private static final class CountingTool implements ToolExecutor {

        private final AtomicInteger runs = new AtomicInteger();
        private final int failingRun;

        CountingTool(int failingRun) {
            this.failingRun = failingRun;
        }

        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            var run = runs.incrementAndGet();
            if (run == failingRun) {
                throw new IllegalStateException("boom " + run);
            }
            return "result " + run;
        }

        @Override
        public CompletableFuture<ToolExecutionResult> executeAsync(
                ToolExecutionRequest request, InvocationContext context) {
            return CompletableFuture.completedFuture(
                    ToolExecutionResult.builder().resultText(execute(request, null)).build());
        }
    }

    private static ToolExecutionRequest callWithoutId() {
        return ToolExecutionRequest.builder().name(TOOL).arguments("{}").build();
    }

    private static ToolExecutionRound roundOf(CountingTool tool) {
        var context = ToolServiceContext.builder()
                .toolExecutors(Map.of(TOOL, tool))
                .build();
        return new ToolService().startRound(context, INVOCATION, null);
    }

    private static List<String> resultTextsOf(ToolExecutionRound.Outcome outcome) {
        return ToolExecutionRound.callsOf(outcome).stream()
                .map(call -> (call.result() != null) ? call.result().resultText() : null)
                .toList();
    }

    @Test
    void each_call_of_a_round_of_equal_requests_keeps_its_own_result() {
        var tool = new CountingTool(0);
        var round = roundOf(tool);
        var first = callWithoutId();
        var second = callWithoutId();

        round.executeTool(0, first, null, null);
        round.executeTool(1, second, null, null);
        var outcome = round.complete();

        assertThat(resultTextsOf(outcome)).containsExactly("result 1", "result 2");
        assertThat(outcome.requests()).hasSize(2);
        assertThat(outcome.firstError()).isEmpty();
    }

    @Test
    void each_call_of_a_round_of_equal_requests_keeps_its_own_result_without_blocking() {
        var tool = new CountingTool(0);
        var round = roundOf(tool);
        var first = callWithoutId();
        var second = callWithoutId();

        round.startTool(0, first, null, null, Runnable::run);
        round.startTool(1, second, null, null, Runnable::run);
        var outcome = round.completeAsync();

        assertThat(outcome).succeedsWithin(Duration.ofSeconds(10));
        assertThat(resultTextsOf(outcome.join())).containsExactly("result 1", "result 2");
        assertThat(outcome.join().firstError()).isEmpty();
    }

    @Test
    void a_call_that_fails_does_not_hide_the_result_of_the_equal_call_beside_it() {
        var tool = new CountingTool(2);
        var round = roundOf(tool);
        var first = callWithoutId();
        var second = callWithoutId();

        round.startTool(0, first, null, null, Runnable::run);
        round.startTool(1, second, null, null, Runnable::run);
        var outcome = round.completeAsync();

        assertThat(outcome).succeedsWithin(Duration.ofSeconds(10));
        assertThat(resultTextsOf(outcome.join()))
                .hasSize(2)
                .first()
                .isEqualTo("result 1");
        assertThat(resultTextsOf(outcome.join()).get(1)).contains("boom 2");
    }

    @Test
    void the_same_request_instance_twice_is_two_calls() {
        var tool = new CountingTool(0);
        var round = roundOf(tool);
        var call = callWithoutId();

        round.executeTool(0, call, null, null);
        round.executeTool(1, call, null, null);
        var outcome = round.complete();

        assertThat(resultTextsOf(outcome)).containsExactly("result 1", "result 2");
    }

    @Test
    void a_round_refuses_two_calls_at_the_same_position() {
        var round = roundOf(new CountingTool(0));
        round.executeTool(0, callWithoutId(), null, null);

        assertThatThrownBy(() -> round.executeTool(0, callWithoutId(), null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("position 0");
    }

    @Test
    void a_round_reports_its_calls_in_the_order_of_the_llm() {
        var round = roundOf(new CountingTool(0));
        var first = callWithoutId();
        var second = callWithoutId();

        // started in the reverse order, as a concurrent round can
        round.startTool(1, second, null, null, Runnable::run);
        round.startTool(0, first, null, null, Runnable::run);
        var outcome = round.completeAsync();

        assertThat(outcome).succeedsWithin(Duration.ofSeconds(10));
        assertThat(resultTextsOf(outcome.join())).containsExactly("result 2", "result 1");
    }
}
