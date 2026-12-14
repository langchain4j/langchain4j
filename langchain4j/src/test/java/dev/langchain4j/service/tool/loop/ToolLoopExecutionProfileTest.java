package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.service.tool.loop.ScriptedModel.ANSWER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.USER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.call;
import static dev.langchain4j.service.tool.loop.ScriptedModel.calls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.tool;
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
import dev.langchain4j.service.guardrail.ToolGuardrailService;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

@Isolated
class ToolLoopExecutionProfileTest {

    @Test
    void sync_uses_only_synchronous_memory_and_tools_on_the_calling_thread() {
        var caller = Thread.currentThread();
        var memory = new SyncMemory();
        memory.add(USER);
        var response = calls(call("1", "weather"));
        var model = new ScriptedModel(response, ANSWER);
        var config = ToolLoopConfig.builder()
                .toolExecutor(task -> {
                    throw new AssertionError("A single complete call runs inline");
                })
                .build();
        var executor = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                assertThat(Thread.currentThread()).isSameAs(caller);
                assertThat(CurrentInvocation.invocationId()).isEqualTo(model.invocation.invocationId());
                assertThat(memoryId).isEqualTo(memory.id());
                return "rain";
            }

            @Override
            public CompletableFuture<ToolExecutionResult> executeAsync(
                    ToolExecutionRequest request, InvocationContext context) {
                throw new AssertionError("Unexpected executeAsync");
            }
        };
        var request = model.request(config)
                .chatMemory(memory)
                .staticToolResolver(() -> List.of(tool("weather", executor)))
                .build();

        var future = ToolLoopRunner.instance().run(request);

        assertThat(future).isCompletedWithValueMatching(ToolLoopResult.Completed.class::isInstance);
        assertThat(model.threads).containsExactly(caller, caller);
        assertThat(memory.messages())
                .hasSize(4)
                .startsWith(USER, response.aiMessage())
                .endsWith(ANSWER.aiMessage());
        assertThat(memory.messages().get(2))
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        result -> assertThat(result)
                                .returns("rain", ToolExecutionResultMessage::text)
                                .returns("1", ToolExecutionResultMessage::id));
    }

    @Test
    void sync_uses_only_decide_for_the_policy_and_approver_on_the_calling_thread() {
        var caller = Thread.currentThread();
        var model = new ScriptedModel(calls(call("1", "weather")), ANSWER);
        var decisions = new ArrayList<String>();
        var policy = new ToolCallPolicy() {
            @Override
            public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                assertThat(Thread.currentThread()).isSameAs(caller);
                assertThat(CurrentInvocation.invocationId()).isEqualTo(model.invocation.invocationId());
                decisions.add("policy");
                return ToolCallPolicyResult.from(ToolCallPolicyDecision.requireApproval());
            }

            @Override
            public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
                throw new AssertionError("Unexpected policy decideAsync");
            }
        };
        var approver = new ToolCallApprover() {
            @Override
            public ToolCallApproverResult decide(ToolCallApproverRequest request) {
                assertThat(Thread.currentThread()).isSameAs(caller);
                assertThat(CurrentInvocation.invocationId()).isEqualTo(model.invocation.invocationId());
                decisions.add("approver");
                return ToolCallApproverResult.from(ToolCallApproverDecision.approve());
            }

            @Override
            public CompletableFuture<ToolCallApproverResult> decideAsync(ToolCallApproverRequest request) {
                throw new AssertionError("Unexpected approver decideAsync");
            }
        };
        var config = ToolLoopConfig.builder()
                .toolCallPolicy(policy)
                .toolCallApprover(approver)
                .build();
        var request = model.request(config).methodKey("forecast").build();

        var result = ToolLoopRunner.instance().run(request).join();

        assertThat(result.toolExecutions()).singleElement().returns("rain", ToolExecution::result);
        assertThat(decisions).containsExactly("policy", "approver");
    }

    @Test
    void sync_uses_only_validate_for_input_and_output_guardrails() {
        var validations = new ArrayList<String>();
        var input = new ToolInputGuardrail() {
            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                validations.add("input");
                return successWith("{\"city\":\"Boston\"}");
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                throw new AssertionError("Unexpected input validateAsync");
            }
        };
        var output = new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                validations.add("output");
                return successWith("sanitized");
            }

            @Override
            public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
                throw new AssertionError("Unexpected output validateAsync");
            }
        };
        var weather = tool("weather", (call, id) -> {
                    validations.add(call.arguments());
                    return "rain";
                })
                .toBuilder()
                .toolInputGuardrails(input)
                .toolOutputGuardrails(output)
                .build();
        var config = ToolLoopConfig.builder()
                .toolGuardrailService(ToolGuardrailService.builder(ToolLoopExecutionProfileTest.class)
                        .build())
                .build();
        var model = new ScriptedModel(calls(call("1", "weather")), ANSWER);
        var request =
                model.request(config).staticToolResolver(() -> List.of(weather)).build();

        var result = ToolLoopRunner.instance().run(request);

        assertThat(result).isCompletedWithValueMatching(ToolLoopResult.Completed.class::isInstance);
        assertThat(validations).containsExactly("input", "{\"city\":\"Boston\"}", "output");
        assertThat(model.requests.get(1).messages())
                .last()
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        message -> assertThat(message.text()).isEqualTo("sanitized"));
    }

    @Test
    void sync_restores_the_captured_context_on_executor_threads_and_preserves_call_order() {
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
            var model = new ScriptedModel(calls(call("1", "weather"), call("2", "weather")), ANSWER);
            var weather = tool("weather", (call, id) -> {
                assertThat(Thread.currentThread()).isNotSameAs(caller);
                assertThat(CurrentInvocation.invocationId()).isEqualTo(invocation.invocationId());
                return "%s-%s".formatted(local.get(), call.id());
            });
            var request = model.request(config)
                    .invocationContext(invocation)
                    .staticToolResolver(() -> List.of(weather))
                    .build();

            var result = ToolLoopRunner.instance().run(request).join();

            assertThat(result.toolExecutions())
                    .extracting(ToolExecution::result)
                    .containsExactly("captured-1", "captured-2");
            assertThat(model.threads).containsExactly(caller, caller);
        } finally {
            local.remove();
            ExecutorProvider.set(previous);
        }
    }

    private static final class SyncMemory implements ChatMemory {
        private final List<ChatMessage> history = new ArrayList<>();

        @Override
        public Object id() {
            return "conversation";
        }

        @Override
        public void add(ChatMessage message) {
            history.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
            return List.copyOf(history);
        }

        @Override
        public void clear() {
            history.clear();
        }

        @Override
        public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
            throw new AssertionError("Unexpected addAsync");
        }

        @Override
        public CompletableFuture<List<ChatMessage>> messagesAsync() {
            throw new AssertionError("Unexpected messagesAsync");
        }
    }
}
