package dev.langchain4j.mcp.protocol;

import dev.langchain4j.Internal;

/**
 * Corresponds to the {@code tasks/cancel} request from the MCP Tasks extension.
 */
@Internal
public class McpCancelTaskRequest extends McpClientRequest {

    public McpCancelTaskRequest(Long id, String taskId) {
        super(id, McpClientMethod.TASKS_CANCEL);
        setParams(new McpTaskParams(taskId));
    }
}
