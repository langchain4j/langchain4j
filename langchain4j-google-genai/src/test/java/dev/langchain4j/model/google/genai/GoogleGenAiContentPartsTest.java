package dev.langchain4j.model.google.genai;

import static dev.langchain4j.model.google.genai.GoogleGenAiContentMapper.CONTENT_PARTS_FINGERPRINT_KEY;
import static dev.langchain4j.model.google.genai.GoogleGenAiContentMapper.CONTENT_PARTS_KEY;
import static dev.langchain4j.model.google.genai.GoogleGenAiContentMapper.SERVER_SIDE_TOOL_PARTS_KEY;
import static dev.langchain4j.model.google.genai.GoogleGenAiContentMapper.fingerprint;
import static dev.langchain4j.model.google.genai.GoogleGenAiContentMapper.toChatResponse;
import static dev.langchain4j.model.google.genai.GoogleGenAiContentMapper.toContents;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.genai.Client;
import com.google.genai.Models;
import com.google.genai.ResponseStream;
import com.google.genai.types.GenerateContentResponse;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.internal.Json;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class GoogleGenAiContentPartsTest {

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
        AiMessage aiMessage = aiMessageOf(RESPONSE_WITH_SIGNATURES, true);

        assertThat(aiMessage.text()).isEqualTo("Checking Paris and Tokyo.");
        assertThat(aiMessage.thinking()).isEqualTo("Let me check the weather.");
        assertThat(aiMessage.toolExecutionRequests()).hasSize(2);
        assertThat(aiMessage.attributes().get(CONTENT_PARTS_KEY)).isEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES));
        // kept as before, for the versions that do not read the stored parts
        assertThat(aiMessage.attributes())
                .containsEntry("thought_signature_call-1", "c2lnLWNhbGw=")
                .containsEntry("thought_signature", "c2lnLWxhc3Q=")
                .containsKey(SERVER_SIDE_TOOL_PARTS_KEY);
    }

    @Test
    void should_not_store_parts_without_a_thought_signature() {
        AiMessage aiMessage = aiMessageOf(
                """
                {"candidates": [{"content": {"role": "model", "parts": [{"text": "Hello"}]}}]}
                """,
                true);

        assertThat(aiMessage.attributes()).doesNotContainKey(CONTENT_PARTS_KEY);
    }

    @Test
    void should_store_parts_deeply_unmodifiable() {
        AiMessage aiMessage = aiMessageOf(RESPONSE_WITH_SIGNATURES, true);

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

    @Test
    void should_store_signatures_but_not_thought_text_when_thinking_is_not_returned() {
        String response =
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"text": "Unsigned thought.", "thought": true},
                  {"text": "Signed thought.", "thought": true, "thoughtSignature": "c2lnLXRob3VnaHQ="},
                  {"functionCall": {"id": "call-1", "name": "get_weather", "args": {"city": "Paris"}},
                   "thoughtSignature": "c2lnLWNhbGw="}
                ]}}]}
                """;

        AiMessage aiMessage = aiMessageOf(response, false);

        assertThat(aiMessage.thinking()).isNull();
        assertThat(aiMessage.attributes().get(CONTENT_PARTS_KEY))
                .isEqualTo(List.of(
                        Map.of("text", "", "thought", true, "thoughtSignature", "c2lnLXRob3VnaHQ="),
                        rawPartsOf(response).get(2)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_send_unchanged_message_back_exactly(boolean returnThinking) {
        AiMessage aiMessage = aiMessageOf(RESPONSE_WITH_SIGNATURES, returnThinking);

        assertThat(sentModelParts(aiMessage, true))
                .isEqualTo(
                        returnThinking
                                ? rawPartsOf(RESPONSE_WITH_SIGNATURES)
                                : withoutThoughtText(rawPartsOf(RESPONSE_WITH_SIGNATURES)));
        assertThat(sentModelParts(aiMessage, false)).isEqualTo(withoutThoughtText(rawPartsOf(RESPONSE_WITH_SIGNATURES)));
    }

    @Test
    void should_send_unchanged_message_back_exactly_with_code_execution_output_in_text() {
        String response =
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"text": "Let me compute it."},
                  {"executableCode": {"language": "PYTHON", "code": "print(6 * 7)"}, "thoughtSignature": "c2lnLWNvZGU="},
                  {"codeExecutionResult": {"outcome": "OUTCOME_OK", "output": "42\\n"}},
                  {"text": "The answer is 42."}
                ]}}]}
                """;
        AiMessage aiMessage = toChatResponse(GenerateContentResponse.fromJson(response), "gemini", false, true)
                .aiMessage();
        assertThat(aiMessage.text()).contains("print(6 * 7)");

        assertThat(sentModelParts(aiMessage, false)).isEqualTo(rawPartsOf(response));
    }

    @Test
    void should_rebuild_message_when_text_was_changed() {
        AiMessage aiMessage = aiMessageOf(RESPONSE_WITH_SIGNATURES, true);
        AiMessage changed = aiMessage.toBuilder().text("Something else.").build();

        List<Map<String, Object>> sent = sentModelParts(changed, false);

        assertThat(sent).isNotEqualTo(withoutThoughtText(rawPartsOf(RESPONSE_WITH_SIGNATURES)));
        assertThat(sent).contains(Map.of("text", "Something else."));
        // the signature of the function call is still sent, as before
        assertThat(sent)
                .filteredOn(part -> part.containsKey("functionCall"))
                .first()
                .satisfies(part -> assertThat(part).containsEntry("thoughtSignature", "c2lnLWNhbGw="));
    }

    @Test
    void should_rebuild_message_when_thinking_was_cleared() {
        AiMessage aiMessage = aiMessageOf(RESPONSE_WITH_SIGNATURES, true);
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
        AiMessage aiMessage = aiMessageOf(response, true);
        AiMessage changed = aiMessage.toBuilder().text("firstsecond").build();

        assertThat(sentModelParts(aiMessage, false)).isEqualTo(rawPartsOf(response));
        assertThat(sentModelParts(changed, false))
                .first()
                .satisfies(part -> assertThat(part).containsEntry("text", "firstsecond"));
    }

    @Test
    void should_rebuild_message_when_the_fingerprint_is_missing() {
        AiMessage aiMessage = aiMessageOf(RESPONSE_WITH_SIGNATURES, true);
        Map<String, Object> attributes = new HashMap<>(aiMessage.attributes());
        attributes.remove(CONTENT_PARTS_FINGERPRINT_KEY);
        AiMessage withoutFingerprint = aiMessage.toBuilder().attributes(attributes).build();

        assertThat(sentModelParts(withoutFingerprint, true)).isNotEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES));
    }

    @Test
    void should_rebuild_message_when_tool_arguments_were_changed() {
        AiMessage aiMessage = aiMessageOf(RESPONSE_WITH_SIGNATURES, true);
        List<ToolExecutionRequest> requests = new ArrayList<>(aiMessage.toolExecutionRequests());
        requests.set(0, requests.get(0).toBuilder().arguments("{\"city\":\"Rome\",\"days\":2}").build());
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
        AiMessage aiMessage = aiMessageOf(RESPONSE_WITH_SIGNATURES, true);
        List<ToolExecutionRequest> requests = new ArrayList<>(aiMessage.toolExecutionRequests());
        requests.set(0, requests.get(0).toBuilder().id("other-id").build());
        AiMessage changed = aiMessage.toBuilder().toolExecutionRequests(requests).build();

        assertThat(sentModelParts(changed, true)).isNotEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES));
    }

    @Test
    void should_send_back_exactly_when_tool_arguments_are_formatted_differently() {
        AiMessage aiMessage = aiMessageOf(RESPONSE_WITH_SIGNATURES, true);
        List<ToolExecutionRequest> requests = new ArrayList<>(aiMessage.toolExecutionRequests());
        requests.set(0, requests.get(0).toBuilder().arguments("{ \"days\": 2, \"city\": \"Paris\" }").build());
        AiMessage reformatted = aiMessage.toBuilder().toolExecutionRequests(requests).build();

        assertThat(sentModelParts(reformatted, true)).isEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES));
    }

    @Test
    void should_send_the_generated_id_of_a_function_call_that_came_without_one() {
        String response =
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"functionCall": {"name": "get_weather", "args": {"city": "Paris"}}, "thoughtSignature": "c2lnLWNhbGw="}
                ]}}]}
                """;
        AiMessage aiMessage = aiMessageOf(response, false);
        String generatedId = aiMessage.toolExecutionRequests().get(0).id();
        assertThat(generatedId).isNotNull();

        Map<String, Object> functionCall = Map.of("id", generatedId, "name", "get_weather", "args", Map.of("city", "Paris"));
        assertThat(sentModelParts(aiMessage, false))
                .isEqualTo(List.of(Map.of("functionCall", functionCall, "thoughtSignature", "c2lnLWNhbGw=")));
    }

    @ParameterizedTest
    @MethodSource("unusableStoredParts")
    void should_rebuild_message_when_stored_parts_are_not_usable(Object storedParts) {
        AiMessage aiMessage = aiMessageOf(RESPONSE_WITH_SIGNATURES, true);
        Map<String, Object> attributes = new HashMap<>(aiMessage.attributes());
        attributes.put(CONTENT_PARTS_KEY, storedParts);
        AiMessage withUnusableParts = aiMessage.toBuilder().attributes(attributes).build();
        attributes.remove(CONTENT_PARTS_KEY);
        AiMessage withoutParts = aiMessage.toBuilder().attributes(attributes).build();

        assertThat(sentModelParts(withUnusableParts, true)).isEqualTo(sentModelParts(withoutParts, true));
    }

    static Stream<Arguments> unusableStoredParts() {
        return Stream.of(
                Arguments.of("not a list"),
                Arguments.of(List.of()),
                Arguments.of(List.of("not a map")),
                Arguments.of(List.of(Map.of("text", 42))),
                Arguments.of(List.of(Map.of("text", "Checking Paris and Tokyo.", "thoughtSignature", "not base64!"))),
                Arguments.of(List.of(Map.of("functionCall", Map.of("name", 42)))));
    }

    @Test
    void should_not_send_stored_parts_without_a_thought_signature() {
        AiMessage aiMessage = AiMessage.builder()
                .text("Hello")
                .attributes(Map.of(
                        CONTENT_PARTS_KEY,
                        List.of(
                                Map.of("text", "Hello"),
                                Map.of("inlineData", Map.of("mimeType", "image/png", "data", "AAAA"))),
                        CONTENT_PARTS_FINGERPRINT_KEY,
                        fingerprint(AiMessage.from("Hello"))))
                .build();

        assertThat(sentModelParts(aiMessage, false)).containsExactly(Map.of("text", "Hello"));
    }

    @Test
    void should_send_back_exactly_when_tool_arguments_are_set_to_null() {
        String response =
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"functionCall": {"id": "call-1", "name": "update_user", "args": {"nickname": null, "age": 3}},
                   "thoughtSignature": "c2lnLWNhbGw="}
                ]}}]}
                """;
        AiMessage aiMessage = aiMessageOf(response, false);

        assertThat(sentModelParts(aiMessage, false))
                .hasSize(1)
                .first()
                .satisfies(part -> assertThat(part).containsEntry("thoughtSignature", "c2lnLWNhbGw="));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_keep_function_calls_marked_as_thoughts(boolean signed) {
        String signature = signed ? ", \"thoughtSignature\": \"c2lnLWNhbGw=\"" : "";
        String response =
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"functionCall": {"id": "call-1", "name": "get_weather", "args": {"city": "Paris"}}, "thought": true%s},
                  {"functionCall": {"id": "call-2", "name": "get_weather", "args": {"city": "Tokyo"}}, "thought": true},
                  {"text": "", "thoughtSignature": "c2lnLWxhc3Q="}
                ]}}]}
                """
                        .formatted(signature);

        AiMessage aiMessage = aiMessageOf(response, false);

        assertThat(aiMessage.attributes().get(CONTENT_PARTS_KEY)).isEqualTo(rawPartsOf(response));
        assertThat(sentModelParts(aiMessage, false)).isEqualTo(rawPartsOf(response));
    }

    @Test
    void should_send_back_exactly_after_chat_memory_serialization() {
        AiMessage aiMessage = aiMessageOf(RESPONSE_WITH_SIGNATURES, true);

        AiMessage restored =
                (AiMessage) ChatMessageDeserializer.messageFromJson(ChatMessageSerializer.messageToJson(aiMessage));

        assertThat(sentModelParts(restored, true)).isEqualTo(rawPartsOf(RESPONSE_WITH_SIGNATURES));
    }

    @Test
    void should_keep_sending_legacy_signatures_for_messages_without_stored_parts() {
        AiMessage aiMessage = AiMessage.builder()
                .toolExecutionRequests(List.of(ToolExecutionRequest.builder()
                        .id("call-1")
                        .name("get_weather")
                        .arguments("{\"city\":\"Paris\"}")
                        .build()))
                .attributes(Map.of("thought_signature_call-1", "c2ln"))
                .build();

        List<Map<String, Object>> sent = sentModelParts(aiMessage, false);

        assertThat(sent).hasSize(1);
        assertThat(sent.get(0)).containsEntry("thoughtSignature", "c2ln");
    }

    @Test
    void should_store_streamed_parts_in_order_without_merging() throws Exception {
        List<String> chunks = List.of(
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

        AiMessage aiMessage = streamedAiMessage(chunks, true);

        assertThat(aiMessage.text()).isEqualTo("Hello");
        assertThat(aiMessage.thinking()).isEqualTo("Thinking...");
        List<Map<String, Object>> expectedParts = new ArrayList<>();
        chunks.forEach(chunk -> expectedParts.addAll(rawPartsOf(chunk)));
        assertThat(aiMessage.attributes().get(CONTENT_PARTS_KEY)).isEqualTo(expectedParts);
        assertThat(sentModelParts(aiMessage, true)).isEqualTo(expectedParts);
        assertThat(sentModelParts(aiMessage, false)).isEqualTo(expectedParts.subList(1, expectedParts.size()));
    }

    @Test
    void should_store_streamed_function_call_with_its_signature() throws Exception {
        List<String> chunks = List.of(
                """
                {"candidates": [{"content": {"role": "model", "parts": [{"text": "Checking.", "thought": true}]}}]}
                """,
                """
                {"candidates": [{"content": {"role": "model", "parts": [
                  {"functionCall": {"id": "call-1", "name": "get_weather", "args": {"city": "Paris"}},
                   "thoughtSignature": "c2lnLWNhbGw="}
                ]}, "finishReason": "STOP"}]}
                """);

        AiMessage aiMessage = streamedAiMessage(chunks, false);

        // the unsigned thought part is not stored without returnThinking, the function call with its signature is
        assertThat(aiMessage.attributes().get(CONTENT_PARTS_KEY)).isEqualTo(rawPartsOf(chunks.get(1)));
        assertThat(sentModelParts(aiMessage, true)).isEqualTo(rawPartsOf(chunks.get(1)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_send_back_exactly_when_stream_chunks_carry_several_parts(boolean returnThinking) throws Exception {
        List<String> chunks = List.of(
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
                  {"functionCall": {"id": "call-1", "name": "get_weather", "args": {"city": "Paris"}},
                   "thoughtSignature": "c2lnLWNhbGw="}
                ]}, "finishReason": "STOP"}]}
                """);

        AiMessage aiMessage = streamedAiMessage(chunks, returnThinking);

        List<Map<String, Object>> streamedParts = new ArrayList<>();
        chunks.forEach(chunk -> streamedParts.addAll(rawPartsOf(chunk)));
        assertThat(sentModelParts(aiMessage, false)).isEqualTo(withoutThoughtText(streamedParts));
    }

    private static AiMessage aiMessageOf(String responseJson, boolean returnThinking) {
        return toChatResponse(GenerateContentResponse.fromJson(responseJson), "gemini", returnThinking)
                .aiMessage();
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

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rawPartsOf(String responseJson) {
        Map<String, Object> response = Json.fromJson(responseJson, Map.class);
        Map<String, Object> candidate = ((List<Map<String, Object>>) response.get("candidates")).get(0);
        Map<String, Object> content = (Map<String, Object>) candidate.get("content");
        return (List<Map<String, Object>>) content.get("parts");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> sentModelParts(AiMessage aiMessage, boolean sendThinking) {
        String toolCallId = aiMessage.hasToolExecutionRequests()
                ? aiMessage.toolExecutionRequests().get(0).id()
                : "call-1";
        List<ChatMessage> messages = List.of(
                UserMessage.from("What is the weather?"),
                aiMessage,
                ToolExecutionResultMessage.from(toolCallId, "get_weather", "sunny"));
        Map<String, Object> modelContent =
                Json.fromJson(toContents(messages, sendThinking).get(1).toJson(), Map.class);
        assertThat(modelContent.get("role")).isEqualTo("model");
        return (List<Map<String, Object>>) modelContent.get("parts");
    }

    private static AiMessage streamedAiMessage(List<String> chunks, boolean returnThinking) throws Exception {
        Client client = mock(Client.class);
        Models models = mock(Models.class);
        Field modelsField = Client.class.getDeclaredField("models");
        modelsField.setAccessible(true);
        modelsField.set(client, models);
        @SuppressWarnings("unchecked")
        ResponseStream<GenerateContentResponse> stream = mock(ResponseStream.class);
        when(models.generateContentStream(any(String.class), any(List.class), any()))
                .thenReturn(stream);
        when(stream.iterator())
                .thenReturn(chunks.stream()
                        .map(GenerateContentResponse::fromJson)
                        .toList()
                        .iterator());

        GoogleGenAiStreamingChatModel model = GoogleGenAiStreamingChatModel.builder()
                .client(client)
                .modelName("gemini-3.8-flash")
                .returnThinking(returnThinking)
                .build();

        CompletableFuture<ChatResponse> future = new CompletableFuture<>();
        model.chat(List.of(UserMessage.from("Hello")), new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String partialResponse) {}

            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {
                future.complete(completeResponse);
            }

            @Override
            public void onError(Throwable error) {
                future.completeExceptionally(error);
            }
        });
        return future.get(30, TimeUnit.SECONDS).aiMessage();
    }
}
