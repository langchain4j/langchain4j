package dev.langchain4j.service.guardrail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.service.tool.ToolExecutionResult;
import org.junit.jupiter.api.Test;

class GuardedToolInputTest {

    private static final ToolExecutionRequest CALL = ToolExecutionRequest.builder()
            .id("1")
            .name("sendEmail")
            .arguments("{\"to\":\"bob@example.com\"}")
            .build();

    @Test
    void passed() {
        GuardedToolInput input = GuardedToolInput.passed(CALL);

        assertThat(input.passed()).isTrue();
        assertThat(input.toolExecutionRequest()).isSameAs(CALL);
        assertThat(input.failure()).isNull();
    }

    @Test
    void rejected_takes_the_request_of_the_failure() {
        GuardedToolExecution failure = GuardedToolExecution.builder()
                .toolExecutionRequest(CALL)
                .result(ToolExecutionResult.builder()
                        .isError(true)
                        .resultText("Not allowed")
                        .build())
                .build();

        GuardedToolInput input = GuardedToolInput.rejected(failure);

        assertThat(input.passed()).isFalse();
        assertThat(input.toolExecutionRequest()).isSameAs(CALL);
        assertThat(input.failure()).isSameAs(failure);
    }

    @Test
    void equal_when_the_request_and_the_failure_are_equal() {
        ToolExecutionRequest sameCall = CALL.toBuilder().build();
        GuardedToolExecution failure = GuardedToolExecution.builder()
                .toolExecutionRequest(CALL)
                .result(ToolExecutionResult.builder().isError(true).resultText("No").build())
                .build();

        assertThat(GuardedToolInput.passed(CALL))
                .isEqualTo(GuardedToolInput.passed(sameCall))
                .hasSameHashCodeAs(GuardedToolInput.passed(sameCall))
                .isNotEqualTo(GuardedToolInput.rejected(failure));
        assertThat(GuardedToolInput.rejected(failure)).isEqualTo(GuardedToolInput.rejected(failure));
    }

    @Test
    void fails_on_null() {
        assertThatThrownBy(() -> GuardedToolInput.passed(null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolExecutionRequest cannot be null");
        assertThatThrownBy(() -> GuardedToolInput.rejected(null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("failure cannot be null");
    }
}
