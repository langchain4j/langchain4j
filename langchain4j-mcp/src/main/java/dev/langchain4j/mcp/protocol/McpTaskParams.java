package dev.langchain4j.mcp.protocol;


import dev.langchain4j.Internal;

/**
 * Parameters shared by {@code tasks/get} and {@code tasks/cancel}.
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
