package dev.langchain4j.mcp.client.integration;

import static dev.langchain4j.mcp.client.integration.McpServerHelper.STDIO_INITIALIZATION_TIMEOUT;
import static dev.langchain4j.mcp.client.integration.McpServerHelper.getJBangCommand;
import static dev.langchain4j.mcp.client.integration.McpServerHelper.getPathToScript;
import static dev.langchain4j.mcp.client.integration.McpServerHelper.skipTestsIfJbangNotAvailable;

import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

class McpResourceSubscriptionStdioIT extends McpResourceSubscriptionTestBase {

    @Disabled("Requires a quarkus-mcp-server release with https://github.com/quarkiverse/quarkus-mcp-server/issues/925"
            + " fixed: over stdio the server ignores the notifications/cancelled that unsubscribes."
            + " The Streamable HTTP variant of this test is not affected and runs.")
    @Test
    @Override
    public void unsubscribeStopsNotifications() {
        super.unsubscribeStopsNotifications();
    }

    @BeforeAll
    static void setup() {
        skipTestsIfJbangNotAvailable();
        McpTransport transport = new StdioMcpTransport.Builder()
                .command(List.of(
                        getJBangCommand(),
                        "--quiet",
                        "run",
                        getPathToScript("resource_subscriptions_mcp_server.java")))
                .logEvents(true)
                .build();
        mcpClient = new DefaultMcpClient.Builder()
                .transport(transport)
                .initializationTimeout(STDIO_INITIALIZATION_TIMEOUT)
                .toolExecutionTimeout(Duration.ofSeconds(4))
                .protocolVersion("2026-07-28")
                .onResourceUpdated((mcpClient, uri) -> updatedResourceUris.add(uri))
                .build();
    }

    @AfterAll
    static void teardown() throws Exception {
        if (mcpClient != null) {
            mcpClient.close();
        }
    }
}
