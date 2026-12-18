package dev.langchain4j.model.mistralai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.TestStreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class MistralAiChatModelCachedTokensTest {

    private static final String MODEL = "mistral-small-latest";

    static Stream<Arguments> usages() {
        return Stream.of(
                Arguments.of(
                        "{\"prompt_tokens\":1200,\"completion_tokens\":20,\"total_tokens\":1220,\"prompt_tokens_details\":{\"cached_tokens\":1024}}",
                        1024),
                Arguments.of(
                        "{\"prompt_tokens\":1200,\"completion_tokens\":20,\"total_tokens\":1220,\"num_cached_tokens\":512}",
                        512),
                Arguments.of(
                        "{\"prompt_tokens\":1200,\"completion_tokens\":20,\"total_tokens\":1220,\"num_cached_tokens\":512,\"prompt_tokens_details\":{\"cached_tokens\":1024}}",
                        1024),
                Arguments.of("{\"prompt_tokens\":1200,\"completion_tokens\":20,\"total_tokens\":1220}", null));
    }

    @ParameterizedTest
    @MethodSource("usages")
    void should_return_cached_tokens(String usage, Integer expectedCachedTokens) {
        ChatResponse response = chat(usage);

        assertThat(response.tokenUsage()).isEqualTo(tokenUsage(expectedCachedTokens));
    }

    @ParameterizedTest
    @MethodSource("usages")
    void should_return_cached_tokens_when_streaming(String usage, Integer expectedCachedTokens) {
        ChatResponse response = streamingChat(usage);

        assertThat(response.tokenUsage()).isEqualTo(tokenUsage(expectedCachedTokens));
    }

    private static MistralAiTokenUsage tokenUsage(Integer cachedTokens) {
        return MistralAiTokenUsage.builder()
                .inputTokenCount(1200)
                .outputTokenCount(20)
                .totalTokenCount(1220)
                .cachedTokens(cachedTokens)
                .build();
    }

    private static ChatResponse chat(String usage) {
        String body =
                "{\"id\":\"abc123\",\"object\":\"chat.completion\",\"model\":\"%s\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"Hello\"},\"finish_reason\":\"stop\"}],\"usage\":%s}"
                        .formatted(MODEL, usage);
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(
                SuccessfulHttpResponse.builder().statusCode(200).body(body).build());

        ChatModel model = MistralAiChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .apiKey("test-api-key")
                .modelName(MODEL)
                .build();

        return model.chat(UserMessage.from("Hi"));
    }

    private static ChatResponse streamingChat(String usage) {
        List<ServerSentEvent> events = List.of(
                new ServerSentEvent(
                        null,
                        "{\"id\":\"abc123\",\"model\":\"%s\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello\"}}]}"
                                .formatted(MODEL)),
                new ServerSentEvent(
                        null,
                        "{\"id\":\"abc123\",\"model\":\"%s\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\"},\"finish_reason\":\"stop\"}],\"usage\":%s}"
                                .formatted(MODEL, usage)),
                new ServerSentEvent(null, "[DONE]"));

        StreamingChatModel model = MistralAiStreamingChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(MockHttpClient.thatAlwaysResponds(events)))
                .apiKey("test-api-key")
                .modelName(MODEL)
                .build();

        TestStreamingChatResponseHandler handler = new TestStreamingChatResponseHandler();
        model.chat("Hi", handler);
        return handler.get();
    }
}
