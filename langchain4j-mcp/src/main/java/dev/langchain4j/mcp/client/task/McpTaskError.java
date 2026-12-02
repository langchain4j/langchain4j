package dev.langchain4j.mcp.client.task;

import dev.langchain4j.Experimental;
import org.jspecify.annotations.Nullable;

/**
 * JSON-RPC error that caused an MCP task to enter the {@code failed} state.
 */
@Experimental
public record McpTaskError(int code, String message, @Nullable Object data) {}
