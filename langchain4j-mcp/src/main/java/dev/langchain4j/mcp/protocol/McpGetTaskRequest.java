package dev.langchain4j.mcp.protocol;

import dev.langchain4j.Internal;

/**
 * Corresponds to the {@code GetTaskRequest} type from the MCP Tasks extension
 * ({@code io.modelcontextprotocol/tasks}).
 */
@Internal
public class McpGetTaskRequest extends McpClientRequest {

    public McpGetTaskRequest(Long id, String taskId) {
        super(id, McpClientMethod.TASKS_GET);
        setParams(new McpTaskParams(taskId));
    }
}
