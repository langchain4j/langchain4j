package dev.langchain4j.mcp.protocol;


import com.fasterxml.jackson.annotation.JsonInclude;
import dev.langchain4j.Internal;
import java.util.Map;

/**
 * Parameters of a {@code tasks/update} request.
 */
@Internal
public class McpUpdateTaskParams extends McpTaskParams{

    @JsonInclude(JsonInclude.Include.ALWAYS)
    private Map<String, Object> inputResponses;

    public McpUpdateTaskParams() {
    }

    public McpUpdateTaskParams(final String taskId, final Map<String, Object> inputResponses) {
        super(taskId);
        this.inputResponses = inputResponses;
    }

    public Map<String, Object> getInputResponses() {
        return inputResponses;
    }

    public void setInputResponses(final Map<String, Object> inputResponses) {
        this.inputResponses = inputResponses;
    }
}
