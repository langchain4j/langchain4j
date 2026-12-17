package dev.langchain4j.mcp.client.task;

import dev.langchain4j.Experimental;
import dev.langchain4j.exception.ToolExecutionException;
import org.jspecify.annotations.Nullable;
import java.time.Duration;

/**
 * Indicates that an MCP task did not finish within the configured total timeout.
 */
@Experimental
public class McpTaskTimeoutException extends ToolExecutionException {

    private final @Nullable String taskId;
    private final Duration timeout;

    public McpTaskTimeoutException(@Nullable String taskId, Duration timeout) {
        super(taskId == null
                ? "MCP tool call timed out after " + timeout
                : "MCP task " + taskId + " timed out after " + timeout);
        this.taskId = taskId;
        this.timeout = timeout;
    }

    public @Nullable String taskId() {
        return taskId;
    }

    public Duration timeout() {
        return timeout;
    }
}
