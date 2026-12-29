package dev.langchain4j.model.anthropic;

import static dev.langchain4j.data.message.ChatMessageDeserializer.messagesFromJson;
import static dev.langchain4j.data.message.ChatMessageSerializer.messageToJson;
import static dev.langchain4j.data.message.ChatMessageSerializer.messagesToJson;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Users keep chat messages in a {@code ChatMemoryStore}, serialized with {@code ChatMessageSerializer}.
 * The Anthropic models keep what is needed to send thinking back in {@code AiMessage.attributes()},
 * so the attribute keys and values are a stored format: messages stored by an older version must still work.
 * <p>
 * The files in {@code src/test/resources/stored-messages/<version>} were stored by that version
 * from real API responses (see the README there). Never change or regenerate them.
 * When the stored format changes, add a new version directory and keep the old ones.
 * <p>
 * The tests read the stored values from the raw JSON, not through the constants of the main code,
 * so that a renamed key or a changed value fails here.
 */
class AnthropicStoredMessagesCompatibilityTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final String RESPONSE = """
            {
              "id": "msg_1",
              "type": "message",
              "role": "assistant",
              "model": "test-model",
              "content": [{"type": "text", "text": "OK"}],
              "stop_reason": "end_turn",
              "usage": {"input_tokens": 1, "output_tokens": 1}
            }
            """;

    @ParameterizedTest
    @ValueSource(
            strings = {
                "1.25.0/thinking-and-tool-call.json",
                "1.25.0/redacted-thinking.json",
                "1.25.0/thinking-and-web-search.json",
                "1.26.0/thinking-and-tool-call.json",
                "1.26.0/redacted-thinking.json",
                "1.26.0/thinking-and-web-search.json"
            })
    void should_keep_every_stored_value_when_read_and_stored_again(String file) throws Exception {
        // users read the attributes of stored messages (e.g. "server_tool_results"),
        // and a chat memory stores the messages again after every update
        String json = read(file);

        String storedAgain = messagesToJson(messagesFromJson(json));

        assertThat(OBJECT_MAPPER.readTree(storedAgain)).isEqualTo(OBJECT_MAPPER.readTree(json));
    }

    @Test
    void should_send_back_thinking_and_tool_call_stored_by_1_25_0() throws Exception {
        String file = "1.25.0/thinking-and-tool-call.json";
        JsonNode stored = storedAiMessage(file);

        JsonNode sent = sentAssistantContent(file);

        assertThat(sent).isEqualTo(array(
                thinkingBlock(stored.get("thinking"), stored.at("/attributes/thinking_signature")),
                toolUseBlock(stored.at("/toolExecutionRequests/0"))));
    }

    @Test
    void should_send_back_redacted_thinking_stored_by_1_25_0() throws Exception {
        String file = "1.25.0/redacted-thinking.json";
        JsonNode stored = storedAiMessage(file);
        assertThat(stored.at("/attributes/redacted_thinking")).isNotEmpty();

        JsonNode sent = sentAssistantContent(file);

        List<JsonNode> expected = new ArrayList<>();
        for (JsonNode data : stored.at("/attributes/redacted_thinking")) {
            expected.add(object().put("type", "redacted_thinking").set("data", data));
        }
        expected.add(textBlock(stored.get("text")));
        assertThat(sent).isEqualTo(array(expected.toArray(JsonNode[]::new)));
    }

    @Test
    void should_send_back_thinking_and_text_of_web_search_stored_by_1_25_0() throws Exception {
        // 1.25.0 did not store the server tool blocks in a form that can be sent back,
        // so the thinking and the text are sent; the real API accepts this
        String file = "1.25.0/thinking-and-web-search.json";
        JsonNode stored = storedAiMessage(file);
        assertThat(stored.at("/attributes/server_tool_results")).isNotEmpty();

        JsonNode sent = sentAssistantContent(file);

        assertThat(sent).isEqualTo(array(
                thinkingBlock(stored.get("thinking"), stored.at("/attributes/thinking_signature")),
                textBlock(stored.get("text"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.25.0/thinking-and-tool-call.json", "1.26.0/thinking-and-tool-call.json"})
    void should_send_back_stored_tool_result_for_the_stored_tool_call(String file) throws Exception {
        JsonNode stored = OBJECT_MAPPER.readTree(read(file));
        assertThat(stored.get(2).get("type").asText()).isEqualTo("TOOL_EXECUTION_RESULT");

        JsonNode toolResult = sentMessages(file).get(2);

        assertThat(toolResult.get("role").asText()).isEqualTo("user");
        assertThat(toolResult.at("/content/0/type").asText()).isEqualTo("tool_result");
        assertThat(toolResult.at("/content/0/tool_use_id")).isEqualTo(stored.at("/1/toolExecutionRequests/0/id"));
        assertThat(toolResult.at("/content/0/tool_use_id")).isEqualTo(stored.at("/2/id"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "1.26.0/thinking-and-tool-call.json",
                "1.26.0/redacted-thinking.json",
                "1.26.0/thinking-and-web-search.json"
            })
    void should_send_back_content_blocks_exactly_as_stored_by_1_26_0(String file) throws Exception {
        JsonNode stored = storedAiMessage(file);
        assertThat(stored.at("/attributes/content_blocks")).isNotEmpty();

        JsonNode sent = sentAssistantContent(file);

        assertThat(sent).isEqualTo(stored.at("/attributes/content_blocks"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "1.26.0/thinking-and-tool-call.json",
                "1.26.0/redacted-thinking.json",
                "1.26.0/thinking-and-web-search.json"
            })
    void should_store_a_response_in_the_same_format_as_1_26_0(String file) throws Exception {
        // the stored content blocks are the blocks of the API response that the message was made from
        JsonNode stored = storedAiMessage(file);
        ObjectNode response = (ObjectNode) OBJECT_MAPPER.readTree(RESPONSE);
        response.set("content", stored.at("/attributes/content_blocks"));
        if (!stored.get("toolExecutionRequests").isEmpty()) {
            response.put("stop_reason", "tool_use");
        }
        MockHttpClient httpClient = new MockHttpClient(SuccessfulHttpResponse.builder()
                .statusCode(200)
                .body(OBJECT_MAPPER.writeValueAsString(response))
                .build());

        ChatMessage aiMessage = model(httpClient).chat(UserMessage.from("Hi")).aiMessage();

        assertThat(withParsedArguments(OBJECT_MAPPER.readTree(messageToJson(aiMessage))))
                .isEqualTo(withParsedArguments(stored));
    }

    /**
     * The tool call arguments are pretty-printed JSON, with the line separator of the platform,
     * so they are compared as JSON, not as text.
     */
    private static JsonNode withParsedArguments(JsonNode aiMessage) throws IOException {
        ObjectNode copy = aiMessage.deepCopy();
        for (JsonNode toolExecutionRequest : copy.get("toolExecutionRequests")) {
            JsonNode arguments = toolExecutionRequest.get("arguments");
            assertThat(arguments.isTextual()).isTrue();
            ((ObjectNode) toolExecutionRequest).set("arguments", OBJECT_MAPPER.readTree(arguments.asText()));
        }
        return copy;
    }

    private static JsonNode sentAssistantContent(String file) throws IOException {
        JsonNode sentMessages = sentMessages(file);
        assertThat(sentMessages.get(1).get("role").asText()).isEqualTo("assistant");
        return sentMessages.get(1).get("content");
    }

    private static JsonNode sentMessages(String file) throws IOException {
        MockHttpClient httpClient = new MockHttpClient(
                SuccessfulHttpResponse.builder().statusCode(200).body(RESPONSE).build());
        List<ChatMessage> messages = new ArrayList<>(messagesFromJson(read(file)));
        messages.add(UserMessage.from("Thanks."));

        model(httpClient).chat(messages);

        return OBJECT_MAPPER.readTree(httpClient.request().body()).get("messages");
    }

    private static AnthropicChatModel model(MockHttpClient httpClient) {
        return AnthropicChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("test-model")
                .thinkingType("enabled")
                .thinkingBudgetTokens(1024)
                .returnThinking(true)
                .sendThinking(true)
                .returnServerToolResults(true)
                .build();
    }

    private static JsonNode storedAiMessage(String file) throws IOException {
        JsonNode aiMessage = OBJECT_MAPPER.readTree(read(file)).get(1);
        assertThat(aiMessage.get("type").asText()).isEqualTo("AI");
        return aiMessage;
    }

    private static String read(String file) throws IOException {
        try (InputStream in = AnthropicStoredMessagesCompatibilityTest.class.getResourceAsStream(
                "/stored-messages/" + file)) {
            assertThat(in).as(file).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static ObjectNode thinkingBlock(JsonNode thinking, JsonNode signature) {
        assertThat(signature.isTextual()).isTrue();
        return object().put("type", "thinking").put("thinking", thinking.asText()).put("signature", signature.asText());
    }

    private static ObjectNode textBlock(JsonNode text) {
        return object().put("type", "text").put("text", text.asText());
    }

    private static ObjectNode toolUseBlock(JsonNode toolExecutionRequest) throws IOException {
        ObjectNode block = object()
                .put("type", "tool_use")
                .put("id", toolExecutionRequest.get("id").asText())
                .put("name", toolExecutionRequest.get("name").asText());
        block.set("input", OBJECT_MAPPER.readTree(toolExecutionRequest.get("arguments").asText()));
        return block;
    }

    private static ObjectNode object() {
        return OBJECT_MAPPER.createObjectNode();
    }

    private static ArrayNode array(JsonNode... nodes) {
        ArrayNode array = OBJECT_MAPPER.createArrayNode();
        for (JsonNode node : nodes) {
            array.add(node);
        }
        return array;
    }
}
