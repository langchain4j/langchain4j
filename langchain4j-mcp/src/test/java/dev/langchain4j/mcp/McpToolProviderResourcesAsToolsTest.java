package dev.langchain4j.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.McpReadResourceResult;
import dev.langchain4j.mcp.client.McpResource;
import dev.langchain4j.mcp.client.McpTextResourceContents;
import dev.langchain4j.mcp.resourcesastools.DefaultMcpResourcesAsToolsPresenter;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import java.util.List;
import org.junit.jupiter.api.Test;

class McpToolProviderResourcesAsToolsTest {

    @Test
    void should_restrict_resource_tools_to_considered_clients() {

        // given
        McpClient clientA = mock(McpClient.class);
        McpClient clientB = mock(McpClient.class);
        setUpResourceClient(clientA, "A");
        setUpResourceClient(clientB, "B");

        McpToolProvider toolProvider = McpToolProvider.builder()
                .mcpClients(clientA, clientB)
                .resourcesAsToolsPresenter(
                        DefaultMcpResourcesAsToolsPresenter.builder().build())
                .build();

        InvocationContext context = InvocationContext.builder().build();
        ToolProviderResult result = toolProvider.provideTools(toolProviderRequest(), List.of(clientA));

        when(clientA.listResources(context))
                .thenReturn(List.of(new McpResource("file:///a", "resource A", null, "text/plain")));
        when(clientA.readResource("file:///a", context))
                .thenReturn(new McpReadResourceResult(
                        List.of(new McpTextResourceContents("file:///a", "content A", "text/plain"))));

        // when
        ToolExecutor listResources = toolExecutor(result, "list_resources");
        String listResult = listResources
                .executeWithContext(toolExecutionRequest("list_resources", "{}"), context)
                .resultText();

        ToolExecutor getResource = toolExecutor(result, "get_resource");
        String readResult = getResource
                .executeWithContext(
                        toolExecutionRequest("get_resource", "{\"mcpServer\":\"A\",\"uri\":\"file:///a\"}"), context)
                .resultText();

        // then
        assertThat(listResult).contains("file:///a");
        verify(clientA).listResources(context);
        verify(clientA).listResourceTemplates(context);
        verify(clientB, never()).listResources(any(InvocationContext.class));
        verify(clientB, never()).listResourceTemplates(any(InvocationContext.class));

        assertThat(readResult).isEqualTo("content A");
        assertThatThrownBy(() -> getResource.executeWithContext(
                        toolExecutionRequest("get_resource", "{\"mcpServer\":\"B\",\"uri\":\"file:///b\"}"), context))
                .isInstanceOf(ToolArgumentsException.class)
                .hasMessageContaining("unknown MCP server: B");
        verify(clientB, never()).readResource(any(String.class), any(InvocationContext.class));
    }

    @Test
    void should_use_all_clients_for_resource_tools_by_default() {

        // given
        McpClient clientA = mock(McpClient.class);
        McpClient clientB = mock(McpClient.class);
        setUpResourceClient(clientA, "A");
        setUpResourceClient(clientB, "B");

        McpToolProvider toolProvider = McpToolProvider.builder()
                .mcpClients(clientA, clientB)
                .resourcesAsToolsPresenter(
                        DefaultMcpResourcesAsToolsPresenter.builder().build())
                .build();

        InvocationContext context = InvocationContext.builder().build();
        ToolProviderResult result = toolProvider.provideTools(toolProviderRequest());

        // when
        toolExecutor(result, "list_resources")
                .executeWithContext(toolExecutionRequest("list_resources", "{}"), context);

        // then
        verify(clientA).listResources(context);
        verify(clientB).listResources(context);
    }

    private static void setUpResourceClient(McpClient mcpClient, String key) {
        when(mcpClient.key()).thenReturn(key);
        when(mcpClient.listTools()).thenReturn(List.of());
        when(mcpClient.listResources(any(InvocationContext.class))).thenReturn(List.of());
        when(mcpClient.listResourceTemplates(any(InvocationContext.class))).thenReturn(List.of());
    }

    private static ToolExecutor toolExecutor(ToolProviderResult result, String name) {
        return result.aiServiceTools().stream()
                .filter(tool -> tool.name().equals(name))
                .findFirst()
                .orElseThrow()
                .toolExecutor();
    }

    private static ToolExecutionRequest toolExecutionRequest(String name, String arguments) {
        return ToolExecutionRequest.builder().name(name).arguments(arguments).build();
    }

    private static ToolProviderRequest toolProviderRequest() {
        return ToolProviderRequest.builder()
                .invocationContext(InvocationContext.builder().build())
                .userMessage(UserMessage.from("does not matter"))
                .build();
    }
}
