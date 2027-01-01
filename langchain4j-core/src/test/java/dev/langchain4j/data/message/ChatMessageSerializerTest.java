package dev.langchain4j.data.message;

import static dev.langchain4j.data.message.ChatMessageDeserializer.messageFromJson;
import static dev.langchain4j.data.message.ChatMessageDeserializer.messagesFromJson;
import static dev.langchain4j.data.message.ChatMessageSerializer.messageToJson;
import static dev.langchain4j.data.message.UserMessage.userMessage;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class ChatMessageSerializerTest {

    @ParameterizedTest
    @MethodSource
    void should_serialize_and_deserialize_chat_message(ChatMessage message, String expectedJson) {

        String json = messageToJson(message);
        assertThat(json).isEqualToIgnoringWhitespace(expectedJson);

        ChatMessage deserializedMessage = messageFromJson(json);
        assertThat(deserializedMessage).isEqualTo(message);
    }

    @Test
    void should_restore_attribute_values_as_plain_json_types() {
        AiMessage message = AiMessage.builder()
                .text("text")
                .attributes(Map.of("long", 1L, "object", TextContent.from("hello")))
                .build();

        AiMessage restored = (AiMessage) messageFromJson(messageToJson(message));

        assertThat(restored.attributes().get("long")).isEqualTo(1);
        assertThat(restored.attributes().get("object")).isInstanceOf(Map.class);
    }

    static Stream<Arguments> should_serialize_and_deserialize_chat_message() {
        return Stream.of(
                Arguments.of(SystemMessage.from("hello"), "{\"text\":\"hello\",\"type\":\"SYSTEM\"}"),
                Arguments.of(
                        SystemMessage.builder()
                                .text("hello")
                                .attributes(Map.of("prompt_cache_breakpoint", "explicit"))
                                .build(),
                        "{\"text\":\"hello\",\"attributes\":{\"prompt_cache_breakpoint\":\"explicit\"},\"type\":\"SYSTEM\"}"),
                Arguments.of(
                        UserMessage.from("hello"),
                        "{\"contents\":[{\"text\":\"hello\",\"type\":\"TEXT\"}],\"type\":\"USER\"}"),
                Arguments.of(
                        UserMessage.from("Klaus", "hello"),
                        "{\"name\":\"Klaus\",\"contents\":[{\"text\":\"hello\",\"type\":\"TEXT\"}],\"type\":\"USER\"}"),
                Arguments.of(
                        UserMessage.from(ImageContent.from("http://image.url")),
                        "{\"contents\":[{\"image\":{\"url\":\"http://image.url\"},\"detailLevel\":\"LOW\",\"type\":\"IMAGE\"}],\"type\":\"USER\"}"),
                Arguments.of(
                        UserMessage.from(ImageContent.from("aGVsbG8=", "image/png")),
                        "{\"contents\":[{\"image\":{\"base64Data\":\"aGVsbG8=\",\"mimeType\":\"image/png\"},\"detailLevel\":\"LOW\",\"type\":\"IMAGE\"}],\"type\":\"USER\"}"),
                Arguments.of(
                        UserMessage.from(AudioContent.from("bXAz", "audio/mp3")),
                        "{\"contents\":[{\"audio\":{\"base64Data\":\"bXAz\",\"mimeType\":\"audio/mp3\"},\"type\":\"AUDIO\"}],\"type\":\"USER\"}"),
                Arguments.of(
                        UserMessage.from(VideoContent.from("bXA0", "video/mp4")),
                        "{\"contents\":[{\"video\":{\"base64Data\":\"bXA0\",\"mimeType\":\"video/mp4\"},\"type\":\"VIDEO\"}],\"type\":\"USER\"}"),
                Arguments.of(
                        UserMessage.from(PdfFileContent.from("cGRm", "application/pdf")),
                        "{\"contents\":[{\"pdfFile\":{\"base64Data\":\"cGRm\",\"mimeType\":\"application/pdf\"},\"type\":\"PDF\"}],\"type\":\"USER\"}"),
                Arguments.of(
                        UserMessage.builder()
                                .addContent(TextContent.from("hello"))
                                .attributes(new LinkedHashMap<>() {
                                    {
                                        put("name", "Klaus");
                                        put("age", 42);
                                        put("extra", List.of("one", "two"));
                                    }
                                })
                                .build(),
                        "{\"contents\":[{\"text\":\"hello\",\"type\":\"TEXT\"}],\"attributes\":{\"name\":\"Klaus\",\"age\":42,\"extra\":[\"one\",\"two\"]},\"type\":\"USER\"}"),
                Arguments.of(
                        AiMessage.from("hello"),
                        "{\"text\":\"hello\",\"toolExecutionRequests\":[],\"attributes\":{},\"type\":\"AI\"}"),
                Arguments.of(
                        AiMessage.from(ToolExecutionRequest.builder()
                                .name("weather")
                                .arguments("{\"city\": \"Munich\"}")
                                .build()),
                        "{\"toolExecutionRequests\":[{\"name\":\"weather\",\"arguments\":\"{\\\"city\\\": \\\"Munich\\\"}\"}],\"attributes\":{},\"type\":\"AI\"}"),
                Arguments.of(
                        AiMessage.builder()
                                .text("test-text")
                                .thinking("test-thinking")
                                .toolExecutionRequests(List.of(ToolExecutionRequest.builder()
                                        .name("weather")
                                        .arguments("{\"city\": \"Munich\"}")
                                        .build()))
                                .attributes(new LinkedHashMap<>() {
                                    {
                                        put("name", "Klaus");
                                        put("age", 42);
                                        put("extra", List.of("one", "two"));
                                    }
                                })
                                .build(),
                        "{\"text\":\"test-text\",\"thinking\":\"test-thinking\",\"toolExecutionRequests\":[{\"name\":\"weather\",\"arguments\":\"{\\\"city\\\": \\\"Munich\\\"}\"}],\"attributes\":{\"name\":\"Klaus\",\"age\":42,\"extra\":[\"one\",\"two\"]},\"type\":\"AI\"}"),
                Arguments.of(
                        ToolExecutionResultMessage.from("12345", "weather", "sunny"),
                        "{\"id\":\"12345\",\"toolName\":\"weather\",\"contents\":[{\"text\":\"sunny\",\"type\":\"TEXT\"}],\"attributes\":{},\"type\":\"TOOL_EXECUTION_RESULT\"}"),
                Arguments.of(
                        ToolExecutionResultMessage.builder()
                                .id("12345")
                                .toolName("weather")
                                .text("error occurred")
                                .isError(true)
                                .build(),
                        "{\"id\":\"12345\",\"toolName\":\"weather\",\"contents\":[{\"text\":\"error occurred\",\"type\":\"TEXT\"}],\"isError\":true,\"attributes\":{},\"type\":\"TOOL_EXECUTION_RESULT\"}"),
                Arguments.of(
                        ToolExecutionResultMessage.builder()
                                .id("12345")
                                .toolName("camera")
                                .contents(
                                        TextContent.from("photo"),
                                        ImageContent.from("aGVsbG8=", "image/png"),
                                        TextContent.from("taken today"))
                                .build(),
                        "{\"id\":\"12345\",\"toolName\":\"camera\",\"contents\":[{\"text\":\"photo\",\"type\":\"TEXT\"},{\"image\":{\"base64Data\":\"aGVsbG8=\",\"mimeType\":\"image/png\"},\"detailLevel\":\"LOW\",\"type\":\"IMAGE\"},{\"text\":\"taken today\",\"type\":\"TEXT\"}],\"attributes\":{},\"type\":\"TOOL_EXECUTION_RESULT\"}"),
                Arguments.of(
                        ToolExecutionResultMessage.from(null, null, "sunny"),
                        "{\"contents\":[{\"text\":\"sunny\",\"type\":\"TEXT\"}],\"attributes\":{},\"type\":\"TOOL_EXECUTION_RESULT\"}"),
                Arguments.of(
                        ToolExecutionResultMessage.from("", "", "sunny"),
                        "{\"id\":\"\",\"toolName\":\"\",\"contents\":[{\"text\":\"sunny\",\"type\":\"TEXT\"}],\"attributes\":{},\"type\":\"TOOL_EXECUTION_RESULT\"}"),
                Arguments.of(
                        ToolExecutionResultMessage.builder()
                                .id("67890")
                                .toolName("tool_search_tool")
                                .text("Tools found: weather, time")
                                .attributes(new LinkedHashMap<>() {
                                    {
                                        put("found_tools", List.of("weather", "time"));
                                    }
                                })
                                .build(),
                        "{\"id\":\"67890\",\"toolName\":\"tool_search_tool\",\"contents\":[{\"text\":\"Tools found: weather, time\",\"type\":\"TEXT\"}],\"attributes\":{\"found_tools\":[\"weather\", \"time\"]},\"type\":\"TOOL_EXECUTION_RESULT\"}"),
                Arguments.of(
                        CustomMessage.from(new LinkedHashMap<>() {
                            {
                                put("k1", "v1");
                                put("k2", "v2");
                            }
                        }),
                        "{\"attributes\":{\"k1\":\"v1\", \"k2\":\"v2\"},\"type\":\"CUSTOM\"}"));
    }

    @Test
    void should_serialize_and_deserialize_empty_list() {

        List<ChatMessage> messages = emptyList();

        String json = ChatMessageSerializer.messagesToJson(messages);
        List<ChatMessage> deserializedMessages = messagesFromJson(json);

        assertThat(deserializedMessages).isEmpty();
    }

    @Test
    void should_deserialize_null_as_empty_list() {
        assertThat(messagesFromJson(null)).isEmpty();
    }

    @Test
    void should_serialize_and_deserialize_list_with_one_message() {

        List<ChatMessage> messages = singletonList(userMessage("hello"));

        String json = ChatMessageSerializer.messagesToJson(messages);
        assertThat(json).isEqualTo("[{\"contents\":[{\"text\":\"hello\",\"type\":\"TEXT\"}],\"type\":\"USER\"}]");

        List<ChatMessage> deserializedMessages = messagesFromJson(json);
        assertThat(deserializedMessages).isEqualTo(messages);
    }

    @Test
    void should_deserialize_SystemMessage_without_attributes() {

        SystemMessage deserialized = (SystemMessage) messageFromJson("{\"text\":\"hello\",\"type\":\"SYSTEM\"}");

        assertThat(deserialized.text()).isEqualTo("hello");
        assertThat(deserialized.attributes()).isEmpty();

        deserialized.attributes().put("k", "v");
        assertThat(deserialized.attributes()).containsExactly(Map.entry("k", "v"));
    }

    @Test
    void should_deserialize_UserMessage_without_attributes() {

        UserMessage deserialized = (UserMessage)
                messageFromJson("{\"contents\":[{\"text\":\"hello\",\"type\":\"TEXT\"}],\"type\":\"USER\"}");

        assertThat(deserialized.name()).isNull();
        assertThat(deserialized.contents()).containsExactly(TextContent.from("hello"));
        assertThat(deserialized.attributes()).isEmpty();

        deserialized.attributes().put("k", "v");
        assertThat(deserialized.attributes()).containsExactly(Map.entry("k", "v"));
    }

    @Test
    void should_deserialize_empty_AiMessage() {

        AiMessage deserialized = (AiMessage) messageFromJson("{\"type\":\"AI\"}");

        assertThat(deserialized.text()).isNull();
        assertThat(deserialized.thinking()).isNull();
        assertThat(deserialized.toolExecutionRequests()).isEmpty();
        assertThat(deserialized.attributes()).isEmpty();
    }

    @Test
    void should_deserialize_ToolExecutionResultMessage_without_isError() {

        ToolExecutionResultMessage deserialized = (ToolExecutionResultMessage) messageFromJson(
                "{\"id\":\"12345\",\"toolName\":\"weather\",\"text\":\"sunny\",\"type\":\"TOOL_EXECUTION_RESULT\"}");

        assertThat(deserialized.id()).isEqualTo("12345");
        assertThat(deserialized.toolName()).isEqualTo("weather");
        assertThat(deserialized.text()).isEqualTo("sunny");
        assertThat(deserialized.contents()).isEqualTo(List.of(TextContent.from("sunny")));
        assertThat(deserialized.isError()).isNull();
    }

    @Test
    void should_deserialize_ToolExecutionResultMessage_without_attributes() {

        ToolExecutionResultMessage deserialized = (ToolExecutionResultMessage) messageFromJson(
                "{\"id\":\"12345\",\"toolName\":\"weather\",\"text\":\"sunny\",\"type\":\"TOOL_EXECUTION_RESULT\"}");

        assertThat(deserialized.id()).isEqualTo("12345");
        assertThat(deserialized.toolName()).isEqualTo("weather");
        assertThat(deserialized.text()).isEqualTo("sunny");
        assertThat(deserialized.contents()).isEqualTo(List.of(TextContent.from("sunny")));
        assertThat(deserialized.attributes()).isEmpty();
    }

    @Test
    void should_throw_on_null_json() {
        assertThatThrownBy(() -> messageFromJson(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("JSON string is null or blank");
    }

    @Test
    void should_throw_on_empty_json() {
        assertThatThrownBy(() -> messageFromJson("{}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("JSON string is null or blank");
    }

    @Test
    void should_throw_on_blank_json() {
        assertThatThrownBy(() -> messageFromJson("   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("JSON string is null or blank");
    }
}
