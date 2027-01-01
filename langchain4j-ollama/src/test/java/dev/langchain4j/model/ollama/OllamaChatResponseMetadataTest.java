package dev.langchain4j.model.ollama;

import static dev.langchain4j.model.output.FinishReason.STOP;
import static dev.langchain4j.model.output.FinishReason.TOOL_EXECUTION;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.model.chat.TestStreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class OllamaChatResponseMetadataTest {

    private static final String RESPONSE = """
            {
              "model": "llama3",
              "created_at": "2026-01-02T03:04:05.123456789Z",
              "message": {"role": "assistant", "content": "Hello"},
              "done": true, "done_reason": "stop",
              "total_duration": 5200000001, "load_duration": 0,
              "prompt_eval_count": 13, "prompt_eval_cached_count": 8,
              "prompt_eval_duration": 12003, "eval_count": 2, "eval_duration": 75011
            }
            """;

    @Test
    void should_expose_server_timings_and_cached_tokens() {
        ChatResponse response = chat(RESPONSE);

        assertThat(response.aiMessage().text()).isEqualTo("Hello");
        assertThat(response.finishReason()).isEqualTo(STOP);
        assertMetadata(response);
    }

    @Test
    void should_use_the_terminal_event_for_streaming_statistics() {
        ChatResponse response = stream("""
                {"model":"llama3","created_at":"2026-01-02T03:04:04Z",
                 "message":{"role":"assistant","content":"Hi! "},"done":false}
                """, RESPONSE);

        assertThat(response.aiMessage().text()).isEqualTo("Hi! Hello");
        assertThat(response.finishReason()).isEqualTo(STOP);
        assertMetadata(response);
    }

    @Test
    void should_preserve_metadata_for_streamed_tool_calls() {
        ChatResponse response = stream("""
                {"model":"llama3","message":{"role":"assistant","tool_calls":[
                  {"function":{"name":"weather","arguments":{}}}
                ]},"done":false}
                """, """
                {"message":{"role":"assistant","content":""},"done":true,"done_reason":"stop",
                 "total_duration":42,"prompt_eval_cached_count":0}
                """);

        assertThat(response.finishReason()).isEqualTo(TOOL_EXECUTION);
        assertThat(response.modelName()).isEqualTo("llama3");
        assertThat(response.tokenUsage()).isNull();
        OllamaChatResponseMetadata metadata = (OllamaChatResponseMetadata) response.metadata();
        assertThat(metadata.totalDuration()).isEqualTo(Duration.ofNanos(42));
        assertThat(metadata.promptEvalCachedCount()).isZero();
        assertThat(metadata.loadDuration()).isNull();
    }

    @Test
    void should_leave_missing_statistics_absent() {
        ChatResponse response = chat("""
                {"model":"llama3","message":{"role":"assistant","content":"Hi"},"done":true}
                """);

        OllamaChatResponseMetadata metadata = (OllamaChatResponseMetadata) response.metadata();
        assertThat(metadata.createdAt()).isNull();
        assertThat(metadata.totalDuration()).isNull();
        assertThat(metadata.loadDuration()).isNull();
        assertThat(metadata.promptEvalCachedCount()).isNull();
        assertThat(metadata.promptEvalDuration()).isNull();
        assertThat(metadata.evalDuration()).isNull();
        assertThat(metadata.tokenUsage()).isEqualTo(new TokenUsage());
    }

    @Test
    void should_preserve_metadata_when_rebuilding_the_response() {
        OllamaChatResponseMetadata metadata =
                (OllamaChatResponseMetadata) chat(RESPONSE).metadata();

        assertThat(metadata.toBuilder().build()).isEqualTo(metadata).hasSameHashCodeAs(metadata);
        assertThat(metadata.toBuilder().totalDuration(Duration.ZERO).build()).isNotEqualTo(metadata);
    }

    private static void assertMetadata(ChatResponse response) {
        OllamaChatResponseMetadata metadata = (OllamaChatResponseMetadata) response.metadata();
        assertThat(metadata.modelName()).isEqualTo("llama3");
        assertThat(metadata.tokenUsage()).isEqualTo(new TokenUsage(13, 2));
        assertThat(metadata.createdAt()).isEqualTo("2026-01-02T03:04:05.123456789Z");
        assertThat(metadata.totalDuration()).isEqualTo(Duration.ofNanos(5_200_000_001L));
        assertThat(metadata.loadDuration()).isEqualTo(Duration.ZERO);
        assertThat(metadata.promptEvalCachedCount()).isEqualTo(8);
        assertThat(metadata.promptEvalDuration()).isEqualTo(Duration.ofNanos(12_003));
        assertThat(metadata.evalDuration()).isEqualTo(Duration.ofNanos(75_011));
    }

    private static ChatResponse chat(String json) {
        MockHttpClient client = MockHttpClient.thatAlwaysResponds(
                SuccessfulHttpResponse.builder().statusCode(200).body(json).build());
        OllamaChatModel model = OllamaChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(client))
                .baseUrl("http://localhost:11434")
                .modelName("llama3")
                .build();
        return model.chat(UserMessage.from("Hi"));
    }

    private static ChatResponse stream(String first, String last) {
        MockHttpClient client = MockHttpClient.thatAlwaysResponds(
                List.of(new ServerSentEvent(null, first), new ServerSentEvent(null, last)));
        OllamaStreamingChatModel model = OllamaStreamingChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(client))
                .baseUrl("http://localhost:11434")
                .modelName("llama3")
                .build();
        TestStreamingChatResponseHandler handler = new TestStreamingChatResponseHandler();
        model.chat("Hi", handler);
        return handler.get(Duration.ofSeconds(5));
    }
}
