package dev.langchain4j.exception;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ToolExceptionErrorCodeTest {

    @Test
    void should_carry_64_bit_error_code() {
        ToolExecutionException execution = new ToolExecutionException("boom", 10990201005L);
        ToolArgumentsException arguments = new ToolArgumentsException("bad input", 10990201005L);

        assertThat(execution.errorCodeAsLong()).isEqualTo(10990201005L);
        assertThat(arguments.errorCodeAsLong()).isEqualTo(10990201005L);
        // the legacy Integer accessor truncates out-of-range codes to their low 32 bits
        assertThat(execution.errorCode()).isEqualTo((int) 10990201005L);
        assertThat(arguments.errorCode()).isEqualTo((int) 10990201005L);
    }

    @Test
    void should_carry_64_bit_error_code_with_cause() {
        RuntimeException cause = new RuntimeException("boom");

        assertThat(new ToolExecutionException("boom", cause, 10990201005L).errorCodeAsLong())
                .isEqualTo(10990201005L);
        assertThat(new ToolArgumentsException("bad input", cause, 10990201005L).errorCodeAsLong())
                .isEqualTo(10990201005L);
        assertThat(new ToolExecutionException(cause, 10990201005L).errorCodeAsLong())
                .isEqualTo(10990201005L);
        assertThat(new ToolArgumentsException(cause, 10990201005L).errorCodeAsLong())
                .isEqualTo(10990201005L);
    }

    @Test
    void should_keep_accepting_int_error_codes() {
        assertThat(new ToolExecutionException("boom", 42).errorCode()).isEqualTo(42L);
        assertThat(new ToolArgumentsException("bad input", 42).errorCode()).isEqualTo(42L);
        assertThat(new ToolExecutionException("boom", (Integer) null).errorCode())
                .isNull();
        assertThat(new ToolArgumentsException("bad input", (Integer) null).errorCode())
                .isNull();
    }
}
