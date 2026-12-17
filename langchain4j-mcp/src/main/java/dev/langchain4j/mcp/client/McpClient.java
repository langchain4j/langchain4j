package dev.langchain4j.mcp.client;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.internal.AsyncNotSupported;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.mcp.client.task.McpTaskSnapshot;
import dev.langchain4j.service.tool.ToolExecutionResult;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.mcp.McpToolProvider;

/**
 * Represents a client that can communicate with an MCP server over a given transport protocol,
 * retrieve and execute tools using the server.
 */
public interface McpClient extends AutoCloseable {

    /**
     * Returns the unique key of this client.
     * <p>
     * {@link McpToolProvider} stamps this key onto the {@link ToolSource} of every tool obtained from this client,
     * when the key was set explicitly (see {@link #hasExplicitKey()}). Note that {@link DefaultMcpClient} defaults the
     * key to a random UUID, which changes at every start and is not stamped; configure an explicit key via
     * {@link DefaultMcpClient.Builder#key(String)} if tool guardrails route on the server key, or so that a tool
     * approval that waits across a restart can tell this server from others.
     */
    String key();

    /**
     * Returns whether the {@link #key() key} of this client was chosen by the application, so that it stays the same
     * across restarts and instances. {@link McpToolProvider} stamps only such a key onto the {@link ToolSource} of the
     * tools of this client: the tools of a client with a generated key get an MCP source without server keys.
     * <p>
     * A client that wraps another client (to add logging or metrics, for example) must delegate this method to the
     * wrapped client: otherwise the default value is used, whatever the wrapped client returns.
     *
     * @return {@code true} by default; {@link DefaultMcpClient} returns {@code false} when no key was set with
     * {@link DefaultMcpClient.Builder#key(String)}.
     * @since 1.25.0
     */
    @Experimental
    default boolean hasExplicitKey() {
        return true;
    }

    /**
     * Returns whether the hints that the MCP server gives about its tools (the tool annotations of the MCP
     * specification, such as {@code readOnlyHint}) can be trusted. The MCP specification says: "clients MUST consider
     * tool annotations to be untrusted unless they come from trusted servers".
     * <p>
     * {@link McpToolProvider} turns the hints into the {@link AiServiceTool#hints() hints} of the tools only for a
     * client that returns {@code true}, so {@link ToolCallPolicy#requireApprovalForSideEffects()} relaxes approval only
     * for the tools of such a client: a call of a tool of any other client must be approved, whatever its hints say.
     * <p>
     * A client that wraps another client (to add logging or metrics, for example) must delegate this method to the
     * wrapped client: otherwise the default value is used, so the hints of a trusted server are not trusted.
     *
     * @return {@code false} by default; {@link DefaultMcpClient} returns the value set with
     * {@link DefaultMcpClient.Builder#trustToolHints(boolean)}.
     * @since 1.25.0
     */
    @Experimental
    default boolean trustsToolHints() {
        return false;
    }

    /**
     * Returns the server instructions from the initialize result, or null if the server did not provide any.
     */
    default @Nullable String instructions() {
        return null;
    }

    /**
     * Obtains a list of tools from the MCP server.
     */
    List<ToolSpecification> listTools();

    /**
     * Obtains a list of tools from the MCP server.
     */
    List<ToolSpecification> listTools(InvocationContext invocationContext);

    /**
     * Executes a tool on the MCP server and returns the result.
     * Currently, this expects a tool execution to only contain text-based results or JSON structured content.
     */
    ToolExecutionResult executeTool(ToolExecutionRequest executionRequest);

    /**
     * Executes a tool on the MCP server and returns the result.
     * Currently, this expects a tool execution to only contain text-based results or JSON structured content.
     */
    ToolExecutionResult executeTool(ToolExecutionRequest executionRequest, InvocationContext invocationContext);

    /**
     * Non-blocking counterpart of {@link #executeTool(ToolExecutionRequest, InvocationContext)}:
     * executes a tool on the MCP server without holding a thread while the result is in flight.
     * <p>
     * The default implementation returns a failed future carrying {@link AsyncNotSupportedException}.
     * <p>
     * An implementation must not throw and must not return {@code null}: every failure, including invalid tool
     * arguments or a closed client, completes the returned future exceptionally.
     *
     * @since 1.20.0
     */
    @Experimental
    default CompletableFuture<ToolExecutionResult> executeToolAsync(
            ToolExecutionRequest executionRequest, InvocationContext invocationContext) {
        return AsyncNotSupported.failedFuture(getClass(), "executeToolAsync");
    }

    /**
     * Retrieves the latest state of an MCP task.
     *
     * @throws UnsupportedOperationException if Tasks support is not enabled or was not negotiated
     */
    @Experimental
    default CompletableFuture<McpTaskSnapshot> getTask(String taskId) {
        return getTask(taskId, null);
    }

    /**
     * Retrieves the latest state of an MCP task.
     *
     * @throws UnsupportedOperationException if Tasks support is not enabled or was not negotiated
     */
    @Experimental
    default CompletableFuture<McpTaskSnapshot> getTask(
            String taskId, @Nullable InvocationContext invocationContext) {
        return AsyncNotSupported.failedFuture(getClass(), "getTask");
    }

    /**
     * Supplies responses to outstanding task input requests.
     *
     * <p>The acknowledgement is eventually consistent. Callers should continue with
     * {@link #getTask(String)} after this future completes.
     */
    @Experimental
    default CompletableFuture<Void> updateTask(
            String taskId, Map<String, Object> inputResponses) {
        return updateTask(taskId, inputResponses, null);
    }

    /**
     * Supplies responses to outstanding task input requests.
     */
    @Experimental
    default CompletableFuture<Void> updateTask(
            String taskId, Map<String, Object> inputResponses, @Nullable InvocationContext invocationContext) {
        return AsyncNotSupported.failedFuture(getClass(), "updateTask");
    }

    /**
     * Requests cooperative cancellation of an MCP task.
     *
     * <p>Completion only acknowledges receipt; it does not guarantee that the server
     * transitioned the task to {@code cancelled}.
     */
    @Experimental
    default CompletableFuture<Void> cancelTask(String taskId) {
        return cancelTask(taskId, null);
    }

    /**
     * Requests cooperative cancellation of an MCP task.
     */
    @Experimental
    default CompletableFuture<Void> cancelTask(
            String taskId, @Nullable InvocationContext invocationContext) {
        return AsyncNotSupported.failedFuture(getClass(), "cancelTask");
    }

    /**
     * Obtains the current list of resources available on the MCP server.
     */
    List<McpResource> listResources();

    /**
     * Obtains the current list of resources available on the MCP server.
     */
    List<McpResource> listResources(InvocationContext invocationContext);

    /**
     * Obtains the current list of resource templates (dynamic resources) available on the MCP server.
     */
    List<McpResourceTemplate> listResourceTemplates();

    /**
     * Obtains the current list of resource templates (dynamic resources) available on the MCP server.
     */
    List<McpResourceTemplate> listResourceTemplates(InvocationContext invocationContext);

    /**
     * Retrieves the contents of the resource with the specified URI. This also
     * works for dynamic resources (templates).
     */
    McpReadResourceResult readResource(String uri);

    /**
     * Retrieves the contents of the resource with the specified URI. This also
     * works for dynamic resources (templates).
     */
    McpReadResourceResult readResource(String uri, InvocationContext invocationContext);

    /**
     * Subscribes to updates for the resource with the specified URI.
     * When the resource changes, the server will send a {@code notifications/resources/updated} notification.
     * The client will invoke the {@code onResourceUpdated} callback (if configured) with the URI of the updated resource.
     *
     * @deprecated Use {@link #subscribeToResources(List)} for MCP 2026-07-28 and later.
     *             Throws {@link UnsupportedOperationException} when using the modern protocol.
     */
    @Deprecated(since = "1.19.0-beta29")
    void subscribeToResource(String uri);

    /**
     * Unsubscribes from updates for the resource with the specified URI.
     *
     * @deprecated Use {@link #unsubscribeFromResources(long)} for MCP 2026-07-28 and later.
     *             Throws {@link UnsupportedOperationException} when using the modern protocol.
     */
    @Deprecated(since = "1.19.0-beta29")
    void unsubscribeFromResource(String uri);

    /**
     * Subscribes to resource content update notifications for the given URIs. Once subscribed,
     * the server notifies the client whenever one of those resources changes; the notifications
     * are delivered to the callback registered via {@code DefaultMcpClient.Builder#onResourceUpdated}.
     * <p>
     * The MCP specification requires the server to confirm a subscription before it sends anything
     * on it, so this method blocks until that confirmation arrives and fails if it does not. When it
     * returns normally, the subscription is established and the returned subscription ID can be
     * passed to {@link #unsubscribeFromResources(long)} to stop receiving the notifications.
     * How long the client waits for the confirmation is governed by
     * {@code DefaultMcpClient.Builder#resourcesTimeout(Duration)}.
     * <p>
     * Because this method blocks, do not call it from inside a notification callback such as
     * {@code onResourceUpdated}: those callbacks run on the thread that reads messages from the
     * server, which is the same thread that would have to deliver the confirmation.
     * <p>
     * Only available with MCP protocol version 2026-07-28 and later.
     *
     * @param uris the list of resource URIs to subscribe to
     * @return a subscription ID
     * @throws UnsupportedOperationException when using legacy protocol (2025-11-25)
     * @throws McpException if the server rejects the subscription
     * @throws IllegalStateException if the server confirms the subscription but declines to honour
     *     the requested resource URIs, if it ends the subscription without ever confirming it, or if
     *     the client is closed while the call is still waiting
     * @throws java.util.concurrent.CancellationException if the subscription is cancelled before the
     *     server confirms it, for example by a concurrent {@link #unsubscribeFromResources(long)}
     * @throws RuntimeException if the underlying transport fails, or the server does not confirm the
     *     subscription in time
     */
    default long subscribeToResources(List<String> uris) {
        throw new UnsupportedOperationException("subscribeToResources requires MCP protocol 2026-07-28 or later");
    }

    /**
     * Unsubscribes from resource content update notifications for the given subscription ID.
     * Only available with MCP protocol version 2026-07-28 and later.
     *
     * @param subscriptionId the subscription ID returned by {@link #subscribeToResources(List)}
     * @throws UnsupportedOperationException when using legacy protocol (2025-11-25)
     */
    default void unsubscribeFromResources(long subscriptionId) {
        throw new UnsupportedOperationException("unsubscribeFromResources requires MCP protocol 2026-07-28 or later");
    }

    /**
     * Obtain a list of prompts available on the MCP server.
     */
    List<McpPrompt> listPrompts();

    /**
     * Render the contents of a prompt.
     */
    McpGetPromptResult getPrompt(String name, Map<String, Object> arguments);

    /**
     * Performs a health check that returns normally if the MCP server is reachable and
     * properly responding to ping requests. If this method throws an exception,
     * the health of this MCP client is considered degraded.
     */
    void checkHealth();

    /**
     * Sets the roots that are made available to the server upon its request.
     * After calling this method, the client also sends a {@code notifications/roots/list_changed}
     * message to the server.
     *
     * @deprecated Roots are deprecated in MCP protocol version 2026-07-28. This method throws
     *     {@link UnsupportedOperationException} when the modern protocol is in use.
     */
    @Deprecated(since = "1.19.0-beta29")
    void setRoots(List<McpRoot> roots);
}
