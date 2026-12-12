package dev.langchain4j.mcp.client.task;


import dev.langchain4j.Experimental;
import dev.langchain4j.exception.ToolExecutionException;
import org.jspecify.annotations.Nullable;

/**
 * Indicates that a remote MCP task reached the {@code failed} state.
 */
@Experimental
public class McpTaskExecutionException extends ToolExecutionException {

    private final String taskId;
    private final @Nullable McpTaskError taskError;

    public McpTaskExecutionException(String taskId, @Nullable McpTaskError taskError) {
        super(message(taskId, taskError), taskError == null ? null : taskError.code());
        this.taskId = taskId;
        this.taskError = taskError;
    }

    public String taskId() {
        return taskId;
    }

    public @Nullable McpTaskError taskError() {
        return taskError;
    }

    private static String message(String taskId, @Nullable McpTaskError error) {
        return error == null
                ? "MCP task " + taskId + " failed"
                : "MCP task " + taskId + " failed: " + error.message();
    }
}
