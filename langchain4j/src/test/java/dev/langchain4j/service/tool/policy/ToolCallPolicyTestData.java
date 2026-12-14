package dev.langchain4j.service.tool.policy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.AiServiceTool;
import java.util.List;
import org.jspecify.annotations.Nullable;

final class ToolCallPolicyTestData {

    static final InvocationContext INVOCATION_CONTEXT = InvocationContext.builder()
            .interfaceName("Assistant")
            .methodName("chat")
            .build();

    static final String NO_HINTS_REASON =
            "The tool may change data (no READ_ONLY hint), may delete or overwrite data (no NON_DESTRUCTIVE hint)"
                    + " and may reach the outside world (no CLOSED_WORLD hint).";

    private ToolCallPolicyTestData() {}

    static ToolExecutionRequest call(String id, String toolName) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name(toolName)
                .arguments("{}")
                .build();
    }

    static AiServiceTool aiServiceTool(String name) {
        return AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name(name).build())
                .toolExecutor((request, memoryId) -> "done")
                .build();
    }

    static AiServiceTool aiServiceTool(String name, ToolHint... hints) {
        return aiServiceTool(name).toBuilder().hints(hints).build();
    }

    static ToolCallPolicyRequest request(List<AiServiceTool> tools, ToolExecutionRequest... calls) {
        return request(calls).toBuilder().tools(tools).build();
    }

    static ToolCallPolicyRequest request(ToolExecutionRequest... calls) {
        return ToolCallPolicyRequest.builder()
                .toolExecutionRequests(List.of(calls))
                .aiMessage(AiMessage.from(List.of(calls)))
                .invocationContext(INVOCATION_CONTEXT)
                .build();
    }

    static @Nullable String toolResultTextOf(ToolCallWithStatus call) {
        return call instanceof DecidedToolCall decided ? decided.toolResultText() : null;
    }

    static @Nullable String approvalRequiredReasonOf(ToolCallWithStatus call) {
        return call instanceof PendingToolCall pending ? pending.approvalRequiredReason() : null;
    }
}
