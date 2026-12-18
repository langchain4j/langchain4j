package dev.langchain4j.service;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Before the tool loop was shared, a negative {@code maxToolCallingRoundTrips} never counted down to zero, so it
 * meant "no limit". Applications that rely on it must keep working.
 */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NegativeRoundLimitTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final AiMessage CALL = AiMessage.from(toolCall("lookup", Map.of()));
    private static final AiMessage ANSWER = AiMessage.from("done");

    interface Assistant {
        String chat(String message);

        TokenStream stream(String message);
    }

    private final AtomicInteger lookups = new AtomicInteger();

    private class Tools {
        @Tool
        String lookup() {
            lookups.incrementAndGet();
            return "found";
        }
    }

    @Test
    void a_blocking_call_with_a_negative_limit_is_not_limited() {
        var assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(CALL, CALL, CALL, ANSWER))
                .maxToolCallingRoundTrips(-1)
                .tools(new Tools())
                .build();

        assertThat(assistant.chat("hi")).isEqualTo("done");

        assertThat(lookups).hasValue(3);
    }

    @Test
    void a_token_stream_with_a_negative_limit_is_not_limited() {
        var assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(CALL, CALL, CALL, ANSWER))
                .maxToolCallingRoundTrips(-1)
                .tools(new Tools())
                .build();
        var completed = new CompletableFuture<Void>();

        assistant
                .stream("hi")
                .onPartialResponse(ignored -> {})
                .onCompleteResponse(ignored -> completed.complete(null))
                .onError(completed::completeExceptionally)
                .start();

        assertThat(completed).succeedsWithin(TIMEOUT);
        assertThat(lookups).hasValue(3);
    }

    @Test
    void a_limit_of_zero_still_rejects_the_first_tool_call() {
        var assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(CALL, ANSWER))
                .maxToolCallingRoundTrips(0)
                .tools(new Tools())
                .build();

        assertThatThrownBy(() -> assistant.chat("hi"))
                .hasMessageContaining("exceeded 0 tool calling round trips");

        assertThat(lookups).hasValue(0);
    }

    @Test
    void building_without_a_tool_loop_runner_fails_with_a_clear_message() {
        var builder = AiServices.builder(Assistant.class).chatModel(MockChatModel.thatResponds(ANSWER));
        builder.context.toolLoopRunner = null;

        assertThatThrownBy(builder::build).hasMessageContaining("toolLoopRunner");
    }
}
