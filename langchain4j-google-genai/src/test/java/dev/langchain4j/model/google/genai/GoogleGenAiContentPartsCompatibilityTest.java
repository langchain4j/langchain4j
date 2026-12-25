package dev.langchain4j.model.google.genai;

import static dev.langchain4j.model.google.genai.GoogleGenAiContentMapper.CONTENT_PARTS_FINGERPRINT_KEY;
import static dev.langchain4j.model.google.genai.GoogleGenAiContentMapper.CONTENT_PARTS_KEY;
import static dev.langchain4j.model.google.genai.GoogleGenAiContentMapper.toChatResponse;
import static dev.langchain4j.model.google.genai.GoogleGenAiContentMapper.toContents;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.genai.types.GenerateContentResponse;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.internal.Json;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The files in {@code content-parts} are also in the test resources of {@code langchain4j-google-ai-gemini}, which
 * must store and send back the content parts in the same format, so that a chat memory works with both modules.
 */
class GoogleGenAiContentPartsCompatibilityTest {

    @Test
    void should_store_the_same_parts_as_google_ai_gemini() {
        AiMessage fromGoogleAiGemini = messageFromResource("ai-message-from-google-ai-gemini.json");

        AiMessage aiMessage = aiMessageOfResponse(true);

        assertThat(aiMessage.attributes().get(CONTENT_PARTS_KEY))
                .isEqualTo(fromGoogleAiGemini.attributes().get(CONTENT_PARTS_KEY));
    }

    @Test
    void should_store_the_parts_of_the_stored_message() {
        AiMessage stored = messageFromResource("ai-message-from-google-genai.json");

        AiMessage aiMessage = aiMessageOfResponse(false);

        assertThat(aiMessage.attributes().get(CONTENT_PARTS_KEY)).isEqualTo(stored.attributes().get(CONTENT_PARTS_KEY));
        assertThat(aiMessage.attributes().get(CONTENT_PARTS_FINGERPRINT_KEY))
                .isEqualTo(stored.attributes().get(CONTENT_PARTS_FINGERPRINT_KEY));
    }

    @Test
    void should_send_back_exactly_a_message_stored_by_google_ai_gemini() {
        AiMessage aiMessage = messageFromResource("ai-message-from-google-ai-gemini.json");

        assertThat(sentModelParts(aiMessage, true)).isEqualTo(contentParts(aiMessage));
        assertThat(sentModelParts(aiMessage, false)).isEqualTo(withoutThoughtText(contentParts(aiMessage)));
    }

    @Test
    void should_send_back_exactly_a_message_stored_by_google_genai() {
        AiMessage aiMessage = messageFromResource("ai-message-from-google-genai.json");

        // the second call came without an id: it is sent with the id generated for it, which its result also carries
        List<Map<String, Object>> expected = withFunctionCallId(contentParts(aiMessage), 3, "generated-id-1");
        assertThat(sentModelParts(aiMessage, true)).isEqualTo(expected);
        assertThat(sentModelParts(aiMessage, false)).isEqualTo(expected);
    }

    private static AiMessage aiMessageOfResponse(boolean returnThinking) {
        return toChatResponse(GenerateContentResponse.fromJson(resource("response.json")), "gemini", returnThinking)
                .aiMessage();
    }

    private static AiMessage messageFromResource(String name) {
        return (AiMessage) ChatMessageDeserializer.messageFromJson(resource(name));
    }

    private static String resource(String name) {
        try (InputStream inputStream =
                GoogleGenAiContentPartsCompatibilityTest.class.getResourceAsStream("/content-parts/" + name)) {
            return new String(inputStream.readAllBytes(), UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> contentParts(AiMessage aiMessage) {
        return (List<Map<String, Object>>) aiMessage.attributes().get(CONTENT_PARTS_KEY);
    }

    private static List<Map<String, Object>> withoutThoughtText(List<Map<String, Object>> parts) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> part : parts) {
            Map<String, Object> copy = new LinkedHashMap<>(part);
            if (Boolean.TRUE.equals(part.get("thought"))) {
                copy.put("text", "");
            }
            result.add(copy);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> withFunctionCallId(
            List<Map<String, Object>> parts, int index, String id) {
        List<Map<String, Object>> result = new ArrayList<>(parts);
        Map<String, Object> part = new LinkedHashMap<>(parts.get(index));
        Map<String, Object> functionCall = new LinkedHashMap<>((Map<String, Object>) part.get("functionCall"));
        functionCall.put("id", id);
        part.put("functionCall", functionCall);
        result.set(index, part);
        return result;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> sentModelParts(AiMessage aiMessage, boolean sendThinking) {
        List<ChatMessage> messages = List.of(
                UserMessage.from("What is the weather in Paris and Tokyo?"),
                aiMessage,
                ToolExecutionResultMessage.from("call-1", "get_weather", "sunny"));
        Map<String, Object> modelContent =
                Json.fromJson(toContents(messages, sendThinking).get(1).toJson(), Map.class);
        assertThat(modelContent.get("role")).isEqualTo("model");
        return (List<Map<String, Object>>) modelContent.get("parts");
    }
}
