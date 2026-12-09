package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import java.util.List;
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
    void each_of_two_equal_calls_keeps_its_own_decision() {
        ToolExecutionRequest equalCall = CALL.toBuilder().build();
        ToolExecutionRound round = round();

        round.decide(0, CALL, ToolExecutionRound.DecidedCall.notRun(CALL, "Only once."));
        round.decide(1, equalCall, ToolExecutionRound.DecidedCall.run(equalCall));

        assertThat(round.isNotRun(CALL)).isTrue();
        assertThat(round.isNotRun(equalCall)).isFalse();
    }

    @Test
    void the_same_call_object_twice_is_two_calls_in_the_order_of_the_llm() {
        ToolExecutionRound round = round();
        round.decide(0, CALL, ToolExecutionRound.DecidedCall.run(CALL));
        round.decide(1, CALL, ToolExecutionRound.DecidedCall.notRun(CALL, "Only once."));

        assertThat(round.positionToExecute(CALL)).isZero();
        assertThat(round.positionToExecute(CALL)).isEqualTo(1);
        assertThat(round.positionsOf(List.of(CALL, CALL))).containsExactly(0, 1);
    }

    @Test
    void a_call_the_round_does_not_know_gets_the_next_position() {
        ToolExecutionRound round = round();

        assertThat(round.positionToExecute(CALL)).isZero();
        assertThat(round.positionToExecute(CALL.toBuilder().build())).isEqualTo(1);
        assertThat(round.positionsOf(List.of(CALL, CALL, CALL))).containsExactly(0, 1, -1);
    }
}
