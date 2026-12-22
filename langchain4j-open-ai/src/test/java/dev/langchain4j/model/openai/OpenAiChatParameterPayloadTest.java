package dev.langchain4j.model.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.model.chat.TestStreamingChatResponseHandler;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OpenAiChatParameterPayloadTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_send_per_request_overrides_and_preserve_unspecified_defaults(boolean streaming) throws Exception {
        var defaults = OpenAiChatRequestParameters.builder()
                .modelName("default-model")
                .temperature(0.7)
                .topP(0.9)
                .seed(42)
                .store(true)
                .build();
        var request = ChatRequest.builder()
                .messages(UserMessage.from("Hello"))
                .parameters(OpenAiChatRequestParameters.builder()
                        .modelName("request-model")
                        .temperature(0.0)
                        .frequencyPenalty(0.25)
                        .presencePenalty(-0.5)
                        .maxOutputTokens(32)
                        .stopSequences(List.of("end", "stop"))
                        .seed(0)
                        .store(false)
                        .build())
                .build();

        MockHttpClient client;
        if (streaming) {
            client = new MockHttpClient(List.of(new ServerSentEvent(null, """
                            {"choices":[{"index":0,"delta":{"content":"Hi"},"finish_reason":"stop"}]}
                            """), new ServerSentEvent(null, "[DONE]")));
            var model = OpenAiStreamingChatModel.builder()
                    .apiKey("test-key")
                    .httpClientBuilder(new MockHttpClientBuilder(client))
                    .defaultRequestParameters(defaults)
                    .build();
            var handler = new TestStreamingChatResponseHandler();
            model.chat(request, handler);
            handler.get();
        } else {
            client = new MockHttpClient(
                    SuccessfulHttpResponse.builder().statusCode(200).body("""
                            {"choices":[{"index":0,"message":{"role":"assistant","content":"Hi"},"finish_reason":"stop"}]}
                            """).build());
            OpenAiChatModel.builder()
                    .apiKey("test-key")
                    .httpClientBuilder(new MockHttpClientBuilder(client))
                    .defaultRequestParameters(defaults)
                    .build()
                    .chat(request);
        }

        Map<String, Object> body = new ObjectMapper().readValue(client.request().body(), new TypeReference<>() {});
        assertThat(body)
                .containsEntry("model", "request-model")
                .containsEntry("temperature", 0.0)
                .containsEntry("top_p", 0.9)
                .containsEntry("frequency_penalty", 0.25)
                .containsEntry("presence_penalty", -0.5)
                .containsEntry("max_tokens", 32)
                .containsEntry("stop", List.of("end", "stop"))
                .containsEntry("seed", 0)
                .containsEntry("store", false);
    }

    @Test
    void should_reject_top_k_before_sending_a_request() {
        var client = new MockHttpClient();
        var model = OpenAiChatModel.builder()
                .apiKey("test-key")
                .httpClientBuilder(new MockHttpClientBuilder(client))
                .modelName("test-model")
                .build();
        var request = ChatRequest.builder()
                .messages(UserMessage.from("Hello"))
                .parameters(ChatRequestParameters.builder().topK(3).build())
                .build();

        assertThatThrownBy(() -> model.chat(request))
                .isInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("topK");
        assertThat(client.requests()).isEmpty();
    }
}
