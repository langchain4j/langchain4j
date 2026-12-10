package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
    void each_of_two_equal_calls_keeps_its_own_decision() {
        ToolExecutionRequest equalCall = CALL.toBuilder().build();
        ToolExecutionRound round = round();

        round.decide(0, CALL, ToolExecutionRound.DecidedCall.notRun(CALL, "Only once."));
        round.decide(1, equalCall, ToolExecutionRound.DecidedCall.run(equalCall));

        assertThat(round.isNotRun(0)).isTrue();
        assertThat(round.isNotRun(1)).isFalse();
    }

    @Test
    void the_same_call_object_twice_is_two_calls() {
        ToolExecutionRound round = round();

        round.decide(0, CALL, ToolExecutionRound.DecidedCall.run(CALL));
        round.decide(1, CALL, ToolExecutionRound.DecidedCall.notRun(CALL, "Only once."));

        assertThat(round.isNotRun(0)).isFalse();
        assertThat(round.isNotRun(1)).isTrue();
    }

    @Test
    void a_position_the_round_has_no_call_at_is_not_a_call_that_does_not_run() {
        assertThat(round().isNotRun(0)).isFalse();
    }

    @Test
    void a_position_holds_one_call() {
        ToolExecutionRound round = round();
        round.decide(0, CALL, ToolExecutionRound.DecidedCall.run(CALL));
        ToolExecutionRequest otherCall = CALL.toBuilder().arguments("{\"to\":\"Alice\",\"amount\":5}").build();

        assertThatThrownBy(() -> round.decide(0, otherCall, ToolExecutionRound.DecidedCall.run(otherCall)))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageContaining("position 0");
    }
}
