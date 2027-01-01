package dev.langchain4j.model.vertexai.anthropic.internal.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ToolChoice;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonReferenceSchema;
import dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicRequest;
import dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicTool;
import dev.langchain4j.model.vertexai.anthropic.internal.client.VertexAiAnthropicJsonUtils;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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

    @ParameterizedTest
    @CsvSource({"AUTO, auto", "REQUIRED, any", "NONE, none"})
    void should_map_tool_choice(ToolChoice toolChoice, String expectedType) {
        AnthropicRequest request = AnthropicRequestMapper.toRequest(
                "claude-sonnet-4",
                List.of(UserMessage.from("What is the weather in Munich?")),
                List.of(ToolSpecification.builder().name("getWeather").build()),
                toolChoice,
                null,
                null,
                null,
                null,
                null,
                null);

        assertThat(request.tools).hasSize(1);
        assertThat(request.toolChoice.type).isEqualTo(expectedType);
        assertThat(VertexAiAnthropicJsonUtils.toJson(request))
                .contains("\"tool_choice\":{\"type\":\"%s\"}".formatted(expectedType));
    }
}
