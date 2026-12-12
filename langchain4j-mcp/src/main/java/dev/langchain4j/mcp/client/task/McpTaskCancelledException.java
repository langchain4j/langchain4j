package dev.langchain4j.mcp.client.task;


import dev.langchain4j.Experimental;
import dev.langchain4j.exception.ToolExecutionException;
import org.jspecify.annotations.Nullable;

/**
 * Indicates that the server reports an MCP task as cancelled.
 *
 * <p>This differs from caller-side {@link java.util.concurrent.Future#cancel(boolean)}.
 */
@Experimental
public class McpTaskCancelledException extends ToolExecutionException {

    private final String taskId;

    public McpTaskCancelledException(String taskId, @Nullable String statusMessage) {
        super(statusMessage == null
                ? "MCP task " + taskId + " was cancelled"
                : "MCP task " + taskId + " was cancelled: " + statusMessage);
        this.taskId = taskId;
    }

    public String taskId() {
        return taskId;
    }
}
