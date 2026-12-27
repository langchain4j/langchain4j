package dev.langchain4j.model.googleai;

import static dev.langchain4j.model.googleai.PartsAndContentsMapper.CONTENT_PARTS_FINGERPRINT_KEY;
import static dev.langchain4j.model.googleai.PartsAndContentsMapper.CONTENT_PARTS_KEY;
import static dev.langchain4j.model.googleai.PartsAndContentsMapper.fingerprint;
import static dev.langchain4j.model.googleai.PartsAndContentsMapper.THINKING_SIGNATURE_KEY;
import static dev.langchain4j.model.googleai.PartsAndContentsMapper.fromGContentToAiMessage;
import static dev.langchain4j.model.googleai.PartsAndContentsMapper.fromMessageToGContent;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class GeminiContentPartsTest {

    private static final String RESPONSE_WITH_SIGNATURES =
            """
            {
              "candidates": [{
                "content": {
                  "role": "model",
                  "parts": [
                    {"text": "Let me check the weather.", "thought": true, "thoughtSignature": "c2lnLXRob3VnaHQ="},
                    {"text": "Checking Paris and Tokyo."},
                    {"functionCall": {"id": "call-1", "name": "get_weather", "args": {"city": "Paris", "days": 2}},
                     "thoughtSignature": "c2lnLWNhbGw="},
                    {"functionCall": {"id": "call-2", "name": "get_weather", "args": {"city": "Tokyo", "days": 2}}},
                    {"toolCall": {"id": "srv-1", "toolType": "GOOGLE_SEARCH", "args": {"q": "weather"}},
                     "thoughtSignature": "c2lnLXNydg=="},
                    {"toolResponse": {"id": "srv-1", "response": {"ok": true}}, "partMetadata": {"k": 1.5}},
                    {"text": "", "thoughtSignature": "c2lnLWxhc3Q="}
                  ]
                },
                "finishReason": "STOP"
              }]
            }
            """;

    @Test
    void should_store_every_part_exactly_as_returned() {
        GeminiContent content = contentOf(RESPONSE_WITH_SIGNATURES);

        AiMessage aiMessage = fromGContentToAiMessage(content, false, true);

        assertThat(aiMessage.text()).isEqualTo("Checking Paris and Tokyo.");
        assertThat(aiMessage.thinking()).isEqualTo("Let me check the weather.");
        assertThat(aiMessage.toolExecutionRequests()).hasSize(2);
        assertThat(aiMessage.attributes().get(CONTENT_PARTS_KEY)).isEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES));
        // kept as before, for the versions that do not read the stored parts
        assertThat(aiMessage.attribute(THINKING_SIGNATURE_KEY, String.class))
                .isEqualTo("c2lnLXRob3VnaHQ=\n\nc2lnLWNhbGw=\n\nc2lnLXNydg==\n\nc2lnLWxhc3Q=");
    }

    @Test
    void should_not_store_parts_without_a_thought_signature() {
        GeminiContent content = contentOf(
                """
                {"candidates": [{"content": {"role": "model", "parts": [{"text": "Hello"}]}}]}
                """);

        AiMessage aiMessage = fromGContentToAiMessage(content, false, true);

        assertThat(aiMessage.attributes()).doesNotContainKey(CONTENT_PARTS_KEY);
    }

    @Test
    void should_store_parts_deeply_unmodifiable() {
        AiMessage aiMessage = fromGContentToAiMessage(contentOf(RESPONSE_WITH_SIGNATURES), false, true);

        List<?> parts = (List<?>) aiMessage.attributes().get(CONTENT_PARTS_KEY);
        @SuppressWarnings("unchecked")
        Map<String, Object> functionCallPart = (Map<String, Object>) parts.get(2);
        @SuppressWarnings("unchecked")
        Map<String, Object> functionCall = (Map<String, Object>) functionCallPart.get("functionCall");
        @SuppressWarnings("unchecked")
        Map<String, Object> args = (Map<String, Object>) functionCall.get("args");

        assertThatThrownBy(() -> parts.remove(0)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> functionCallPart.put("thoughtSignature", "x"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> args.put("city", "Rome")).isInstanceOf(UnsupportedOperationException.class);
    }

    @ParameterizedTest
    @MethodSource("returnThinkingValues")
    void should_send_unchanged_message_back_exactly(Boolean returnThinking) {
        AiMessage aiMessage = fromGContentToAiMessage(contentOf(RESPONSE_WITH_SIGNATURES), false, returnThinking);

        assertThat(sentModelParts(aiMessage, true))
                .isEqualTo(
                        Boolean.FALSE.equals(returnThinking)
                                ? withoutThoughtText(rawPartsOf(RESPONSE_WITH_SIGNATURES))
                                : rawPartsOf(RESPONSE_WITH_SIGNATURES));
        assertThat(sentModelParts(aiMessage, false)).isEqualTo(withoutThoughtText(rawPartsOf(RESPONSE_WITH_SIGNATURES)));
    }

    static Stream<Boolean> returnThinkingValues() {
        return Stream.of(Boolean.TRUE, Boolean.FALSE, null);
    }

    @Test
    void should_store_signatures_but_not_thought_text_when_thinking_is_not_returned() {
        String response =
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"text": "Signed thought.", "thought": true, "thoughtSignature": "c2lnLXRob3VnaHQ="},
                  {"text": "Unsigned thought.", "thought": true},
                  {"functionCall": {"name": "get_weather", "args": {"city": "Paris"}}, "thoughtSignature": "c2lnLWNhbGw="}
                ]}}]}
                """;

        AiMessage aiMessage = fromGContentToAiMessage(contentOf(response), false, false);

        assertThat(aiMessage.thinking()).isNull();
        assertThat(aiMessage.attributes().get(CONTENT_PARTS_KEY))
                .isEqualTo(List.of(
                        Map.of("text", "", "thought", true, "thoughtSignature", "c2lnLXRob3VnaHQ="),
                        Map.of(
                                "functionCall",
                                Map.of("name", "get_weather", "args", Map.of("city", "Paris")),
                                "thoughtSignature",
                                "c2lnLWNhbGw=")));
        assertThat(sentModelParts(aiMessage, true)).isEqualTo(aiMessage.attributes().get(CONTENT_PARTS_KEY));
    }

    @Test
    void should_send_signatures_but_not_thought_text_when_thinking_is_not_sent() {
        AiMessage aiMessage = fromGContentToAiMessage(contentOf(RESPONSE_WITH_SIGNATURES), false, true);

        List<Map<String, Object>> sent = sentModelParts(aiMessage, false);

        assertThat(sent.get(0)).isEqualTo(Map.of("text", "", "thought", true, "thoughtSignature", "c2lnLXRob3VnaHQ="));
        assertThat(sent.subList(1, sent.size()))
                .isEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES).subList(1, sent.size()));
    }

    @Test
    void should_send_unchanged_message_back_exactly_with_code_execution_output_in_text() {
        String response =
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"executableCode": {"language": "PYTHON", "code": "print(1 + 1)"}, "thoughtSignature": "c2lnLWNvZGU="},
                  {"codeExecutionResult": {"outcome": "OUTCOME_OK", "output": "2\\n"}},
                  {"text": "The result is 2.", "thoughtSignature": "c2lnLXRleHQ="}
                ]}}]}
                """;
        AiMessage aiMessage = fromGContentToAiMessage(contentOf(response), true, true);

        assertThat(aiMessage.text()).contains("print(1 + 1)").contains("The result is 2.");
        assertThat(sentModelParts(aiMessage, true)).isEqualTo(rawPartsOf(response));
    }

    @Test
    void should_rebuild_message_when_text_was_changed() {
        AiMessage aiMessage = fromGContentToAiMessage(contentOf(RESPONSE_WITH_SIGNATURES), false, true);
        AiMessage changed = aiMessage.toBuilder().text("Changed by a guardrail.").build();

        List<Map<String, Object>> sent = sentModelParts(changed, false);

        assertThat(sent).isNotEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES));
        assertThat(sent.get(0)).isEqualTo(Map.of("text", "Changed by a guardrail."));
    }

    @Test
    void should_rebuild_message_when_thinking_was_cleared() {
        AiMessage aiMessage = fromGContentToAiMessage(contentOf(RESPONSE_WITH_SIGNATURES), false, true);
        AiMessage cleared = aiMessage.toBuilder().thinking(null).build();

        List<Map<String, Object>> sent = sentModelParts(cleared, true);

        assertThat(sent).isNotEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES));
        assertThat(sent.toString()).doesNotContain("Let me check the weather.");
    }

    @Test
    void should_rebuild_message_when_a_line_break_was_removed() {
        String response =
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"text": "first\\nsecond", "thoughtSignature": "c2lnLXRleHQ="}
                ]}}]}
                """;
        AiMessage aiMessage = fromGContentToAiMessage(contentOf(response), false, true);
        AiMessage changed = aiMessage.toBuilder().text("firstsecond").build();

        assertThat(sentModelParts(aiMessage, false)).isEqualTo(rawPartsOf(response));
        assertThat(sentModelParts(changed, false))
                .first()
                .satisfies(part -> assertThat(part).containsEntry("text", "firstsecond"));
    }

    @Test
    void should_rebuild_message_when_the_fingerprint_is_missing() {
        AiMessage aiMessage = fromGContentToAiMessage(contentOf(RESPONSE_WITH_SIGNATURES), false, true);
        Map<String, Object> attributes = new HashMap<>(aiMessage.attributes());
        attributes.remove(CONTENT_PARTS_FINGERPRINT_KEY);
        AiMessage withoutFingerprint = aiMessage.toBuilder().attributes(attributes).build();

        assertThat(sentModelParts(withoutFingerprint, true)).isNotEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES));
    }

    @Test
    void should_rebuild_message_when_tool_arguments_were_changed() {
        AiMessage aiMessage = fromGContentToAiMessage(contentOf(RESPONSE_WITH_SIGNATURES), false, true);
        List<ToolExecutionRequest> requests = new ArrayList<>(aiMessage.toolExecutionRequests());
        requests.set(
                0,
                requests.get(0).toBuilder()
                        .arguments("{\"city\":\"Rome\",\"days\":2}")
                        .build());
        AiMessage changed = aiMessage.toBuilder().toolExecutionRequests(requests).build();

        List<Map<String, Object>> sent = sentModelParts(changed, true);

        assertThat(sent).isNotEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES));
        assertThat(sent)
                .filteredOn(part -> part.containsKey("functionCall"))
                .extracting(part -> (Object) ((Map<?, ?>) part.get("functionCall")).get("args"))
                .containsExactly(Map.of("city", "Rome", "days", 2), Map.of("city", "Tokyo", "days", 2));
    }

    @Test
    void should_rebuild_message_when_tool_call_id_was_changed() {
        AiMessage aiMessage = fromGContentToAiMessage(contentOf(RESPONSE_WITH_SIGNATURES), false, true);
        List<ToolExecutionRequest> requests = new ArrayList<>(aiMessage.toolExecutionRequests());
        requests.set(0, requests.get(0).toBuilder().id("other-id").build());
        AiMessage changed = aiMessage.toBuilder().toolExecutionRequests(requests).build();

        assertThat(sentModelParts(changed, true)).isNotEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES));
    }

    @Test
    void should_send_back_exactly_when_tool_arguments_are_formatted_differently() {
        AiMessage aiMessage = fromGContentToAiMessage(contentOf(RESPONSE_WITH_SIGNATURES), false, true);
        List<ToolExecutionRequest> requests = new ArrayList<>(aiMessage.toolExecutionRequests());
        requests.set(
                0,
                requests.get(0).toBuilder()
                        .arguments("{ \"days\": 2, \"city\": \"Paris\" }")
                        .build());
        AiMessage reformatted = aiMessage.toBuilder().toolExecutionRequests(requests).build();

        assertThat(sentModelParts(reformatted, true)).isEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES));
    }

    @ParameterizedTest
    @MethodSource("unusableStoredParts")
    void should_rebuild_message_when_stored_parts_are_not_usable(Object storedParts) {
        AiMessage aiMessage = AiMessage.builder()
                .text("Hello")
                .attributes(Map.of(
                        CONTENT_PARTS_KEY, storedParts, CONTENT_PARTS_FINGERPRINT_KEY, fingerprint(AiMessage.from("Hello"))))
                .build();

        assertThat(sentModelParts(aiMessage, false)).containsExactly(Map.of("text", "Hello"));
    }

    static Stream<Arguments> unusableStoredParts() {
        return Stream.of(
                Arguments.of("not a list"),
                Arguments.of(List.of()),
                Arguments.of(List.of("not a map")),
                Arguments.of(List.of(Map.of("text", 5, "thoughtSignature", "c2ln"))),
                Arguments.of(List.of(Map.of("text", "Hello", "thoughtSignature", 5))),
                Arguments.of(List.of(Map.of("text", "Hello", "thought", "yes"))),
                Arguments.of(List.of(Map.of("text", "Hello"), Map.of("functionCall", Map.of("args", Map.of())))),
                Arguments.of(List.of(Map.of("text", "Hello"), Map.of("functionCall", "get_weather"))),
                Arguments.of(List.of(Map.of(1, "Hello"))),
                Arguments.of(List.of(
                        Map.of("text", "Hello"), Map.of("inlineData", Map.of("mimeType", "image/png", "data", "AAAA")))));
    }

    @Test
    void should_send_the_checked_snapshot_of_the_stored_parts() {
        List<Map<String, Object>> storedParts = new ArrayList<>();
        Map<String, Object> part = new HashMap<>(Map.of("text", "Hello", "thoughtSignature", "c2ln"));
        storedParts.add(part);
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(CONTENT_PARTS_KEY, storedParts);
        attributes.put(CONTENT_PARTS_FINGERPRINT_KEY, fingerprint(AiMessage.from("Hello")));
        AiMessage aiMessage = AiMessage.builder().text("Hello").attributes(attributes).build();

        List<GeminiContent> contents = fromMessageToGContent(List.of(UserMessage.from("Hi"), aiMessage), null, false);
        part.put("thoughtSignature", "changed later");

        assertThat(Json.toJson(contents.get(1))).contains("c2ln").doesNotContain("changed later");
    }

    @Test
    void should_keep_only_the_first_signature_of_parallel_calls() {
        String response =
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"functionCall": {"name": "get_weather", "args": {"city": "Paris"}}, "thoughtSignature": "c2lnLTE="},
                  {"functionCall": {"name": "get_weather", "args": {"city": "Tokyo"}}}
                ]}}]}
                """;
        AiMessage aiMessage = fromGContentToAiMessage(contentOf(response), false, false);

        assertThat(sentModelParts(aiMessage, false)).isEqualTo(rawPartsOf(response));
    }

    @Test
    void should_send_back_exactly_after_chat_memory_serialization() {
        AiMessage aiMessage = fromGContentToAiMessage(contentOf(RESPONSE_WITH_SIGNATURES), false, true);

        AiMessage restored =
                (AiMessage) ChatMessageDeserializer.messageFromJson(ChatMessageSerializer.messageToJson(aiMessage));

        assertThat(sentModelParts(restored, true)).isEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES));
    }

    @Test
    void should_store_streamed_parts_in_order_without_merging() {
        List<String> events = List.of(
                """
                {"candidates": [{"content": {"role": "model", "parts": [{"text": "Thinking...", "thought": true}]}}]}
                """,
                """
                {"candidates": [{"content": {"role": "model", "parts": [{"text": "Hel"}]}}]}
                """,
                """
                {"candidates": [{"content": {"role": "model", "parts": [{"text": "lo"}]}}]}
                """,
                """
                {"candidates": [{"content": {"role": "model", "parts": [{"text": "", "thoughtSignature": "c2lnLWxhc3Q="}]},
                  "finishReason": "STOP"}]}
                """);
        GeminiStreamingResponseBuilder builder = new GeminiStreamingResponseBuilder(false, true);
        events.forEach(event -> builder.append(Json.fromJson(event, GeminiGenerateContentResponse.class)));

        AiMessage aiMessage = builder.build().aiMessage();

        assertThat(aiMessage.text()).isEqualTo("Hello");
        assertThat(aiMessage.thinking()).isEqualTo("Thinking...");
        List<Map<String, Object>> expectedParts = new ArrayList<>();
        events.forEach(event -> expectedParts.addAll(rawPartsOf(event)));
        assertThat(aiMessage.attributes().get(CONTENT_PARTS_KEY)).isEqualTo(expectedParts);
        assertThat(sentModelParts(aiMessage, true)).isEqualTo(expectedParts);
        assertThat(sentModelParts(aiMessage, false)).isEqualTo(expectedParts.subList(1, expectedParts.size()));
    }

    @Test
    void should_store_streamed_function_call_with_its_signature() {
        List<String> events = List.of(
                """
                {"candidates": [{"content": {"role": "model", "parts": [{"text": "Checking.", "thought": true}]}}]}
                """,
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"functionCall": {"name": "get_weather", "args": {"city": "Paris"}}, "thoughtSignature": "c2lnLWNhbGw="}
                ]}, "finishReason": "STOP"}]}
                """);
        GeminiStreamingResponseBuilder builder = new GeminiStreamingResponseBuilder(false, null);
        events.forEach(event -> builder.append(Json.fromJson(event, GeminiGenerateContentResponse.class)));

        AiMessage aiMessage = builder.build().aiMessage();

        List<Map<String, Object>> expectedParts = new ArrayList<>();
        events.forEach(event -> expectedParts.addAll(rawPartsOf(event)));
        assertThat(sentModelParts(aiMessage, true)).isEqualTo(expectedParts);
        // the unsigned thought part is not sent without sendThinking, the signature of the function call is
        assertThat(sentModelParts(aiMessage, false)).isEqualTo(rawPartsOf(events.get(1)));
    }

    @ParameterizedTest
    @MethodSource("returnThinkingValues")
    void should_send_back_exactly_when_stream_events_carry_several_parts(Boolean returnThinking) {
        List<String> events = List.of(
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"text": "Planning.", "thought": true}, {"text": "First"}
                ]}}]}
                """,
                """
                {"candidates": [{"content": {"role": "model", "parts": [{"text": " part."}]}}]}
                """,
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"text": "Second part."},
                  {"functionCall": {"name": "get_weather", "args": {"city": "Paris"}}, "thoughtSignature": "c2lnLWNhbGw="}
                ]}, "finishReason": "STOP"}]}
                """);
        GeminiStreamingResponseBuilder builder = new GeminiStreamingResponseBuilder(false, returnThinking);
        events.forEach(event -> builder.append(Json.fromJson(event, GeminiGenerateContentResponse.class)));

        AiMessage aiMessage = builder.build().aiMessage();

        List<Map<String, Object>> streamedParts = new ArrayList<>();
        events.forEach(event -> streamedParts.addAll(rawPartsOf(event)));
        assertThat(sentModelParts(aiMessage, false)).isEqualTo(withoutThoughtText(streamedParts));
    }

    @Test
    void should_keep_tool_arguments_set_to_null() {
        String response =
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"functionCall": {"name": "update_user", "args": {"nickname": null, "address": {"city": null}}},
                   "thoughtSignature": "c2lnLWNhbGw="}
                ]}}]}
                """;

        AiMessage aiMessage = fromGContentToAiMessage(contentOf(response), false, null);

        assertThat(aiMessage.toolExecutionRequests().get(0).arguments())
                .isEqualTo("{\"nickname\":null,\"address\":{\"city\":null}}");
        assertThat(sentModelParts(aiMessage, false)).hasSize(1).first().satisfies(part -> assertThat(
                        part.get("thoughtSignature"))
                .isEqualTo("c2lnLWNhbGw="));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_keep_function_calls_marked_as_thoughts(boolean signed) {
        String signature = signed ? ", \"thoughtSignature\": \"c2lnLWNhbGw=\"" : "";
        String response =
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"functionCall": {"name": "get_weather", "args": {"city": "Paris"}}, "thought": true%s},
                  {"functionCall": {"name": "get_weather", "args": {"city": "Tokyo"}}, "thought": true},
                  {"text": "", "thoughtSignature": "c2lnLWxhc3Q="}
                ]}}]}
                """
                        .formatted(signature);

        AiMessage aiMessage = fromGContentToAiMessage(contentOf(response), false, false);

        assertThat(aiMessage.attributes().get(CONTENT_PARTS_KEY)).isEqualTo(rawPartsOf(response));
        assertThat(sentModelParts(aiMessage, false)).isEqualTo(rawPartsOf(response));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_keep_sending_legacy_signature_for_messages_without_stored_parts(boolean sendThinking) {
        AiMessage aiMessage = AiMessage.builder()
                .toolExecutionRequests(List.of(ToolExecutionRequest.builder()
                        .name("get_weather")
                        .arguments("{\"city\":\"Paris\"}")
                        .build()))
                .attributes(Map.of(THINKING_SIGNATURE_KEY, "c2ln"))
                .build();

        List<Map<String, Object>> sent = sentModelParts(aiMessage, sendThinking);

        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).get("thoughtSignature")).isEqualTo(sendThinking ? "c2ln" : null);
    }

    @Test
    void should_write_parts_read_from_json_back_exactly() {
        GeminiContent content = contentOf(RESPONSE_WITH_SIGNATURES);

        assertThat(rawPartsOf("{\"candidates\": [{\"content\": " + Json.toJson(content) + "}]}"))
                .isEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES));
    }

    private static List<Map<String, Object>> withoutThoughtText(List<Map<String, Object>> parts) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> part : parts) {
            if (!Boolean.TRUE.equals(part.get("thought")) || !part.containsKey("text")) {
                result.add(part);
            } else if (part.containsKey("thoughtSignature")) {
                Map<String, Object> withoutText = new LinkedHashMap<>(part);
                withoutText.put("text", "");
                result.add(withoutText);
            }
        }
        return result;
    }

    private static GeminiContent contentOf(String responseJson) {
        return Json.fromJson(responseJson, GeminiGenerateContentResponse.class)
                .candidates()
                .get(0)
                .content();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rawPartsOf(String responseJson) {
        Map<String, Object> response = Json.fromJson(responseJson, Map.class);
        Map<String, Object> candidate = ((List<Map<String, Object>>) response.get("candidates")).get(0);
        Map<String, Object> content = (Map<String, Object>) candidate.get("content");
        return (List<Map<String, Object>>) content.get("parts");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> sentModelParts(AiMessage aiMessage, boolean sendThinking) {
        List<ChatMessage> messages = List.of(
                UserMessage.from("What is the weather?"),
                aiMessage,
                ToolExecutionResultMessage.from("call-1", "get_weather", "sunny"));
        List<GeminiContent> contents = fromMessageToGContent(messages, null, sendThinking);
        Map<String, Object> modelContent = Json.fromJson(Json.toJson(contents.get(1)), LinkedHashMap.class);
        assertThat(modelContent.get("role")).isEqualTo("model");
        return (List<Map<String, Object>>) modelContent.get("parts");
    }
}
