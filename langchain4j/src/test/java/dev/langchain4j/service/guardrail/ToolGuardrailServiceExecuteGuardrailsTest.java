package dev.langchain4j.service.guardrail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailException;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailException;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutionResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The public contract of {@link ToolGuardrailService#executeGuardrails}: what a framework gets when it runs a tool call
 * through the tool guardrails, without knowing how they work.
 */
class ToolGuardrailServiceExecuteGuardrailsTest {

    interface Assistant {}

    private static final String ORIGINAL = "{\"q\":\"a\"}";
    private static final String REWRITTEN = "{\"q\":\"b\"}";
    private static final Object RAW = new Object();
    private static final ToolSpecification SPECIFICATION =
            ToolSpecification.builder().name("search").build();
    private static final ToolSource SOURCE = ToolSource.mcp("server");
    private static final ToolExecutionRequest CALL = ToolExecutionRequest.builder()
            .id("1")
            .name("search")
            .arguments(ORIGINAL)
            .build();
    private static final GuardrailRequestParams PARAMS = GuardrailRequestParams.builder()
            .userMessageTemplate("t")
            .variables(Map.of())
            .invocationContext(InvocationContext.builder().build())
            .build();

    /**
     * Gives a lambda the result factories of {@link ToolInputGuardrail}: they are default methods, which a lambda
     * cannot call.
     */
    private static final ToolInputGuardrail INPUT = request -> null;

    /**
     * Gives a lambda the result factories of {@link ToolOutputGuardrail}: they are default methods, which a lambda
     * cannot call.
     */
    private static final ToolOutputGuardrail OUTPUT = request -> null;
    private static final ToolInputGuardrail INPUT_PASS = request -> ToolInputGuardrailResult.success();
    private static final ToolInputGuardrail INPUT_PASS_ASYNC = new ToolInputGuardrail() {
        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return success();
        }

        @Override
        public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
            return CompletableFuture.completedFuture(success());
        }
    };

    /** A tool that records the requests it ran with. */
    private static final class Tool implements Function<ToolExecutionRequest, ToolExecutionResult> {

        final List<ToolExecutionRequest> requests = new ArrayList<>();
        private final ToolExecutionResult result;

        Tool(ToolExecutionResult result) {
            this.result = result;
        }

        @Override
        public ToolExecutionResult apply(ToolExecutionRequest request) {
            requests.add(request);
            return result;
        }
    }

    private static ToolExecutionResult toolResult(boolean isError) {
        return ToolExecutionResult.builder()
                .resultText("found")
                .isError(isError)
                .result(RAW)
                .attributes(Map.of("k", "v"))
                .build();
    }

    private static GuardedToolExecution execute(
            List<ToolInputGuardrail> inputs,
            List<ToolOutputGuardrail> outputs,
            Function<ToolExecutionRequest, ToolExecutionResult> tool) {
        var service = ToolGuardrailService.builder(Assistant.class).build();
        var key = service.bind(AiServiceTool.builder()
                        .toolSpecification(SPECIFICATION)
                        .toolSource(SOURCE)
                        .toolExecutor((request, memoryId) -> "unused")
                        .toolInputGuardrails(inputs)
                        .toolOutputGuardrails(outputs)
                        .build());
        return service.executeGuardrails(key, CALL, PARAMS, tool);
    }

    @Test
    void without_guardrails_the_tool_runs_with_the_call_and_its_result_is_returned_as_is() {
        var result = toolResult(false);
        var tool = new Tool(result);

        var execution = execute(List.of(), List.of(), tool);

        assertThat(tool.requests).containsExactly(CALL);
        assertThat(execution)
                .returns(CALL, GuardedToolExecution::toolExecutionRequest)
                .returns(result, GuardedToolExecution::result);
    }

    @Test
    void the_guardrail_requests_carry_the_specification_the_source_and_the_parameters() {
        var inputRequests = new ArrayList<ToolInputGuardrailRequest>();
        var outputRequests = new ArrayList<ToolOutputGuardrailRequest>();
        ToolInputGuardrail input = request -> {
            inputRequests.add(request);
            return ToolInputGuardrailResult.success();
        };
        ToolOutputGuardrail output = request -> {
            outputRequests.add(request);
            return ToolOutputGuardrailResult.success();
        };

        execute(List.of(input), List.of(output), new Tool(toolResult(false)));

        assertThat(inputRequests)
                .singleElement()
                .returns(CALL, ToolInputGuardrailRequest::toolExecutionRequest)
                .returns(SPECIFICATION, ToolInputGuardrailRequest::toolSpecification)
                .returns(SOURCE, ToolInputGuardrailRequest::toolSource)
                .returns(PARAMS, ToolInputGuardrailRequest::requestParams);
        assertThat(outputRequests)
                .singleElement()
                .returns(SPECIFICATION, ToolOutputGuardrailRequest::toolSpecification)
                .returns(SOURCE, ToolOutputGuardrailRequest::toolSource)
                .returns("found", ToolOutputGuardrailRequest::text)
                .returns(false, ToolOutputGuardrailRequest::isError);
    }

    @Test
    void an_input_rewrite_is_what_the_tool_and_the_output_guardrails_get_and_what_is_returned() {
        var seenByOutput = new ArrayList<String>();
        ToolInputGuardrail rewrite = request -> ToolInputGuardrailResult.successWith(REWRITTEN);
        ToolOutputGuardrail output = request -> {
            seenByOutput.add(request.toolArguments());
            return ToolOutputGuardrailResult.success();
        };
        var tool = new Tool(toolResult(false));

        var execution = execute(List.of(rewrite), List.of(output), tool);

        assertThat(tool.requests)
                .singleElement()
                .returns("1", ToolExecutionRequest::id)
                .returns(REWRITTEN, ToolExecutionRequest::arguments);
        assertThat(seenByOutput).containsExactly(REWRITTEN);
        assertThat(execution.toolExecutionRequest()).isEqualTo(tool.requests.get(0));
    }

    @Test
    void a_non_fatal_input_failure_does_not_run_the_tool_and_returns_the_message_verbatim() {
        ToolInputGuardrail rewrite = request -> ToolInputGuardrailResult.successWith(REWRITTEN);
        ToolInputGuardrail reject = request -> INPUT.failure("Not allowed");
        var tool = new Tool(toolResult(false));

        var execution = execute(List.of(rewrite, reject), List.of(), tool);

        assertThat(tool.requests).isEmpty();
        assertThat(execution.result())
                .returns(true, ToolExecutionResult::isError)
                .returns("Not allowed", ToolExecutionResult::resultText);
        assertThat(execution.toolExecutionRequest().arguments()).isEqualTo(REWRITTEN);
    }

    @Test
    void an_output_rewrite_keeps_the_attributes_and_drops_the_raw_result() {
        ToolOutputGuardrail rewrite = request -> ToolOutputGuardrailResult.successWith("sanitized");

        var execution = execute(List.of(), List.of(rewrite), new Tool(toolResult(false)));

        assertThat(execution.result())
                .returns("sanitized", ToolExecutionResult::resultText)
                .returns(false, ToolExecutionResult::isError)
                .returns(Map.of("k", "v"), ToolExecutionResult::attributes)
                .returns(null, ToolExecutionResult::result);
    }

    @Test
    void an_output_guardrail_that_keeps_the_result_returns_it_as_is() {
        var result = toolResult(false);
        ToolOutputGuardrail keep = request -> ToolOutputGuardrailResult.success();

        var execution = execute(List.of(), List.of(keep), new Tool(result));

        assertThat(execution.result()).isSameAs(result);
    }

    @Test
    void output_guardrails_also_run_on_an_error_result_and_can_turn_it_into_a_success() {
        ToolOutputGuardrail recover =
                request -> ToolOutputGuardrailResult.successWith(List.of(TextContent.from("recovered")), false);

        var execution = execute(List.of(), List.of(recover), new Tool(toolResult(true)));

        assertThat(execution.result())
                .returns("recovered", ToolExecutionResult::resultText)
                .returns(false, ToolExecutionResult::isError);
    }

    @Test
    void a_non_fatal_output_failure_returns_the_message_verbatim() {
        ToolOutputGuardrail reject = request -> OUTPUT.failure("Blocked");

        var execution = execute(List.of(), List.of(reject), new Tool(toolResult(false)));

        assertThat(execution.result())
                .returns(true, ToolExecutionResult::isError)
                .returns("Blocked", ToolExecutionResult::resultText)
                .returns(null, ToolExecutionResult::result);
    }

    @Test
    void a_fatal_input_failure_throws_without_running_the_tool_and_carries_the_validated_arguments() {
        ToolInputGuardrail rewrite = request -> ToolInputGuardrailResult.successWith(REWRITTEN);
        ToolInputGuardrail fatal = request -> INPUT.fatal("stop");
        var tool = new Tool(toolResult(false));

        assertThatThrownBy(() -> execute(List.of(rewrite, fatal), List.of(), tool))
                .asInstanceOf(InstanceOfAssertFactories.type(ToolInputGuardrailException.class))
                .extracting(exception -> exception.toolExecutionRequest().orElseThrow().arguments())
                .isEqualTo(REWRITTEN);
        assertThat(tool.requests).isEmpty();
    }

    @Test
    void a_fatal_output_failure_throws() {
        ToolOutputGuardrail fatal = request -> OUTPUT.fatal("stop");

        assertThatThrownBy(() -> execute(List.of(), List.of(fatal), new Tool(toolResult(false))))
                .isInstanceOf(ToolOutputGuardrailException.class);
    }

    @Test
    void an_exception_of_the_tool_propagates_as_is() {
        var failure = new IllegalStateException("boom");
        ToolInputGuardrail input = request -> ToolInputGuardrailResult.success();

        assertThatThrownBy(() -> execute(List.of(input), List.of(), request -> {
                    throw failure;
                }))
                .isSameAs(failure);
    }

    @Test
    void the_key_the_request_the_parameters_and_the_tool_are_required() {
        var service = ToolGuardrailService.builder(Assistant.class).build();
        var key = service.bind(AiServiceTool.builder()
                        .toolSpecification(SPECIFICATION)
                        .toolSource(SOURCE)
                        .toolExecutor((request, memoryId) -> "unused")
                        .build());
        var tool = new Tool(toolResult(false));

        assertThatThrownBy(() -> service.executeGuardrails(null, CALL, PARAMS, tool))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.executeGuardrails(key, null, PARAMS, tool))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.executeGuardrails(key, CALL, null, tool))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.executeGuardrails(key, CALL, PARAMS, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void the_execution_builder_requires_the_request_and_the_result() {
        var execution = GuardedToolExecution.builder()
                .toolExecutionRequest(CALL)
                .result(toolResult(false))
                .build();

        assertThat(execution)
                .returns(CALL, GuardedToolExecution::toolExecutionRequest)
                .returns(Optional.empty(), GuardedToolExecution::failedStage);
        assertThatThrownBy(() ->
                        GuardedToolExecution.builder().result(toolResult(false)).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GuardedToolExecution.builder().toolExecutionRequest(CALL).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---------- executeGuardrailsAsync ----------

    /** An input guardrail that also validates asynchronously, as the non-blocking AI service modes require. */
    private static ToolInputGuardrail asyncInput(
            Function<ToolInputGuardrailRequest, ToolInputGuardrailResult> validation) {
        return new ToolInputGuardrail() {
            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                return validation.apply(request);
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                return CompletableFuture.completedFuture(validate(request));
            }
        };
    }

    /** An output guardrail that also validates asynchronously, as the non-blocking AI service modes require. */
    private static ToolOutputGuardrail asyncOutput(
            Function<ToolOutputGuardrailRequest, ToolOutputGuardrailResult> validation) {
        return new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                return validation.apply(request);
            }

            @Override
            public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
                return CompletableFuture.completedFuture(validate(request));
            }
        };
    }

    private static CompletableFuture<GuardedToolExecution> executeAsync(
            List<ToolInputGuardrail> inputs,
            List<ToolOutputGuardrail> outputs,
            Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool) {
        var service = ToolGuardrailService.builder(Assistant.class).build();
        var key = service.bind(AiServiceTool.builder()
                        .toolSpecification(SPECIFICATION)
                        .toolSource(SOURCE)
                        .toolExecutor((request, memoryId) -> "unused")
                        .toolInputGuardrails(inputs)
                        .toolOutputGuardrails(outputs)
                        .build());
        return service.executeGuardrailsAsync(key, CALL, PARAMS, tool);
    }

    private static Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> async(Tool tool) {
        return request -> CompletableFuture.completedFuture(tool.apply(request));
    }

    /** An input guardrail whose validation completes when the test completes {@link #pending}. */
    private static class PendingInputGuardrail implements ToolInputGuardrail {

        final CompletableFuture<ToolInputGuardrailResult> pending = new CompletableFuture<>();

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            throw new UnsupportedOperationException("validated asynchronously only");
        }

        @Override
        public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
            return pending;
        }
    }

    @Test
    void async_without_guardrails_the_tool_runs_with_the_call_and_its_result_is_returned_as_is() {
        var result = toolResult(false);
        var tool = new Tool(result);

        assertThat(executeAsync(List.of(), List.of(), async(tool)))
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(CALL, GuardedToolExecution::toolExecutionRequest)
                .returns(result, GuardedToolExecution::result);
        assertThat(tool.requests).containsExactly(CALL);
    }

    @Test
    void async_an_input_rewrite_and_an_output_rewrite_apply_as_in_the_blocking_variant() {
        ToolInputGuardrail input = asyncInput(request -> ToolInputGuardrailResult.successWith(REWRITTEN));
        ToolOutputGuardrail output = asyncOutput(request -> ToolOutputGuardrailResult.successWith("clean"));
        var tool = new Tool(toolResult(false));

        assertThat(executeAsync(List.of(input), List.of(output), async(tool)))
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(REWRITTEN, execution -> execution.toolExecutionRequest().arguments())
                .returns("clean", execution -> execution.result().resultText())
                .returns(Map.of("k", "v"), execution -> execution.result().attributes())
                .returns(null, execution -> execution.result().result());
        assertThat(tool.requests).extracting(ToolExecutionRequest::arguments).containsExactly(REWRITTEN);
    }

    @Test
    void async_a_non_fatal_input_failure_does_not_run_the_tool_and_returns_the_message_verbatim() {
        ToolInputGuardrail failing = asyncInput(request -> INPUT.failure("not allowed"));
        var tool = new Tool(toolResult(false));

        assertThat(executeAsync(List.of(failing), List.of(), async(tool)))
                .succeedsWithin(Duration.ofSeconds(5))
                .extracting(GuardedToolExecution::result)
                .returns(true, ToolExecutionResult::isError)
                .returns("not allowed", ToolExecutionResult::resultText);
        assertThat(tool.requests).isEmpty();
    }

    @Test
    void async_a_non_fatal_output_failure_returns_the_message_verbatim() {
        ToolOutputGuardrail failing = asyncOutput(request -> OUTPUT.failure("leaky"));

        assertThat(executeAsync(List.of(), List.of(failing), async(new Tool(toolResult(false)))))
                .succeedsWithin(Duration.ofSeconds(5))
                .extracting(GuardedToolExecution::result)
                .returns(true, ToolExecutionResult::isError)
                .returns("leaky", ToolExecutionResult::resultText);
    }

    @Test
    void async_a_fatal_input_failure_fails_the_future_without_running_the_tool() {
        ToolInputGuardrail rewrite = asyncInput(request -> ToolInputGuardrailResult.successWith(REWRITTEN));
        ToolInputGuardrail fatal = asyncInput(request -> INPUT.fatal("stop"));
        var tool = new Tool(toolResult(false));

        var execution = executeAsync(List.of(rewrite, fatal), List.of(), async(tool));

        assertThat(execution)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .asInstanceOf(InstanceOfAssertFactories.type(ToolInputGuardrailException.class))
                .extracting(exception -> exception.toolExecutionRequest().orElseThrow().arguments())
                .isEqualTo(REWRITTEN);
        assertThat(tool.requests).isEmpty();
    }

    @Test
    void async_a_fatal_output_failure_fails_the_future() {
        ToolOutputGuardrail fatal = asyncOutput(request -> OUTPUT.fatal("stop"));

        assertThat(executeAsync(List.of(), List.of(fatal), async(new Tool(toolResult(false)))))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(ToolOutputGuardrailException.class);
    }

    @Test
    void async_a_tool_that_throws_or_fails_its_future_fails_the_returned_future_with_its_exception() {
        var failure = new IllegalStateException("boom");
        ToolInputGuardrail input = asyncInput(request -> ToolInputGuardrailResult.success());

        assertThat(executeAsync(List.of(input), List.of(), request -> {
                    throw failure;
                }))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCause(failure);
        assertThat(executeAsync(List.of(input), List.of(), request -> CompletableFuture.failedFuture(failure)))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCause(failure);
    }

    @Test
    void async_a_guardrail_that_throws_while_starting_fails_the_future_instead_of_throwing() {
        var failure = new IllegalStateException("broken guardrail");
        var throwing = new PendingInputGuardrail() {
            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                throw failure;
            }
        };
        var tool = new Tool(toolResult(false));

        assertThat(executeAsync(List.of(throwing), List.of(), async(tool)))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .isSameAs(failure);
        assertThat(tool.requests).isEmpty();
    }

    @Test
    void async_guardrails_run_with_validate_async_and_do_not_block_the_calling_thread() {
        var guardrail = new PendingInputGuardrail();
        var tool = new Tool(toolResult(false));

        var execution = executeAsync(List.of(guardrail), List.of(), async(tool));

        assertThat(execution).isNotDone();
        assertThat(tool.requests).isEmpty();

        guardrail.pending.complete(ToolInputGuardrailResult.successWith(REWRITTEN));

        assertThat(execution)
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(REWRITTEN, result -> result.toolExecutionRequest().arguments());
        assertThat(tool.requests).extracting(ToolExecutionRequest::arguments).containsExactly(REWRITTEN);
    }

    @Test
    void async_canceling_the_returned_future_cancels_the_guardrails_in_flight_and_never_runs_the_tool() {
        var guardrail = new PendingInputGuardrail();
        var tool = new Tool(toolResult(false));

        var execution = executeAsync(List.of(guardrail), List.of(), async(tool));
        execution.cancel(true);

        assertThat(guardrail.pending).isCancelled();
        assertThat(execution).isCancelled();
        assertThat(tool.requests).isEmpty();
    }

    @Test
    void the_key_carries_the_specification_and_the_source_of_the_tool() {
        var service = ToolGuardrailService.builder(Assistant.class).build();

        var key = service.bind(toolWithInputGuardrail(request -> INPUT.success()));

        assertThat(key)
                .returns(SPECIFICATION, ToolGuardrailService.ToolKey::toolSpecification)
                .returns(SOURCE, ToolGuardrailService.ToolKey::toolSource)
                .returns("search", ToolGuardrailService.ToolKey::toolName);
    }

    @Test
    void a_tool_without_a_source_gets_a_key_with_the_programmatic_source() {
        var service = ToolGuardrailService.builder(Assistant.class).build();

        var key = service.bind(AiServiceTool.builder()
                        .toolSpecification(SPECIFICATION)
                        .toolExecutor((request, memoryId) -> "unused")
                        .build());

        assertThat(key.toolSource()).isEqualTo(ToolSource.programmatic());
    }

    @Test
    void a_null_key_fails_every_lookup() {
        var service = ToolGuardrailService.builder(Assistant.class)
                .inputGuardrails(rejecting())
                .build();

        assertEveryLookupFails(service, null);
    }

    @Test
    void a_key_of_another_implementation_fails_every_lookup() {
        var service = ToolGuardrailService.builder(Assistant.class)
                .inputGuardrails(rejecting())
                .build();
        var handWrittenKey = new ToolGuardrailService.ToolKey() {
            @Override
            public ToolSpecification toolSpecification() {
                return SPECIFICATION;
            }

            @Override
            public ToolSource toolSource() {
                return SOURCE;
            }
        };

        assertEveryLookupFails(service, handWrittenKey);
    }

    @Test
    void a_key_bound_by_another_service_built_the_same_way_fails_every_lookup() {
        ToolInputGuardrail rejecting = rejecting();
        var service = ToolGuardrailService.builder(Assistant.class)
                .inputGuardrails(rejecting)
                .build();
        var otherService = ToolGuardrailService.builder(Assistant.class)
                .inputGuardrails(rejecting)
                .build();
        var keyOfTheOtherService = otherService.bind(toolWithInputGuardrail(INPUT_PASS));

        assertThat(otherService.hasInputGuardrails(keyOfTheOtherService)).isTrue();
        assertEveryLookupFails(service, keyOfTheOtherService);
    }

    @Test
    void the_key_of_another_tool_than_the_called_one_is_rejected() {
        var service = ToolGuardrailService.builder(Assistant.class).build();
        var key = service.bind(toolWithInputGuardrail(INPUT_PASS));
        var callOfAnotherTool = CALL.toBuilder().name("other").build();

        assertThatThrownBy(() -> service.executeGuardrails(
                        key, callOfAnotherTool, PARAMS, request -> toolResult(false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The key of the tool 'search' was given for a call of the tool 'other'");
        assertThat(service.executeGuardrailsAsync(
                        key, callOfAnotherTool, PARAMS, request -> CompletableFuture.completedFuture(toolResult(false))))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(IllegalArgumentException.class)
                .withMessage("The key of the tool 'search' was given for a call of the tool 'other'");
    }

    @Test
    void the_key_of_another_tool_than_the_called_one_is_rejected_by_each_step_before_the_tool_runs() {
        var service = ToolGuardrailService.builder(Assistant.class).build();
        var key = service.bind(toolWithInputGuardrail(INPUT_PASS));
        var callOfAnotherTool = CALL.toBuilder().name("other").build();
        String expected = "The key of the tool 'search' was given for a call of the tool 'other'";
        List<ToolExecutionRequest> ranWith = new ArrayList<>();

        assertThatThrownBy(() -> service.guardInput(key, callOfAnotherTool, PARAMS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(expected);
        assertThat(service.guardInputAsync(key, callOfAnotherTool, PARAMS))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(IllegalArgumentException.class)
                .withMessage(expected);
        assertThatThrownBy(() -> service.executeToolAndOutputGuardrails(
                        key, callOfAnotherTool, callOfAnotherTool, PARAMS, request -> {
                            ranWith.add(request);
                            return toolResult(false);
                        }))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(expected);
        assertThat(service.executeToolAndOutputGuardrailsAsync(
                        key, callOfAnotherTool, callOfAnotherTool, PARAMS, request -> {
                            ranWith.add(request);
                            return CompletableFuture.completedFuture(toolResult(false));
                        }))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(IllegalArgumentException.class)
                .withMessage(expected);
        assertThat(ranWith).isEmpty();
    }

    @Test
    void a_null_parameter_fails_the_future_of_an_asynchronous_step() {
        var service = ToolGuardrailService.builder(Assistant.class).build();
        var key = service.bind(toolWithInputGuardrail(INPUT_PASS));

        assertThat(service.guardInputAsync(key, CALL, null))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.executeToolAndOutputGuardrailsAsync(key, CALL, CALL, PARAMS, null))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ToolInputGuardrail rejecting() {
        return request -> INPUT.failure("rejected");
    }

    private static AiServiceTool toolWithInputGuardrail(ToolInputGuardrail guardrail) {
        return AiServiceTool.builder()
                .toolSpecification(SPECIFICATION)
                .toolSource(SOURCE)
                .toolExecutor((request, memoryId) -> "unused")
                .toolInputGuardrails(guardrail)
                .build();
    }

    /**
     * Every lookup of the service fails for the key, the blocking ones by throwing and the non-blocking ones by failing
     * their future, and the tool never runs.
     */
    private static void assertEveryLookupFails(ToolGuardrailService service, ToolGuardrailService.ToolKey key) {
        var tool = new Tool(toolResult(false));
        var inputRequest = ToolInputGuardrailRequest.builder()
                .toolExecutionRequest(CALL)
                .toolSpecification(SPECIFICATION)
                .toolSource(SOURCE)
                .requestParams(PARAMS)
                .build();
        var outputRequest = ToolOutputGuardrailRequest.builder()
                .toolExecutionRequest(CALL)
                .toolSpecification(SPECIFICATION)
                .toolSource(SOURCE)
                .requestParams(PARAMS)
                .resultContents(List.of(TextContent.from("found")))
                .isError(false)
                .build();

        assertThatThrownBy(() -> service.hasInputGuardrails(key)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.hasOutputGuardrails(key)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.executeInputGuardrails(key, inputRequest))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.executeOutputGuardrails(key, outputRequest))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.executeGuardrails(key, CALL, PARAMS, tool))
                .isInstanceOf(IllegalArgumentException.class);
        assertFailsWithIllegalArgument(service.executeInputGuardrailsAsync(key, inputRequest), "key");
        assertFailsWithIllegalArgument(service.executeOutputGuardrailsAsync(key, outputRequest), "key");
        assertFailsWithIllegalArgument(service.executeGuardrailsAsync(key, CALL, PARAMS, async(tool)), "key");
        assertThat(tool.requests).isEmpty();
    }

    @Test
    void async_the_key_the_request_the_parameters_and_the_tool_are_required() {
        var service = ToolGuardrailService.builder(Assistant.class).build();
        var key = service.bind(AiServiceTool.builder()
                        .toolSpecification(SPECIFICATION)
                        .toolSource(SOURCE)
                        .toolExecutor((request, memoryId) -> "unused")
                        .build());
        Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool =
                request -> CompletableFuture.completedFuture(toolResult(false));

        assertFailsWithIllegalArgument(service.executeGuardrailsAsync(null, CALL, PARAMS, tool), "key");
        assertFailsWithIllegalArgument(service.executeGuardrailsAsync(key, null, PARAMS, tool), "request");
        assertFailsWithIllegalArgument(service.executeGuardrailsAsync(key, CALL, null, tool), "requestParams");
        assertFailsWithIllegalArgument(service.executeGuardrailsAsync(key, CALL, PARAMS, null), "tool");
    }

    @Test
    void async_a_guardrail_that_does_not_implement_validate_async_fails_the_future() {
        ToolInputGuardrail blockingOnly = request -> ToolInputGuardrailResult.success();
        var tool = new Tool(toolResult(false));

        assertThat(executeAsync(List.of(blockingOnly), List.of(), async(tool)))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .isInstanceOf(AsyncNotSupportedException.class);
        assertThat(tool.requests).isEmpty();
    }

    @Test
    void async_a_cancellation_after_the_input_guardrails_ended_does_not_start_the_tool() {
        var service = new ControlledInputService();
        var key = service.bind(AiServiceTool.builder()
                        .toolSpecification(SPECIFICATION)
                        .toolSource(SOURCE)
                        .toolExecutor((request, memoryId) -> "unused")
                        .toolInputGuardrails(INPUT_PASS)
                        .build());
        var tool = new Tool(toolResult(false));

        var execution = service.executeGuardrailsAsync(key, CALL, PARAMS, async(tool));
        service.inputStage.complete(ToolInputGuardrailResult.success());
        // the input stage has ended, and the continuation of the service that starts the tool waits at the gate
        assertThat(service.inputStage.heldContinuations()).isOne();
        execution.cancel(true);
        service.inputStage.releaseContinuations();

        assertThat(execution).isCancelled();
        assertThat(tool.requests).isEmpty();
    }

    @Test
    void async_a_cancellation_after_the_tool_ended_does_not_start_the_output_guardrails() {
        var outputCalls = new ArrayList<ToolOutputGuardrailRequest>();
        var output = new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                outputCalls.add(request);
                return ToolOutputGuardrailResult.success();
            }

            @Override
            public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
                return CompletableFuture.completedFuture(validate(request));
            }
        };
        var toolFuture = new GatedStage<ToolExecutionResult>();

        var execution = executeAsync(List.of(), List.of(output), request -> toolFuture);
        toolFuture.complete(toolResult(false));
        // the tool has ended, and the continuation of the service that starts the output guardrails waits at the gate
        assertThat(toolFuture.heldContinuations()).isOne();
        execution.cancel(true);
        toolFuture.releaseContinuations();

        assertThat(execution).isCancelled();
        assertThat(outputCalls).isEmpty();
    }

    /**
     * A stage whose continuation by {@code thenCompose}, the way the service goes on to its next stage, waits until
     * the test releases it, so that the test can act after this stage ended and before the next one starts.
     */
    private static final class GatedStage<T> extends CompletableFuture<T> {

        private final Queue<Runnable> heldContinuations = new ConcurrentLinkedQueue<>();

        @Override
        public <U> CompletableFuture<U> thenCompose(Function<? super T, ? extends CompletionStage<U>> next) {
            return thenComposeAsync(next, heldContinuations::add);
        }

        int heldContinuations() {
            return heldContinuations.size();
        }

        void releaseContinuations() {
            Runnable continuation;
            while ((continuation = heldContinuations.poll()) != null) {
                continuation.run();
            }
        }
    }

    /**
     * A tool guardrail service whose input stage is a future the test completes, delegating everything else to the
     * default service.
     */
    private static final class ControlledInputService implements ToolGuardrailService {

        final GatedStage<ToolInputGuardrailResult> inputStage = new GatedStage<>();
        private final ToolGuardrailService delegate =
                ToolGuardrailService.builder(Assistant.class).build();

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
            return inputStage;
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

    @Test
    void async_an_error_thrown_while_starting_the_tool_fails_the_future_instead_of_escaping() {
        var error = new AssertionError("broken tool");
        Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool = request -> {
            throw error;
        };

        assertThat(executeAsync(List.of(), List.of(), tool))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCause(error);
        assertThat(executeAsync(List.of(INPUT_PASS_ASYNC), List.of(), tool))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCause(error);
    }

    @Test
    void async_a_tool_that_returns_no_future_fails_the_future_naming_the_tool_function() {
        Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool = request -> null;

        assertThat(executeAsync(List.of(), List.of(), tool))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalStateException.class)
                .withMessageEndingWith(".apply(ToolExecutionRequest) returned null");
        assertThat(executeAsync(List.of(INPUT_PASS_ASYNC), List.of(), tool))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalStateException.class)
                .withMessageEndingWith(".apply(ToolExecutionRequest) returned null");
    }

    @Test
    void async_without_guardrails_canceling_the_returned_future_cancels_the_tool() {
        var toolFuture = new CompletableFuture<ToolExecutionResult>();

        var execution = executeAsync(List.of(), List.of(), request -> toolFuture);
        execution.cancel(true);

        assertThat(toolFuture).isCancelled();
    }

    // ---------- fatal failures ----------

    @Test
    void a_fatal_input_failure_carries_the_arguments_the_failing_guardrail_validated() {
        ToolInputGuardrail rewrite = request -> ToolInputGuardrailResult.successWith(REWRITTEN);
        ToolInputGuardrail fatal = request -> INPUT.fatal("stop");

        var failure = catchThrowable(() -> execute(List.of(rewrite, fatal), List.of(), new Tool(toolResult(false))));

        assertThat(failure)
                .asInstanceOf(InstanceOfAssertFactories.type(ToolInputGuardrailException.class))
                .extracting(exception -> exception.toolExecutionRequest().map(ToolExecutionRequest::arguments))
                .isEqualTo(Optional.of(REWRITTEN));
    }

    // ---------- failedStage ----------

    @Test
    void a_call_without_a_guardrail_failure_tells_no_stage() {
        ToolOutputGuardrail sanitize = request -> OUTPUT.successWith("sanitized");

        assertThat(execute(List.of(), List.of(), new Tool(toolResult(false))).failedStage())
                .isEmpty();
        assertThat(execute(List.of(INPUT_PASS), List.of(sanitize), new Tool(toolResult(false)))
                        .failedStage())
                .isEmpty();
    }

    @Test
    void an_input_rejection_tells_the_input_stage_and_the_tool_does_not_run() {
        ToolInputGuardrail reject = request -> INPUT.failure("denied");
        var tool = new Tool(toolResult(false));

        var execution = execute(List.of(reject), List.of(), tool);

        assertThat(execution.failedStage()).hasValue(ToolGuardrailStage.INPUT);
        assertThat(tool.requests).isEmpty();
    }

    @Test
    void an_output_failure_or_a_rewrite_to_an_error_of_a_success_tells_the_output_stage() {
        ToolOutputGuardrail fail = request -> OUTPUT.failure("blocked");
        ToolOutputGuardrail toError = request -> OUTPUT.successWith(List.of(TextContent.from("flagged")), true);

        assertThat(execute(List.of(), List.of(fail), new Tool(toolResult(false)))
                        .failedStage())
                .hasValue(ToolGuardrailStage.OUTPUT);
        assertThat(execute(List.of(), List.of(toError), new Tool(toolResult(false)))
                        .failedStage())
                .hasValue(ToolGuardrailStage.OUTPUT);
    }

    @Test
    void a_tool_that_failed_on_its_own_tells_no_stage_whatever_the_output_guardrails_do_with_its_error() {
        ToolOutputGuardrail keepError = request -> OUTPUT.successWith("[removed]");
        ToolOutputGuardrail fail = request -> OUTPUT.failure("blocked");

        assertThat(execute(List.of(), List.of(keepError), new Tool(toolResult(true)))
                        .failedStage())
                .isEmpty();
        assertThat(execute(List.of(), List.of(fail), new Tool(toolResult(true))).failedStage())
                .isEmpty();
    }

    @Test
    void an_output_chain_that_flips_back_to_a_success_tells_no_stage() {
        ToolOutputGuardrail toError = request -> OUTPUT.successWith(List.of(TextContent.from("flagged")), true);
        ToolOutputGuardrail toSuccess = request -> OUTPUT.successWith(List.of(TextContent.from("clean")), false);

        assertThat(execute(List.of(), List.of(toError, toSuccess), new Tool(toolResult(false)))
                        .failedStage())
                .isEmpty();
    }

    @Test
    void the_async_execution_tells_the_same_stages() {
        ToolInputGuardrail reject = asyncInput(request -> INPUT.failure("denied"));
        ToolOutputGuardrail fail = asyncOutput(request -> OUTPUT.failure("blocked"));
        ToolOutputGuardrail keepError = asyncOutput(request -> OUTPUT.successWith("[removed]"));

        assertThat(executeAsync(List.of(reject), List.of(), async(new Tool(toolResult(false)))))
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(Optional.of(ToolGuardrailStage.INPUT), GuardedToolExecution::failedStage);
        assertThat(executeAsync(List.of(), List.of(fail), async(new Tool(toolResult(false)))))
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(Optional.of(ToolGuardrailStage.OUTPUT), GuardedToolExecution::failedStage);
        assertThat(executeAsync(List.of(), List.of(keepError), async(new Tool(toolResult(true)))))
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(Optional.empty(), GuardedToolExecution::failedStage);
        assertThat(executeAsync(List.of(), List.of(), async(new Tool(toolResult(false)))))
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(Optional.empty(), GuardedToolExecution::failedStage);
    }

    // ---------- isResultReplaced ----------

    @Test
    void a_result_the_output_guardrails_keep_or_that_has_none_is_not_replaced() {
        ToolOutputGuardrail accepting = request -> OUTPUT.success();

        assertThat(execute(List.of(), List.of(), new Tool(toolResult(false))).isResultReplaced())
                .isFalse();
        assertThat(execute(List.of(INPUT_PASS), List.of(accepting), new Tool(toolResult(false)))
                        .isResultReplaced())
                .isFalse();
    }

    @Test
    void a_rewrite_or_a_non_fatal_failure_of_an_output_guardrail_replaces_the_result() {
        ToolOutputGuardrail sanitize = request -> OUTPUT.successWith("sanitized");
        ToolOutputGuardrail fail = request -> OUTPUT.failure("blocked");

        assertThat(execute(List.of(), List.of(sanitize), new Tool(toolResult(false))).isResultReplaced())
                .isTrue();
        assertThat(execute(List.of(), List.of(fail), new Tool(toolResult(false))).isResultReplaced())
                .isTrue();
    }

    @Test
    void a_rewrite_of_the_error_result_of_a_tool_that_failed_on_its_own_replaces_the_result() {
        ToolOutputGuardrail sanitize = request -> OUTPUT.successWith("[removed]");

        var execution = execute(List.of(), List.of(sanitize), new Tool(toolResult(true)));

        assertThat(execution.isResultReplaced()).isTrue();
        assertThat(execution.failedStage()).isEmpty();
    }

    @Test
    void a_call_an_input_guardrail_rejected_has_no_replaced_result() {
        ToolInputGuardrail reject = request -> INPUT.failure("denied");

        assertThat(execute(List.of(reject), List.of(), new Tool(toolResult(false))).isResultReplaced())
                .isFalse();
    }

    @Test
    void the_async_execution_tells_whether_the_result_was_replaced() {
        ToolOutputGuardrail sanitize = asyncOutput(request -> OUTPUT.successWith("sanitized"));
        ToolOutputGuardrail fail = asyncOutput(request -> OUTPUT.failure("blocked"));
        ToolOutputGuardrail accepting = asyncOutput(request -> OUTPUT.success());
        ToolInputGuardrail reject = asyncInput(request -> INPUT.failure("denied"));

        assertThat(executeAsync(List.of(), List.of(sanitize), async(new Tool(toolResult(false)))))
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(true, GuardedToolExecution::isResultReplaced);
        assertThat(executeAsync(List.of(), List.of(fail), async(new Tool(toolResult(false)))))
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(true, GuardedToolExecution::isResultReplaced);
        assertThat(executeAsync(List.of(), List.of(sanitize), async(new Tool(toolResult(true)))))
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(true, GuardedToolExecution::isResultReplaced);
        assertThat(executeAsync(List.of(), List.of(accepting), async(new Tool(toolResult(false)))))
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(false, GuardedToolExecution::isResultReplaced);
        assertThat(executeAsync(List.of(), List.of(), async(new Tool(toolResult(false)))))
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(false, GuardedToolExecution::isResultReplaced);
        assertThat(executeAsync(List.of(reject), List.of(), async(new Tool(toolResult(false)))))
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(false, GuardedToolExecution::isResultReplaced);
    }

    @Test
    void the_flag_is_false_by_default_can_be_set_on_the_builder_and_is_kept_by_to_builder() {
        var plain = GuardedToolExecution.builder()
                .toolExecutionRequest(CALL)
                .result(toolResult(false))
                .build();
        var replaced = plain.toBuilder().resultReplaced(true).build();

        assertThat(plain.isResultReplaced()).isFalse();
        assertThat(replaced.isResultReplaced()).isTrue();
        assertThat(replaced.toBuilder()
                        .toolExecutionRequest(CALL.toBuilder().id("2").build())
                        .build()
                        .isResultReplaced())
                .isTrue();
    }

    // ---------- the arguments rewrite note is rendered once ----------

    @Test
    void the_note_of_a_template_with_a_time_variable_is_the_same_for_every_result_of_the_call() throws Exception {
        var execution = GuardedToolExecution.builder()
                .toolExecutionRequest(CALL)
                .result(toolResult(false))
                .argumentsRewriteNote(
                        PromptTemplate.from("[{{current_date_time}}] changed: {{arguments}}\n{{result}}"), REWRITTEN)
                .build();

        var first = execution.resultContentsForLlm(List.of(TextContent.from("found")));
        Thread.sleep(20);
        var second = execution.resultContentsForLlm(List.of(TextContent.from("found")));
        var rolledBack = execution.resultContentsForLlm(List.of(TextContent.from("rolled back")));

        assertThat(second).isEqualTo(first);
        assertThat(textOf(rolledBack)).isEqualTo(textOf(first).replace("found", "rolled back"));
    }

    private static String textOf(List<Content> contents) {
        return ((TextContent) contents.get(0)).text();
    }

    // ---------- the request must be about the tool of the key ----------

    private static ToolGuardrailService.ToolKey keyWithPassingGuardrails(ToolGuardrailService service) {
        return service.bind(AiServiceTool.builder()
                        .toolSpecification(SPECIFICATION)
                        .toolSource(SOURCE)
                        .toolExecutor((request, memoryId) -> "unused")
                        .toolInputGuardrails(INPUT_PASS_ASYNC)
                        .toolOutputGuardrails(new ToolOutputGuardrail() {
                            @Override
                            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                                return success();
                            }

                            @Override
                            public CompletableFuture<ToolOutputGuardrailResult> validateAsync(
                                    ToolOutputGuardrailRequest request) {
                                return CompletableFuture.completedFuture(success());
                            }
                        })
                        .build());
    }

    private static ToolInputGuardrailRequest inputRequest(String name, ToolSpecification spec, ToolSource source) {
        return ToolInputGuardrailRequest.builder()
                .toolExecutionRequest(CALL.toBuilder().name(name).build())
                .toolSpecification(spec)
                .toolSource(source)
                .requestParams(PARAMS)
                .build();
    }

    private static ToolOutputGuardrailRequest outputRequest(String name, ToolSpecification spec, ToolSource source) {
        return ToolOutputGuardrailRequest.builder()
                .toolExecutionRequest(CALL.toBuilder().name(name).build())
                .toolSpecification(spec)
                .toolSource(source)
                .requestParams(PARAMS)
                .resultContents(List.of(TextContent.from("found")))
                .isError(false)
                .build();
    }

    static Stream<Arguments> requestsThatDisagreeWithTheKey() {
        var otherSpecification = ToolSpecification.builder()
                .name("search")
                .description("another specification of the tool")
                .build();
        return Stream.of(
                Arguments.of(
                        "name",
                        "fetch",
                        ToolSpecification.builder().name("fetch").build(),
                        SOURCE,
                        "the key is for the tool 'search'"),
                Arguments.of("specification", "search", otherSpecification, SOURCE, "tool specification of its key"),
                Arguments.of("source", "search", SPECIFICATION, ToolSource.programmatic(), "its key has"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("requestsThatDisagreeWithTheKey")
    void a_request_that_disagrees_with_the_key_fails_every_entry_point(
            String disagreement, String name, ToolSpecification spec, ToolSource source, String message) {
        var service = ToolGuardrailService.builder(Assistant.class).build();
        var key = keyWithPassingGuardrails(service);
        var inputRequest = inputRequest(name, spec, source);
        var outputRequest = outputRequest(name, spec, source);

        assertThatThrownBy(() -> service.executeInputGuardrails(key, inputRequest))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(message);
        assertThatThrownBy(() -> service.executeOutputGuardrails(key, outputRequest))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(message);
        assertFailsWithIllegalArgument(service.executeInputGuardrailsAsync(key, inputRequest), message);
        assertFailsWithIllegalArgument(service.executeOutputGuardrailsAsync(key, outputRequest), message);
    }

    @Test
    void a_request_built_from_the_key_runs_at_every_entry_point() {
        var service = ToolGuardrailService.builder(Assistant.class).build();
        var key = keyWithPassingGuardrails(service);
        var inputRequest = inputRequest(key.toolName(), key.toolSpecification(), key.toolSource());
        var outputRequest = outputRequest(key.toolName(), key.toolSpecification(), key.toolSource());

        assertThat(service.executeInputGuardrails(key, inputRequest).isSuccess()).isTrue();
        assertThat(service.executeOutputGuardrails(key, outputRequest).isSuccess()).isTrue();
        assertThat(service.executeInputGuardrailsAsync(key, inputRequest))
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(true, ToolInputGuardrailResult::isSuccess);
        assertThat(service.executeOutputGuardrailsAsync(key, outputRequest))
                .succeedsWithin(Duration.ofSeconds(5))
                .returns(true, ToolOutputGuardrailResult::isSuccess);
    }

    private static void assertFailsWithIllegalArgument(CompletableFuture<?> future, String parameter) {
        assertThat(future)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalArgumentException.class)
                .withMessageContaining(parameter);
    }
}
