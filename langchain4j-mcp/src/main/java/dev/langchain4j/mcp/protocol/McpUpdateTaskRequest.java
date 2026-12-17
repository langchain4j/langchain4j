package dev.langchain4j.mcp.protocol;


import dev.langchain4j.Internal;
import java.util.Map;

/**
 * Corresponds to the {@code tasks/update} request from the MCP Tasks extension.
 */
@Internal
public class McpUpdateTaskRequest extends McpClientRequest{

    public McpUpdateTaskRequest(Long id, String taskId, Map<String, Object> inputResponses) {
        super(id, McpClientMethod.TASKS_UPDATE);
        setParams(new McpUpdateTaskParams(taskId, inputResponses));
    }
}
