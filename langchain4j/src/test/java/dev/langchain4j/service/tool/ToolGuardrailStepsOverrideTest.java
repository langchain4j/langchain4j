package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.guardrail.GuardedToolExecution;
import dev.langchain4j.service.guardrail.GuardedToolInput;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * A tool guardrail service can override the two steps of running a call through the tool guardrails: AI services
 * call them, with and without a tool call policy, blocking and not.
 */
class ToolGuardrailStepsOverrideTest {

    interface Assistant {}

    private static final InvocationContext INVOCATION = InvocationContext.builder().build();

    /**
     * Records the steps it runs, and runs them as the default service does.
     */
    private static final class StepRecordingService implements ToolGuardrailService {

        final List<String> steps = new CopyOnWriteArrayList<>();
        private final ToolGuardrailService delegate =
                ToolGuardrailService.builder(Assistant.class).build();

        @Override
        public GuardedToolInput guardInput(
                ToolKey key, ToolExecutionRequest request, GuardrailRequestParams requestParams) {
            steps.add("input");
            return ToolGuardrailService.super.guardInput(key, request, requestParams);
        }

        @Override
        public CompletableFuture<GuardedToolInput> guardInputAsync(
                ToolKey key, ToolExecutionRequest request, GuardrailRequestParams requestParams) {
            steps.add("input async");
            return ToolGuardrailService.super.guardInputAsync(key, request, requestParams);
        }

        @Override
        public GuardedToolExecution executeToolAndOutputGuardrails(
                ToolKey key,
                ToolExecutionRequest request,
                ToolExecutionRequest guardedRequest,
                GuardrailRequestParams requestParams,
                Function<ToolExecutionRequest, ToolExecutionResult> tool) {
            steps.add("tool and output");
            return ToolGuardrailService.super.executeToolAndOutputGuardrails(
                    key, request, guardedRequest, requestParams, tool);
        }

        @Override
        public CompletableFuture<GuardedToolExecution> executeToolAndOutputGuardrailsAsync(
                ToolKey key,
                ToolExecutionRequest request,
                ToolExecutionRequest guardedRequest,
                GuardrailRequestParams requestParams,
                Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool) {
            steps.add("tool and output async");
            return ToolGuardrailService.super.executeToolAndOutputGuardrailsAsync(
                    key, request, guardedRequest, requestParams, tool);
        }

        @Override
        public ToolKey bind(AiServiceTool tool) {
            return delegate.bind(tool);
        }

        @Override
        public ToolInputGuardrailsConfig toolInputGuardrailsConfig() {
            return delegate.toolInputGuardrailsConfig();
        }

        @Override
        public ToolInputGuardrailResult executeInputGuardrails(ToolKey key, ToolInputGuardrailRequest request) {
            return delegate.executeInputGuardrails(key, request);
        }

        @Override
        public CompletableFuture<ToolInputGuardrailResult> executeInputGuardrailsAsync(
                ToolKey key, ToolInputGuardrailRequest request) {
            return delegate.executeInputGuardrailsAsync(key, request);
        }

        @Override
        public ToolOutputGuardrailResult executeOutputGuardrails(ToolKey key, ToolOutputGuardrailRequest request) {
            return delegate.executeOutputGuardrails(key, request);
        }

        @Override
        public CompletableFuture<ToolOutputGuardrailResult> executeOutputGuardrailsAsync(
                ToolKey key, ToolOutputGuardrailRequest request) {
            return delegate.executeOutputGuardrailsAsync(key, request);
        }

        @Override
        public boolean hasInputGuardrails(ToolKey key) {
            return delegate.hasInputGuardrails(key);
        }

        @Override
        public boolean hasOutputGuardrails(ToolKey key) {
            return delegate.hasOutputGuardrails(key);
        }
    }

    private static ToolExecutor lookup() {
        return new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                return "found";
            }

            @Override
            public CompletableFuture<ToolExecutionResult> executeAsync(
                    ToolExecutionRequest request, InvocationContext context) {
                return CompletableFuture.completedFuture(
                        ToolExecutionResult.builder().resultText("found").build());
            }
        };
    }

    private static final ToolExecutionRequest CALL = ToolExecutionRequest.builder()
            .id("1")
            .name("lookup")
            .arguments("{}")
            .build();

    private final StepRecordingService service = new StepRecordingService();

    private ToolServiceContext context() {
        ToolSpecification lookup = ToolSpecification.builder().name("lookup").build();
        ToolExecutor executor = lookup();
        return ToolServiceContext.builder()
                .methodKey("Assistant#chat")
                .effectiveTools(List.of(lookup))
                .toolExecutors(Map.of("lookup", executor))
                .tools(Map.of(
                        "lookup",
                        AiServiceTool.builder()
                                .toolSpecification(lookup)
                                .toolExecutor(executor)
                                .build()))
                .toolGuardrailService(service)
                .build();
    }

    @Test
    void without_a_policy_the_steps_run() {
        ToolExecutionRound round = new ToolService().startRound(context(), INVOCATION, null);

        GuardedToolExecution execution = round.executeTool(0, CALL, null, null);

        assertThat(execution.result().resultText()).isEqualTo("found");
        assertThat(service.steps).containsExactly("input", "tool and output");
    }

    @Test
    void without_a_policy_the_asynchronous_steps_run() {
        ToolExecutionRound round = new ToolService().startRound(context(), INVOCATION, null);

        assertThat(round.startTool(0, CALL, null, null, Runnable::run))
                .succeedsWithin(Duration.ofSeconds(5))
                .satisfies(result -> assertThat(result.resultText()).isEqualTo("found"));
        assertThat(service.steps).containsExactly("input async", "tool and output async");
    }

    @Test
    void with_a_policy_the_steps_run_apart() {
        ToolService toolService = new ToolService();
        toolService.toolCallPolicy(ToolCallPolicy.forEachToolCall((call, request) -> ToolCallPolicyDecision.allow()));
        ToolServiceContext context = context();
        ToolExecutionRound round = toolService.startRound(context, INVOCATION, null);

        toolService.decideRound(
                round,
                toolService.toolCallPolicy(context).orElseThrow(),
                AiMessage.from(CALL),
                List.of(UserMessage.from("Look it up")),
                context,
                INVOCATION,
                null);
        GuardedToolExecution execution = round.executeTool(0, CALL, null, null);

        assertThat(execution.result().resultText()).isEqualTo("found");
        assertThat(service.steps).containsExactly("input", "tool and output");
    }
}
