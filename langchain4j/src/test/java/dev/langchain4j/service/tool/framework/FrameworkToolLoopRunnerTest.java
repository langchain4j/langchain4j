package dev.langchain4j.service.tool.framework;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.loop.ToolLoopConfig;
import dev.langchain4j.service.tool.loop.ToolLoopExecutionProfile;
import dev.langchain4j.service.tool.loop.ToolLoopModelRequest;
import dev.langchain4j.service.tool.loop.ToolLoopRequest;
import dev.langchain4j.service.tool.loop.ToolLoopResult;
import dev.langchain4j.service.tool.loop.ToolLoopRunner;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FrameworkToolLoopRunnerTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final UserMessage USER = UserMessage.from("Reserve a seat");
    private static final ToolSpecification RESERVE = ToolSpecification.builder()
            .name("reserve")
            .description("Reserves a seat")
            .build();
    private static final ToolExecutionRequest CALL = ToolExecutionRequest.builder()
            .id("1")
            .name("reserve")
            .arguments("{}")
            .build();
    private static final ChatResponse ANSWER = ChatResponse.builder()
            .aiMessage(AiMessage.from("Your seat is reserved"))
            .build();

    private final ExecutorService frameworkExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService toolExecutor = Executors.newSingleThreadExecutor();
    private final CompletableFuture<ChatResponse> firstResponse = new CompletableFuture<>();
    private final List<ModelCall> modelCalls = new CopyOnWriteArrayList<>();
    private final List<Thread> resolverThreads = new CopyOnWriteArrayList<>();
    private final ToolLoopRunner runner = ToolLoopRunner.instance();

    @AfterEach
    void shutDownExecutors() {
        frameworkExecutor.shutdownNow();
        toolExecutor.shutdownNow();
    }

    @Test
    void the_runner_executes_the_resolved_tool_and_sends_the_guarded_result_on_the_framework_thread() {
        var guardrailService =
                ToolGuardrailService.builder(FrameworkToolLoopRunnerTest.class).build();
        var config =
                ToolLoopConfig.builder().toolGuardrailService(guardrailService).build();
        var toolThreads = new CopyOnWriteArrayList<Thread>();
        var guardrailInputs = new CopyOnWriteArrayList<String>();
        var tool = AiServiceTool.builder()
                .toolSpecification(RESERVE)
                .toolExecutor((call, memoryId) -> {
                    toolThreads.add(Thread.currentThread());
                    return "reserved, internal ID 42";
                })
                .toolOutputGuardrails(output -> {
                    guardrailInputs.add(output.text());
                    return ToolOutputGuardrailResult.successWith("reserved");
                })
                .build();
        var toolResponse =
                ChatResponse.builder().aiMessage(AiMessage.from(CALL)).build();

        var caller = Thread.currentThread();
        var result = runner.run(buildFrameworkRequest(config, tool));
        // Deliver only after run returns so the runner is already waiting for the response.
        var deliveryThread = CompletableFuture.supplyAsync(
                () -> {
                    firstResponse.complete(toolResponse);
                    return Thread.currentThread();
                },
                frameworkExecutor);

        assertThat(result).succeedsWithin(TIMEOUT).isInstanceOfSatisfying(ToolLoopResult.Completed.class, completed -> {
            assertThat(completed.finalResponse()).isSameAs(ANSWER);
            assertThat(completed.intermediateResponses()).containsExactly(toolResponse);
            assertThat(completed.toolExecutions())
                    .singleElement()
                    .returns(CALL, ToolExecution::request)
                    .returns("reserved", ToolExecution::result)
                    .returns(true, ToolExecution::isResultReplaced);
        });
        assertThat(deliveryThread).succeedsWithin(TIMEOUT).isNotSameAs(caller);
        var worker = deliveryThread.join();
        assertThat(toolThreads).containsExactly(worker);
        assertThat(resolverThreads).containsExactly(caller);
        assertThat(guardrailInputs).containsExactly("reserved, internal ID 42");
        var guardedResult = ToolExecutionResultMessage.builder()
                .id(CALL.id())
                .toolName(CALL.name())
                .text("reserved")
                .isError(false)
                .build();
        assertThat(modelCalls)
                .satisfiesExactly(
                        first -> {
                            assertThat(first.caller()).isSameAs(caller);
                            assertThat(first.request().chatRequest().toolSpecifications())
                                    .containsExactly(RESERVE);
                        },
                        second -> {
                            assertThat(second.caller()).isSameAs(worker);
                            var request = second.request().chatRequest();
                            assertThat(request.toolSpecifications()).containsExactly(RESERVE);
                            assertThat(request.messages())
                                    .containsExactly(USER, toolResponse.aiMessage(), guardedResult);
                        });
    }

    @Test
    void a_framework_reprompt_reuses_the_guarded_tool_with_a_fresh_round_limit() {
        var guardrail =
                ToolGuardrailService.builder(FrameworkToolLoopRunnerTest.class).build();
        var config = ToolLoopConfig.builder()
                .toolGuardrailService(guardrail)
                .maxToolCallingRoundTrips(1)
                .build();
        var guardedResults = new CopyOnWriteArrayList<String>();
        var tool = AiServiceTool.builder()
                .toolSpecification(RESERVE)
                .toolExecutor((call, memoryId) -> "internal reservation")
                .toolOutputGuardrails(output -> {
                    guardedResults.add(output.text());
                    return ToolOutputGuardrailResult.successWith("reserved");
                })
                .build();
        var response = ChatResponse.builder().aiMessage(AiMessage.from(CALL)).build();
        firstResponse.complete(response);
        var request = buildFrameworkRequest(config, tool);
        var original = runner.run(request);
        assertThat(original).succeedsWithin(TIMEOUT);
        var retry = request.toBuilder()
                .firstRequest(null)
                .firstResponse(response)
                .messages(List.of(USER))
                .staticToolResolver(null)
                .reusingToolsOf(original.join())
                .build();

        assertThat(runner.run(retry))
                .succeedsWithin(TIMEOUT)
                .isInstanceOfSatisfying(
                        ToolLoopResult.Completed.class,
                        result -> assertThat(result.finalResponse()).isSameAs(ANSWER));
        assertThat(resolverThreads).containsExactly(Thread.currentThread());
        assertThat(guardedResults).containsExactly("internal reservation", "internal reservation");
        assertThat(modelCalls)
                .hasSize(3)
                .last()
                .satisfies(call -> assertThat(call.request().chatRequest().messages())
                        .last()
                        .isInstanceOfSatisfying(
                                ToolExecutionResultMessage.class,
                                message -> assertThat(message.text()).isEqualTo("reserved")));
    }

    @Test
    void the_runner_rolls_back_an_announced_tool_when_the_framework_cancels_without_a_complete_response() {
        var config = ToolLoopConfig.builder()
                .toolExecutor(toolExecutor)
                .compensateOnToolErrors(true)
                .build();
        var started = new CompletableFuture<ToolStart>();
        var rolledBack = new CompletableFuture<ToolExecution>();
        var tool = AiServiceTool.builder()
                .toolSpecification(RESERVE)
                .toolExecutor((call, memoryId) -> {
                    started.complete(new ToolStart(call, Thread.currentThread()));
                    return "reserved";
                })
                .compensatingAction(ToolCompensatingAction.from(rolledBack::complete))
                .build();
        var request = buildFrameworkRequest(config, tool);

        var caller = Thread.currentThread();
        var result = runner.run(request);
        var firstCall = modelCalls.get(0);
        var announcingThread = CompletableFuture.supplyAsync(
                () -> {
                    firstCall.request().announce(0, CALL);
                    firstCall.request().announce(1, CALL.toBuilder().id("held").build());
                    return Thread.currentThread();
                },
                frameworkExecutor);
        assertThat(announcingThread).succeedsWithin(TIMEOUT).isNotSameAs(caller);
        assertThat(started)
                .succeedsWithin(TIMEOUT)
                .returns(CALL, ToolStart::call)
                .extracting(ToolStart::thread)
                .isNotSameAs(caller)
                .isNotSameAs(announcingThread.join());
        request.cancellation().cancel(false);

        assertThat(result).isCancelled();
        assertThat(rolledBack)
                .succeedsWithin(TIMEOUT)
                .returns(CALL, ToolExecution::request)
                .returns("reserved", ToolExecution::result);
        assertThat(firstResponse).isNotDone();
        assertThat(modelCalls).containsExactly(firstCall);
    }

    private ToolLoopRequest buildFrameworkRequest(ToolLoopConfig config, AiServiceTool tool) {
        var invocation = InvocationContext.builder()
                .chatMemoryId("conversation")
                .userMessage(USER)
                .build();
        var firstRequest = ChatRequest.builder().messages(USER).build();
        return ToolLoopRequest.builder(config)
                .invocationContext(invocation)
                .executionProfile(ToolLoopExecutionProfile.asyncDecisionsOnly())
                .firstRequest(firstRequest)
                .staticToolResolver(() -> {
                    resolverThreads.add(Thread.currentThread());
                    return List.of(tool);
                })
                .modelInvoker(this::invokeFrameworkModel)
                .build();
    }

    private CompletableFuture<ChatResponse> invokeFrameworkModel(ToolLoopModelRequest request) {
        modelCalls.add(new ModelCall(Thread.currentThread(), request));
        if (modelCalls.size() == 1) {
            return firstResponse;
        } else {
            return CompletableFuture.supplyAsync(() -> ANSWER, frameworkExecutor);
        }
    }

    private record ModelCall(Thread caller, ToolLoopModelRequest request) {}

    private record ToolStart(ToolExecutionRequest call, Thread thread) {}
}
