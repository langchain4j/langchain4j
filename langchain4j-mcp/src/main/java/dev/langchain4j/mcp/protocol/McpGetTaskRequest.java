package dev.langchain4j.mcp.protocol;


import dev.langchain4j.Internal;

/**
 * Corresponds to the {@code tasks/get} request from the MCP Tasks extension.
 */
@Internal
public class McpGetTaskRequest extends McpClientRequest {

    public McpGetTaskRequest(Long id, String taskId) {
        super(id, McpClientMethod.TASKS_GET);
        setParams(new McpTaskParams(taskId));
    }
}
