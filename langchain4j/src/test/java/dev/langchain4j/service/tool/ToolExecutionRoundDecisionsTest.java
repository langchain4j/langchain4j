package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import org.junit.jupiter.api.Test;

class ToolExecutionRoundDecisionsTest {

    static final ToolExecutionRequest CALL = ToolExecutionRequest.builder()
            .name("transfer")
            .arguments("{\"to\":\"Bob\",\"amount\":5}")
            .build();

    static ToolExecutionRound round() {
        return new ToolService()
                .startRound(
                        ToolServiceContext.Empty.INSTANCE,
                        InvocationContext.builder()
                                .interfaceName("Assistant")
                                .methodName("chat")
                                .build(),
                        null);
    }

    @Test
    void of_two_equal_calls_one_not_run_and_one_run_neither_runs() {
        // equal calls without ids cannot be told apart: a rejection must not be overwritten by an approval
        ToolExecutionRound round = round();

        round.decide(CALL, ToolExecutionRound.DecidedCall.notRun(CALL, "Only once."));
        round.decide(CALL, ToolExecutionRound.DecidedCall.run(CALL));

        assertThat(round.isNotRun(CALL)).isTrue();
    }

    @Test
    void the_order_of_the_decisions_does_not_matter() {
        ToolExecutionRound round = round();

        round.decide(CALL, ToolExecutionRound.DecidedCall.run(CALL));
        round.decide(CALL, ToolExecutionRound.DecidedCall.notRun(CALL, "Only once."));

        assertThat(round.isNotRun(CALL)).isTrue();
    }
}
