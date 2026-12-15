package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Named.named;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.policy.ToolCallApprover;
import dev.langchain4j.service.tool.policy.ToolCallApproverRequest;
import dev.langchain4j.service.tool.policy.ToolCallApproverResult;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;

final class ScriptedModel implements ToolLoopModelInvoker {

    static final UserMessage USER = UserMessage.from("Weather?");
    static final ChatRequest FIRST = ChatRequest.builder().messages(USER).build();
    static final ChatResponse ANSWER = ChatResponse.builder()
            .aiMessage(AiMessage.from("Rain"))
            .tokenUsage(new TokenUsage(4, 5))
            .build();
    static final AiServiceTool WEATHER = scriptedTool("weather", (call, id) -> "rain");
    static final String NOT_COMPLETED = "The call was not completed: the invocation failed or was cancelled";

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

    static Stream<Named<ToolLoopExecutionProfile>> executionProfiles() {
        return Stream.of(
                named("sync", ToolLoopExecutionProfile.sync()),
                named("async", ToolLoopExecutionProfile.async()),
                named("asyncDecisionsOnly", ToolLoopExecutionProfile.asyncDecisionsOnly()));
    }

    static Stream<Named<ToolLoopExecutionProfile>> synchronousMemoryProfiles() {
        return Stream.of(
                named("sync", ToolLoopExecutionProfile.sync()),
                named("asyncDecisionsOnly", ToolLoopExecutionProfile.asyncDecisionsOnly()));
    }

    static Stream<Named<ToolLoopExecutionProfile>> asynchronousToolProfiles() {
        return Stream.of(named("async", ToolLoopExecutionProfile.async()));
    }

    static Stream<Named<ToolLoopExecutionProfile>> synchronousToolProfiles() {
        return Stream.of(
                named("sync", ToolLoopExecutionProfile.sync()),
                named("asyncDecisionsOnly", ToolLoopExecutionProfile.asyncDecisionsOnly()));
    }

    ToolLoopRequest.Builder requestBuilder(ToolLoopConfig config, ToolLoopExecutionProfile profile) {
        return ToolLoopRequest.builder(config)
                .executionProfile(profile)
                .invocationContext(invocation)
                .modelInvoker(this)
                .firstRequest(FIRST)
                .staticToolResolver(() -> List.of(WEATHER));
    }

    static MessageWindowChatMemory createMemoryWithUserMessage() {
        var memory = MessageWindowChatMemory.withMaxMessages(10);
        memory.add(USER);
        return memory;
    }

    static AiServiceTool scriptedTool(String name, ScriptedTool executor) {
        return AiServiceTool.builder()
                .toolSpecification(
                        ToolSpecification.builder().name(name).description(name).build())
                .toolExecutor(executor)
                .build();
    }

    static ToolExecutionRequest toolCall(String id, String name) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments("{}").build();
    }

    static ChatResponse responseWithToolCalls(ToolExecutionRequest... calls) {
        return ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(calls)))
                .tokenUsage(new TokenUsage(2, 3))
                .build();
    }

    // The behavior suite shares the same script across contracts. Profile tests supply their own traps.
    interface ScriptedTool extends ToolExecutor {
        @Override
        default CompletableFuture<ToolExecutionResult> executeAsync(
                ToolExecutionRequest call, InvocationContext context) {
            return failOnThrow(() -> completedFuture(executeWithContext(call, context)));
        }
    }

    interface ScriptedPolicy extends ToolCallPolicy {
        @Override
        default CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
            return failOnThrow(() -> completedFuture(decide(request)));
        }
    }

    interface ScriptedApprover extends ToolCallApprover {
        @Override
        default CompletableFuture<ToolCallApproverResult> decideAsync(ToolCallApproverRequest request) {
            return failOnThrow(() -> completedFuture(decide(request)));
        }
    }

    interface ScriptedInput extends ToolInputGuardrail {
        @Override
        default CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
            return failOnThrow(() -> completedFuture(validate(request)));
        }
    }

    interface ScriptedOutput extends ToolOutputGuardrail {
        @Override
        default CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
            return failOnThrow(() -> completedFuture(validate(request)));
        }
    }
}
