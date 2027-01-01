package dev.langchain4j.model.anthropic;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.model.chat.TestStreamingChatResponseHandler;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.ResponseFormatType;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AnthropicEffortTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    // language=json
    private static final String RESPONSE_BODY = """
            {
              "id": "msg_123",
              "type": "message",
              "role": "assistant",
              "model": "claude-opus-5-5",
              "content": [{"type": "text", "text": "{\\"city\\": \\"Paris\\"}"}],
              "stop_reason": "end_turn",
              "usage": {"input_tokens": 10, "output_tokens": 5}
            }
            """;

    private static final ResponseFormat CITY_RESPONSE_FORMAT = ResponseFormat.builder()
            .type(ResponseFormatType.JSON)
            .jsonSchema(JsonSchema.builder()
                    .name("City")
                    .rootElement(JsonObjectSchema.builder()
                            .addStringProperty("city")
                            .required("city")
                            .build())
                    .build())
            .build();

    private final MockHttpClient httpClient = new MockHttpClient(SuccessfulHttpResponse.builder()
            .statusCode(200)
            .headers(Map.of("content-type", List.of("application/json")))
            .body(RESPONSE_BODY)
            .build());

    @Test
    void should_send_effort_in_output_config() throws Exception {
        AnthropicChatModel model = modelBuilder().effort("low").build();

        model.chat(request());

        assertThat(lastRequestBody().get("output_config").toString()).isEqualTo("{\"effort\":\"low\"}");
    }

    @Test
    void should_send_effort_and_response_format_in_one_output_config() throws Exception {
        AnthropicChatModel model = modelBuilder().effort("high").build();

        model.chat(ChatRequest.builder()
                .messages(UserMessage.from("What is the capital of France?"))
                .responseFormat(CITY_RESPONSE_FORMAT)
                .build());

        assertThat(httpClient.request().body()).containsOnlyOnce("\"output_config\"");
        JsonNode outputConfig = lastRequestBody().get("output_config");
        assertThat(outputConfig.get("effort").asText()).isEqualTo("high");
        assertThat(outputConfig.get("format").get("type").asText()).isEqualTo("json_schema");
        assertThat(outputConfig.get("format").get("schema").get("properties").has("city"))
                .isTrue();
    }

    @Test
    void should_send_only_response_format_in_output_config_when_effort_is_not_set() throws Exception {
        AnthropicChatModel model = modelBuilder().build();

        model.chat(ChatRequest.builder()
                .messages(UserMessage.from("What is the capital of France?"))
                .responseFormat(CITY_RESPONSE_FORMAT)
                .build());

        JsonNode outputConfig = lastRequestBody().get("output_config");
        assertThat(outputConfig.has("effort")).isFalse();
        assertThat(outputConfig.get("format").get("type").asText()).isEqualTo("json_schema");
    }

    @Test
    void should_not_send_output_config_when_neither_effort_nor_response_format_is_set() {
        AnthropicChatModel model = modelBuilder().build();

        model.chat(request());

        assertThat(httpClient.request().body()).doesNotContain("output_config");
    }

    @Test
    void should_override_effort_per_request() throws Exception {
        AnthropicChatModel model = modelBuilder().effort("low").build();

        model.chat(ChatRequest.builder()
                .messages(UserMessage.from("Hi"))
                .parameters(
                        AnthropicChatRequestParameters.builder().effort("max").build())
                .build());

        assertThat(lastRequestBody().get("output_config").toString()).isEqualTo("{\"effort\":\"max\"}");
    }

    @Test
    void should_fall_back_to_model_effort_when_request_does_not_set_it() throws Exception {
        AnthropicChatModel model = modelBuilder().effort("medium").build();

        model.chat(ChatRequest.builder()
                .messages(UserMessage.from("Hi"))
                .parameters(AnthropicChatRequestParameters.builder()
                        .userId("user-1")
                        .build())
                .build());

        assertThat(lastRequestBody().get("output_config").toString()).isEqualTo("{\"effort\":\"medium\"}");
    }

    @Test
    void should_configure_effort_via_default_request_parameters() throws Exception {
        AnthropicChatModel model = modelBuilder()
                .defaultRequestParameters(
                        AnthropicChatRequestParameters.builder().effort("xhigh").build())
                .build();

        assertThat(model.defaultRequestParameters())
                .isInstanceOfSatisfying(
                        AnthropicChatRequestParameters.class,
                        parameters -> assertThat(parameters.effort()).isEqualTo("xhigh"));

        model.chat(request());

        assertThat(lastRequestBody().get("output_config").toString()).isEqualTo("{\"effort\":\"xhigh\"}");
    }

    @Test
    void should_send_effort_from_streaming_model() throws Exception {
        MockHttpClient streamingHttpClient = MockHttpClient.thatAlwaysResponds(List.of(
                new ServerSentEvent(
                        "message_start",
                        "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_123\",\"type\":\"message\","
                                + "\"role\":\"assistant\",\"model\":\"claude-opus-5-5\","
                                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}"),
                new ServerSentEvent("message_stop", "{\"type\":\"message_stop\"}")));
        AnthropicStreamingChatModel model = AnthropicStreamingChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(streamingHttpClient))
                .apiKey("test-key")
                .modelName("claude-opus-5-5")
                .effort("low")
                .build();

        TestStreamingChatResponseHandler handler = new TestStreamingChatResponseHandler();
        model.chat(
                ChatRequest.builder()
                        .messages(UserMessage.from("What is the capital of France?"))
                        .responseFormat(CITY_RESPONSE_FORMAT)
                        .build(),
                handler);
        assertThat(handler.get()).isNotNull();

        assertThat(streamingHttpClient.request().body()).containsOnlyOnce("\"output_config\"");
        JsonNode outputConfig =
                OBJECT_MAPPER.readTree(streamingHttpClient.request().body()).get("output_config");
        assertThat(outputConfig.get("effort").asText()).isEqualTo("low");
        assertThat(outputConfig.get("format").get("type").asText()).isEqualTo("json_schema");
    }

    private AnthropicChatModel.AnthropicChatModelBuilder modelBuilder() {
        return AnthropicChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("claude-opus-5-5");
    }

    private static ChatRequest request() {
        return ChatRequest.builder().messages(UserMessage.from("Hi")).build();
    }

    private JsonNode lastRequestBody() throws Exception {
        return OBJECT_MAPPER.readTree(httpClient.request().body());
    }
}
