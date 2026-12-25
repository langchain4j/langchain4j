package dev.langchain4j.mcp.client;

import static dev.langchain4j.agent.tool.ToolHint.CLOSED_WORLD;
import static dev.langchain4j.agent.tool.ToolHint.IDEMPOTENT;
import static dev.langchain4j.agent.tool.ToolHint.NON_DESTRUCTIVE;
import static dev.langchain4j.agent.tool.ToolHint.READ_ONLY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.transport.McpJson;
import dev.langchain4j.mcp.resourcesastools.DefaultMcpResourcesAsToolsPresenter;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequest;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * {@link McpToolProvider} turns the tool annotations of a trusted MCP server into the hints of its tools.
 */
class McpToolProviderToolHintsTest {

    private static final InvocationContext INVOCATION_CONTEXT = InvocationContext.builder()
            .interfaceName("Assistant")
            .methodName("chat")
            .build();

    private static final String TOOLS = """
            [{"name":"read_file","inputSchema":{"type":"object"},"annotations":{"readOnlyHint":true}},
             {"name":"search_web","inputSchema":{"type":"object"},
              "annotations":{"readOnlyHint":true,"openWorldHint":true}},
             {"name":"create_note","inputSchema":{"type":"object"},
              "annotations":{"destructiveHint":false,"openWorldHint":false}},
             {"name":"send_email","inputSchema":{"type":"object"},"annotations":{"destructiveHint":false}},
             {"name":"delete_note","inputSchema":{"type":"object"},
              "annotations":{"readOnlyHint":false,"destructiveHint":true,"openWorldHint":false}},
             {"name":"no_annotations","inputSchema":{"type":"object"}},
             {"name":"not_booleans","inputSchema":{"type":"object"},
              "annotations":{"readOnlyHint":"true","destructiveHint":0,"openWorldHint":null}},
             {"name":"meta_only","inputSchema":{"type":"object"},
              "_meta":{"readOnlyHint":true,"destructiveHint":false,"openWorldHint":false}},
             {"name":"annotation_wins_over_meta","inputSchema":{"type":"object"},
              "annotations":{"readOnlyHint":false},"_meta":{"readOnlyHint":true}},
             {"name":"meta_not_booleans","inputSchema":{"type":"object"},
              "_meta":{"readOnlyHint":"true","destructiveHint":"false","openWorldHint":"false"}}]""";

    @Test
    void maps_the_tool_annotations_of_a_trusted_server_to_hints() {
        Map<String, AiServiceTool> tools = provideTools(McpToolProvider.builder()
                .mcpClients(client("trusted", true, decode(TOOLS)))
                .build());

        assertThat(tools.get("read_file").hints()).containsExactly(READ_ONLY, NON_DESTRUCTIVE, IDEMPOTENT);
        assertThat(tools.get("search_web").hints()).containsExactly(READ_ONLY, NON_DESTRUCTIVE, IDEMPOTENT);
        assertThat(tools.get("create_note").hints()).containsExactly(NON_DESTRUCTIVE, CLOSED_WORLD);
        assertThat(tools.get("send_email").hints()).containsExactly(NON_DESTRUCTIVE);
        assertThat(tools.get("delete_note").hints()).containsExactly(CLOSED_WORLD);
        assertThat(tools.get("no_annotations").hints()).isEmpty();
        assertThat(tools.get("not_booleans").hints()).isEmpty();
        assertThat(tools.get("meta_only").hints())
                .containsExactly(READ_ONLY, NON_DESTRUCTIVE, CLOSED_WORLD, IDEMPOTENT);
        assertThat(tools.get("annotation_wins_over_meta").hints()).isEmpty();
        assertThat(tools.get("meta_not_booleans").hints()).isEmpty();
        assertThat(tools.get("meta_not_booleans").toolSpecification().metadata())
                .containsEntry(McpToolMetadataKeys.READ_ONLY_HINT, "true");
    }

    @Test
    void maps_idempotent_hint_true_of_a_trusted_server_to_idempotent() {
        Map<String, AiServiceTool> tools = provideTools(McpToolProvider.builder()
                .mcpClients(client("trusted", true, decode("""
                                [{"name":"set_status","inputSchema":{"type":"object"},
                                  "annotations":{"destructiveHint":true,"idempotentHint":true}},
                                 {"name":"send_email","inputSchema":{"type":"object"},
                                  "annotations":{"idempotentHint":false}},
                                 {"name":"not_boolean","inputSchema":{"type":"object"},
                                  "annotations":{"idempotentHint":"true"}},
                                 {"name":"meta_only","inputSchema":{"type":"object"},
                                  "_meta":{"idempotentHint":true}}]""")))
                .build());

        assertThat(tools.get("set_status").hints()).containsExactly(IDEMPOTENT);
        assertThat(tools.get("send_email").hints()).isEmpty();
        assertThat(tools.get("not_boolean").hints()).isEmpty();
        assertThat(tools.get("meta_only").hints()).containsExactly(IDEMPOTENT);
    }

    @Test
    void gives_no_hints_to_the_tools_of_an_untrusted_server() {
        Map<String, AiServiceTool> tools = provideTools(McpToolProvider.builder()
                .mcpClients(client("untrusted", false, decode(TOOLS)))
                .build());

        assertThat(tools.values()).allSatisfy(tool -> assertThat(tool.hints()).isEmpty());
        // the annotations stay in the metadata
        assertThat(tools.get("read_file").toolSpecification().metadata())
                .containsEntry(McpToolMetadataKeys.READ_ONLY_HINT, true);
    }

    @Test
    void gives_no_hints_to_the_tools_of_a_client_that_fails_to_say_whether_it_trusts_its_server() {
        McpClient client = client("failing", true, decode(TOOLS));
        when(client.trustsToolHints()).thenThrow(new IllegalStateException("broken"));

        Map<String, AiServiceTool> tools =
                provideTools(McpToolProvider.builder().mcpClients(client).build());

        assertThat(tools.get("read_file").hints()).isEmpty();
    }

    @Test
    void trusts_the_hints_of_the_built_in_resource_tools_whatever_the_clients_trust() {
        Map<String, AiServiceTool> tools = provideTools(McpToolProvider.builder()
                .mcpClients(client("untrusted", false, List.of()))
                .resourcesAsToolsPresenter(
                        DefaultMcpResourcesAsToolsPresenter.builder().build())
                .build());

        assertThat(tools.get("list_resources").hints()).containsExactly(READ_ONLY, NON_DESTRUCTIVE, IDEMPOTENT);
        assertThat(tools.get("get_resource").hints()).containsExactly(READ_ONLY, NON_DESTRUCTIVE, IDEMPOTENT);
    }

    @Test
    void keeps_the_hints_when_the_executor_is_wrapped() {
        Map<String, AiServiceTool> tools = provideTools(McpToolProvider.builder()
                .mcpClients(client("trusted", true, decode(TOOLS)))
                .toolWrapper(executor -> (request, memoryId) -> executor.execute(request, memoryId))
                .build());

        assertThat(tools.get("create_note").hints()).containsExactly(NON_DESTRUCTIVE, CLOSED_WORLD);
    }

    @Test
    void the_general_policy_relies_only_on_the_hints_of_trusted_servers() {
        McpToolProvider toolProvider = McpToolProvider.builder()
                .mcpClients(client("trusted", true, decode(TOOLS)), client("untrusted", false, decode("""
                                [{"name":"read_other_file","inputSchema":{"type":"object"},
                                  "annotations":{"readOnlyHint":true}}]""")))
                .build();
        List<AiServiceTool> tools = List.copyOf(provideTools(toolProvider).values());
        List<String> names = List.of("read_file", "create_note", "send_email", "read_other_file");
        ToolCallPolicyRequest request = ToolCallPolicyRequest.builder()
                .toolExecutionRequests(
                        names.stream().map(McpToolProviderToolHintsTest::call).toList())
                .tools(tools)
                .aiMessage(AiMessage.from(
                        names.stream().map(McpToolProviderToolHintsTest::call).toList()))
                .invocationContext(INVOCATION_CONTEXT)
                .build();

        List<ToolCallPolicyDecision> decisions =
                ToolCallPolicy.requireApprovalForSideEffects().decide(request).decisions();

        assertThat(decisions).extracting(ToolCallPolicyDecision::isAllowed).containsExactly(true, true, false, false);
        assertThat(decisions.get(3).approvalRequiredReason())
                .isEqualTo("The tool may change data (no READ_ONLY hint), may delete or overwrite data "
                        + "(no NON_DESTRUCTIVE hint) and may reach the outside world (no CLOSED_WORLD hint).");
    }

    @SuppressWarnings("unchecked")
    private static List<ToolSpecification> decode(String toolsArrayJson) {
        List<Map<String, Object>> tools = (List<Map<String, Object>>)
                McpJson.toMap("{\"tools\":" + toolsArrayJson + "}").get("tools");
        return ToolSpecificationHelper.toolSpecificationListFromMcpResponse(tools);
    }

    private static McpClient client(String key, boolean trustsToolHints, List<ToolSpecification> tools) {
        McpClient client = mock(McpClient.class);
        when(client.key()).thenReturn(key);
        when(client.hasExplicitKey()).thenReturn(true);
        when(client.trustsToolHints()).thenReturn(trustsToolHints);
        when(client.listTools()).thenReturn(tools);
        return client;
    }

    private static Map<String, AiServiceTool> provideTools(McpToolProvider toolProvider) {
        return toolProvider
                .provideTools(ToolProviderRequest.builder()
                        .invocationContext(INVOCATION_CONTEXT)
                        .userMessage(UserMessage.from("hi"))
                        .build())
                .aiServiceTools()
                .stream()
                .collect(Collectors.toMap(AiServiceTool::name, Function.identity()));
    }

    private static ToolExecutionRequest call(String toolName) {
        return ToolExecutionRequest.builder()
                .id(toolName)
                .name(toolName)
                .arguments("{}")
                .build();
    }
}
