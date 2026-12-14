package dev.langchain4j.service.tool.loop;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class ScriptedModel implements ToolLoopModelInvoker {

    static final UserMessage USER = UserMessage.from("Weather?");
    static final ChatRequest FIRST = ChatRequest.builder().messages(USER).build();
    static final ChatResponse ANSWER = ChatResponse.builder()
            .aiMessage(AiMessage.from("Rain"))
            .tokenUsage(new TokenUsage(4, 5))
            .build();
    static final AiServiceTool WEATHER = tool("weather", (call, id) -> "rain");

    final InvocationContext invocation = InvocationContext.builder()
            .invocationId(UUID.randomUUID())
            .chatMemoryId("conversation")
            .build();
    final List<ChatRequest> requests = new ArrayList<>();
    final List<Thread> threads = new ArrayList<>();
    private final List<ChatResponse> responses;

    ScriptedModel(ChatResponse... responses) {
        this.responses = List.of(responses);
    }

    @Override
    public CompletableFuture<ChatResponse> invoke(ToolLoopModelRequest request) {
        requests.add(request.chatRequest());
        threads.add(Thread.currentThread());
        return CompletableFuture.completedFuture(responses.get(requests.size() - 1));
    }

    ToolLoopRequest.Builder request(ToolLoopConfig config) {
        return ToolLoopRequest.builder(config)
                .executionProfile(ToolLoopExecutionProfile.sync())
                .invocationContext(invocation)
                .modelInvoker(this)
                .firstRequest(FIRST)
                .staticToolResolver(() -> List.of(WEATHER));
    }

    static AiServiceTool tool(String name, ToolExecutor executor) {
        return AiServiceTool.builder()
                .toolSpecification(
                        ToolSpecification.builder().name(name).description(name).build())
                .toolExecutor(executor)
                .build();
    }

    static ToolExecutionRequest call(String id, String name) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments("{}").build();
    }

    static ChatResponse calls(ToolExecutionRequest... calls) {
        return ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(calls)))
                .tokenUsage(new TokenUsage(2, 3))
                .build();
    }
}
