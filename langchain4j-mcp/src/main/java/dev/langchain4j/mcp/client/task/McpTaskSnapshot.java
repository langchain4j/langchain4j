package dev.langchain4j.mcp.client.task;

import dev.langchain4j.Experimental;
import org.jspecify.annotations.Nullable;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Immutable snapshot returned by {@code tasks/get}, or embedded in a
 * {@code resultType: "task"} response.
 */
@Experimental
public record McpTaskSnapshot(
        String taskId,
        McpTaskStatus status,
        @Nullable String statusMessage,
        Instant createdAt,
        Instant lastUpdatedAt,
        @Nullable Long ttlMs,
        @Nullable Long pollIntervalMs,
        Map<String, Object> inputRequests,
        @Nullable Map<String, Object> result,
        @Nullable McpTaskError error,
        Map<String, Object> meta) {

    public McpTaskSnapshot {
        inputRequests = immutableCopy(inputRequests);
        result = result == null ? null : immutableCopy(result);
        meta = immutableCopy(meta);
    }

    private static Map<String, Object> immutableCopy(Map<String, Object> source) {
        return source == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
