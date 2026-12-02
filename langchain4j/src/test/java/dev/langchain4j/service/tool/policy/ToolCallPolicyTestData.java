package dev.langchain4j.service.tool.policy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.AiServiceTool;
import java.util.List;

final class ToolCallPolicyTestData {

    static final InvocationContext INVOCATION_CONTEXT = InvocationContext.builder()
            .interfaceName("Assistant")
            .methodName("chat")
            .build();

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

    static ToolCallPolicyRequest request(ToolExecutionRequest... calls) {
        return ToolCallPolicyRequest.builder()
                .toolExecutionRequests(List.of(calls))
                .aiMessage(AiMessage.from(List.of(calls)))
                .invocationContext(INVOCATION_CONTEXT)
                .build();
    }
}
