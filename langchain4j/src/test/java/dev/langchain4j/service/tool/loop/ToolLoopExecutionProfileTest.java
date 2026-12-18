package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.service.tool.loop.ScriptedModel.ANSWER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.USER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.responseWithToolCalls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.scriptedTool;
import static dev.langchain4j.service.tool.loop.ScriptedModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.invocation.CapturedContextSupport;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.policy.ToolCallApprover;
import dev.langchain4j.service.tool.policy.ToolCallApproverDecision;
import dev.langchain4j.service.tool.policy.ToolCallApproverRequest;
import dev.langchain4j.service.tool.policy.ToolCallApproverResult;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import dev.langchain4j.spi.CapturedContext;
import dev.langchain4j.spi.ExecutorProvider;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Isolated
@ParameterizedClass
@MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#executionProfiles")
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolLoopExecutionProfileTest {

    @Parameter
    ToolLoopExecutionProfile profile;

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void memory_and_tools_follow_the_profile_and_synchronous_calls_stay_on_the_caller() {
        var caller = Thread.currentThread();
        var usesAsyncTools = profile == ToolLoopExecutionProfile.async();
        var memory = new ProfileMemory(usesAsyncTools);
        var toolResult = new CompletableFuture<ToolExecutionResult>().orTimeout(5, TimeUnit.SECONDS);
        var started = new CompletableFuture<Thread>();
        var response = responseWithToolCalls(toolCall("1", "weather"));
        var model = new ScriptedModel(response, ANSWER);
        var config = ToolLoopConfig.builder();
        if (!usesAsyncTools) {
            config.toolExecutor(task -> {
                throw new AssertionError("A single synchronous call runs inline");
            });
        }
        var executor = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                assertThat(usesAsyncTools).as("Unexpected execute").isFalse();
                assertThat(Thread.currentThread()).isSameAs(caller);
                assertThat(CurrentInvocation.invocationId()).isEqualTo(model.invocation.invocationId());
                assertThat(memoryId).isEqualTo(memory.id());
                return "rain";
            }

            @Override
            public CompletableFuture<ToolExecutionResult> executeAsync(
                    ToolExecutionRequest request, InvocationContext context) {
                assertThat(usesAsyncTools).as("Unexpected executeAsync").isTrue();
                assertThat(context).isSameAs(model.invocation);
                assertThat(CurrentInvocation.invocationId()).isEqualTo(model.invocation.invocationId());
                started.complete(Thread.currentThread());
                return toolResult;
            }
        };
        var request = model.requestBuilder(config.build(), profile)
                .chatMemory(memory)
                .staticToolResolver(() -> List.of(
                        ScriptedModel.WEATHER.toBuilder().toolExecutor(executor).build()))
                .build();

        var future = ToolLoopRunner.instance().run(request);

        if (usesAsyncTools) {
            assertThat(future).isNotDone();
            assertThat(started).isNotDone();
            memory.allowWrites.complete(null);
            assertThat(started).succeedsWithin(TIMEOUT).isNotSameAs(caller);
            assertThat(future).isNotDone();
            assertThat(model.requests).hasSize(1);
            toolResult.complete(ToolExecutionResult.builder().resultText("rain").build());
        } else {
            assertThat(future).isDone();
            assertThat(model.threads).containsExactly(caller, caller);
        }
        assertThat(future).succeedsWithin(TIMEOUT).isInstanceOf(ToolLoopResult.Completed.class);
        assertThat(memory.history)
                .hasSize(4)
                .startsWith(USER, response.aiMessage())
                .endsWith(ANSWER.aiMessage());
        assertThat(memory.history.get(2))
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        result -> assertThat(result)
                                .returns("rain", ToolExecutionResultMessage::text)
                                .returns("1", ToolExecutionResultMessage::id));
    }

    @Test
    void a_canceled_suspension_write_error_fails_the_future_instead_of_throwing() {
        var error = new StackOverflowError("Cannot read chat memory");
        var memory = new ChatMemory() {
            @Override
            public Object id() {
                return "conversation";
            }

            @Override
            public List<ChatMessage> messages() {
                throw error;
            }

            @Override
            public CompletableFuture<List<ChatMessage>> messagesAsync() {
                throw error;
            }

            @Override
            public void add(ChatMessage message) {
                throw new AssertionError("Unexpected add");
            }

            @Override
            public void clear() {
                throw new AssertionError("Unexpected clear");
            }
        };
        var response = responseWithToolCalls(toolCall("1", "weather"));

        var write = ToolLoopOperations.from(profile).storeMissingSuspensionResults(memory, response.aiMessage());

        assertThat(write).failsWithin(TIMEOUT).withThrowableThat().havingCause().isSameAs(error);
    }

    @Test
    void policy_and_approver_use_only_the_selected_decision_contract() {
        var usesSyncDecisions = profile == ToolLoopExecutionProfile.sync();
        var policyResult = new CompletableFuture<ToolCallPolicyResult>().orTimeout(5, TimeUnit.SECONDS);
        var approval = new CompletableFuture<ToolCallApproverResult>().orTimeout(5, TimeUnit.SECONDS);
        var caller = Thread.currentThread();
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "weather")), ANSWER);
        var decisions = new ArrayList<String>();
        var policy = new ToolCallPolicy() {
            @Override
            public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                assertThat(usesSyncDecisions).as("Unexpected policy decide").isTrue();
                assertThat(Thread.currentThread()).isSameAs(caller);
                assertThat(CurrentInvocation.invocationId()).isEqualTo(model.invocation.invocationId());
                decisions.add("policy");
                return ToolCallPolicyResult.from(ToolCallPolicyDecision.requireApproval());
            }

            @Override
            public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
                assertThat(usesSyncDecisions)
                        .as("Unexpected policy decideAsync")
                        .isFalse();
                assertThat(CurrentInvocation.invocationId()).isEqualTo(model.invocation.invocationId());
                decisions.add("policy");
                return policyResult;
            }
        };
        var approver = new ToolCallApprover() {
            @Override
            public ToolCallApproverResult decide(ToolCallApproverRequest request) {
                assertThat(usesSyncDecisions).as("Unexpected approver decide").isTrue();
                assertThat(Thread.currentThread()).isSameAs(caller);
                assertThat(CurrentInvocation.invocationId()).isEqualTo(model.invocation.invocationId());
                decisions.add("approver");
                return ToolCallApproverResult.from(ToolCallApproverDecision.approve());
            }

            @Override
            public CompletableFuture<ToolCallApproverResult> decideAsync(ToolCallApproverRequest request) {
                assertThat(usesSyncDecisions)
                        .as("Unexpected approver decideAsync")
                        .isFalse();
                assertThat(CurrentInvocation.invocationId()).isEqualTo(model.invocation.invocationId());
                decisions.add("approver");
                return approval;
            }
        };
        var config = ToolLoopConfig.builder()
                .toolCallPolicy(policy)
                .toolCallApprover(approver)
                .build();
        var request =
                model.requestBuilder(config, profile).methodKey("forecast").build();

        var future = ToolLoopRunner.instance().run(request);

        if (usesSyncDecisions) {
            assertThat(future).isDone();
        } else {
            assertThat(future).isNotDone();
            assertThat(decisions).containsExactly("policy");
            policyResult.complete(ToolCallPolicyResult.from(ToolCallPolicyDecision.requireApproval()));
            assertThat(future).isNotDone();
            assertThat(decisions).containsExactly("policy", "approver");
            approval.complete(ToolCallApproverResult.from(ToolCallApproverDecision.approve()));
        }
        var result = future.join();
        assertThat(result.toolExecutions()).singleElement().returns("rain", ToolExecution::result);
        assertThat(decisions).containsExactly("policy", "approver");
    }

    /** Validates a tool input in the way that the profile is expected to ask for, and records that it did. */
    private static final class RecordingInputGuardrail implements ToolInputGuardrail {
        private final List<String> validations;
        private final boolean expectsAsync;
        private final CompletableFuture<Thread> started;
        private final CompletableFuture<ToolInputGuardrailResult> result;

        private RecordingInputGuardrail(
                List<String> validations,
                boolean expectsAsync,
                CompletableFuture<Thread> started,
                CompletableFuture<ToolInputGuardrailResult> result) {
            this.validations = validations;
            this.expectsAsync = expectsAsync;
            this.started = started;
            this.result = result;
        }

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            assertThat(expectsAsync).as("Unexpected input validate").isFalse();
            validations.add("input");
            return successWith("{\"city\":\"Boston\"}");
        }

        @Override
        public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
            assertThat(expectsAsync).as("Unexpected input validateAsync").isTrue();
            validations.add("input");
            started.complete(Thread.currentThread());
            return result;
        }
    }

    /** Validates a tool output in the way that the profile is expected to ask for, and records that it did. */
    private static final class RecordingOutputGuardrail implements ToolOutputGuardrail {
        private final List<String> validations;
        private final boolean expectsAsync;
        private final CompletableFuture<Thread> started;
        private final CompletableFuture<ToolOutputGuardrailResult> result;

        private RecordingOutputGuardrail(
                List<String> validations,
                boolean expectsAsync,
                CompletableFuture<Thread> started,
                CompletableFuture<ToolOutputGuardrailResult> result) {
            this.validations = validations;
            this.expectsAsync = expectsAsync;
            this.started = started;
            this.result = result;
        }

        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            assertThat(expectsAsync).as("Unexpected output validate").isFalse();
            validations.add("output");
            return successWith("sanitized");
        }

        @Override
        public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
            assertThat(expectsAsync).as("Unexpected output validateAsync").isTrue();
            validations.add("output");
            started.complete(Thread.currentThread());
            return result;
        }
    }

    @ParameterizedTest
    @EnumSource
    void input_guardrails_follow_decisions_when_present_and_output_guardrails_follow_tools(Decision decision) {
        var usesAsyncOutput = profile == ToolLoopExecutionProfile.async();
        var usesAsyncInput = usesAsyncOutput
                || ((profile == ToolLoopExecutionProfile.asyncDecisionsOnly()) && (decision != Decision.NONE));
        var inputResult = new CompletableFuture<ToolInputGuardrailResult>().orTimeout(5, TimeUnit.SECONDS);
        var outputResult = new CompletableFuture<ToolOutputGuardrailResult>().orTimeout(5, TimeUnit.SECONDS);
        var inputStarted = new CompletableFuture<Thread>();
        var outputStarted = new CompletableFuture<Thread>();
        var validations = new ArrayList<String>();
        var input = new RecordingInputGuardrail(validations, usesAsyncInput, inputStarted, inputResult);
        var output = new RecordingOutputGuardrail(validations, usesAsyncOutput, outputStarted, outputResult);
        var weather = scriptedTool("weather", (call, id) -> {
                    validations.add(call.arguments());
                    return "rain";
                })
                .toBuilder()
                .requiresApproval(decision == Decision.REQUIRED_APPROVAL)
                .toolInputGuardrails(input)
                .toolOutputGuardrails(output)
                .build();
        var config = ToolLoopConfig.builder()
                .toolCallPolicy((decision == Decision.POLICY) ? ToolCallPolicy.requireApprovalForAll() : null)
                .toolCallApprover(
                        ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.approve()))
                .toolGuardrailService(ToolGuardrailService.builder(ToolLoopExecutionProfileTest.class)
                        .build())
                .build();
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "weather")), ANSWER);
        var request = model.requestBuilder(config, profile)
                .methodKey("forecast")
                .staticToolResolver(() -> List.of(weather))
                .build();

        var result = ToolLoopRunner.instance().run(request);

        if (usesAsyncInput) {
            assertThat(inputStarted).succeedsWithin(TIMEOUT);
            assertThat(result).isNotDone();
            assertThat(validations).containsExactly("input");
            completeOnAnotherThread(inputResult, input.successWith("{\"city\":\"Boston\"}"), inputStarted.join());
        }
        if (usesAsyncOutput) {
            assertThat(outputStarted).succeedsWithin(TIMEOUT);
            assertThat(result).isNotDone();
            assertThat(model.requests).hasSize(1);
            completeOnAnotherThread(outputResult, output.successWith("sanitized"), outputStarted.join());
        }
        assertThat(result).succeedsWithin(TIMEOUT).isInstanceOf(ToolLoopResult.Completed.class);
        assertThat(validations).containsExactly("input", "{\"city\":\"Boston\"}", "output");
        assertThat(model.requests.get(1).messages())
                .last()
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        message -> assertThat(message.text()).isEqualTo("sanitized"));
    }

    private static <T> void completeOnAnotherThread(CompletableFuture<T> future, T value, Thread startedOn) {
        var completion = CompletableFuture.runAsync(
                () -> {
                    assertThat(Thread.currentThread()).isNotSameAs(startedOn);
                    future.complete(value);
                },
                task -> new Thread(task).start());
        assertThat(completion).succeedsWithin(TIMEOUT);
    }

    @Test
    void restores_the_captured_context_on_executor_threads_and_preserves_call_order() {
        var caller = Thread.currentThread();
        var local = new ThreadLocal<String>();
        var previous = ExecutorProvider.get();
        ExecutorProvider.set(new ExecutorProvider() {
            @Override
            public Executor executor() {
                return Runnable::run;
            }

            @Override
            public CapturedContext captureContext() {
                var captured = local.get();
                return task -> () -> {
                    local.set(captured);
                    try {
                        task.run();
                    } finally {
                        local.remove();
                    }
                };
            }
        });
        try {
            local.set("captured");
            var invocation = CapturedContextSupport.captureInto(InvocationContext.builder())
                    .invocationId(UUID.randomUUID())
                    .build();
            local.remove();
            var config = ToolLoopConfig.builder()
                    .toolExecutor(task -> new Thread(task).start())
                    .build();
            var model = new ScriptedModel(
                    responseWithToolCalls(toolCall("1", "weather"), toolCall("2", "weather")), ANSWER);
            var weather = scriptedTool("weather", (call, id) -> {
                assertThat(Thread.currentThread()).isNotSameAs(caller);
                assertThat(CurrentInvocation.invocationId()).isEqualTo(invocation.invocationId());
                return "%s-%s".formatted(local.get(), call.id());
            });
            var request = model.requestBuilder(config, profile)
                    .invocationContext(invocation)
                    .staticToolResolver(() -> List.of(weather))
                    .build();

            var result = ToolLoopRunner.instance().run(request).join();

            assertThat(result.toolExecutions())
                    .extracting(ToolExecution::result)
                    .containsExactly("captured-1", "captured-2");
            if (profile != ToolLoopExecutionProfile.async()) {
                assertThat(model.threads).containsExactly(caller, caller);
            }
        } finally {
            local.remove();
            ExecutorProvider.set(previous);
        }
    }

    @Test
    void cancellation_restores_the_captured_context_on_the_configured_tool_executor() {
        var caller = Thread.currentThread();
        var context = new ThreadLocal<String>();
        var previous = ExecutorProvider.get();
        ExecutorProvider.set(new ExecutorProvider() {
            @Override
            public Executor executor() {
                throw new AssertionError("Expected the configured tool executor");
            }

            @Override
            public CapturedContext captureContext() {
                var captured = context.get();
                return action -> () -> {
                    context.set(captured);
                    try {
                        action.run();
                    } finally {
                        context.remove();
                    }
                };
            }
        });
        try {
            context.set("captured");
            var invocation = CapturedContextSupport.captureInto(InvocationContext.builder())
                    .invocationId(UUID.randomUUID())
                    .build();
            context.remove();
            var workers = new CopyOnWriteArrayList<Thread>();
            var config = ToolLoopConfig.builder()
                    .compensateOnToolErrors(true)
                    .toolExecutor(action -> {
                        var thread = new Thread(action);
                        workers.add(thread);
                        thread.start();
                    })
                    .build();
            var pending = new CompletableFuture<Void>();
            var rollbackThread = new CompletableFuture<Thread>();
            var rollbackContext = new CompletableFuture<String>();
            var credit = scriptedTool("credit", (call, id) -> "credited").toBuilder()
                    .compensatingAction(ToolCompensatingAction.from(execution -> {
                        rollbackContext.complete(context.get());
                        rollbackThread.complete(Thread.currentThread());
                    }))
                    .build();
            var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "credit")));
            var request = model.requestBuilder(config, profile)
                    .invocationContext(invocation)
                    .staticToolResolver(() -> List.of(credit))
                    .modelInvoker(input -> {
                        if (model.requests.isEmpty()) {
                            return model.invoke(input);
                        } else {
                            pending.complete(null);
                            return new CompletableFuture<ChatResponse>();
                        }
                    })
                    .build();

            var result = ToolLoopRunner.instance().run(request);
            assertThat(pending).succeedsWithin(TIMEOUT);
            request.cancellation().cancel(false);
            assertThat(result).isCancelled();
            assertThat(rollbackThread)
                    .succeedsWithin(TIMEOUT)
                    .isNotSameAs(caller)
                    .isIn(workers);
            assertThat(rollbackContext).isCompletedWithValue("captured");
        } finally {
            ExecutorProvider.set(previous);
        }
    }

    private static final class ProfileMemory implements ChatMemory {
        private final List<ChatMessage> history = new ArrayList<>(List.of(USER));
        private final CompletableFuture<Void> allowWrites =
                new CompletableFuture<Void>().orTimeout(5, TimeUnit.SECONDS);
        private final boolean usesAsyncTools;

        private ProfileMemory(boolean usesAsyncTools) {
            this.usesAsyncTools = usesAsyncTools;
        }

        @Override
        public Object id() {
            return "conversation";
        }

        @Override
        public void add(ChatMessage message) {
            assertThat(usesAsyncTools).as("Unexpected add").isFalse();
            history.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
            assertThat(usesAsyncTools).as("Unexpected messages").isFalse();
            return List.copyOf(history);
        }

        @Override
        public void clear() {
            history.clear();
        }

        @Override
        public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
            assertThat(usesAsyncTools).as("Unexpected addAsync").isTrue();
            return allowWrites.thenRun(() -> history.addAll(messages));
        }

        @Override
        public CompletableFuture<List<ChatMessage>> messagesAsync() {
            assertThat(usesAsyncTools).as("Unexpected messagesAsync").isTrue();
            return CompletableFuture.completedFuture(List.copyOf(history));
        }
    }

    private enum Decision {
        NONE,
        POLICY,
        REQUIRED_APPROVAL
    }
}
