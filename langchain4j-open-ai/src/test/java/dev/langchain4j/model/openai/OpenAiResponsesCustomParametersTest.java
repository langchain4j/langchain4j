package dev.langchain4j.model.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.model.chat.TestStreamingChatResponseHandler;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OpenAiResponsesCustomParametersTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String MODEL_NAME = "test-model";
    private static final String RESPONSE = """
            {
              "id": "resp_test",
              "model": "test-model",
              "status": "completed",
              "output": [
                {
                  "id": "msg_test",
                  "type": "message",
                  "role": "assistant",
                  "content": [{"type": "output_text", "text": "OK"}]
                }
              ]
            }
            """;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_keep_concurrent_custom_parameters_request_scoped(boolean stream) throws Exception {
        MockHttpClient client = client();
        Function<ChatRequest, ChatResponse> chat = chat(client, stream, OpenAiResponsesChatRequestParameters.EMPTY);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("scenario", "search");
        ChatRequest a = request("A", Map.of("metadata", metadata));

        metadata.put("scenario", "summarize");
        ChatRequest b = request(
                "B",
                Map.of(
                        "metadata",
                        metadata,
                        "store",
                        true,
                        "stream",
                        !stream,
                        "stream_options",
                        Map.of("include_obfuscation", false),
                        "background",
                        true,
                        "temperature",
                        0.9,
                        "model",
                        "not-the-configured-model"));

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<ChatResponse> first = submit(executor, ready, start, chat, a);
            Future<ChatResponse> second = submit(executor, ready, start, chat, b);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS).aiMessage().text()).isEqualTo("OK");
            assertThat(second.get(10, TimeUnit.SECONDS).aiMessage().text()).isEqualTo("OK");
        } finally {
            executor.shutdownNow();
        }
        assertThat(chat.apply(request("C", Map.of())).aiMessage().text()).isEqualTo("OK");

        assertThat(client.requests()).hasSize(3);
        Map<String, JsonNode> bodies = new LinkedHashMap<>();
        for (HttpRequest request : client.requests()) {
            assertThat(request.headers().get("Accept"))
                    .containsExactly(stream ? "text/event-stream" : "application/json");
            JsonNode body = OBJECT_MAPPER.readTree(request.body());
            assertThat(body.path("model").asText()).isEqualTo(MODEL_NAME);
            assertThat(body.get("store").asBoolean()).isFalse();
            assertThat(body.get("stream").asBoolean()).isEqualTo(stream);
            assertThat(body.has("stream_options")).isFalse();
            assertThat(body.has("background")).isFalse();
            assertThat(body.has("temperature")).isFalse();
            bodies.put(body.at("/input/0/content/0/text").asText(), body);
        }
        assertThat(bodies).containsOnlyKeys("A", "B", "C");
        assertThat(bodies.get("A").get("metadata")).isEqualTo(OBJECT_MAPPER.readTree("""
                {"scenario":"search"}
                """));
        assertThat(bodies.get("B").get("metadata")).isEqualTo(OBJECT_MAPPER.readTree("""
                {"scenario":"summarize"}
                """));
        assertThat(bodies.get("C").has("metadata")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_inherit_defaults_or_replace_them_with_request_parameters(boolean stream) throws Exception {
        MockHttpClient client = client();
        OpenAiResponsesChatRequestParameters defaults = OpenAiResponsesChatRequestParameters.builder()
                .customParameters(
                        Map.of("metadata", Map.of("scenario", "default"), "instructions", "Default instruction"))
                .build();
        Function<ChatRequest, ChatResponse> chat = chat(client, stream, defaults);

        chat.apply(request("default", Map.of()));
        chat.apply(request("override", Map.of("metadata", Map.of("other", "value"))));
        chat.apply(request("default again", Map.of()));

        assertThat(client.requests()).hasSize(3);
        JsonNode defaultMetadata = OBJECT_MAPPER.readTree("""
                {"scenario":"default"}
                """);
        JsonNode firstBody = OBJECT_MAPPER.readTree(client.requests().get(0).body());
        JsonNode overriddenBody =
                OBJECT_MAPPER.readTree(client.requests().get(1).body());
        JsonNode thirdBody = OBJECT_MAPPER.readTree(client.requests().get(2).body());
        assertThat(firstBody.get("metadata")).isEqualTo(defaultMetadata);
        assertThat(firstBody.path("instructions").asText()).isEqualTo("Default instruction");
        assertThat(overriddenBody.get("metadata")).isEqualTo(OBJECT_MAPPER.readTree("""
                {"other":"value"}
                """));
        assertThat(overriddenBody.has("instructions")).isFalse();
        assertThat(thirdBody.get("metadata")).isEqualTo(defaultMetadata);
        assertThat(thirdBody.path("instructions").asText()).isEqualTo("Default instruction");
    }

    @Test
    void should_copy_custom_parameters_and_include_them_in_equality() {
        Map<String, Object> customParameters = new LinkedHashMap<>();
        Map<String, Object> nested = new LinkedHashMap<>();
        List<String> list = new ArrayList<>(List.of("search"));
        nested.put("list", list);
        customParameters.put("metadata", nested);
        OpenAiResponsesChatRequestParameters parameters = OpenAiResponsesChatRequestParameters.builder()
                .customParameters(customParameters)
                .build();
        OpenAiResponsesChatRequestParameters same = OpenAiResponsesChatRequestParameters.builder()
                .customParameters(Map.of("metadata", Map.of("list", List.of("search"))))
                .build();

        customParameters.clear();
        nested.clear();
        list.set(0, "different");

        assertThat(parameters.customParameters()).containsExactlyEntriesOf(same.customParameters());
        Map<?, ?> actualNested = (Map<?, ?>) parameters.customParameters().get("metadata");
        assertThatThrownBy(() -> parameters.customParameters().clear())
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(actualNested::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(((List<?>) actualNested.get("list"))::clear)
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(parameters).isEqualTo(same).hasSameHashCodeAs(same);
        assertThat(parameters).isNotEqualTo(OpenAiResponsesChatRequestParameters.EMPTY);
    }

    @Test
    void should_reject_java_values_outside_the_json_value_contract() {
        assertThatThrownBy(() -> OpenAiResponsesChatRequestParameters.builder()
                        .customParameters(Map.of("sample", new byte[] {1, 2}))
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be JSON values");

        assertThatThrownBy(() -> OpenAiResponsesChatRequestParameters.builder()
                        .customParameters(Map.of("sample", Map.of(1, "value")))
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("keys must be strings");
    }

    private static Future<ChatResponse> submit(
            ExecutorService executor,
            CountDownLatch ready,
            CountDownLatch start,
            Function<ChatRequest, ChatResponse> chat,
            ChatRequest request) {
        return executor.submit(() -> {
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting to start concurrent requests");
            }
            return chat.apply(request);
        });
    }

    private static MockHttpClient client() {
        SuccessfulHttpResponse response =
                SuccessfulHttpResponse.builder().statusCode(200).body(RESPONSE).build();
        ServerSentEvent event =
                new ServerSentEvent(null, "{\"type\":\"response.completed\",\"response\":" + RESPONSE + "}");
        return MockHttpClient.thatAlwaysResponds(response, List.of(event));
    }

    private static Function<ChatRequest, ChatResponse> chat(
            MockHttpClient client, boolean stream, OpenAiResponsesChatRequestParameters defaults) {
        if (stream) {
            OpenAiResponsesStreamingChatModel model = OpenAiResponsesStreamingChatModel.builder()
                    .apiKey("test-key")
                    .modelName(MODEL_NAME)
                    .httpClientBuilder(new MockHttpClientBuilder(client))
                    .defaultRequestParameters(defaults)
                    .build();
            return request -> {
                TestStreamingChatResponseHandler handler = new TestStreamingChatResponseHandler();
                model.chat(request, handler);
                return handler.get(Duration.ofSeconds(5));
            };
        }

        OpenAiResponsesChatModel model = OpenAiResponsesChatModel.builder()
                .apiKey("test-key")
                .modelName(MODEL_NAME)
                .httpClientBuilder(new MockHttpClientBuilder(client))
                .defaultRequestParameters(defaults)
                .build();
        return model::chat;
    }

    private static ChatRequest request(String message, Map<String, Object> customParameters) {
        return ChatRequest.builder()
                .messages(UserMessage.from(message))
                .parameters(OpenAiResponsesChatRequestParameters.builder()
                        .store(false)
                        .customParameters(customParameters)
                        .build())
                .build();
    }
}
