package dev.langchain4j.mcp.protocol;


import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.langchain4j.Internal;
import java.util.Map;

/**
 * A task-bearing JSON-RPC response from the MCP Tasks extension.
 */
@Internal
@JsonIgnoreProperties(ignoreUnknown = true)
public class McpTaskResponse extends McpJsonRpcMessage {

    private final Result result;

    @JsonCreator
    public McpTaskResponse(@JsonProperty("id") Long id, @JsonProperty("result") Result result) {
        super(id);
        this.result = result;
    }

    public Result getResult() {
        return result;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Result {

        private final String resultType;
        private final String taskId;
        private final String status;
        private final String statusMessage;
        private final String createdAt;
        private final String lastUpdatedAt;
        private final Long ttlMs;
        private final Long pollIntervalMs;
        private final Map<String, Object> inputRequests;
        private final Map<String, Object> result;
        private final Map<String, Object> error;
        private final Map<String, Object> meta;

        @JsonCreator
        public Result(
                @JsonProperty("resultType") String resultType,
                @JsonProperty("taskId") String taskId,
                @JsonProperty("status") String status,
                @JsonProperty("statusMessage") String statusMessage,
                @JsonProperty("createdAt") String createdAt,
                @JsonProperty("lastUpdatedAt") String lastUpdatedAt,
                @JsonProperty("ttlMs") Long ttlMs,
                @JsonProperty("pollIntervalMs") Long pollIntervalMs,
                @JsonProperty("inputRequests") Map<String, Object> inputRequests,
                @JsonProperty("result") Map<String, Object> result,
                @JsonProperty("error") Map<String, Object> error,
                @JsonProperty("_meta") Map<String, Object> meta) {
            this.resultType = resultType;
            this.taskId = taskId;
            this.status = status;
            this.statusMessage = statusMessage;
            this.createdAt = createdAt;
            this.lastUpdatedAt = lastUpdatedAt;
            this.ttlMs = ttlMs;
            this.pollIntervalMs = pollIntervalMs;
            this.inputRequests = inputRequests;
            this.result = result;
            this.error = error;
            this.meta = meta;
        }

        public String getResultType() {
            return resultType;
        }

        public String getTaskId() {
            return taskId;
        }

        public String getStatus() {
            return status;
        }

        public String getStatusMessage() {
            return statusMessage;
        }

        public String getCreatedAt() {
            return createdAt;
        }

        public String getLastUpdatedAt() {
            return lastUpdatedAt;
        }

        public Long getTtlMs() {
            return ttlMs;
        }

        public Long getPollIntervalMs() {
            return pollIntervalMs;
        }

        public Map<String, Object> getInputRequests() {
            return inputRequests;
        }

        public Map<String, Object> getResult() {
            return result;
        }

        public Map<String, Object> getError() {
            return error;
        }

        @JsonProperty("_meta")
        public Map<String, Object> getMeta() {
            return meta;
        }
    }
}
