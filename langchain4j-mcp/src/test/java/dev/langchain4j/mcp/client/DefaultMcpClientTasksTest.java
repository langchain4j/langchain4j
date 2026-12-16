package dev.langchain4j.mcp.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.exception.ToolExecutionException;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.protocol.McpClientRequest;
import dev.langchain4j.mcp.protocol.McpTaskParams;
import dev.langchain4j.service.tool.ToolExecutionResult;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Tests for the MCP Tasks extension ({@code io.modelcontextprotocol/tasks}) in {@link DefaultMcpClient}.
 */
class DefaultMcpClientTasksTest {

    private static final String TASK_ID = "786512e2-9e0d-44bd-8f29-789f320fe840";
    private static final String EXTENSION = "io.modelcontextprotocol/tasks";

    /** Scripted server: answers server/discover, tools/call and the tasks/* requests in order. */
    private static class ScriptedServer {
        final McpTransport transport = mock(McpTransport.class);
        final Queue<ObjectNode> taskGetResponses = new ArrayDeque<>();
        final List<McpClientRequest> requests = new ArrayList<>();
        final List<Map<String, Object>> toolCallMetas = new ArrayList<>();
        ObjectNode toolCallResponse;

        ScriptedServer(ObjectNode toolCallResponse) {
            this.toolCallResponse = toolCallResponse;
            when(transport.requiresCancellationNotification()).thenReturn(true);
            when(transport.sendRequest(any(McpCallContext.class))).thenAnswer(invocation -> {
                McpCallContext context = invocation.getArgument(0);
                McpClientRequest request = (McpClientRequest) context.message();
                requests.add(request);
                switch (request.method) {
                    case SERVER_DISCOVER:
                        return CompletableFuture.completedFuture(discover().toString());
                    case TOOLS_CALL:
                        toolCallMetas.add(request.getParams().getMeta());
                        return CompletableFuture.completedFuture(
                                this.toolCallResponse.toString());
                    case TASKS_GET:
                        ObjectNode next = taskGetResponses.poll();
                        assertThat(next).as("unexpected tasks/get").isNotNull();
                        return CompletableFuture.completedFuture(next.toString());
                    case TASKS_CANCEL:
                        return CompletableFuture.completedFuture(
                                response().put("resultType", "complete").toString());
                    default:
                        throw new IllegalStateException("Unexpected method " + request.method);
                }
            });
        }

        long count(String method) {
            return requests.stream()
                    .filter(r -> r.method.name().equals(method))
                    .count();
        }

        static ObjectNode discover() {
            ObjectNode node = JsonNodeFactory.instance.objectNode();
            ObjectNode result = node.putObject("result");
            result.putArray("supportedVersions").add("2026-07-28");
            result.putObject("capabilities");
            result.put("resultType", "complete");
            return node;
        }
    }

    /** Builds {@code {"jsonrpc":"2.0","id":1,"result":{}}} and returns the {@code result} object. */
    private static ObjectNode response() {
        return resultOf(JsonNodeFactory.instance.objectNode());
    }

    private static ObjectNode resultOf(ObjectNode message) {
        message.put("jsonrpc", "2.0");
        message.put("id", 1);
        return message.putObject("result");
    }

    private static ObjectNode taskHandle(String status, long pollIntervalMs) {
        ObjectNode message = JsonNodeFactory.instance.objectNode();
        ObjectNode result = resultOf(message);
        result.put("resultType", "task");
        result.put("taskId", TASK_ID);
        result.put("status", status);
        result.put("pollIntervalMs", pollIntervalMs);
        return message;
    }

    private static ObjectNode taskState(String status, long pollIntervalMs) {
        ObjectNode message = JsonNodeFactory.instance.objectNode();
        ObjectNode result = resultOf(message);
        result.put("resultType", "complete");
        result.put("taskId", TASK_ID);
        result.put("status", status);
        result.put("pollIntervalMs", pollIntervalMs);
        return message;
    }

    private static ObjectNode completedTask(String text) {
        ObjectNode message = taskState("completed", 1);
        ObjectNode taskResult = ((ObjectNode) message.get("result")).putObject("result");
        taskResult.putArray("content").addObject().put("type", "text").put("text", text);
        taskResult.put("isError", false);
        return message;
    }

    private static DefaultMcpClient client(McpTransport transport, boolean tasksExtension, Duration timeout) {
        return new DefaultMcpClient.Builder()
                .transport(transport)
                .protocolVersion("2026-07-28")
                .toolExecutionTimeout(timeout)
                .tasksExtension(tasksExtension)
                .subscribeToToolListChanges(false)
                .subscribeToPromptListChanges(false)
                .subscribeToResourceListChanges(false)
                .build();
    }

    private static ToolExecutionRequest toolCall() {
        return ToolExecutionRequest.builder().name("slow-tool").arguments("{}").build();
    }

    @Test
    void polls_until_the_task_completes_and_returns_its_result() {
        ScriptedServer server = new ScriptedServer(taskHandle("working", 1));
        server.taskGetResponses.add(taskState("working", 1));
        server.taskGetResponses.add(completedTask("Hello, Luca!"));

        ToolExecutionResult result = client(server.transport, true, Duration.ofSeconds(10))
                .executeTool(toolCall());

        assertThat(result.resultText()).isEqualTo("Hello, Luca!");
        assertThat(result.isError()).isFalse();
        assertThat(server.count("TASKS_GET")).isEqualTo(2);
        assertThat(server.count("TASKS_CANCEL")).isZero();
        // every tasks/get targets the task from the handle
        server.requests.stream()
                .filter(r -> r.method.name().equals("TASKS_GET"))
                .forEach(r -> assertThat(((McpTaskParams) r.getParams()).getTaskId())
                        .isEqualTo(TASK_ID));
    }

    @Test
    void a_task_that_is_already_completed_is_fetched_with_tasks_get() {
        ScriptedServer server = new ScriptedServer(taskHandle("completed", 1));
        server.taskGetResponses.add(completedTask("done"));

        ToolExecutionResult result = client(server.transport, true, Duration.ofSeconds(10))
                .executeTool(toolCall());

        assertThat(result.resultText()).isEqualTo("done");
        assertThat(server.count("TASKS_GET")).isEqualTo(1);
    }

    @Test
    void a_tool_error_inside_a_completed_task_is_reported_as_a_tool_execution_error() {
        ScriptedServer server = new ScriptedServer(taskHandle("working", 1));
        ObjectNode failedTool = taskState("completed", 1);
        ObjectNode taskResult = ((ObjectNode) failedTool.get("result")).putObject("result");
        taskResult.putArray("content").addObject().put("type", "text").put("text", "boom");
        taskResult.put("isError", true);
        server.taskGetResponses.add(failedTool);

        assertThatThrownBy(() -> client(server.transport, true, Duration.ofSeconds(10))
                        .executeTool(toolCall()))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("boom");
    }

    @Test
    void a_failed_task_surfaces_its_json_rpc_error() {
        ScriptedServer server = new ScriptedServer(taskHandle("working", 1));
        ObjectNode failed = taskState("failed", 1);
        ObjectNode error = ((ObjectNode) failed.get("result")).putObject("error");
        error.put("code", -32603);
        error.put("message", "backend exploded");
        server.taskGetResponses.add(failed);

        assertThatThrownBy(() -> client(server.transport, true, Duration.ofSeconds(10))
                        .executeTool(toolCall()))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("backend exploded");
    }

    @Test
    void a_cancelled_task_fails_the_tool_call() {
        ScriptedServer server = new ScriptedServer(taskHandle("working", 1));
        server.taskGetResponses.add(taskState("cancelled", 1));

        assertThatThrownBy(() -> client(server.transport, true, Duration.ofSeconds(10))
                        .executeTool(toolCall()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("was cancelled");
    }

    @Test
    void a_task_that_needs_input_fails_and_is_cancelled() {
        ScriptedServer server = new ScriptedServer(taskHandle("working", 1));
        server.taskGetResponses.add(taskState("input_required", 1));

        assertThatThrownBy(() -> client(server.transport, true, Duration.ofSeconds(10))
                        .executeTool(toolCall()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("requires client input");
        assertThat(server.count("TASKS_CANCEL")).isEqualTo(1);
    }

    @Test
    void a_task_that_does_not_finish_in_time_is_cancelled_with_tasks_cancel() {
        ScriptedServer server = new ScriptedServer(taskHandle("working", 20));
        for (int i = 0; i < 1000; i++) {
            server.taskGetResponses.add(taskState("working", 20));
        }

        ToolExecutionResult result = client(server.transport, true, Duration.ofMillis(200))
                .executeTool(toolCall());

        // the usual tool timeout result
        assertThat(result.isError()).isTrue();
        assertThat(server.count("TASKS_CANCEL")).isEqualTo(1);
        McpClientRequest cancel = server.requests.stream()
                .filter(r -> r.method.name().equals("TASKS_CANCEL"))
                .findFirst()
                .orElseThrow();
        assertThat(((McpTaskParams) cancel.getParams()).getTaskId()).isEqualTo(TASK_ID);
        // notifications/cancelled must not be used to cancel a task
        verify(server.transport, never()).sendMessage(any(McpCallContext.class));
    }

    @Test
    void the_extension_is_advertised_only_when_enabled() {
        ScriptedServer enabled = new ScriptedServer(taskHandle("completed", 1));
        enabled.taskGetResponses.add(completedTask("x"));
        client(enabled.transport, true, Duration.ofSeconds(10)).executeTool(toolCall());

        ScriptedServer disabled = new ScriptedServer(completeToolResponse());
        client(disabled.transport, false, Duration.ofSeconds(10)).executeTool(toolCall());

        assertThat(capabilitiesOf(enabled.toolCallMetas.get(0)))
                .isEqualTo(Map.of("extensions", Map.of(EXTENSION, Map.of())));
        assertThat(capabilitiesOf(disabled.toolCallMetas.get(0))).isEqualTo(Map.of());
    }

    @Test
    void a_task_handle_is_rejected_when_the_extension_is_not_enabled() {
        ScriptedServer server = new ScriptedServer(taskHandle("working", 1));

        assertThatThrownBy(() -> client(server.transport, false, Duration.ofSeconds(10))
                        .executeTool(toolCall()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Unexpected resultType for tools/call: task");
        assertThat(server.count("TASKS_GET")).isZero();
    }

    @Test
    void ordinary_results_are_unaffected_when_the_extension_is_enabled() {
        ScriptedServer server = new ScriptedServer(completeToolResponse());

        ToolExecutionResult result = client(server.transport, true, Duration.ofSeconds(10))
                .executeTool(toolCall());

        assertThat(result.resultText()).isEqualTo("plain");
        assertThat(server.count("TASKS_GET")).isZero();
    }

    private static ObjectNode completeToolResponse() {
        ObjectNode message = JsonNodeFactory.instance.objectNode();
        ObjectNode result = resultOf(message);
        result.put("resultType", "complete");
        result.putArray("content").addObject().put("type", "text").put("text", "plain");
        return message;
    }

    @SuppressWarnings("unchecked")
    private static Object capabilitiesOf(Map<String, Object> meta) {
        return meta.get("io.modelcontextprotocol/clientCapabilities");
    }
}
