package dev.langchain4j.mcp.protocol;

import dev.langchain4j.Internal;

/**
 * Corresponds to the {@code params} of the {@code GetTaskRequest} and {@code CancelTaskRequest}
 * types from the MCP Tasks extension ({@code io.modelcontextprotocol/tasks}).
 */
@Internal
public class McpTaskParams extends McpClientParams {

    private String taskId;

    public McpTaskParams() {}

    public McpTaskParams(String taskId) {
        this.taskId = taskId;
    }

    public String getTaskId() {
        return taskId;
    }

    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }
}
