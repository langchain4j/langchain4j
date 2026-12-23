package dev.langchain4j.model.anthropic;

import static dev.langchain4j.model.anthropic.internal.api.AnthropicRole.ASSISTANT;
import static dev.langchain4j.model.anthropic.internal.api.AnthropicRole.SYSTEM;
import static dev.langchain4j.model.anthropic.internal.api.AnthropicRole.USER;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.CONTENT_BLOCKS_KEY;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.SERVER_TOOL_RESULTS_KEY;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.THINKING_SIGNATURE_KEY;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.retainKeys;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.toAiMessage;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.toAnthropicMessages;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.toAnthropicSchema;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.toAnthropicSystemPrompt;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.toAnthropicTool;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.toAnthropicTools;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.toCacheDiagnostics;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static java.util.stream.Collectors.toMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCacheControl;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCacheMissReason;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCacheType;
import dev.langchain4j.model.anthropic.internal.api.AnthropicContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCreateMessageResponse;
import dev.langchain4j.model.anthropic.internal.api.AnthropicDiagnostics;
import dev.langchain4j.model.anthropic.internal.api.AnthropicImageContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicMessage;
import dev.langchain4j.model.anthropic.internal.api.AnthropicMessageContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicPdfContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicRawContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicTextContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicThinkingContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicTool;
import dev.langchain4j.model.anthropic.internal.api.AnthropicToolResultContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicToolSchema;
import dev.langchain4j.model.anthropic.internal.api.AnthropicToolUseContent;
import dev.langchain4j.model.anthropic.internal.client.Json;
import dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonReferenceSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import java.net.URI;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class AnthropicMapperTest {

    @Test
    void should_cache_mid_conversation_system_message_with_requested_ttl() {
        for (String ttl : List.of("5m", "1h")) {
            List<ChatMessage> messages = List.of(
                    SystemMessage.from("Shared instructions"),
                    UserMessage.from("Load the skill"),
                    SystemMessage.builder()
                            .text("Retained skill instructions")
                            .attributes(Map.of("cache_control", "ephemeral"))
                            .build(),
                    SystemMessage.from("Later instructions"));

            List<AnthropicMessage> wire = toAnthropicMessages(messages, false, true, ttl);

            assertThat(wire).hasSize(3);
            assertThat(wire.get(0).content.get(0).cacheControl).isNull();
            assertThat(wire.get(1).role).isEqualTo(dev.langchain4j.model.anthropic.internal.api.AnthropicRole.SYSTEM);
            AnthropicCacheControl marker = wire.get(1).content.get(0).cacheControl;
            assertThat(marker.getType()).isEqualTo("ephemeral");
            assertThat(marker.getTtl()).isEqualTo(ttl);
            assertThat(wire.get(2).content.get(0).cacheControl).isNull();
            assertThat(toAnthropicMessages(messages, false, false, ttl)).hasSize(1);
        }
    }

    static final String DICE_IMAGE_URL =
            "https://upload.wikimedia.org/wikipedia/commons/4/47/PNG_transparency_demonstration_1.png";

    static final String BASE64_IMAGE_DATA = "iVBORw0KGgo=";

    static final String BASE64_PDF_DATA = "JVBERi0xLjQK";

    @ParameterizedTest
    @MethodSource
    void test_toAnthropicMessages(List<ChatMessage> messages, List<AnthropicMessage> expectedAnthropicMessages) {
        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(messages);

        // then
        assertThat(anthropicMessages).containsExactlyElementsOf(expectedAnthropicMessages);
    }

    static Stream<Arguments> test_toAnthropicMessages() {
        return Stream.of(
                Arguments.of(
                        singletonList(UserMessage.from("Hello")),
                        singletonList(new AnthropicMessage(USER, singletonList(new AnthropicTextContent("Hello"))))),
                Arguments.of(
                        asList(SystemMessage.from("Ignored"), UserMessage.from("Hello")),
                        singletonList(new AnthropicMessage(USER, singletonList(new AnthropicTextContent("Hello"))))),
                Arguments.of(
                        asList(UserMessage.from("Hello"), SystemMessage.from("Ignored")),
                        singletonList(new AnthropicMessage(USER, singletonList(new AnthropicTextContent("Hello"))))),
                Arguments.of(
                        asList(UserMessage.from("Hello"), AiMessage.from("Hi"), UserMessage.from("How are you?")),
                        asList(
                                new AnthropicMessage(USER, singletonList(new AnthropicTextContent("Hello"))),
                                new AnthropicMessage(ASSISTANT, singletonList(new AnthropicTextContent("Hi"))),
                                new AnthropicMessage(USER, singletonList(new AnthropicTextContent("How are you?"))))),
                Arguments.of(
                        asList(
                                UserMessage.from("How much is 2+2?"),
                                AiMessage.from(ToolExecutionRequest.builder()
                                        .id("12345")
                                        .name("calculator")
                                        .arguments("{\"first\": 2, \"second\": 2}")
                                        .build()),
                                ToolExecutionResultMessage.from("12345", "calculator", "4")),
                        asList(
                                new AnthropicMessage(USER, singletonList(new AnthropicTextContent("How much is 2+2?"))),
                                new AnthropicMessage(
                                        ASSISTANT,
                                        singletonList(AnthropicToolUseContent.builder()
                                                .id("12345")
                                                .name("calculator")
                                                .input("{\"first\": 2, \"second\": 2}")
                                                .build())),
                                new AnthropicMessage(
                                        USER, singletonList(new AnthropicToolResultContent("12345", "4", null))))),
                Arguments.of(
                        asList(
                                UserMessage.from("How much is 2+2?"),
                                new AiMessage(
                                        "<thinking>I need to use the calculator tool</thinking>",
                                        singletonList(ToolExecutionRequest.builder()
                                                .id("12345")
                                                .name("calculator")
                                                .arguments("{\"first\": 2, \"second\": 2}")
                                                .build())),
                                ToolExecutionResultMessage.from("12345", "calculator", "4")),
                        asList(
                                new AnthropicMessage(USER, singletonList(new AnthropicTextContent("How much is 2+2?"))),
                                new AnthropicMessage(
                                        ASSISTANT,
                                        asList(
                                                new AnthropicTextContent(
                                                        "<thinking>I need to use the calculator tool</thinking>"),
                                                AnthropicToolUseContent.builder()
                                                        .id("12345")
                                                        .name("calculator")
                                                        .input("{\"first\": 2, \"second\": 2}")
                                                        .build())),
                                new AnthropicMessage(
                                        USER, singletonList(new AnthropicToolResultContent("12345", "4", null))))),
                Arguments.of(
                        asList(
                                UserMessage.from("How much is 2+2 and 3+3?"),
                                AiMessage.from(
                                        ToolExecutionRequest.builder()
                                                .id("12345")
                                                .name("calculator")
                                                .arguments("{\"first\": 2, \"second\": 2}")
                                                .build(),
                                        ToolExecutionRequest.builder()
                                                .id("67890")
                                                .name("calculator")
                                                .arguments("{\"first\": 3, \"second\": 3}")
                                                .build()),
                                ToolExecutionResultMessage.from("12345", "calculator", "4"),
                                ToolExecutionResultMessage.from("67890", "calculator", "6")),
                        asList(
                                new AnthropicMessage(
                                        USER, singletonList(new AnthropicTextContent("How much is 2+2 and 3+3?"))),
                                new AnthropicMessage(
                                        ASSISTANT,
                                        asList(
                                                AnthropicToolUseContent.builder()
                                                        .id("12345")
                                                        .name("calculator")
                                                        .input("{\"first\": 2, \"second\": 2}")
                                                        .build(),
                                                AnthropicToolUseContent.builder()
                                                        .id("67890")
                                                        .name("calculator")
                                                        .input("{\"first\": 3, \"second\": 3}")
                                                        .build())),
                                new AnthropicMessage(
                                        USER,
                                        asList(
                                                new AnthropicToolResultContent("12345", "4", null),
                                                new AnthropicToolResultContent("67890", "6", null))))),
                Arguments.of(
                        asList(
                                UserMessage.from("How much is 2+2 and 3+3?"),
                                AiMessage.from(ToolExecutionRequest.builder()
                                        .id("12345")
                                        .name("calculator")
                                        .arguments("{\"first\": 2, \"second\": 2}")
                                        .build()),
                                ToolExecutionResultMessage.from("12345", "calculator", "4"),
                                AiMessage.from(ToolExecutionRequest.builder()
                                        .id("67890")
                                        .name("calculator")
                                        .arguments("{\"first\": 3, \"second\": 3}")
                                        .build()),
                                ToolExecutionResultMessage.from("67890", "calculator", "6")),
                        asList(
                                new AnthropicMessage(
                                        USER, singletonList(new AnthropicTextContent("How much is 2+2 and 3+3?"))),
                                new AnthropicMessage(
                                        ASSISTANT,
                                        singletonList(AnthropicToolUseContent.builder()
                                                .id("12345")
                                                .name("calculator")
                                                .input("{\"first\": 2, \"second\": 2}")
                                                .build())),
                                new AnthropicMessage(
                                        USER, singletonList(new AnthropicToolResultContent("12345", "4", null))),
                                new AnthropicMessage(
                                        ASSISTANT,
                                        singletonList(AnthropicToolUseContent.builder()
                                                .id("67890")
                                                .name("calculator")
                                                .input("{\"first\": 3, \"second\": 3}")
                                                .build())),
                                new AnthropicMessage(
                                        USER, singletonList(new AnthropicToolResultContent("67890", "6", null))))),
                Arguments.of(
                        singletonList(UserMessage.from(ImageContent.from(
                                Image.builder().url(URI.create(DICE_IMAGE_URL)).build()))),
                        singletonList(new AnthropicMessage(
                                USER, singletonList(AnthropicImageContent.fromUrl(DICE_IMAGE_URL))))),
                Arguments.of(
                        singletonList(UserMessage.from(ImageContent.from(Image.builder()
                                .base64Data("base64data")
                                .mimeType("image/jpeg")
                                .build()))),
                        singletonList(new AnthropicMessage(
                                USER, singletonList(AnthropicImageContent.fromBase64("image/jpeg", "base64data"))))),
                Arguments.of(
                        singletonList(UserMessage.from(
                                TextContent.from("Describe this image"),
                                ImageContent.from(Image.builder()
                                        .url(URI.create(DICE_IMAGE_URL))
                                        .build()))),
                        singletonList(new AnthropicMessage(
                                USER,
                                asList(
                                        new AnthropicTextContent("Describe this image"),
                                        AnthropicImageContent.fromUrl(DICE_IMAGE_URL))))),
                Arguments.of(
                        singletonList(
                                UserMessage.from(PdfFileContent.from(URI.create("https://example.com/document.pdf")))),
                        singletonList(new AnthropicMessage(
                                USER, singletonList(AnthropicPdfContent.fromUrl("https://example.com/document.pdf"))))),
                Arguments.of(
                        singletonList(UserMessage.from(PdfFileContent.from("base64data", "application/pdf"))),
                        singletonList(new AnthropicMessage(
                                USER, singletonList(AnthropicPdfContent.fromBase64("application/pdf", "base64data"))))),
                Arguments.of(
                        singletonList(UserMessage.from(
                                TextContent.from("Analyze this document"),
                                PdfFileContent.from(URI.create("https://example.com/document.pdf")))),
                        singletonList(new AnthropicMessage(
                                USER,
                                asList(
                                        new AnthropicTextContent("Analyze this document"),
                                        AnthropicPdfContent.fromUrl("https://example.com/document.pdf"))))));
    }

    @ParameterizedTest
    @MethodSource
    void test_toAnthropicTool(ToolSpecification toolSpecification, AnthropicTool expectedAnthropicTool) {

        // when
        AnthropicTool anthropicTool = toAnthropicTool(toolSpecification, AnthropicCacheType.NO_CACHE);

        // then
        assertThat(anthropicTool).isEqualTo(expectedAnthropicTool);
    }

    @Test
    void test_toAnthropicSchema_with_objects() throws JsonProcessingException {

        // given
        JsonSchemaElement jsonSchemaElement = JsonObjectSchema.builder()
                .addStringProperty("name")
                .addStringProperty("email")
                .addStringProperty("plan_interest")
                .addBooleanProperty("demo_requested")
                .required("name", "email", "plan_interest", "demo_requested")
                .build();

        // when
        Map<String, Object> map = toAnthropicSchema(jsonSchemaElement);

        // then
        assertThat(Json.toJson(map)).isEqualToIgnoringWhitespace("""
                        {
                          "type": "object",
                          "properties": {
                              "name": {"type": "string"},
                              "email": {"type": "string"},
                              "plan_interest": {"type": "string"},
                              "demo_requested": {"type": "boolean"}
                          },
                          "required": ["name", "email", "plan_interest", "demo_requested"],
                          "additionalProperties": false
                        }
                       """);
    }

    @Test
    void test_toAnthropicSchema_with_definitions() throws JsonProcessingException {

        // given
        String reference = "Person";
        JsonSchemaElement personSchema = JsonObjectSchema.builder()
                .addStringProperty("name")
                .required("name")
                .build();
        JsonSchemaElement rootSchema = JsonObjectSchema.builder()
                .addProperty(
                        "person",
                        JsonReferenceSchema.builder().reference(reference).build())
                .required("person")
                .definitions(Map.of(reference, personSchema))
                .build();

        // when
        Map<String, Object> map = toAnthropicSchema(rootSchema);

        // then
        assertThat(Json.toJson(map)).isEqualToIgnoringWhitespace("""
                        {
                          "type": "object",
                          "properties": {
                              "person": { "$ref": "#/$defs/Person" }
                          },
                          "required": ["person"],
                          "additionalProperties": false,
                          "$defs": {
                              "Person": {
                                  "type": "object",
                                  "properties": { "name": { "type": "string" } },
                                  "required": ["name"],
                                  "additionalProperties": false
                              }
                          }
                        }
                       """);
    }

    @Test
    void test_toAnthropicTool_with_definitions() throws JsonProcessingException {

        // given
        String reference = "Foo";
        JsonSchemaElement fooSchema = JsonObjectSchema.builder()
                .addStringProperty("name")
                .required("name")
                .build();
        ToolSpecification toolSpecification = ToolSpecification.builder()
                .name("tool")
                .description("description")
                .parameters(JsonObjectSchema.builder()
                        .addProperty(
                                "foo",
                                JsonReferenceSchema.builder()
                                        .reference(reference)
                                        .build())
                        .required("foo")
                        .definitions(Map.of(reference, fooSchema))
                        .build())
                .build();

        // when
        AnthropicTool anthropicTool = toAnthropicTool(toolSpecification, AnthropicCacheType.NO_CACHE, Set.of(), null);

        // then
        assertThat(anthropicTool.inputSchema.defs).isNotNull();
        assertThat(anthropicTool.inputSchema.defs).containsKey(reference);

        // and the $defs key is serialized as "$defs" (not snake_cased to "defs")
        String json = new ObjectMapper().writeValueAsString(anthropicTool.inputSchema);
        assertThat(json).contains("\"$defs\"");
        assertThat(json).doesNotContain("\"defs\"");
    }

    @Test
    void test_toAnthropicTool_without_definitions_omits_defs() throws JsonProcessingException {

        // given
        ToolSpecification toolSpecification = ToolSpecification.builder()
                .name("tool")
                .description("description")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("parameter")
                        .required("parameter")
                        .build())
                .build();

        // when
        AnthropicTool anthropicTool = toAnthropicTool(toolSpecification, AnthropicCacheType.NO_CACHE, Set.of(), null);

        // then
        assertThat(anthropicTool.inputSchema.defs).isNull();

        String json = new ObjectMapper().writeValueAsString(anthropicTool.inputSchema);
        assertThat(json).doesNotContain("$defs");
    }

    @Test
    void test_toAnthropicSchema_with_optional_fields() throws JsonProcessingException {

        // given
        JsonSchemaElement bookRecord = JsonObjectSchema.builder()
                .addStringProperty("author")
                .addStringProperty("title")
                .addEnumProperty("style", List.of("classical", "modern"))
                .addIntegerProperty("publicationYear")
                .required("author", "title")
                .build();

        // when
        Map<String, Object> map = toAnthropicSchema(bookRecord);

        // then
        assertThat(Json.toJson(map)).isEqualToIgnoringWhitespace("""
                        {
                          "type": "object",
                          "properties": {
                              "author": { "type": "string" },
                              "title": { "type": "string" },
                              "style": {
                                "type": "string",
                                "enum": ["classical", "modern"]
                              },
                              "publicationYear": { "type": "integer" }
                          },
                          "required": ["author", "title"],
                          "additionalProperties": false
                        }
                       """);
    }

    static Stream<Arguments> test_toAnthropicTool() {
        return Stream.of(
                Arguments.of(
                        ToolSpecification.builder()
                                .name("name")
                                .description("description")
                                .parameters(JsonObjectSchema.builder()
                                        .addStringProperty("parameter")
                                        .required("parameter")
                                        .build())
                                .build(),
                        AnthropicTool.builder()
                                .name("name")
                                .description("description")
                                .inputSchema(AnthropicToolSchema.builder()
                                        .properties(singletonMap("parameter", singletonMap("type", "string")))
                                        .required(singletonList("parameter"))
                                        .build())
                                .build()),
                Arguments.of(
                        ToolSpecification.builder().name("tool").build(),
                        AnthropicTool.builder()
                                .name("tool")
                                .inputSchema(AnthropicToolSchema.builder()
                                        .properties(emptyMap())
                                        .required(emptyList())
                                        .build())
                                .build()));
    }

    @Test
    void per_tool_strict_true_should_override_model_level_null() {
        // given
        ToolSpecification toolSpec = ToolSpecification.builder()
                .name("strict_tool")
                .description("description")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("param")
                        .required("param")
                        .build())
                .strict(true)
                .build();

        // when - model-level strictTools is null
        AnthropicTool tool = toAnthropicTool(toolSpec, AnthropicCacheType.NO_CACHE, Set.of(), null);

        // then
        assertThat(tool.strict).isTrue();
        assertThat(tool.inputSchema.additionalProperties).isFalse();
    }

    @Test
    void per_tool_strict_false_should_override_model_level_true() {
        // given
        ToolSpecification toolSpec = ToolSpecification.builder()
                .name("non_strict_tool")
                .description("description")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("param")
                        .required("param")
                        .build())
                .strict(false)
                .build();

        // when - model-level strictTools is true
        AnthropicTool tool = toAnthropicTool(toolSpec, AnthropicCacheType.NO_CACHE, Set.of(), true);

        // then
        assertThat(tool.strict).isNull();
        assertThat(tool.inputSchema.additionalProperties).isNull();
    }

    @Test
    void per_tool_strict_null_should_fall_back_to_model_level() {
        // given
        ToolSpecification toolSpec = ToolSpecification.builder()
                .name("default_tool")
                .description("description")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("param")
                        .required("param")
                        .build())
                .build();

        // when - model-level strictTools is true
        AnthropicTool tool = toAnthropicTool(toolSpec, AnthropicCacheType.NO_CACHE, Set.of(), true);

        // then - falls back to model-level
        assertThat(tool.strict).isTrue();
        assertThat(tool.inputSchema.additionalProperties).isFalse();
    }

    @Test
    void should_retain_keys() {
        assertThat(retainKeys(Map.of(), Set.of())).isEqualTo(Map.of());
        assertThat(retainKeys(Map.of("one", "one"), Set.of("one"))).isEqualTo(Map.of("one", "one"));
        assertThat(retainKeys(Map.of("one", "one"), Set.of("two"))).isEqualTo(Map.of());
        assertThat(retainKeys(Map.of("one", "one", "two", "two"), Set.of("one")))
                .isEqualTo(Map.of("one", "one"));
    }

    @Test
    void should_extract_server_tool_results_when_enabled() {
        // given
        AnthropicContent textContent = AnthropicContent.builder()
                .type("text")
                .text("Here are the search results")
                .build();

        AnthropicContent webSearchResult = AnthropicContent.builder()
                .type("web_search_tool_result")
                .toolUseId("srvtoolu_123")
                .content(List.of(Map.of(
                        "type", "web_search_result",
                        "url", "https://example.com",
                        "title", "Example")))
                .build();

        List<AnthropicContent> contents = List.of(textContent, webSearchResult);

        // when
        AiMessage aiMessage = toAiMessage(contents, false, true);

        // then
        assertThat(aiMessage.text()).isEqualTo("Here are the search results");

        List<AnthropicServerToolResult> results = aiMessage.attribute(SERVER_TOOL_RESULTS_KEY, List.class);
        assertThat(results).hasSize(1);
        assertThat(results.get(0).type()).isEqualTo("web_search_tool_result");
        assertThat(results.get(0).toolUseId()).isEqualTo("srvtoolu_123");
        assertThat(results.get(0).content()).isNotNull();
    }

    @Test
    void should_not_extract_server_tool_results_when_disabled() {
        // given
        AnthropicContent webSearchResult = AnthropicContent.builder()
                .type("web_search_tool_result")
                .toolUseId("srvtoolu_123")
                .content(List.of(Map.of("url", "https://example.com")))
                .build();

        // when
        AiMessage aiMessage = toAiMessage(List.of(webSearchResult), false, false);

        // then
        assertThat(aiMessage.attributes()).doesNotContainKey(SERVER_TOOL_RESULTS_KEY);
    }

    @Test
    void should_map_user_message_with_cache_control_metadata() {
        // Given
        UserMessage userMessage = UserMessage.from("Hello cached world");
        userMessage.attributes().put("cache_control", "ephemeral");

        // When
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(userMessage));

        // Then
        assertThat(anthropicMessages).hasSize(1);
        AnthropicMessage message = anthropicMessages.get(0);

        assertThat(message.content).hasSize(1);

        AnthropicMessageContent content = message.content.get(0);

        assertThat(content).isInstanceOf(AnthropicTextContent.class);

        AnthropicTextContent textContent = (AnthropicTextContent) content;

        assertThat(textContent.text).isEqualTo("Hello cached world");

        assertThat(textContent.cacheControl).isNotNull();
        assertThat(textContent.cacheControl).extracting("type").isEqualTo("ephemeral");
    }

    @Test
    void should_only_apply_cache_control_to_last_item_when_multiple_items_present() {
        // Given
        UserMessage userMessage = UserMessage.from(TextContent.from("First item"), TextContent.from("Second item"));
        userMessage.attributes().put("cache_control", "ephemeral");

        // When
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(userMessage));

        // Then
        assertThat(anthropicMessages).hasSize(1);
        AnthropicMessage message = anthropicMessages.get(0);
        assertThat(message.content).hasSize(2);

        // First item should NOT have cache control
        AnthropicTextContent first = (AnthropicTextContent) message.content.get(0);
        assertThat(first.text).isEqualTo("First item");
        assertThat(first.cacheControl).isNull();

        // Second (last) item SHOULD have cache control
        AnthropicTextContent second = (AnthropicTextContent) message.content.get(1);
        assertThat(second.text).isEqualTo("Second item");

        // FIX: Use extracting("type") to access the internal class field safely
        assertThat(second.cacheControl).isNotNull();
        assertThat(second.cacheControl).extracting("type").isEqualTo("ephemeral");
    }

    @Test
    void should_map_ai_message_text_with_cache_control_metadata() {
        // given
        AiMessage aiMessage = AiMessage.builder()
                .text("Hi")
                .attributes(singletonMap("cache_control", "ephemeral"))
                .build();

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage));

        // then
        assertThat(anthropicMessages).hasSize(1);
        AnthropicMessage message = anthropicMessages.get(0);
        assertThat(message.content).hasSize(1);

        AnthropicTextContent textContent = (AnthropicTextContent) message.content.get(0);
        assertThat(textContent.text).isEqualTo("Hi");
        assertThat(textContent.cacheControl).isNotNull();
        assertThat(textContent.cacheControl).extracting("type").isEqualTo("ephemeral");
    }

    @Test
    void should_apply_cache_control_to_last_content_block_of_ai_message_with_tool_execution_requests() {
        // given
        AiMessage aiMessage = AiMessage.builder()
                .text("Let me check that")
                .toolExecutionRequests(singletonList(ToolExecutionRequest.builder()
                        .id("12345")
                        .name("calculator")
                        .arguments("{\"first\": 2, \"second\": 2}")
                        .build()))
                .attributes(singletonMap("cache_control", "ephemeral"))
                .build();

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage));

        // then
        AnthropicMessage message = anthropicMessages.get(0);
        assertThat(message.content).hasSize(2);

        AnthropicTextContent textContent = (AnthropicTextContent) message.content.get(0);
        assertThat(textContent.cacheControl).isNull();

        AnthropicToolUseContent toolUseContent = (AnthropicToolUseContent) message.content.get(1);
        assertThat(toolUseContent.cacheControl).isNotNull();
        assertThat(toolUseContent.cacheControl).extracting("type").isEqualTo("ephemeral");
    }

    @Test
    void should_not_apply_cache_control_to_ai_message_without_cache_control_attribute() {
        // given
        AiMessage aiMessage = AiMessage.from("Hi");

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage));

        // then
        AnthropicTextContent textContent =
                (AnthropicTextContent) anthropicMessages.get(0).content.get(0);
        assertThat(textContent.cacheControl).isNull();
    }

    @Test
    void should_map_tool_execution_result_message_with_single_text_and_cache_control_metadata() {
        // given
        ToolExecutionResultMessage toolExecutionResultMessage = ToolExecutionResultMessage.builder()
                .id("12345")
                .toolName("calculator")
                .text("4")
                .attributes(singletonMap("cache_control", "ephemeral"))
                .build();

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(toolExecutionResultMessage));

        // then
        assertThat(anthropicMessages).hasSize(1);
        AnthropicToolResultContent content =
                (AnthropicToolResultContent) anthropicMessages.get(0).content.get(0);
        assertThat(content.content).isEqualTo("4");
        assertThat(content.cacheControl).isNotNull();
        assertThat(content.cacheControl).extracting("type").isEqualTo("ephemeral");
    }

    @Test
    void should_serialize_base64_tool_image_as_native_image_block() throws Exception {
        ToolExecutionResultMessage message = ToolExecutionResultMessage.builder()
                .id("call_123")
                .toolName("screenshot")
                .contents(TextContent.from("diagnostic screenshot"), ImageContent.from("iVBORw0KGgo=", "image/png"))
                .isError(true)
                .build();
        AnthropicToolResultContent toolResult = (AnthropicToolResultContent)
                toAnthropicMessages(List.of(message)).get(0).content.get(0);
        com.fasterxml.jackson.databind.JsonNode json = new ObjectMapper().readTree(Json.toJson(toolResult));
        assertThat(json.get("type").asText()).isEqualTo("tool_result");
        assertThat(json.get("tool_use_id").asText()).isEqualTo("call_123");
        assertThat(json.get("is_error").asBoolean()).isTrue();
        assertThat(json.get("content").get(0).get("text").asText()).isEqualTo("diagnostic screenshot");
        com.fasterxml.jackson.databind.JsonNode image = json.get("content").get(1);
        assertThat(image.get("type").asText()).isEqualTo("image");
        assertThat(image.get("source").get("type").asText()).isEqualTo("base64");
        assertThat(image.get("source").get("media_type").asText()).isEqualTo("image/png");
        assertThat(image.get("source").get("data").asText()).isEqualTo("iVBORw0KGgo=");
    }

    @Test
    void should_map_tool_execution_result_message_with_multiple_content_blocks_and_cache_control_metadata() {
        // given
        ToolExecutionResultMessage toolExecutionResultMessage = ToolExecutionResultMessage.builder()
                .id("12345")
                .toolName("calculator")
                .contents(TextContent.from("here is the chart"), ImageContent.from(DICE_IMAGE_URL))
                .attributes(singletonMap("cache_control", "ephemeral"))
                .build();

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(toolExecutionResultMessage));

        // then
        AnthropicToolResultContent content =
                (AnthropicToolResultContent) anthropicMessages.get(0).content.get(0);
        // cache control is applied to the outer tool_result block, not an inner content block
        assertThat(content.cacheControl).isNotNull();
        assertThat(content.cacheControl).extracting("type").isEqualTo("ephemeral");
        assertThat(content.content).isInstanceOf(List.class);
    }

    @Test
    void should_not_apply_cache_control_to_tool_execution_result_message_without_cache_control_attribute() {
        // given
        ToolExecutionResultMessage toolExecutionResultMessage =
                ToolExecutionResultMessage.from("12345", "calculator", "4");

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(toolExecutionResultMessage));

        // then
        AnthropicToolResultContent content =
                (AnthropicToolResultContent) anthropicMessages.get(0).content.get(0);
        assertThat(content.cacheControl).isNull();
    }

    @Test
    void should_only_apply_cache_control_to_last_tool_when_multiple_tools_present() {
        // given
        ToolSpecification firstTool = ToolSpecification.builder()
                .name("getWeather")
                .description("Gets the weather")
                .build();
        ToolSpecification secondTool = ToolSpecification.builder()
                .name("getStockPrice")
                .description("Gets a stock price")
                .build();

        // when
        List<AnthropicTool> tools =
                toAnthropicTools(List.of(firstTool, secondTool), AnthropicCacheType.EPHEMERAL, false);

        // then
        assertThat(tools).hasSize(2);

        // first tool should NOT have cache control
        assertThat(tools.get(0).name).isEqualTo("getWeather");
        assertThat(tools.get(0).cacheControl).isNull();

        // second (last) tool SHOULD have cache control
        assertThat(tools.get(1).name).isEqualTo("getStockPrice");
        assertThat(tools.get(1).cacheControl).isNotNull();
        assertThat(tools.get(1).cacheControl).extracting("type").isEqualTo("ephemeral");
    }

    @Test
    void should_only_apply_cache_control_to_last_tool_even_when_an_earlier_tool_is_structurally_equal() {
        // given two structurally identical ToolSpecifications (same name, description, parameters, metadata, strict)
        ToolSpecification firstTool = ToolSpecification.builder()
                .name("getWeather")
                .description("Gets the weather")
                .build();
        ToolSpecification duplicateOfFirstTool = ToolSpecification.builder()
                .name("getWeather")
                .description("Gets the weather")
                .build();

        // sanity check: these are genuinely equal by value, not by reference, which is what makes the bug reachable
        assertThat(firstTool).isNotSameAs(duplicateOfFirstTool).isEqualTo(duplicateOfFirstTool);

        // when
        List<AnthropicTool> tools =
                toAnthropicTools(List.of(firstTool, duplicateOfFirstTool), AnthropicCacheType.EPHEMERAL, false);

        // then
        assertThat(tools).hasSize(2);

        // only the tool at the true last index should have cache control...
        assertThat(tools.get(1).cacheControl).isNotNull();
        assertThat(tools.get(1).cacheControl).extracting("type").isEqualTo("ephemeral");

        // ...even though it is structurally equal to the first one
        assertThat(tools.get(0).cacheControl).isNull();
    }

    @Test
    void mid_conversation_system_messages_disabled_sends_all_system_messages_via_top_level_system_prompt() {
        // given
        List<ChatMessage> messages = asList(
                SystemMessage.from("leading"),
                UserMessage.from("hi"),
                SystemMessage.from("mid-conversation"),
                UserMessage.from("bye"));

        // when
        List<AnthropicTextContent> systemPrompt = toAnthropicSystemPrompt(messages, AnthropicCacheType.NO_CACHE, false);
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(messages, false, false);

        // then - both system messages go to the top-level system prompt, none are inlined
        assertThat(systemPrompt)
                .containsExactly(new AnthropicTextContent("leading"), new AnthropicTextContent("mid-conversation"));
        assertThat(anthropicMessages)
                .containsExactly(
                        new AnthropicMessage(USER, singletonList(new AnthropicTextContent("hi"))),
                        new AnthropicMessage(USER, singletonList(new AnthropicTextContent("bye"))));
    }

    @Test
    void mid_conversation_system_messages_enabled_keeps_only_leading_system_messages_in_top_level_system_prompt() {
        // given
        List<ChatMessage> messages = asList(
                SystemMessage.from("leading-1"),
                SystemMessage.from("leading-2"),
                UserMessage.from("hi"),
                SystemMessage.from("mid-conversation"),
                UserMessage.from("bye"));

        // when
        List<AnthropicTextContent> systemPrompt = toAnthropicSystemPrompt(messages, AnthropicCacheType.NO_CACHE, true);
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(messages, false, true);

        // then - only the leading (pre-conversation) system messages populate the top-level system prompt
        assertThat(systemPrompt)
                .containsExactly(new AnthropicTextContent("leading-1"), new AnthropicTextContent("leading-2"));

        // and the mid-conversation system message is emitted inline, in order, as a system-role message
        assertThat(anthropicMessages)
                .containsExactly(
                        new AnthropicMessage(USER, singletonList(new AnthropicTextContent("hi"))),
                        new AnthropicMessage(SYSTEM, singletonList(new AnthropicTextContent("mid-conversation"))),
                        new AnthropicMessage(USER, singletonList(new AnthropicTextContent("bye"))));
    }

    @Test
    void only_last_system_message_gets_cache_control_when_duplicate_texts_present() {
        // given two system messages with identical text
        List<ChatMessage> messages =
                asList(SystemMessage.from("same"), SystemMessage.from("same"), UserMessage.from("hi"));

        // when
        List<AnthropicTextContent> systemPrompt =
                toAnthropicSystemPrompt(messages, AnthropicCacheType.EPHEMERAL, false);

        // then - only the last system message receives the cache_control block, by position not by value
        assertThat(systemPrompt).hasSize(2);
        assertThat(systemPrompt.get(0).text).isEqualTo("same");
        assertThat(systemPrompt.get(0).cacheControl).isNull();
        assertThat(systemPrompt.get(1).text).isEqualTo("same");
        assertThat(systemPrompt.get(1).cacheControl).isNotNull();
        assertThat(systemPrompt.get(1).cacheControl).extracting("type").isEqualTo("ephemeral");
    }

    @Test
    void mid_conversation_system_messages_enabled_inlines_system_message_after_pending_tool_result() {
        // given a system message that appears mid-conversation, right after a tool result
        List<ChatMessage> messages = asList(
                UserMessage.from("calc 2+2"),
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name("calculator")
                        .arguments("{}")
                        .build()),
                ToolExecutionResultMessage.from("1", "calculator", "4"),
                SystemMessage.from("be concise"),
                UserMessage.from("thanks"));

        // when
        List<AnthropicTextContent> systemPrompt = toAnthropicSystemPrompt(messages, AnthropicCacheType.NO_CACHE, true);
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(messages, false, true);

        // then - no leading system message, so the top-level system prompt is empty
        assertThat(systemPrompt).isEmpty();

        // and the pending tool result is flushed before the inline system message, which precedes the next user message
        assertThat(anthropicMessages)
                .containsExactly(
                        new AnthropicMessage(USER, singletonList(new AnthropicTextContent("calc 2+2"))),
                        new AnthropicMessage(
                                ASSISTANT,
                                singletonList(AnthropicToolUseContent.builder()
                                        .id("1")
                                        .name("calculator")
                                        .input("{}")
                                        .build())),
                        new AnthropicMessage(USER, singletonList(new AnthropicToolResultContent("1", "4", null))),
                        new AnthropicMessage(SYSTEM, singletonList(new AnthropicTextContent("be concise"))),
                        new AnthropicMessage(USER, singletonList(new AnthropicTextContent("thanks"))));
    }

    @Test
    void should_map_null_diagnostics_to_null() {
        assertThat(toCacheDiagnostics(null)).isNull();
    }

    @Test
    void should_map_diagnostics_with_no_cache_miss_reason_to_null_reason_type() {
        // Given
        AnthropicDiagnostics anthropicDiagnostics = new AnthropicDiagnostics();
        anthropicDiagnostics.cacheMissReason = null;

        // When
        AnthropicCacheDiagnostics cacheDiagnostics = toCacheDiagnostics(anthropicDiagnostics);

        // Then
        assertThat(cacheDiagnostics).isNotNull();
        assertThat(cacheDiagnostics.cacheMissReasonType()).isNull();
        assertThat(cacheDiagnostics.cacheMissedInputTokens()).isNull();
    }

    @Test
    void should_map_diagnostics_with_cache_miss_reason() {
        // Given
        AnthropicCacheMissReason reason = new AnthropicCacheMissReason();
        reason.type = "system_changed";
        reason.cacheMissedInputTokens = 41850;
        AnthropicDiagnostics anthropicDiagnostics = new AnthropicDiagnostics();
        anthropicDiagnostics.cacheMissReason = reason;

        // When
        AnthropicCacheDiagnostics cacheDiagnostics = toCacheDiagnostics(anthropicDiagnostics);

        // Then
        assertThat(cacheDiagnostics.cacheMissReasonType()).isEqualTo("system_changed");
        assertThat(cacheDiagnostics.cacheMissedInputTokens()).isEqualTo(41850);
    }

    @Test
    void should_apply_cache_control_to_last_content_block_of_user_message_ending_with_image() {
        // given
        UserMessage userMessage = UserMessage.from(
                TextContent.from("What is on this image?"),
                ImageContent.from(
                        Image.builder().url(URI.create(DICE_IMAGE_URL)).build()));
        userMessage.attributes().put("cache_control", "ephemeral");

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(userMessage));

        // then
        AnthropicTextContent textContent =
                (AnthropicTextContent) anthropicMessages.get(0).content.get(0);
        assertThat(textContent.cacheControl).isNull();

        AnthropicImageContent imageContent =
                (AnthropicImageContent) anthropicMessages.get(0).content.get(1);
        assertThat(imageContent.cacheControl).isNotNull();
        assertThat(imageContent.cacheControl).extracting("type").isEqualTo("ephemeral");
    }

    @Test
    void should_apply_cache_control_to_last_content_block_of_user_message_ending_with_pdf() {
        // given
        UserMessage userMessage = UserMessage.from(
                TextContent.from("What is in this document?"),
                PdfFileContent.from(URI.create("https://example.com/document.pdf")));
        userMessage.attributes().put("cache_control", "ephemeral");

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(userMessage));

        // then
        AnthropicTextContent textContent =
                (AnthropicTextContent) anthropicMessages.get(0).content.get(0);
        assertThat(textContent.cacheControl).isNull();

        AnthropicPdfContent pdfContent =
                (AnthropicPdfContent) anthropicMessages.get(0).content.get(1);
        assertThat(pdfContent.cacheControl).isNotNull();
        assertThat(pdfContent.cacheControl).extracting("type").isEqualTo("ephemeral");
    }

    @Test
    void should_not_apply_cache_control_to_image_content_when_not_last_item() {
        // given
        UserMessage userMessage = UserMessage.from(
                ImageContent.from(
                        Image.builder().url(URI.create(DICE_IMAGE_URL)).build()),
                TextContent.from("What is on this image?"));
        userMessage.attributes().put("cache_control", "ephemeral");

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(userMessage));

        // then
        AnthropicImageContent imageContent =
                (AnthropicImageContent) anthropicMessages.get(0).content.get(0);
        assertThat(imageContent.cacheControl).isNull();

        AnthropicTextContent textContent =
                (AnthropicTextContent) anthropicMessages.get(0).content.get(1);
        assertThat(textContent.cacheControl).isNotNull();
    }

    @Test
    void should_apply_cache_control_to_base64_image_content() {
        // given
        UserMessage userMessage = UserMessage.from(ImageContent.from(BASE64_IMAGE_DATA, "image/png"));
        userMessage.attributes().put("cache_control", "ephemeral");

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(userMessage));

        // then
        AnthropicImageContent imageContent =
                (AnthropicImageContent) anthropicMessages.get(0).content.get(0);
        assertThat(imageContent.source.type).isEqualTo("base64");
        assertThat(imageContent.cacheControl).isNotNull();
        assertThat(imageContent.cacheControl).extracting("type").isEqualTo("ephemeral");
    }

    @Test
    void should_apply_cache_control_to_base64_pdf_content() {
        // given
        UserMessage userMessage = UserMessage.from(PdfFileContent.from(BASE64_PDF_DATA, "application/pdf"));
        userMessage.attributes().put("cache_control", "ephemeral");

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(userMessage));

        // then
        AnthropicPdfContent pdfContent =
                (AnthropicPdfContent) anthropicMessages.get(0).content.get(0);
        assertThat(pdfContent.source.type).isEqualTo("base64");
        assertThat(pdfContent.cacheControl).isNotNull();
        assertThat(pdfContent.cacheControl).extracting("type").isEqualTo("ephemeral");
    }

    @Test
    void should_not_apply_cache_control_to_image_content_without_cache_control_attribute() {
        // given
        UserMessage userMessage = UserMessage.from(ImageContent.from(
                Image.builder().url(URI.create(DICE_IMAGE_URL)).build()));

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(userMessage));

        // then
        AnthropicImageContent imageContent =
                (AnthropicImageContent) anthropicMessages.get(0).content.get(0);
        assertThat(imageContent.cacheControl).isNull();
    }

    @Test
    void should_not_apply_cache_control_to_pdf_content_without_cache_control_attribute() {
        // given
        UserMessage userMessage = UserMessage.from(PdfFileContent.from(URI.create("https://example.com/document.pdf")));

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(userMessage));

        // then
        AnthropicPdfContent pdfContent =
                (AnthropicPdfContent) anthropicMessages.get(0).content.get(0);
        assertThat(pdfContent.cacheControl).isNull();
    }

    @Test
    void should_serialize_image_content_with_cache_control_next_to_source() throws JsonProcessingException {
        // given
        UserMessage userMessage = UserMessage.from(ImageContent.from(
                Image.builder().url(URI.create(DICE_IMAGE_URL)).build()));
        userMessage.attributes().put("cache_control", "ephemeral");

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(userMessage));

        // then
        String json = Json.toJson(anthropicMessages.get(0).content.get(0));
        assertThat(json).isEqualToIgnoringWhitespace("""
                        {
                          "type": "image",
                          "cache_control": {"type": "ephemeral"},
                          "source": {"type": "url", "url": "%s"}
                        }
                        """.formatted(DICE_IMAGE_URL));
    }

    @Test
    void should_serialize_pdf_content_with_cache_control_next_to_source() throws JsonProcessingException {
        // given
        UserMessage userMessage = UserMessage.from(PdfFileContent.from(BASE64_PDF_DATA, "application/pdf"));
        userMessage.attributes().put("cache_control", "ephemeral");

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(userMessage));

        // then
        String json = Json.toJson(anthropicMessages.get(0).content.get(0));
        assertThat(json).isEqualToIgnoringWhitespace("""
                        {
                          "type": "document",
                          "cache_control": {"type": "ephemeral"},
                          "source": {"type": "base64", "media_type": "application/pdf", "data": "%s"}
                        }
                        """.formatted(BASE64_PDF_DATA));
    }

    @Test
    void should_send_thinking_block_that_has_only_a_signature() {
        // given an assistant turn whose thinking text is empty and whose reasoning is carried entirely by the
        // (encrypted) signature: this is what a model returns when "thinking.display" is "omitted",
        // which is the default for claude-sonnet-5, claude-opus-5 and others
        String signature = "EoAECpABCBEYAipARsBWFsXRge7q";

        AnthropicContent thinking = AnthropicContent.builder()
                .type("thinking")
                .thinking("")
                .signature(signature)
                .build();

        AnthropicContent toolUse = AnthropicContent.builder()
                .type("tool_use")
                .id("tool-1")
                .name("getWeather")
                .input(emptyMap())
                .build();

        AiMessage aiMessage = toAiMessage(asList(thinking, toolUse), true);
        // "toAiMessage" turns the empty thinking text into null, so only the signature survives
        assertThat(aiMessage.thinking()).isNull();
        assertThat(aiMessage.attribute(THINKING_SIGNATURE_KEY, String.class)).isEqualTo(signature);

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        // then the block must still be echoed back: Anthropic requires the assistant turn to be sent back unchanged
        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "thinking", "thinking": "", "signature": "EoAECpABCBEYAipARsBWFsXRge7q"},
                  {"type": "tool_use", "id": "tool-1", "name": "getWeather", "input": {}}
                ]
                """);
    }

    @Test
    void should_send_thinking_block_that_has_only_a_signature_when_thinking_text_is_empty() {
        // given an AiMessage that carries an empty instead of a null thinking text,
        // for example one restored from a serialized chat memory
        AiMessage aiMessage = AiMessage.builder()
                .thinking("")
                .attributes(singletonMap(THINKING_SIGNATURE_KEY, "sig-abc"))
                .toolExecutionRequests(singletonList(ToolExecutionRequest.builder()
                        .id("tool-1")
                        .name("getWeather")
                        .arguments("{}")
                        .build()))
                .build();

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        // then
        AnthropicMessageContent content = anthropicMessages.get(0).content.get(0);
        assertThat(content).isInstanceOf(AnthropicThinkingContent.class);

        AnthropicThinkingContent thinkingContent = (AnthropicThinkingContent) content;
        assertThat(thinkingContent.thinking).isEmpty();
        assertThat(thinkingContent.signature).isEqualTo("sig-abc");
    }

    @Test
    void should_send_thinking_block_with_both_text_and_signature() {
        AiMessage aiMessage = AiMessage.builder()
                .text("Hello")
                .thinking("Let me think about this")
                .attributes(singletonMap(THINKING_SIGNATURE_KEY, "sig-abc"))
                .build();

        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        AnthropicMessageContent content = anthropicMessages.get(0).content.get(0);
        assertThat(content).isInstanceOf(AnthropicThinkingContent.class);
        AnthropicThinkingContent thinkingContent = (AnthropicThinkingContent) content;
        assertThat(thinkingContent.thinking).isEqualTo("Let me think about this");
        assertThat(thinkingContent.signature).isEqualTo("sig-abc");
    }

    @ParameterizedTest
    @NullAndEmptySource
    void should_not_send_thinking_block_when_there_is_neither_text_nor_signature(String thinking) {
        AiMessage aiMessage =
                AiMessage.builder().text("Hello").thinking(thinking).build();

        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        assertThat(anthropicMessages.get(0).content).noneMatch(AnthropicThinkingContent.class::isInstance);
    }

    @Test
    void should_not_send_thinking_block_when_sendThinking_is_false() {
        AiMessage aiMessage = AiMessage.builder()
                .text("Hello")
                .thinking("")
                .attributes(singletonMap(THINKING_SIGNATURE_KEY, "sig-abc"))
                .build();

        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), false);

        assertThat(anthropicMessages.get(0).content).noneMatch(AnthropicThinkingContent.class::isInstance);
    }

    @Test
    void should_not_send_thinking_block_that_has_text_but_no_signature() {
        // given an AiMessage with thinking text but no signature,
        // for example one produced by another provider or built by hand (issue #7342)
        AiMessage aiMessage = AiMessage.builder()
                .text("Hello")
                .thinking("Let me think about this")
                .build();

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        // then the API would reject it with "thinking.signature: Field required"
        assertThat(anthropicMessages.get(0).content).noneMatch(AnthropicThinkingContent.class::isInstance);
        assertThat(anthropicMessages.get(0).content)
                .singleElement()
                .isInstanceOfSatisfying(
                        AnthropicTextContent.class,
                        text -> assertThat(text.text).isEqualTo("Hello"));
    }

    @Test
    void should_not_send_thinking_block_without_signature_from_content_blocks() {
        AiMessage aiMessage = AiMessage.builder()
                .text("Hello")
                .thinking("Let me think about this")
                .attributes(singletonMap(
                        CONTENT_BLOCKS_KEY,
                        List.of(
                                Map.of("type", "thinking", "thinking", "Let me think about this"),
                                Map.of("type", "text", "text", "Hello"))))
                .build();

        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "text", "text": "Hello"}
                ]
                """);
    }

    @Test
    void should_join_adjacent_text_blocks_without_line_break() {
        // given text blocks split around citations, as in the Anthropic citations docs (issue #7172)
        List<AnthropicContent> contents = List.of(
                textBlock("According to the document, "),
                textBlock("the grass is green"),
                textBlock(" and "),
                textBlock("the sky is blue"),
                textBlock(".\ngrass_color: "),
                textBlock("green"));

        // when
        AiMessage aiMessage = toAiMessage(contents);

        // then
        assertThat(aiMessage.text())
                .isEqualTo("According to the document, the grass is green and the sky is blue.\ngrass_color: green");
    }

    @Test
    void should_separate_text_blocks_with_line_break_when_another_block_is_between_them() {
        // given a web search: text, server_tool_use, web_search_tool_result, text
        List<AnthropicContent> contents = List.of(
                textBlock("I'll search for that."),
                AnthropicContent.builder()
                        .type("server_tool_use")
                        .id("srvtoolu_1")
                        .name("web_search")
                        .build(),
                AnthropicContent.builder()
                        .type("web_search_tool_result")
                        .toolUseId("srvtoolu_1")
                        .build(),
                textBlock("Based on the results, "),
                textBlock("Claude Shannon was born in 1916."));

        // when
        AiMessage aiMessage = toAiMessage(contents);

        // then
        assertThat(aiMessage.text())
                .isEqualTo("I'll search for that.\nBased on the results, Claude Shannon was born in 1916.");
    }

    @Test
    void should_send_each_thinking_block_back_with_its_own_signature_at_its_original_position() {
        // given a response where the model writes a progress update (a separate thinking block)
        // before each tool call
        List<AnthropicContent> contents = List.of(
                thinkingBlock("I need the weather and the time.", "sig-1"),
                textBlock("Let me check."),
                thinkingBlock("First the weather.", "sig-2"),
                toolUseBlock("tool-1", "getWeather"),
                thinkingBlock("Now the time.", "sig-3"),
                toolUseBlock("tool-2", "getTime"));

        AiMessage aiMessage = toAiMessage(contents, true);

        // the flat fields stay as before
        assertThat(aiMessage.text()).isEqualTo("Let me check.");
        assertThat(aiMessage.thinking())
                .isEqualTo("I need the weather and the time.\nFirst the weather.\nNow the time.");
        assertThat(aiMessage.attribute(THINKING_SIGNATURE_KEY, String.class)).isEqualTo("sig-1\nsig-2\nsig-3");

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        // then
        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "thinking", "thinking": "I need the weather and the time.", "signature": "sig-1"},
                  {"type": "text", "text": "Let me check."},
                  {"type": "thinking", "thinking": "First the weather.", "signature": "sig-2"},
                  {"type": "tool_use", "id": "tool-1", "name": "getWeather", "input": {}},
                  {"type": "thinking", "thinking": "Now the time.", "signature": "sig-3"},
                  {"type": "tool_use", "id": "tool-2", "name": "getTime", "input": {}}
                ]
                """);
    }

    @Test
    void should_send_thinking_blocks_back_unchanged_after_chat_memory_serialization() {
        // given
        List<AnthropicContent> contents = List.of(
                thinkingBlock("", "sig-1"),
                AnthropicContent.builder().type("redacted_thinking").data("redacted-1").build(),
                toolUseBlock("tool-1", "getWeather"),
                thinkingBlock("", "sig-2"),
                toolUseBlock("tool-2", "getTime"));
        AiMessage aiMessage = toAiMessage(contents, true);

        // when
        AiMessage restored = (AiMessage)
                ChatMessageDeserializer.messageFromJson(ChatMessageSerializer.messageToJson(aiMessage));
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(restored), true);

        // then
        assertThat(restored).isEqualTo(aiMessage);
        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "thinking", "thinking": "", "signature": "sig-1"},
                  {"type": "redacted_thinking", "data": "redacted-1"},
                  {"type": "tool_use", "id": "tool-1", "name": "getWeather", "input": {}},
                  {"type": "thinking", "thinking": "", "signature": "sig-2"},
                  {"type": "tool_use", "id": "tool-2", "name": "getTime", "input": {}}
                ]
                """);
    }

    @Test
    void should_send_changed_message_without_its_thinking() {
        // given an AiMessage whose text and tool calls were changed after the response,
        // for example by an output guardrail
        AiMessage original = toAiMessage(
                List.of(
                        thinkingBlock("First", "sig-1"),
                        textBlock("Original text"),
                        toolUseBlock("tool-1", "a"),
                        thinkingBlock("Second", "sig-2"),
                        toolUseBlock("tool-2", "b")),
                true);
        AiMessage aiMessage = original.toBuilder()
                .text("Rewritten text")
                .toolExecutionRequests(List.of(
                        ToolExecutionRequest.builder()
                                .id("tool-2")
                                .name("b")
                                .arguments("{\"changed\":true}")
                                .build(),
                        ToolExecutionRequest.builder()
                                .id("tool-1")
                                .name("a")
                                .arguments("{}")
                                .build()))
                .build();

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        // then the thinking blocks are not sent: the API accepts them only together with the original content
        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "text", "text": "Rewritten text"},
                  {"type": "tool_use", "id": "tool-2", "name": "b", "input": {"changed": true}},
                  {"type": "tool_use", "id": "tool-1", "name": "a", "input": {}}
                ]
                """);
    }

    @Test
    void should_send_message_without_its_thinking_when_only_the_text_was_changed() {
        AiMessage original = toAiMessage(List.of(thinkingBlock("Plan", "sig-1"), textBlock("Original")), true);
        AiMessage aiMessage = original.toBuilder().text("Rewritten").build();

        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "text", "text": "Rewritten"}
                ]
                """);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "Changed thinking")
    void should_send_message_without_its_thinking_when_the_thinking_was_cleared_or_changed(String thinking) {
        AiMessage original = toAiMessage(List.of(thinkingBlock("Plan", "sig-1"), textBlock("Hello")), true);
        AiMessage aiMessage = original.toBuilder().thinking(thinking).build();

        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "text", "text": "Hello"}
                ]
                """);
    }

    @Test
    void should_send_message_without_its_thinking_when_a_tool_call_was_added() {
        AiMessage original = toAiMessage(List.of(thinkingBlock("Plan", "sig-1"), toolUseBlock("tool-1", "a")), true);
        AiMessage aiMessage = original.toBuilder()
                .toolExecutionRequests(List.of(
                        original.toolExecutionRequests().get(0),
                        ToolExecutionRequest.builder()
                                .id("tool-2")
                                .name("b")
                                .arguments("{}")
                                .build()))
                .build();

        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "tool_use", "id": "tool-1", "name": "a", "input": {}},
                  {"type": "tool_use", "id": "tool-2", "name": "b", "input": {}}
                ]
                """);
    }

    @Test
    void should_treat_tool_arguments_with_other_formatting_as_unchanged() {
        // given tool call arguments as streamed by the API, formatted differently from the stored input
        AiMessage original = toAiMessage(
                List.of(
                        thinkingBlock("Plan", "sig-1"),
                        AnthropicContent.builder()
                                .type("tool_use")
                                .id("tool-1")
                                .name("getWeather")
                                .input(Map.of("city", "Ljubljana", "days", 3))
                                .build()),
                true);
        AiMessage aiMessage = original.toBuilder()
                .toolExecutionRequests(List.of(ToolExecutionRequest.builder()
                        .id("tool-1")
                        .name("getWeather")
                        .arguments("{\"days\":3,\"city\":\"Ljubljana\"}")
                        .build()))
                .build();

        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        assertThat(anthropicMessages.get(0).content).first().isInstanceOf(AnthropicRawContent.class);
        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "thinking", "thinking": "Plan", "signature": "sig-1"},
                  {"type": "tool_use", "id": "tool-1", "name": "getWeather", "input": {"city": "Ljubljana", "days": 3}}
                ]
                """);
    }

    @Test
    void should_send_text_blocks_back_at_their_original_positions() {
        // given a response with a thinking block between two text blocks
        AiMessage aiMessage = toAiMessage(
                List.of(
                        thinkingBlock("First", "sig-1"),
                        textBlock("A"),
                        thinkingBlock("Second", "sig-2"),
                        textBlock("B"),
                        toolUseBlock("tool-1", "a")),
                true);
        assertThat(aiMessage.text()).isEqualTo("A\nB");

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        // then
        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "thinking", "thinking": "First", "signature": "sig-1"},
                  {"type": "text", "text": "A"},
                  {"type": "thinking", "thinking": "Second", "signature": "sig-2"},
                  {"type": "text", "text": "B"},
                  {"type": "tool_use", "id": "tool-1", "name": "a", "input": {}}
                ]
                """);
    }

    @Test
    void should_send_server_tool_blocks_and_citations_back_exactly() {
        // given a web search response, parsed from the JSON of the API
        String responseJson = """
                {
                  "id": "msg_1",
                  "type": "message",
                  "role": "assistant",
                  "model": "claude-haiku-5-5",
                  "content": [
                    {"type": "thinking", "thinking": "", "signature": "sig-1"},
                    {"type": "server_tool_use", "id": "srvtoolu_1", "name": "web_search",
                     "input": {"query": "Ljubljana population"}, "caller": {"type": "direct"}},
                    {"type": "web_search_tool_result", "tool_use_id": "srvtoolu_1", "caller": {"type": "direct"},
                     "content": [{"type": "web_search_result", "title": "Ljubljana", "url": "https://example.com",
                                  "encrypted_content": "enc-1", "page_age": null}]},
                    {"type": "thinking", "thinking": "", "signature": "sig-2"},
                    {"type": "text", "text": "Ljubljana has "},
                    {"type": "text", "text": "about 298,000 inhabitants",
                     "citations": [{"type": "web_search_result_location", "url": "https://example.com",
                                    "title": "Ljubljana", "encrypted_index": "idx-1", "cited_text": "298,000"}]},
                    {"type": "text", "text": "."}
                  ],
                  "stop_reason": "end_turn",
                  "usage": {"input_tokens": 10, "output_tokens": 20}
                }
                """;
        AnthropicCreateMessageResponse response = Json.fromJson(responseJson, AnthropicCreateMessageResponse.class);
        AiMessage aiMessage = toAiMessage(response.content, true);
        assertThat(aiMessage.text()).isEqualTo("Ljubljana has about 298,000 inhabitants.");

        // when stored in chat memory and sent back
        AiMessage restored = (AiMessage)
                ChatMessageDeserializer.messageFromJson(ChatMessageSerializer.messageToJson(aiMessage));
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(restored), true);

        // then the turn is sent back exactly as the API returned it
        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "thinking", "thinking": "", "signature": "sig-1"},
                  {"type": "server_tool_use", "id": "srvtoolu_1", "name": "web_search",
                   "input": {"query": "Ljubljana population"}, "caller": {"type": "direct"}},
                  {"type": "web_search_tool_result", "tool_use_id": "srvtoolu_1", "caller": {"type": "direct"},
                   "content": [{"type": "web_search_result", "title": "Ljubljana", "url": "https://example.com",
                                "encrypted_content": "enc-1", "page_age": null}]},
                  {"type": "thinking", "thinking": "", "signature": "sig-2"},
                  {"type": "text", "text": "Ljubljana has "},
                  {"type": "text", "text": "about 298,000 inhabitants",
                   "citations": [{"type": "web_search_result_location", "url": "https://example.com",
                                  "title": "Ljubljana", "encrypted_index": "idx-1", "cited_text": "298,000"}]},
                  {"type": "text", "text": "."}
                ]
                """);
    }

    @Test
    void should_apply_cache_control_to_the_last_text_or_tool_use_block_of_the_stored_blocks() {
        AiMessage aiMessage = toAiMessage(
                List.of(thinkingBlock("Plan", "sig-1"), textBlock("Hello"), toolUseBlock("tool-1", "a")), true);
        Map<String, Object> attributes = new HashMap<>(aiMessage.attributes());
        attributes.put("cache_control", "ephemeral");

        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(
                singletonList(aiMessage.toBuilder().attributes(attributes).build()), true);

        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "thinking", "thinking": "Plan", "signature": "sig-1"},
                  {"type": "text", "text": "Hello"},
                  {"type": "tool_use", "id": "tool-1", "name": "a", "input": {}, "cache_control": {"type": "ephemeral"}}
                ]
                """);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_ignore_content_blocks_attribute_of_unexpected_type(boolean sendThinking) {
        // given an attribute with the same key set by the application or by another integration
        AiMessage aiMessage = AiMessage.builder()
                .text("Hello")
                .thinking("Thinking")
                .attributes(Map.<String, Object>of(
                        CONTENT_BLOCKS_KEY,
                        "something else",
                        THINKING_SIGNATURE_KEY,
                        "sig-1"))
                .build();

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), sendThinking);

        // then the previous behaviour is used
        assertJsonEquals(anthropicMessages.get(0).content, sendThinking ? """
                [
                  {"type": "thinking", "thinking": "Thinking", "signature": "sig-1"},
                  {"type": "text", "text": "Hello"}
                ]
                """ : """
                [
                  {"type": "text", "text": "Hello"}
                ]
                """);
    }

    @ParameterizedTest
    @MethodSource("content_blocks_of_unexpected_shape")
    void should_send_message_without_its_thinking_when_content_blocks_have_unexpected_shape(List<?> contentBlocks) {
        AiMessage aiMessage = AiMessage.builder()
                .text("Hello")
                .attributes(Map.<String, Object>of(CONTENT_BLOCKS_KEY, contentBlocks))
                .build();

        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "text", "text": "Hello"}
                ]
                """);
    }

    static Stream<List<?>> content_blocks_of_unexpected_shape() {
        Map<String, Object> thinking = Map.of("type", "thinking", "thinking", "", "signature", "sig-1");
        Map<String, Object> text = Map.of("type", "text", "text", "Hello");
        return Stream.of(
                List.of(),
                List.of("not a map", thinking, text),
                List.of(Map.of("type", 42), thinking, text),
                List.of(Map.of("type", "thinking", "thinking", 42, "signature", "sig-1"), text),
                List.of(thinking, Map.of("type", "text", "text", "Hello", "id", 42)),
                // not written by LangChain4j: content blocks are stored only for responses with thinking
                List.of(Map.of("type", "text", "text", "Hello", "private_note", "not for the API")));
    }

    @Test
    void should_send_thinking_blocks_from_chat_memory_json() {
        // given a message stored in chat memory, with the attribute keys written as literals
        String json = """
                {
                  "type": "AI",
                  "text": "Let me check.",
                  "thinking": "Plan\\nNext",
                  "toolExecutionRequests": [
                    {"id": "tool-1", "name": "a", "arguments": "{\\"limit\\": 2}"},
                    {"id": "tool-2", "name": "b", "arguments": "{}"}
                  ],
                  "attributes": {
                    "thinking_signature": "sig-1\\nsig-2",
                    "redacted_thinking": ["redacted-1"],
                    "content_blocks": [
                      {"type": "thinking", "thinking": "Plan", "signature": "sig-1"},
                      {"type": "text", "text": "Let me check."},
                      {"type": "tool_use", "id": "tool-1", "name": "a", "input": {"limit": 2}},
                      {"type": "redacted_thinking", "data": "redacted-1"},
                      {"type": "thinking", "thinking": "Next", "signature": "sig-2"},
                      {"type": "tool_use", "id": "tool-2", "name": "b", "input": {}}
                    ]
                  }
                }
                """;

        // when
        ChatMessage message = ChatMessageDeserializer.messageFromJson(json);
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(message), true);

        // then
        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "thinking", "thinking": "Plan", "signature": "sig-1"},
                  {"type": "text", "text": "Let me check."},
                  {"type": "tool_use", "id": "tool-1", "name": "a", "input": {"limit": 2}},
                  {"type": "redacted_thinking", "data": "redacted-1"},
                  {"type": "thinking", "thinking": "Next", "signature": "sig-2"},
                  {"type": "tool_use", "id": "tool-2", "name": "b", "input": {}}
                ]
                """);
    }

    @Test
    void should_keep_legacy_thinking_attributes_next_to_content_blocks() {
        // so that a message stored by this version can still be sent by an older version
        AiMessage aiMessage = toAiMessage(
                List.of(
                        thinkingBlock("Plan", "sig-1"),
                        AnthropicContent.builder()
                                .type("redacted_thinking")
                                .data("redacted-1")
                                .build(),
                        textBlock("Hello")),
                true);

        assertThat(aiMessage.attributes())
                .containsEntry("thinking_signature", "sig-1")
                .containsEntry("redacted_thinking", List.of("redacted-1"))
                .containsKey("content_blocks");
    }

    @Test
    void should_not_allow_changing_content_blocks() {
        AiMessage aiMessage = toAiMessage(List.of(thinkingBlock("Plan", "sig-1"), textBlock("Hello")), true);

        List<Map<String, Object>> contentBlocks = aiMessage.attribute(CONTENT_BLOCKS_KEY, List.class);

        assertThatThrownBy(() -> contentBlocks.add(Map.of("type", "text")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> contentBlocks.get(0).put("thinking", "changed"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void should_store_nested_values_of_content_blocks_as_an_unmodifiable_copy() {
        List<String> units = new ArrayList<>(List.of("celsius"));
        Map<String, Object> input = new HashMap<>(Map.of("units", units));
        AiMessage aiMessage = toAiMessage(
                List.of(
                        thinkingBlock("Plan", "sig-1"),
                        AnthropicContent.builder()
                                .type("tool_use")
                                .id("tool-1")
                                .name("getWeather")
                                .input(input)
                                .build()),
                true);

        units.add("fahrenheit");
        input.put("city", "Ljubljana");

        List<Map<String, Object>> contentBlocks = aiMessage.attribute(CONTENT_BLOCKS_KEY, List.class);
        Map<String, Object> storedInput = (Map<String, Object>) contentBlocks.get(1).get("input");
        assertThat(storedInput).isEqualTo(Map.of("units", List.of("celsius")));
        assertThatThrownBy(() -> storedInput.put("city", "Zagreb")).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> ((List<String>) storedInput.get("units")).add("kelvin"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void should_send_the_checked_content_blocks_even_when_they_are_changed_later() {
        // given mutable content blocks, as restored from chat memory
        Map<String, Object> text = new HashMap<>(Map.of("type", "text", "text", "Hello"));
        AiMessage aiMessage = AiMessage.builder()
                .text("Hello")
                .attributes(Map.of(
                        CONTENT_BLOCKS_KEY,
                        new ArrayList<>(List.of(
                                new HashMap<>(Map.of("type", "thinking", "thinking", "", "signature", "sig-1")),
                                text))))
                .build();

        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);
        text.put("text", "Changed");

        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "thinking", "thinking": "", "signature": "sig-1"},
                  {"type": "text", "text": "Hello"}
                ]
                """);
    }

    @Test
    void should_send_message_without_its_thinking_when_only_a_tool_argument_was_changed() {
        AiMessage original = toAiMessage(
                List.of(
                        thinkingBlock("Plan", "sig-1"),
                        AnthropicContent.builder()
                                .type("tool_use")
                                .id("tool-1")
                                .name("getWeather")
                                .input(Map.of("city", "Ljubljana"))
                                .build()),
                true);
        AiMessage aiMessage = original.toBuilder()
                .toolExecutionRequests(List.of(original.toolExecutionRequests().get(0).toBuilder()
                        .arguments("{\"city\": \"Zagreb\"}")
                        .build()))
                .build();

        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "tool_use", "id": "tool-1", "name": "getWeather", "input": {"city": "Zagreb"}}
                ]
                """);
    }

    @Test
    void should_not_send_cache_control_stored_in_content_blocks() {
        AiMessage aiMessage = AiMessage.builder()
                .text("Hello")
                .attributes(Map.of(
                        CONTENT_BLOCKS_KEY,
                        List.of(
                                Map.of("type", "thinking", "thinking", "", "signature", "sig-1"),
                                Map.of("type", "text", "text", "Hello", "cache_control", Map.of("type", "ephemeral")))))
                .build();

        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), true);

        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "thinking", "thinking": "", "signature": "sig-1"},
                  {"type": "text", "text": "Hello"}
                ]
                """);
    }

    @Test
    void should_not_return_thinking_when_no_thinking_block_has_text() {
        // given thinking blocks with display "omitted"
        AiMessage aiMessage = toAiMessage(List.of(thinkingBlock("", "sig-1"), thinkingBlock("", "sig-2")), true);

        assertThat(aiMessage.thinking()).isNull();
        assertThat(aiMessage.attribute(THINKING_SIGNATURE_KEY, String.class)).isEqualTo("sig-1\nsig-2");
    }

    @Test
    void should_not_send_thinking_blocks_from_content_blocks_when_sendThinking_is_false() {
        AiMessage aiMessage = toAiMessage(
                List.of(thinkingBlock("Thinking", "sig-1"), textBlock("Hello"), toolUseBlock("tool-1", "a")), true);

        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(aiMessage), false);

        assertJsonEquals(anthropicMessages.get(0).content, """
                [
                  {"type": "text", "text": "Hello"},
                  {"type": "tool_use", "id": "tool-1", "name": "a", "input": {}}
                ]
                """);
    }

    @Test
    void should_not_store_content_blocks_when_response_has_no_thinking_or_returnThinking_is_false() {
        assertThat(toAiMessage(List.of(textBlock("Hello"), toolUseBlock("tool-1", "a")), true)
                        .attributes())
                .doesNotContainKey(CONTENT_BLOCKS_KEY);
        assertThat(toAiMessage(List.of(thinkingBlock("Thinking", "sig-1"), textBlock("Hello")), false)
                        .attributes())
                .doesNotContainKey(CONTENT_BLOCKS_KEY);
    }

    @Test
    void should_store_all_blocks_in_full_in_content_blocks() {
        AnthropicContent textWithCitations = textBlock("Hello");
        textWithCitations.additionalProperty("citations", List.of(Map.of("cited_text", "Hi")));
        AiMessage aiMessage = toAiMessage(
                List.of(thinkingBlock("Thinking", "sig-1"), textWithCitations, toolUseBlock("tool-1", "a")), true);

        assertThat(aiMessage.attribute(CONTENT_BLOCKS_KEY, List.class))
                .containsExactly(
                        Map.of("type", "thinking", "thinking", "Thinking", "signature", "sig-1"),
                        Map.of("type", "text", "text", "Hello", "citations", List.of(Map.of("cited_text", "Hi"))),
                        Map.of("type", "tool_use", "id", "tool-1", "name", "a", "input", Map.of()));
    }

    private static void assertJsonEquals(Object actual, String expectedJson) {
        try {
            ObjectMapper objectMapper = new ObjectMapper();
            assertThat(objectMapper.readTree(Json.toJson(actual))).isEqualTo(objectMapper.readTree(expectedJson));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }

    private static AnthropicContent textBlock(String text) {
        return AnthropicContent.builder().type("text").text(text).build();
    }

    private static AnthropicContent thinkingBlock(String thinking, String signature) {
        return AnthropicContent.builder()
                .type("thinking")
                .thinking(thinking)
                .signature(signature)
                .build();
    }

    private static AnthropicContent toolUseBlock(String id, String name) {
        return AnthropicContent.builder()
                .type("tool_use")
                .id(id)
                .name(name)
                .input(emptyMap())
                .build();
    }

    @SafeVarargs
    private static <K, V> Map<K, V> mapOf(Map.Entry<K, V>... entries) {
        return Stream.of(entries).collect(toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    @ParameterizedTest
    @MethodSource("messagesMarkedForCaching")
    void should_apply_cache_ttl_to_message_marked_for_caching(ChatMessage message) {
        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(message), false, false, "1h");

        // then
        List<AnthropicCacheControl> cacheControls = anthropicMessages.get(0).content.stream()
                .map(content -> content.cacheControl)
                .filter(Objects::nonNull)
                .toList();
        assertThat(cacheControls).hasSize(1);
        assertThat(cacheControls.get(0).getType()).isEqualTo("ephemeral");
        assertThat(cacheControls.get(0).getTtl()).isEqualTo("1h");
    }

    static Stream<ChatMessage> messagesMarkedForCaching() {
        Map<String, Object> cacheControl = singletonMap("cache_control", "ephemeral");
        UserMessage userText = UserMessage.from("Hello");
        userText.attributes().putAll(cacheControl);
        UserMessage userImage = UserMessage.from(ImageContent.from(
                Image.builder().base64Data("base64data").mimeType("image/jpeg").build()));
        userImage.attributes().putAll(cacheControl);
        UserMessage userPdf = UserMessage.from(PdfFileContent.from("base64data", "application/pdf"));
        userPdf.attributes().putAll(cacheControl);
        return Stream.of(
                userText,
                userImage,
                userPdf,
                AiMessage.builder().text("Hi").attributes(cacheControl).build(),
                AiMessage.builder()
                        .text("Let me check")
                        .toolExecutionRequests(List.of(ToolExecutionRequest.builder()
                                .id("12345")
                                .name("weather")
                                .arguments("{}")
                                .build()))
                        .attributes(cacheControl)
                        .build(),
                ToolExecutionResultMessage.builder()
                        .id("12345")
                        .toolName("weather")
                        .text("sunny")
                        .attributes(cacheControl)
                        .build(),
                ToolExecutionResultMessage.builder()
                        .id("12345")
                        .toolName("weather")
                        .contents(TextContent.from("here is the map"), ImageContent.from(DICE_IMAGE_URL))
                        .attributes(cacheControl)
                        .build());
    }

    @Test
    void should_apply_cache_ttl_to_last_system_message_and_last_tool() {
        // when
        List<AnthropicTextContent> systemPrompt = toAnthropicSystemPrompt(
                List.of(SystemMessage.from("one"), SystemMessage.from("two")),
                AnthropicCacheType.EPHEMERAL,
                false,
                "1h");
        List<AnthropicTool> tools = AnthropicMapper.toAnthropicTools(
                List.of(
                        ToolSpecification.builder().name("one").build(),
                        ToolSpecification.builder().name("two").build()),
                AnthropicCacheType.EPHEMERAL,
                Set.of(),
                null,
                "1h");

        // then
        assertThat(systemPrompt.get(0).cacheControl).isNull();
        assertThat(systemPrompt.get(1).cacheControl.getTtl()).isEqualTo("1h");
        assertThat(tools.get(0).cacheControl).isNull();
        assertThat(tools.get(1).cacheControl.getTtl()).isEqualTo("1h");
    }

    @Test
    void should_not_send_ttl_when_cache_ttl_is_not_set() {
        // given
        UserMessage userMessage = UserMessage.from("Hello");
        userMessage.attributes().put("cache_control", "ephemeral");

        // when
        List<AnthropicMessage> anthropicMessages = toAnthropicMessages(singletonList(userMessage), false, false, null);

        // then
        assertThat(anthropicMessages.get(0).content.get(0).cacheControl.getTtl())
                .isNull();
    }

    private static <K, V> Map.Entry<K, V> entry(K key, V value) {
        return new AbstractMap.SimpleEntry<>(key, value);
    }
}
