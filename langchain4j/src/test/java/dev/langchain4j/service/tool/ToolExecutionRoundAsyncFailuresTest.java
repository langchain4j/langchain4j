package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import org.junit.jupiter.api.Test;

/**
 * The non-blocking methods of a {@link ToolExecutionRound} report every failure through the returned future, including
 * the ones that happen before anything is started.
 */
class ToolExecutionRoundAsyncFailuresTest {

    private static final InvocationContext INVOCATION =
            InvocationContext.builder().build();

    private static ToolExecutionRound round() {
        return new ToolService().startRound(ToolServiceContext.builder().build(), INVOCATION, null);
    }

    @Test
    void start_tool_fails_its_future_for_a_null_call() {
        assertThat(round().startTool(0, null, null, null, Runnable::run))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(IllegalArgumentException.class)
                .withMessageContaining("call");
    }

    @Test
    void complete_async_fails_its_future_for_null_calls() {
        assertThat(round().completeAsync(null))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void execute_tool_on_an_executor_fails_its_future_for_a_null_call() {
        assertThat(round().executeToolAsync(0, null, null, null, Runnable::run))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(IllegalArgumentException.class)
                .withMessageContaining("call");
    }

    @Test
    void start_tool_fails_its_future_for_a_position_the_round_already_has() {
        var call = ToolExecutionRequest.builder()
                .id("1")
                .name("tool")
                .arguments("{}")
                .build();
        var round = round();
        round.startTool(0, call, null, null, Runnable::run);

        assertThat(round.startTool(0, call, null, null, Runnable::run))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(IllegalStateException.class)
                .withMessageContaining("position 0");
    }

    @Test
    void execute_tool_on_an_executor_fails_its_future_and_records_the_call_when_the_executor_throws_an_error() {
        var error = new AssertionError("broken executor");
        Executor throwing = task -> {
            throw error;
        };
        var call = ToolExecutionRequest.builder()
                .id("1")
                .name("tool")
                .arguments("{}")
                .build();
        var round = round();

        assertThat(round.executeToolAsync(0, call, null, null, throwing))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCause(error);
        // the round reports it like a call that threw
        assertThat(round.completeAsync())
                .succeedsWithin(Duration.ofSeconds(5))
                .extracting(outcome -> outcome.firstError().orElse(null))
                .isSameAs(error);
    }

    @Test
    void compensate_collected_round_async_fails_its_future_for_a_null_round() {
        var toolService = new ToolService();
        toolService.compensateOnToolErrors(true);

        assertThat(toolService.compensateCollectedRoundAsync(
                        null,
                        List.of(),
                        toolService.newCompensableExecutionsAccumulator(),
                        true,
                        null,
                        List.of(),
                        INVOCATION,
                        null,
                        null,
                        null))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(NullPointerException.class);
    }
}
