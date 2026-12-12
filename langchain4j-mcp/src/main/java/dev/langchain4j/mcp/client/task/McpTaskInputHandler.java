package dev.langchain4j.mcp.client.task;

import dev.langchain4j.Experimental;
import dev.langchain4j.invocation.InvocationContext;
import org.jspecify.annotations.Nullable;
import java.util.Map;
import java.util.concurrent.CompletionStage;

/**
 * Asynchronously supplies responses to input requests exposed by an MCP task.
 *
 * <p>The returned stage may remain incomplete while waiting for a user. No MCP
 * client thread is blocked during that wait.
 */
@Experimental
@FunctionalInterface
public interface McpTaskInputHandler {

    /**
     * Handles currently outstanding, not-yet-answered input requests.
     *
     * @param task a task snapshot whose {@code inputRequests} contains only requests
     *             not already answered by this client
     * @param invocationContext the originating AI invocation context, if any
     * @return a stage producing {@code inputResponses}, keyed by input request ID
     */
    CompletionStage<Map<String, Object>> handle(
            McpTaskSnapshot task, @Nullable InvocationContext invocationContext);
}
