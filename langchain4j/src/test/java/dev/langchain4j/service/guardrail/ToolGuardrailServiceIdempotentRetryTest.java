package dev.langchain4j.service.guardrail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailException;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.guardrail.config.ToolOutputGuardrailsConfig;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutionResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * An idempotent tool whose result a non-fatal tool output guardrail rejects runs again, up to
 * {@link ToolOutputGuardrailsConfig#maxAttempts()} times.
 */
class ToolGuardrailServiceIdempotentRetryTest {

    interface Assistant {}

    private static final ToolSpecification SEARCH =
            ToolSpecification.builder().name("search").build();
    private static final Set<ToolHint> IDEMPOTENT = Set.of(ToolHint.IDEMPOTENT);
    private static final Set<ToolHint> NOT_IDEMPOTENT = Set.of(ToolHint.NON_DESTRUCTIVE, ToolHint.CLOSED_WORLD);
    private static final ToolExecutionRequest CALL = ToolExecutionRequest.builder()
            .id("call-1")
            .name("search")
            .arguments("{}")
            .build();
    private static final GuardrailRequestParams PARAMS = GuardrailRequestParams.builder()
            .userMessageTemplate("t")
            .variables(Map.of())
            .invocationContext(InvocationContext.builder().build())
            .build();

    /** Gives a lambda the result factories of {@link ToolOutputGuardrail}, which are default methods. */
    private static final ToolOutputGuardrail OUTPUT = request -> null;

    /** A tool that returns "result-1", "result-2", ... and records the requests it ran with. */
    private static final class CountingTool implements Function<ToolExecutionRequest, ToolExecutionResult> {

        final List<ToolExecutionRequest> requests = new ArrayList<>();

        @Override
        public ToolExecutionResult apply(ToolExecutionRequest request) {
            requests.add(request);
            return ToolExecutionResult.builder()
                    .resultText("result-" + requests.size())
                    .build();
        }
    }

    /** Rejects every result except {@code accepted}. */
    private static ToolOutputGuardrail acceptOnly(String accepted) {
        return new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                return text(request).equals(accepted) ? success() : failure("rejected " + text(request));
            }

            @Override
            public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
                return CompletableFuture.completedFuture(validate(request));
            }
        };
    }

    private static String text(ToolOutputGuardrailRequest request) {
        return request.text();
    }

    private static ToolGuardrailService service(int maxAttempts) {
        return ToolGuardrailService.builder(Assistant.class)
                .outputGuardrailsConfig(ToolOutputGuardrailsConfig.builder()
                        .maxAttempts(maxAttempts)
                        .build())
                .build();
    }

    private static ToolGuardrailService.ToolKey bind(
            ToolGuardrailService service,
            Set<ToolHint> hints,
            List<ToolInputGuardrail> inputs,
            List<ToolOutputGuardrail> outputs) {
        return service.bind(AiServiceTool.builder()
                .toolSpecification(SEARCH)
                .hints(hints)
                .toolSource(ToolSource.programmatic())
                .toolExecutor((request, memoryId) -> "unused")
                .toolInputGuardrails(inputs)
                .toolOutputGuardrails(outputs)
                .build());
    }

    private static GuardedToolExecution execute(
            int maxAttempts, Set<ToolHint> hints, ToolOutputGuardrail output, CountingTool tool) {
        var service = service(maxAttempts);
        var key = bind(service, hints, List.of(), List.of(output));
        return service.executeGuardrails(key, CALL, PARAMS, tool);
    }

    @Test
    void idempotent_tool_runs_again_until_the_output_guardrails_accept_its_result() {
        var tool = new CountingTool();

        var execution = execute(3, IDEMPOTENT, acceptOnly("result-2"), tool);

        assertThat(tool.requests).hasSize(2);
        assertThat(execution.result().resultText()).isEqualTo("result-2");
        assertThat(execution.result().isError()).isFalse();
        assertThat(execution.failedStage()).isEmpty();
        assertThat(execution.isResultReplaced()).isFalse();
    }

    @Test
    void every_run_gets_the_same_call() {
        var tool = new CountingTool();

        execute(3, IDEMPOTENT, acceptOnly("result-3"), tool);

        assertThat(tool.requests).hasSize(3).containsOnly(CALL);
    }

    @Test
    void after_the_last_attempt_the_failure_message_goes_to_the_llm() {
        var tool = new CountingTool();

        var execution = execute(3, IDEMPOTENT, acceptOnly("never"), tool);

        assertThat(tool.requests).hasSize(3);
        assertThat(execution.result().isError()).isTrue();
        assertThat(execution.result().resultText()).isEqualTo("rejected result-3");
        assertThat(execution.failedStage()).contains(ToolGuardrailStage.OUTPUT);
    }

    @Test
    void a_tool_that_is_not_idempotent_runs_once() {
        var tool = new CountingTool();

        var execution = execute(3, NOT_IDEMPOTENT, acceptOnly("result-2"), tool);

        assertThat(tool.requests).hasSize(1);
        assertThat(execution.result().resultText()).isEqualTo("rejected result-1");
    }

    @Test
    void a_read_only_tool_is_idempotent_and_runs_again() {
        var tool = new CountingTool();

        var execution = execute(3, Set.of(ToolHint.READ_ONLY), acceptOnly("result-2"), tool);

        assertThat(tool.requests).hasSize(2);
        assertThat(execution.result().resultText()).isEqualTo("result-2");
    }

    @Test
    void the_key_carries_the_hints_of_the_tool() {
        var service = service(3);

        assertThat(bind(service, IDEMPOTENT, List.of(), List.of()).toolHints()).containsExactly(ToolHint.IDEMPOTENT);
        assertThat(bind(service, Set.of(), List.of(), List.of()).toolHints()).isEmpty();
    }

    @Test
    void a_key_written_before_tool_hints_existed_has_no_hints() {
        ToolGuardrailService.ToolKey key = new ToolGuardrailService.ToolKey() {
            @Override
            public ToolSpecification toolSpecification() {
                return SEARCH;
            }

            @Override
            public ToolSource toolSource() {
                return ToolSource.programmatic();
            }
        };

        assertThat(key.toolHints()).isEmpty();
    }

    @Test
    void the_default_configuration_does_not_retry() {
        var service = ToolGuardrailService.builder(Assistant.class).build();
        var key = bind(service, IDEMPOTENT, List.of(), List.of(acceptOnly("result-2")));
        var tool = new CountingTool();

        var execution = service.executeGuardrails(key, CALL, PARAMS, tool);

        assertThat(service.toolOutputGuardrailsConfig().maxAttempts())
                .isEqualTo(ToolOutputGuardrailsConfig.MAX_ATTEMPTS_DEFAULT);
        assertThat(tool.requests).hasSize(1);
        assertThat(execution.result().resultText()).isEqualTo("rejected result-1");
    }

    @Test
    void max_attempts_below_one_runs_the_tool_once() {
        var tool = new CountingTool();

        execute(0, IDEMPOTENT, acceptOnly("result-2"), tool);

        assertThat(tool.requests).hasSize(1);
    }

    @Test
    void a_fatal_failure_is_not_retried() {
        var tool = new CountingTool();
        ToolOutputGuardrail fatal = request -> OUTPUT.fatal("stop");

        assertThatThrownBy(() -> execute(3, IDEMPOTENT, fatal, tool)).isInstanceOf(ToolOutputGuardrailException.class);
        assertThat(tool.requests).hasSize(1);
    }

    @Test
    void a_rewrite_is_not_retried() {
        var tool = new CountingTool();
        ToolOutputGuardrail rewrite = request -> OUTPUT.successWith("rewritten");

        var execution = execute(3, IDEMPOTENT, rewrite, tool);

        assertThat(tool.requests).hasSize(1);
        assertThat(execution.result().resultText()).isEqualTo("rewritten");
    }

    @Test
    void an_input_guardrail_failure_does_not_run_the_tool() {
        var service = service(3);
        ToolInputGuardrail reject = new ToolInputGuardrail() {
            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                return failure("no");
            }
        };
        var key = bind(service, IDEMPOTENT, List.of(reject), List.of(acceptOnly("result-2")));
        var tool = new CountingTool();

        var execution = service.executeGuardrails(key, CALL, PARAMS, tool);

        assertThat(tool.requests).isEmpty();
        assertThat(execution.failedStage()).contains(ToolGuardrailStage.INPUT);
    }

    @Test
    void idempotent_tool_runs_again_asynchronously() throws Exception {
        var service = service(3);
        var key = bind(service, IDEMPOTENT, List.of(), List.of(acceptOnly("result-2")));
        var tool = new CountingTool();

        var execution = service.executeGuardrailsAsync(
                        key, CALL, PARAMS, request -> CompletableFuture.completedFuture(tool.apply(request)))
                .get();

        assertThat(tool.requests).hasSize(2).containsOnly(CALL);
        assertThat(execution.result().resultText()).isEqualTo("result-2");
        assertThat(execution.failedStage()).isEmpty();
    }

    @Test
    void asynchronous_retries_stop_after_max_attempts() throws Exception {
        var service = service(2);
        var key = bind(service, IDEMPOTENT, List.of(), List.of(acceptOnly("never")));
        var tool = new CountingTool();

        var execution = service.executeGuardrailsAsync(
                        key, CALL, PARAMS, request -> CompletableFuture.completedFuture(tool.apply(request)))
                .get();

        assertThat(tool.requests).hasSize(2);
        assertThat(execution.result().resultText()).isEqualTo("rejected result-2");
        assertThat(execution.failedStage()).contains(ToolGuardrailStage.OUTPUT);
    }
}
