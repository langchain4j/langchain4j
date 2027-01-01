package dev.langchain4j.model.vertexai.anthropic.internal.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonReferenceSchema;
import dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicContent;
import dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicMessage;
import dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicTool;
import dev.langchain4j.model.vertexai.anthropic.internal.client.VertexAiAnthropicJsonUtils;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AnthropicRequestMapperTest {

    @Test
    void should_include_defs_when_parameters_have_definitions() {
        JsonObjectSchema address = JsonObjectSchema.builder()
                .addStringProperty("street")
                .addStringProperty("city")
                .build();

        JsonObjectSchema parameters = JsonObjectSchema.builder()
                .addProperty(
                        "address",
                        JsonReferenceSchema.builder().reference("Address").build())
                .definitions(Map.of("Address", address))
                .build();

        ToolSpecification toolSpecification = ToolSpecification.builder()
                .name("register_address")
                .description("Registers an address")
                .parameters(parameters)
                .build();

        AnthropicTool tool = AnthropicRequestMapper.toAnthropicTool(toolSpecification);

        assertThat(tool.inputSchema).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> inputSchema = (Map<String, Object>) tool.inputSchema;
        assertThat(inputSchema).containsKey("$defs");

        @SuppressWarnings("unchecked")
        Map<String, Object> defs = (Map<String, Object>) inputSchema.get("$defs");
        assertThat(defs).containsKey("Address");
    }

    @Test
    void should_pass_tool_description_through_unchanged() {
        ToolSpecification toolSpecification = ToolSpecification.builder()
                .name("time")
                .description("Returns the number of seconds the build has been running")
                .build();

        AnthropicTool tool = AnthropicRequestMapper.toAnthropicTool(toolSpecification);

        assertThat(tool.description).isEqualTo("Returns the number of seconds the build has been running");
    }

    @Test
    void should_mark_a_failed_tool_result_as_an_error() {
        AnthropicContent toolResult = lastContentOf(ToolExecutionResultMessage.builder()
                .id("toolu_1")
                .toolName("getWeather")
                .text("java.net.ConnectException: Connection refused")
                .isError(true)
                .build());

        assertThat(toJsonMap(toolResult))
                .containsEntry("type", "tool_result")
                .containsEntry("tool_use_id", "toolu_1")
                .containsEntry("is_error", true);
    }

    @Test
    void should_leave_is_error_out_of_a_successful_tool_result() {
        AnthropicContent toolResult = lastContentOf(ToolExecutionResultMessage.from("toolu_1", "getWeather", "sunny"));

        assertThat(toJsonMap(toolResult)).containsEntry("type", "tool_result").doesNotContainKey("is_error");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toJsonMap(AnthropicContent content) {
        return VertexAiAnthropicJsonUtils.fromJson(VertexAiAnthropicJsonUtils.toJson(content), Map.class);
    }

    private static AnthropicContent lastContentOf(ToolExecutionResultMessage toolResult) {
        List<ChatMessage> messages = List.of(
                UserMessage.from("What is the weather in Munich?"),
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("toolu_1")
                        .name("getWeather")
                        .arguments("{}")
                        .build()),
                toolResult);

        List<AnthropicMessage> anthropicMessages = AnthropicRequestMapper.toAnthropicMessages(messages);

        List<AnthropicContent> contents = anthropicMessages.get(anthropicMessages.size() - 1).content;
        return contents.get(contents.size() - 1);
    }

    @Test
    void should_not_invent_a_description_when_tool_has_none() {
        ToolSpecification toolSpecification =
                ToolSpecification.builder().name("time").build();

        AnthropicTool tool = AnthropicRequestMapper.toAnthropicTool(toolSpecification);

        assertThat(tool.description).isNull();
    }

    @Test
    void should_not_include_defs_when_parameters_have_no_definitions() {
        JsonObjectSchema parameters =
                JsonObjectSchema.builder().addStringProperty("name").build();

        ToolSpecification toolSpecification = ToolSpecification.builder()
                .name("greet")
                .description("Greets a person")
                .parameters(parameters)
                .build();

        AnthropicTool tool = AnthropicRequestMapper.toAnthropicTool(toolSpecification);

        @SuppressWarnings("unchecked")
        Map<String, Object> inputSchema = (Map<String, Object>) tool.inputSchema;
        assertThat(inputSchema).doesNotContainKey("$defs");
    }
}
