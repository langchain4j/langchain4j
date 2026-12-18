package dev.langchain4j.exception;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ToolExceptionErrorCodeTest {

    @Test
    void toolExecutionException_should_support_32_bit_and_64_bit_error_codes() {
        ToolExecutionException noCode = new ToolExecutionException("boom");
        assertThat(noCode.errorCode()).isNull();
        assertThat(noCode.errorCodeAsLong()).isNull();

        ToolExecutionException intCode = new ToolExecutionException("invalid", -32603);
        assertThat(intCode.errorCode()).isEqualTo(-32603);
        assertThat(intCode.errorCodeAsLong()).isEqualTo(-32603L);

        ToolExecutionException boxedIntCode = new ToolExecutionException("boxed", Integer.valueOf(42));
        assertThat(boxedIntCode.errorCode()).isEqualTo(42);
        assertThat(boxedIntCode.errorCodeAsLong()).isEqualTo(42L);

        ToolExecutionException longCode = new ToolExecutionException("moderation", 10990201005L);
        assertThat(longCode.errorCode()).isNull();
        assertThat(longCode.errorCodeAsLong()).isEqualTo(10990201005L);

        Throwable cause = new IllegalStateException("root");
        ToolExecutionException withCauseAndLongCode =
                new ToolExecutionException("moderation", cause, Long.MIN_VALUE);
        assertThat(withCauseAndLongCode.getCause()).isSameAs(cause);
        assertThat(withCauseAndLongCode.errorCode()).isNull();
        assertThat(withCauseAndLongCode.errorCodeAsLong()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void toolArgumentsException_should_support_32_bit_and_64_bit_error_codes() {
        ToolArgumentsException noCode = new ToolArgumentsException("bad args");
        assertThat(noCode.errorCode()).isNull();
        assertThat(noCode.errorCodeAsLong()).isNull();

        ToolArgumentsException intCode = new ToolArgumentsException("invalid params", -32602);
        assertThat(intCode.errorCode()).isEqualTo(-32602);
        assertThat(intCode.errorCodeAsLong()).isEqualTo(-32602L);

        ToolArgumentsException longCode = new ToolArgumentsException("vendor code", 10990201005L);
        assertThat(longCode.errorCode()).isNull();
        assertThat(longCode.errorCodeAsLong()).isEqualTo(10990201005L);
    }
}
