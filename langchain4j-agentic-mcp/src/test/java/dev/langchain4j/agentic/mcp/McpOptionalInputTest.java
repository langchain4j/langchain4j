package dev.langchain4j.agentic.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonNullSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import dev.langchain4j.service.tool.ToolExecutionResult;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class McpOptionalInputTest {

    @Test
    void an_optional_input_without_a_value_is_not_sent() {
        JsonObjectSchema schema = JsonObjectSchema.builder()
                .addStringProperty("path")
                .addIntegerProperty("head")
                .required("path")
                .build();

        assertThat(argumentsSentWithOnlyPath(schema, "path", "head")).isEqualTo("{\"path\":\"a.txt\"}");
    }

    @Test
    void a_required_input_that_can_be_null_is_sent_as_null() {
        JsonObjectSchema schema = JsonObjectSchema.builder()
                .addStringProperty("path")
                .addProperty(
                        "encoding",
                        JsonAnyOfSchema.builder()
                                .anyOf(new JsonStringSchema(), new JsonNullSchema())
                                .build())
                .required("path", "encoding")
                .build();

        assertThat((String) argumentsSentWithOnlyPath(schema, "path", "encoding")).contains("\"encoding\":null");
    }

    private static Object argumentsSentWithOnlyPath(JsonObjectSchema schema, String... inputKeys) {
        McpClient mcpClient = mock(McpClient.class);
        when(mcpClient.listTools())
                .thenReturn(List.of(ToolSpecification.builder()
                        .name("read_text_file")
                        .parameters(schema)
                        .build()));
        when(mcpClient.executeTool(any()))
                .thenAnswer(call -> ToolExecutionResult.builder()
                        .resultText(call.getArgument(0, ToolExecutionRequest.class).arguments())
                        .build());

        UntypedAgent reader = McpAgent.builder(mcpClient)
                .inputKeys(inputKeys)
                .outputKey("sent")
                .build();

        return AgenticServices.sequenceBuilder()
                .subAgents(reader)
                .outputKey("sent")
                .build()
                .invoke(Map.of("path", "a.txt"));
    }
}