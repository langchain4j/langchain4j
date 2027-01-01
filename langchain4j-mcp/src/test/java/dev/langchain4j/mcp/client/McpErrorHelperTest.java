package dev.langchain4j.mcp.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import org.junit.jupiter.api.Test;

/**
 * Errors of the protocol operations (initialize, list tools, ...) surface as {@link McpException},
 * so the exception must carry the error code the server actually sent.
 */
class McpErrorHelperTest {

    @Test
    void should_carry_64_bit_error_code() {
        String response = """
                {
                  "jsonrpc": "2.0",
                  "id": 1,
                  "error": {
                    "code": 10990201005,
                    "message": "moderation rejected the request"
                  }
                }
                """;

        Throwable thrown = catchThrowable(() -> McpErrorHelper.checkForErrors(response));

        assertThat(thrown).isInstanceOf(McpException.class);
        assertThat(((McpException) thrown).errorCodeAsLong()).isEqualTo(10990201005L);
        assertThat(((McpException) thrown).errorCode()).isEqualTo((int) 10990201005L);
        assertThat(thrown).hasMessage("Code: 10990201005, message: moderation rejected the request");
    }

    @Test
    void should_carry_int_error_code() {
        String response = """
                {
                  "jsonrpc": "2.0",
                  "id": 1,
                  "error": {"code": -32001, "message": "no such tool"}
                }
                """;

        Throwable thrown = catchThrowable(() -> McpErrorHelper.checkForErrors(response));

        assertThat(thrown).isInstanceOf(McpException.class);
        assertThat(((McpException) thrown).errorCode()).isEqualTo(-32001);
        assertThat(((McpException) thrown).errorCodeAsLong()).isEqualTo(-32001L);
    }
}
