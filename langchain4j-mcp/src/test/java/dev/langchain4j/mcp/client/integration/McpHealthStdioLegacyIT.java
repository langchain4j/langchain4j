package dev.langchain4j.mcp.client.integration;

import static dev.langchain4j.mcp.client.integration.McpServerHelper.STDIO_INITIALIZATION_TIMEOUT;
import static dev.langchain4j.mcp.client.integration.McpServerHelper.destroyProcessTree;
import static dev.langchain4j.mcp.client.integration.McpServerHelper.getJBangCommand;
import static dev.langchain4j.mcp.client.integration.McpServerHelper.getPathToScript;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class McpHealthStdioLegacyIT {

    static McpClient mcpClient;
    static McpTransport transport;
    static Process process;

    @BeforeAll
    static void setup() {
        StdioMcpTransport transport = new StdioMcpTransport.Builder()
                .command(List.of(
                        getJBangCommand(), "--quiet", "run", getPathToScript("logging_mcp_server.java")))
                .logEvents(true)
                .build();
        McpHealthStdioLegacyIT.transport = transport;
        mcpClient = new DefaultMcpClient.Builder()
                .transport(transport)
                .initializationTimeout(STDIO_INITIALIZATION_TIMEOUT)
                .toolExecutionTimeout(Duration.ofSeconds(4))
                .protocolVersion("2025-11-25")
                .build();
        process = transport.getProcess();
    }

    @AfterAll
    static void teardown() throws Exception {
        if (mcpClient != null) {
            mcpClient.close();
        }
        if (process != null && process.isAlive()) {
            destroyProcessTree(process);
        }
    }

    @Test
    void health() throws ExecutionException, InterruptedException {
        mcpClient.checkHealth();
        destroyProcessTree(process);
        process.onExit().get();
        assertThatThrownBy(() -> mcpClient.checkHealth())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Process is not alive");
    }
}
