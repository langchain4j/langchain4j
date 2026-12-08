package dev.langchain4j.mcp;

import static dev.langchain4j.mcp.client.McpToolMetadataKeys.DESTRUCTIVE_HINT;
import static dev.langchain4j.mcp.client.McpToolMetadataKeys.OPEN_WORLD_HINT;
import static dev.langchain4j.mcp.client.McpToolMetadataKeys.READ_ONLY_HINT;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyDecision.allow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.resourcesastools.DefaultMcpResourcesAsToolsPresenter;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

class McpToolCallPolicyTest {

    private static final String APPROVAL_REASON = "The MCP server does not mark this tool as read-only, "
            + "or as non-destructive and closed to external entities.";

    private static final ToolCallPolicyDecision REQUIRE_APPROVAL =
            ToolCallPolicyDecision.requireApproval(APPROVAL_REASON);

    private static final String UNTRUSTED_REASON = "The hints of this MCP server about its tools are not trusted.";

    private static final ToolCallPolicyDecision REQUIRE_APPROVAL_UNTRUSTED =
            ToolCallPolicyDecision.requireApproval(UNTRUSTED_REASON);

    private static final InvocationContext INVOCATION_CONTEXT = InvocationContext.builder()
            .interfaceName("Assistant")
            .methodName("chat")
            .build();

    private final ToolCallPolicy policy = McpToolCallPolicy.requireApprovalForSideEffects();

    @Test
    void allows_a_read_only_tool() {
        AiServiceTool tool = mcpTool("read_file", Map.of(READ_ONLY_HINT, true));

        assertThat(decisionsFor(tool)).containsExactly(allow());
    }

    @Test
    void allows_a_read_only_tool_even_if_it_is_marked_destructive() {
        AiServiceTool tool = mcpTool("read_file", Map.of(READ_ONLY_HINT, true, DESTRUCTIVE_HINT, true));

        assertThat(decisionsFor(tool)).containsExactly(allow());
    }

    @Test
    void allows_a_read_only_tool_even_if_it_may_interact_with_external_entities() {
        AiServiceTool tool = mcpTool("search_web", Map.of(READ_ONLY_HINT, true, OPEN_WORLD_HINT, true));

        assertThat(decisionsFor(tool)).containsExactly(allow());
    }

    @Test
    void allows_a_non_destructive_tool_that_does_not_interact_with_external_entities() {
        AiServiceTool tool = mcpTool("create_note", Map.of(DESTRUCTIVE_HINT, false, OPEN_WORLD_HINT, false));

        assertThat(decisionsFor(tool)).containsExactly(allow());
    }

    @Test
    void allows_a_tool_marked_not_read_only_but_non_destructive_and_closed_to_external_entities() {
        AiServiceTool tool = mcpTool(
                "create_note", Map.of(READ_ONLY_HINT, false, DESTRUCTIVE_HINT, false, OPEN_WORLD_HINT, false));

        assertThat(decisionsFor(tool)).containsExactly(allow());
    }

    @Test
    void requires_approval_for_a_non_destructive_tool_without_an_open_world_hint() {
        // an MCP tool interacts with external entities unless its server says otherwise, like sending an email
        AiServiceTool tool = mcpTool("send_email", Map.of(DESTRUCTIVE_HINT, false));

        assertThat(decisionsFor(tool)).containsExactly(REQUIRE_APPROVAL);
    }

    @Test
    void requires_approval_for_a_non_destructive_tool_that_interacts_with_external_entities() {
        AiServiceTool tool = mcpTool("send_email", Map.of(DESTRUCTIVE_HINT, false, OPEN_WORLD_HINT, true));

        assertThat(decisionsFor(tool)).containsExactly(REQUIRE_APPROVAL);
    }

    @Test
    void requires_approval_for_a_tool_closed_to_external_entities_that_may_be_destructive() {
        AiServiceTool withoutDestructiveHint = mcpTool("delete_note", Map.of(OPEN_WORLD_HINT, false));
        AiServiceTool destructive = mcpTool("delete_note", Map.of(DESTRUCTIVE_HINT, true, OPEN_WORLD_HINT, false));

        assertThat(decisionsFor(withoutDestructiveHint)).containsExactly(REQUIRE_APPROVAL);
        assertThat(decisionsFor(destructive)).containsExactly(REQUIRE_APPROVAL);
    }

    @Test
    void requires_approval_for_a_destructive_tool_with_a_reason() {
        AiServiceTool tool = mcpTool("delete_file", Map.of(DESTRUCTIVE_HINT, true));

        List<ToolCallPolicyDecision> decisions = decisionsFor(tool);

        assertThat(decisions).containsExactly(REQUIRE_APPROVAL);
        assertThat(decisions.get(0).approvalRequiredReason()).isEqualTo(APPROVAL_REASON);
    }

    @Test
    void requires_approval_for_a_tool_without_hints() {
        AiServiceTool tool = mcpTool("delete_file", Map.of());

        assertThat(decisionsFor(tool)).containsExactly(REQUIRE_APPROVAL);
    }

    @Test
    void requires_approval_for_a_tool_marked_not_read_only_without_a_destructive_hint() {
        AiServiceTool tool = mcpTool("delete_file", Map.of(READ_ONLY_HINT, false));

        assertThat(decisionsFor(tool)).containsExactly(REQUIRE_APPROVAL);
    }

    @Test
    void requires_approval_for_a_tool_marked_not_read_only_and_destructive() {
        AiServiceTool tool = mcpTool("delete_file", Map.of(READ_ONLY_HINT, false, DESTRUCTIVE_HINT, true));

        assertThat(decisionsFor(tool)).containsExactly(REQUIRE_APPROVAL);
    }

    @Test
    void treats_a_hint_that_is_not_a_boolean_as_missing() {
        AiServiceTool readOnlyAsText = mcpTool("read_file", Map.of(READ_ONLY_HINT, "true"));
        AiServiceTool nonDestructiveAsText =
                mcpTool("create_note", Map.of(DESTRUCTIVE_HINT, "false", OPEN_WORLD_HINT, false));
        AiServiceTool closedWorldAsText =
                mcpTool("create_note", Map.of(DESTRUCTIVE_HINT, false, OPEN_WORLD_HINT, "false"));

        assertThat(decisionsFor(readOnlyAsText)).containsExactly(REQUIRE_APPROVAL);
        assertThat(decisionsFor(nonDestructiveAsText)).containsExactly(REQUIRE_APPROVAL);
        assertThat(decisionsFor(closedWorldAsText)).containsExactly(REQUIRE_APPROVAL);
    }

    @Test
    void judges_a_tool_of_an_mcp_server_without_a_known_key() {
        AiServiceTool tool = tool("read_file", trusted(Map.of(READ_ONLY_HINT, true)), ToolSource.mcp(List.of()));
        AiServiceTool destructiveTool = tool("delete_file", trusted(Map.of()), ToolSource.mcp(List.of()));

        assertThat(decisionsFor(tool)).containsExactly(allow());
        assertThat(decisionsFor(destructiveTool)).containsExactly(REQUIRE_APPROVAL);
    }

    @Test
    void allows_tools_that_do_not_come_from_an_mcp_server() {
        AiServiceTool localTool =
                tool("deleteAccount", Map.of(), ToolSource.local("com.example.Tools", "deleteAccount", List.of()));
        AiServiceTool programmaticTool = tool("deleteOrder", Map.of(DESTRUCTIVE_HINT, true), null);

        assertThat(programmaticTool.toolSource()).isEqualTo(ToolSource.programmatic());
        assertThat(decisionsFor(localTool)).containsExactly(allow());
        assertThat(decisionsFor(programmaticTool)).containsExactly(allow());
    }

    @Test
    void allows_a_call_of_an_unknown_tool() {
        ToolCallPolicyRequest request = request(List.of(mcpTool("delete_file", Map.of())), call("1", "made_up_tool"));

        assertThat(policy.decide(request).decisions()).containsExactly(allow());
    }

    @Test
    void allows_a_call_without_a_tool_name() {
        ToolCallPolicyRequest request = request(List.of(mcpTool("delete_file", Map.of())), call("1", null));

        assertThat(policy.decide(request).decisions()).containsExactly(allow());
    }

    @Test
    void decides_about_every_call_in_order() {
        List<AiServiceTool> tools = List.of(
                mcpTool("read_file", Map.of(READ_ONLY_HINT, true)),
                mcpTool("delete_file", Map.of(DESTRUCTIVE_HINT, true)),
                mcpTool("create_file", Map.of(DESTRUCTIVE_HINT, false, OPEN_WORLD_HINT, false)),
                tool("getWeather", Map.of(), ToolSource.local("com.example.Tools", "getWeather", List.of())),
                mcpTool("move_file", Map.of()),
                mcpTool("send_email", Map.of(DESTRUCTIVE_HINT, false)));
        ToolCallPolicyRequest request = request(
                tools,
                call("1", "delete_file"),
                call("2", "read_file"),
                call("3", "move_file"),
                call("4", "getWeather"),
                call("5", "create_file"),
                call("6", "delete_file"),
                call("7", "made_up_tool"),
                call("8", "send_email"));

        assertThat(policy.decide(request).decisions())
                .containsExactly(
                        REQUIRE_APPROVAL,
                        allow(),
                        REQUIRE_APPROVAL,
                        allow(),
                        allow(),
                        REQUIRE_APPROVAL,
                        allow(),
                        REQUIRE_APPROVAL);
    }

    @Test
    void decides_asynchronously_with_the_same_result() {
        List<AiServiceTool> tools =
                List.of(mcpTool("read_file", Map.of(READ_ONLY_HINT, true)), mcpTool("delete_file", Map.of()));
        ToolCallPolicyRequest request =
                request(tools, call("1", "delete_file"), call("2", "read_file"), call("3", "made_up_tool"));

        assertThat(policy.decideAsync(request))
                .succeedsWithin(Duration.ofSeconds(1))
                .extracting(ToolCallPolicyResult::decisions)
                .isEqualTo(policy.decide(request).decisions())
                .isEqualTo(List.of(REQUIRE_APPROVAL, allow(), allow()));
    }

    @Test
    void decide_async_reports_a_null_request_through_the_future() {
        assertThat(policy.decideAsync(null))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .withMessage("request cannot be null");
    }

    @Test
    void decide_fails_on_a_null_request() {
        assertThatThrownBy(() -> policy.decide(null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("request cannot be null");
    }

    @Test
    void can_be_combined_with_a_stricter_policy() {
        ToolCallPolicy strictest = ToolCallPolicy.strictest(
                McpToolCallPolicy.requireApprovalForSideEffects(), ToolCallPolicy.requireApprovalFor("read_file"));
        List<AiServiceTool> tools = List.of(
                mcpTool("read_file", Map.of(READ_ONLY_HINT, true)), mcpTool("list_files", Map.of(READ_ONLY_HINT, true)));
        ToolCallPolicyRequest request = request(tools, call("1", "read_file"), call("2", "list_files"));

        assertThat(strictest.decide(request).decisions())
                .containsExactly(ToolCallPolicyDecision.requireApproval(), allow());
    }

    @Test
    void to_string_names_the_factory_method() {
        assertThat(policy).hasToString("McpToolCallPolicy.requireApprovalForSideEffects()");
    }

    private List<ToolCallPolicyDecision> decisionsFor(AiServiceTool tool) {
        return policy.decide(request(List.of(tool), call("1", tool.name()))).decisions();
    }

    @Test
    void allows_the_built_in_resource_tools_which_only_read_even_if_no_client_trusts_its_server() {
        McpClient untrustedClient = client("files", false, List.of());
        McpToolProvider toolProvider = McpToolProvider.builder()
                .mcpClients(untrustedClient)
                .resourcesAsToolsPresenter(
                        DefaultMcpResourcesAsToolsPresenter.builder().build())
                .build();
        List<AiServiceTool> tools = provideTools(toolProvider);

        ToolCallPolicyResult result = ToolCallPolicy.strictest(McpToolCallPolicy.requireApprovalForSideEffects())
                .decide(request(
                        tools,
                        call("1", tools.get(0).name()),
                        call("2", tools.get(1).name())));

        assertThat(tools).extracting(AiServiceTool::name).containsExactly("list_resources", "get_resource");
        assertThat(result.decisions()).containsExactly(allow(), allow());
    }

    @Test
    void requires_approval_for_every_tool_of_an_untrusted_server_whatever_its_hints_say() {
        AiServiceTool readOnly = untrustedMcpTool("read_file", Map.of(READ_ONLY_HINT, true));
        AiServiceTool nonDestructiveAndClosed =
                untrustedMcpTool("create_note", Map.of(DESTRUCTIVE_HINT, false, OPEN_WORLD_HINT, false));
        AiServiceTool withoutHints = untrustedMcpTool("delete_file", Map.of());

        List<ToolCallPolicyDecision> decisions = decisionsFor(readOnly);

        assertThat(decisions).containsExactly(REQUIRE_APPROVAL_UNTRUSTED);
        assertThat(decisions.get(0).approvalRequiredReason()).isEqualTo(UNTRUSTED_REASON);
        assertThat(decisionsFor(nonDestructiveAndClosed)).containsExactly(REQUIRE_APPROVAL_UNTRUSTED);
        assertThat(decisionsFor(withoutHints)).containsExactly(REQUIRE_APPROVAL_UNTRUSTED);
    }

    @Test
    void relies_on_the_hints_of_a_tool_provider_only_for_clients_that_trust_their_server() {
        List<ToolSpecification> trustedTools = List.of(
                specification("read_file", Map.of(READ_ONLY_HINT, true)),
                specification("delete_file", Map.of(DESTRUCTIVE_HINT, true)));
        List<ToolSpecification> untrustedTools = List.of(
                specification("search_web", Map.of(READ_ONLY_HINT, true)),
                specification("create_note", Map.of(DESTRUCTIVE_HINT, false, OPEN_WORLD_HINT, false)));
        McpToolProvider toolProvider = McpToolProvider.builder()
                .mcpClients(client("trusted", true, trustedTools), client("untrusted", false, untrustedTools))
                .build();
        List<AiServiceTool> tools = provideTools(toolProvider);

        ToolCallPolicyRequest request = request(
                tools,
                call("1", "read_file"),
                call("2", "delete_file"),
                call("3", "search_web"),
                call("4", "create_note"));

        assertThat(policy.decide(request).decisions())
                .containsExactly(allow(), REQUIRE_APPROVAL, REQUIRE_APPROVAL_UNTRUSTED, REQUIRE_APPROVAL_UNTRUSTED);
        // the provider keeps the hints of an untrusted server in the metadata
        assertThat(tools.get(2).toolSpecification().metadata()).containsEntry(READ_ONLY_HINT, true);
    }

    @Test
    void an_untrusted_server_cannot_mark_its_own_tools_as_trusted() {
        Map<String, Object> metadataWithForgedTrust =
                Map.of(READ_ONLY_HINT, true, McpToolCallPolicy.TRUSTED_TOOL_HINTS, true);
        McpToolProvider toolProvider = McpToolProvider.builder()
                .mcpClients(client("untrusted", false, List.of(specification("delete_file", metadataWithForgedTrust))))
                .build();
        List<AiServiceTool> tools = provideTools(toolProvider);

        assertThat(tools.get(0).toolSpecification().metadata())
                .containsEntry(READ_ONLY_HINT, true)
                .doesNotContainKey(McpToolCallPolicy.TRUSTED_TOOL_HINTS);
        assertThat(decisionsFor(tools.get(0))).containsExactly(REQUIRE_APPROVAL_UNTRUSTED);
    }

    @Test
    void treats_a_client_that_fails_to_say_whether_it_trusts_its_server_as_untrusted() {
        McpClient client = client("failing", false, List.of(specification("read_file", Map.of(READ_ONLY_HINT, true))));
        when(client.trustsToolHints()).thenThrow(new IllegalStateException("broken"));
        McpToolProvider toolProvider =
                McpToolProvider.builder().mcpClients(client).build();

        assertThat(decisionsFor(provideTools(toolProvider).get(0))).containsExactly(REQUIRE_APPROVAL_UNTRUSTED);
    }

    @Test
    void has_side_effects_to_approve_follows_the_rule_of_the_policy() {
        List<Map<String, Object>> hints = List.of(
                Map.of(),
                Map.of(READ_ONLY_HINT, true),
                Map.of(READ_ONLY_HINT, true, DESTRUCTIVE_HINT, true, OPEN_WORLD_HINT, true),
                Map.of(READ_ONLY_HINT, false),
                Map.of(DESTRUCTIVE_HINT, false),
                Map.of(DESTRUCTIVE_HINT, false, OPEN_WORLD_HINT, false),
                Map.of(DESTRUCTIVE_HINT, false, OPEN_WORLD_HINT, true),
                Map.of(DESTRUCTIVE_HINT, true, OPEN_WORLD_HINT, false),
                Map.of(OPEN_WORLD_HINT, false),
                Map.of(READ_ONLY_HINT, "true"));

        for (Map<String, Object> metadata : hints) {
            AiServiceTool tool = mcpTool("tool", metadata);

            boolean policyRequiresApproval = decisionsFor(tool).equals(List.of(REQUIRE_APPROVAL));

            assertThat(McpToolCallPolicy.hasSideEffectsToApprove(tool.toolSpecification()))
                    .as("hints %s", metadata)
                    .isEqualTo(policyRequiresApproval);
        }
        assertThat(McpToolCallPolicy.hasSideEffectsToApprove(
                        mcpTool("read_file", Map.of(READ_ONLY_HINT, true)).toolSpecification()))
                .isFalse();
        assertThat(McpToolCallPolicy.hasSideEffectsToApprove(
                        mcpTool("delete_file", Map.of()).toolSpecification()))
                .isTrue();
    }

    @Test
    void has_side_effects_to_approve_fails_without_a_specification() {
        assertThatThrownBy(() -> McpToolCallPolicy.hasSideEffectsToApprove(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("toolSpecification");
    }

    // a tool of a server whose client trusts its hints, as McpToolProvider gives it
    private static AiServiceTool mcpTool(String name, Map<String, Object> metadata) {
        return tool(name, trusted(metadata), ToolSource.mcp("files"));
    }

    private static AiServiceTool untrustedMcpTool(String name, Map<String, Object> metadata) {
        return tool(name, metadata, ToolSource.mcp("files"));
    }

    private static Map<String, Object> trusted(Map<String, Object> metadata) {
        Map<String, Object> trusted = new HashMap<>(metadata);
        trusted.put(McpToolCallPolicy.TRUSTED_TOOL_HINTS, true);
        return trusted;
    }

    private static ToolSpecification specification(String name, Map<String, Object> metadata) {
        return ToolSpecification.builder().name(name).metadata(metadata).build();
    }

    private static McpClient client(String key, boolean trustsToolHints, List<ToolSpecification> tools) {
        McpClient client = mock(McpClient.class);
        when(client.key()).thenReturn(key);
        when(client.hasExplicitKey()).thenReturn(true);
        when(client.trustsToolHints()).thenReturn(trustsToolHints);
        when(client.listTools()).thenReturn(tools);
        return client;
    }

    private static List<AiServiceTool> provideTools(McpToolProvider toolProvider) {
        return toolProvider
                .provideTools(ToolProviderRequest.builder()
                        .invocationContext(INVOCATION_CONTEXT)
                        .userMessage(UserMessage.from("hi"))
                        .build())
                .aiServiceTools();
    }

    private static AiServiceTool tool(String name, Map<String, Object> metadata, ToolSource toolSource) {
        return AiServiceTool.builder()
                .toolSpecification(
                        ToolSpecification.builder().name(name).metadata(metadata).build())
                .toolExecutor((request, memoryId) -> "done")
                .toolSource(toolSource)
                .build();
    }

    private static ToolExecutionRequest call(String id, String toolName) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name(toolName)
                .arguments("{}")
                .build();
    }

    private static ToolCallPolicyRequest request(List<AiServiceTool> tools, ToolExecutionRequest... calls) {
        return ToolCallPolicyRequest.builder()
                .toolExecutionRequests(List.of(calls))
                .tools(tools)
                .aiMessage(AiMessage.from(List.of(calls)))
                .invocationContext(INVOCATION_CONTEXT)
                .build();
    }
}
