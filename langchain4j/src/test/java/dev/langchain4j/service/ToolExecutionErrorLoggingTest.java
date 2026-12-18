package dev.langchain4j.service;

import static dev.langchain4j.service.AiServiceTokenStreamEarlyFailuresTest.captureErrorLog;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * Without a configured {@code ToolExecutionErrorHandler}, a tool failure in a blocking or {@link TokenStream} call is
 * sent to the LLM, and logged at WARN so that the developer sees which tool failed. These tests go through the AI
 * Service, because the handler that runs is the one of the tool loop, not the one of the tool service.
 */
// Swaps System.err to read the log, which is process-wide. @Isolated already runs the class alone.
@Isolated
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolExecutionErrorLoggingTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final AiMessage CALL = AiMessage.from(toolCall("boom", Map.of()));
    private static final AiMessage ANSWER = AiMessage.from("done");

    interface Assistant {
        String chat(String message);

        TokenStream stream(String message);
    }

    static class Tools {
        @Tool
        String boom() {
            throw new IllegalStateException("tool-failure-marker");
        }
    }

    private String blockingLog(boolean customHandler) {
        var builder = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(CALL, ANSWER))
                .tools(new Tools());
        if (customHandler) {
            builder.toolExecutionErrorHandler((error, context) -> ToolErrorHandlerResult.text("handled"));
        }
        var assistant = builder.build();
        return captureErrorLog(() -> assertThat(assistant.chat("hi")).isEqualTo("done"));
    }

    private String streamLog() {
        var assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(CALL, ANSWER))
                .tools(new Tools())
                .build();
        return captureErrorLog(() -> {
            var completed = new CompletableFuture<Void>();
            assistant
                    .stream("hi")
                    .onPartialResponse(ignored -> {})
                    .onCompleteResponse(ignored -> completed.complete(null))
                    .onError(completed::completeExceptionally)
                    .start();
            assertThat(completed).succeedsWithin(TIMEOUT);
        });
    }

    @Test
    void a_blocking_call_logs_the_tool_failure_at_warn() {
        assertThat(blockingLog(false))
                .contains("WARN")
                .contains("Tool 'boom' execution failed")
                .contains("tool-failure-marker");
    }

    @Test
    void a_token_stream_logs_the_tool_failure_at_warn() {
        assertThat(streamLog())
                .contains("WARN")
                .contains("Tool 'boom' execution failed")
                .contains("tool-failure-marker");
    }

    @Test
    void a_custom_handler_silences_the_log() {
        assertThat(blockingLog(true)).doesNotContain("tool-failure-marker");
    }
}
