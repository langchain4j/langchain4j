package dev.langchain4j.mcp.protocol;

import dev.langchain4j.Internal;

/**
 * Corresponds to the {@code CancelTaskRequest} type from the MCP Tasks extension
 * ({@code io.modelcontextprotocol/tasks}).
 */
@Internal
public class McpCancelTaskRequest extends McpClientRequest {

    public McpCancelTaskRequest(Long id, String taskId) {
        super(id, McpClientMethod.TASKS_CANCEL);
        setParams(new McpTaskParams(taskId));
    }
}
