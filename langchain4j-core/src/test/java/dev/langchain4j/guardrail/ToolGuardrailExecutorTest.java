package dev.langchain4j.guardrail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.guardrail.config.ToolOutputGuardrailsConfig;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.ToolInputGuardrailExecutedEvent;
import dev.langchain4j.observability.api.event.ToolOutputGuardrailExecutedEvent;
import dev.langchain4j.observability.api.listener.ToolInputGuardrailExecutedListener;
import dev.langchain4j.observability.api.listener.ToolOutputGuardrailExecutedListener;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ToolGuardrailExecutorTest {

    private static final ToolExecutionRequest EXEC = ToolExecutionRequest.builder()
            .id("id1")
            .name("search")
            .arguments("{\"q\":\"a\"}")
            .build();
    private static final ToolSpecification SPEC =
            ToolSpecification.builder().name(EXEC.name()).build();
    private static final ImageContent IMAGE = ImageContent.from("http://example.com/a.png");

    private final AiServiceListenerRegistrar registrar = AiServiceListenerRegistrar.newInstance();

    private GuardrailRequestParams params() {
        return GuardrailRequestParams.builder()
                .userMessageTemplate("t")
                .variables(Map.of())
                .invocationContext(InvocationContext.builder().build())
                .aiServiceListenerRegistrar(registrar)
                .build();
    }

    private ToolInputGuardrailRequest inputRequest() {
        return ToolInputGuardrailRequest.builder()
                .toolExecutionRequest(EXEC)
                .toolSpecification(SPEC)
                .requestParams(params())
                .toolSource(ToolSource.programmatic())
                .build();
    }

    private ToolInputGuardrailRequest malformedInputRequest() {
        return ToolInputGuardrailRequest.builder()
                .toolExecutionRequest(EXEC.toBuilder().arguments("{not json").build())
                .toolSpecification(SPEC)
                .requestParams(params())
                .toolSource(ToolSource.programmatic())
                .build();
    }

    private ToolOutputGuardrailRequest outputRequest(boolean isError, Content... contents) {
        return ToolOutputGuardrailRequest.builder()
                .toolExecutionRequest(EXEC)
                .toolSpecification(SPEC)
                .requestParams(params())
                .resultContents(List.of(contents))
                .isError(isError)
                .toolSource(ToolSource.programmatic())
                .build();
    }

    private static ToolInputGuardrailExecutor input(ToolInputGuardrail... guardrails) {
        return ToolInputGuardrailExecutor.builder().guardrails(guardrails).build();
    }

    private static ToolOutputGuardrailExecutor output(ToolOutputGuardrail... guardrails) {
        return ToolOutputGuardrailExecutor.builder().guardrails(guardrails).build();
    }

    private static ToolInputGuardrailExecutor inputStoppingOnFirstFailure(ToolInputGuardrail... guardrails) {
        return ToolInputGuardrailExecutor.builder()
                .config(ToolInputGuardrailsConfig.builder()
                        .stopOnFirstFailure(true)
                        .build())
                .guardrails(guardrails)
                .build();
    }

    private static ToolOutputGuardrailExecutor outputStoppingOnFirstFailure(ToolOutputGuardrail... guardrails) {
        return ToolOutputGuardrailExecutor.builder()
                .config(ToolOutputGuardrailsConfig.builder()
                        .stopOnFirstFailure(true)
                        .build())
                .guardrails(guardrails)
                .build();
    }

    private static ToolInputGuardrail async(ToolInputGuardrail delegate) {
        return new ToolInputGuardrail() {
            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                return delegate.validate(request);
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                try {
                    return CompletableFuture.completedFuture(delegate.validate(request));
                } catch (RuntimeException e) {
                    return CompletableFuture.failedFuture(e);
                }
            }
        };
    }

    private static ToolOutputGuardrail async(ToolOutputGuardrail delegate) {
        return new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                return delegate.validate(request);
            }

            @Override
            public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
                try {
                    return CompletableFuture.completedFuture(delegate.validate(request));
                } catch (RuntimeException e) {
                    return CompletableFuture.failedFuture(e);
                }
            }
        };
    }

    private static Throwable rootOf(CompletableFuture<?> future) {
        return catchThrowableOf(future);
    }

    private static Throwable catchThrowableOf(CompletableFuture<?> future) {
        try {
            future.get();
            return null;
        } catch (ExecutionException e) {
            return e.getCause();
        } catch (Exception e) {
            return e;
        }
    }

    // ---------- input ----------

    @Test
    void input_builder_uses_default_config_and_exposes_guardrails() {
        ToolInputGuardrail g = request -> ToolInputGuardrailResult.success();
        var executor = ToolInputGuardrailExecutor.builder().guardrails(g).build();

        assertThat(executor.guardrails()).containsExactly(g);
        assertThat(executor.config()).isNotNull();
        assertThat(ToolInputGuardrailExecutor.builder()
                        .config(ToolInputGuardrailsConfig.builder().build())
                        .build()
                        .guardrails())
                .isEmpty();
    }

    @Test
    void input_no_guardrails_is_success() {
        assertThat(input().execute(inputRequest()).isSuccess()).isTrue();
    }

    @Test
    void input_rewrite_chains_to_the_next_guardrail() {
        var seen = new ArrayList<String>();
        ToolInputGuardrail first = r -> ToolInputGuardrailResult.successWith("{\"q\":\"b\"}");
        ToolInputGuardrail second = r -> {
            seen.add(r.arguments());
            return ToolInputGuardrailResult.success();
        };

        var result = input(first, second).execute(inputRequest());

        assertThat(seen).containsExactly("{\"q\":\"b\"}");
        assertThat(result.hasRewrittenResult()).isTrue();
        assertThat(result.successfulText()).isEqualTo("{\"q\":\"b\"}");
    }

    @Test
    void input_rewrite_with_arguments_chains_to_the_next_guardrail() {
        var seen = new ArrayList<Map<String, Object>>();
        ToolInputGuardrail first = r -> ToolInputGuardrailResult.successWithArguments(Map.of("q", "it's \"quoted\""));
        ToolInputGuardrail second = r -> {
            seen.add(r.argumentsAsMap());
            return ToolInputGuardrailResult.success();
        };

        var result = input(first, second).execute(inputRequest());

        assertThat(seen).containsExactly(Map.of("q", "it's \"quoted\""));
        assertThat(result.hasRewrittenResult()).isTrue();
    }

    @Test
    void input_rewrite_with_a_null_map_is_fatal_and_short_circuits() {
        var calls = new AtomicInteger();
        ToolInputGuardrail redactsToNull = r -> ToolInputGuardrailResult.successWithArguments(null);
        ToolInputGuardrail never = r -> {
            calls.incrementAndGet();
            return ToolInputGuardrailResult.success();
        };

        assertThatThrownBy(() -> input(redactsToNull, never).execute(inputRequest()))
                .isExactlyInstanceOf(ToolInputGuardrailException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class);
        assertThat(calls).hasValue(0);
    }

    @Test
    void input_rewrite_with_a_value_without_a_json_representation_is_fatal() {
        ToolInputGuardrail unserializable = r -> ToolInputGuardrailResult.successWithArguments(
                Map.of("q", new ToolGuardrailResultTest.Unserializable()));

        assertThatThrownBy(() -> input(unserializable).execute(inputRequest()))
                .isExactlyInstanceOf(ToolInputGuardrailException.class);
    }

    @Test
    void input_failure_after_a_rewrite_keeps_the_rewritten_arguments() {
        ToolInputGuardrail rewrite = r -> ToolInputGuardrailResult.successWith("{\"q\":\"b\"}");
        ToolInputGuardrail reject =
                r -> new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("no"), false);

        var result = input(rewrite, reject).execute(inputRequest());

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.failureMessage()).isEqualTo("no");
        assertThat(result.rewrittenArguments()).contains("{\"q\":\"b\"}");
    }

    @Test
    void input_failure_before_a_rewrite_keeps_the_rewritten_arguments_and_the_latest_rewrite_wins() {
        ToolInputGuardrail reject =
                r -> new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("no"), false);
        ToolInputGuardrail first = r -> ToolInputGuardrailResult.successWith("{\"q\":\"b\"}");
        ToolInputGuardrail second = r -> ToolInputGuardrailResult.successWith("{\"q\":\"c\"}");
        ToolInputGuardrail rejectAgain =
                r -> new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("again"), false);

        var result = input(reject, first, second, rejectAgain).execute(inputRequest());

        assertThat(result.failureMessage()).isEqualTo("no\nagain");
        assertThat(result.rewrittenArguments()).contains("{\"q\":\"c\"}");
    }

    @Test
    void input_failure_without_a_rewrite_has_no_rewritten_arguments() {
        ToolInputGuardrail reject =
                r -> new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("no"), false);

        var result = input(reject).execute(inputRequest());

        assertThat(result.rewrittenArguments()).isEmpty();
        assertThat(result.successfulText()).isNull();
    }

    @Test
    void input_async_failure_after_a_rewrite_keeps_the_rewritten_arguments() throws Exception {
        ToolInputGuardrail rewrite = r -> ToolInputGuardrailResult.successWith("{\"q\":\"b\"}");
        ToolInputGuardrail reject =
                r -> new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("no"), false);

        var result = input(async(rewrite), async(reject))
                .executeAsync(inputRequest())
                .get();

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.rewrittenArguments()).contains("{\"q\":\"b\"}");
    }

    @Test
    void input_non_fatal_failures_are_aggregated_without_throwing_and_chain_continues() {
        var calls = new AtomicInteger();
        ToolInputGuardrail f1 = r -> {
            calls.incrementAndGet();
            return new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("one"), false);
        };
        ToolInputGuardrail ok = r -> {
            calls.incrementAndGet();
            return ToolInputGuardrailResult.success();
        };
        ToolInputGuardrail f2 = r -> {
            calls.incrementAndGet();
            return new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("two"), false);
        };

        var result = input(f1, ok, f2).execute(inputRequest());

        assertThat(calls).hasValue(3);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.isFatal()).isFalse();
        assertThat(result.failureMessage()).isEqualTo("one\ntwo");
        assertThat(result.failures()).hasSize(2);
    }

    @Test
    void input_stop_on_first_failure_skips_later_guardrails() {
        var calls = new AtomicInteger();
        ToolInputGuardrail f1 = r -> {
            calls.incrementAndGet();
            return new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("one"), false);
        };
        ToolInputGuardrail f2 = r -> {
            calls.incrementAndGet();
            return new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("two"), false);
        };

        var result = inputStoppingOnFirstFailure(f1, f2).execute(inputRequest());

        assertThat(calls).hasValue(1);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.failureMessage()).isEqualTo("one");
    }

    @Test
    void input_stop_on_first_failure_still_runs_guardrails_after_a_success() {
        var calls = new AtomicInteger();
        ToolInputGuardrail ok = r -> {
            calls.incrementAndGet();
            return ToolInputGuardrailResult.success();
        };
        ToolInputGuardrail fail = r -> {
            calls.incrementAndGet();
            return new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("no"), false);
        };
        ToolInputGuardrail never = r -> {
            calls.incrementAndGet();
            return ToolInputGuardrailResult.success();
        };

        var result = inputStoppingOnFirstFailure(ok, fail, never).execute(inputRequest());

        assertThat(calls).hasValue(2);
        assertThat(result.failureMessage()).isEqualTo("no");
    }

    @Test
    void input_async_stop_on_first_failure_skips_later_guardrails() {
        var calls = new AtomicInteger();
        ToolInputGuardrail f1 = r -> {
            calls.incrementAndGet();
            return new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("one"), false);
        };
        ToolInputGuardrail f2 = r -> {
            calls.incrementAndGet();
            return new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("two"), false);
        };

        var future = inputStoppingOnFirstFailure(async(f1), async(f2)).executeAsync(inputRequest());

        assertThat(catchThrowableOf(future)).isNull();
        assertThat(future.join().failureMessage()).isEqualTo("one");
        assertThat(calls).hasValue(1);
    }

    @Test
    void input_fatal_throws_and_short_circuits() {
        var calls = new AtomicInteger();
        ToolInputGuardrail fatal = r -> new ToolInputGuardrailResult(
                new ToolInputGuardrailResult.Failure("stop", new IllegalStateException("cause")), true);
        ToolInputGuardrail never = r -> {
            calls.incrementAndGet();
            return ToolInputGuardrailResult.success();
        };

        assertThatThrownBy(() -> input(fatal, never).execute(inputRequest()))
                .isExactlyInstanceOf(ToolInputGuardrailException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
        assertThat(calls).hasValue(0);
    }

    @Test
    void input_fatal_exception_carries_the_call_with_the_arguments_rewritten_before_it_and_names_the_tool() {
        ToolInputGuardrail rewrite = r -> ToolInputGuardrailResult.successWith("{\"q\":\"b\"}");
        ToolInputGuardrail fatal =
                r -> new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("stop"), true);

        assertThatThrownBy(() -> input(rewrite, fatal).execute(inputRequest()))
                .hasMessageStartingWith("Tool 'search': ")
                .hasMessageContaining("stop")
                .hasMessageNotContaining("\"q\"")
                .asInstanceOf(InstanceOfAssertFactories.type(ToolInputGuardrailException.class))
                .extracting(ToolInputGuardrailException::toolExecutionRequest)
                .isEqualTo(
                        Optional.of(EXEC.toBuilder().arguments("{\"q\":\"b\"}").build()));
    }

    @Test
    void input_fatal_exception_carries_the_received_call_without_a_rewrite() {
        ToolInputGuardrail fatal =
                r -> new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("stop"), true);

        assertThatThrownBy(() -> input(fatal).execute(inputRequest()))
                .asInstanceOf(InstanceOfAssertFactories.type(ToolInputGuardrailException.class))
                .extracting(ToolInputGuardrailException::toolExecutionRequest)
                .isEqualTo(Optional.of(EXEC));
    }

    @Test
    void input_throwing_guardrail_exception_carries_the_call_with_the_arguments_rewritten_before_it() {
        ToolInputGuardrail rewrite = r -> ToolInputGuardrailResult.successWith("{\"q\":\"b\"}");
        ToolInputGuardrail boom = r -> {
            throw new IllegalArgumentException("boom");
        };

        assertThatThrownBy(() -> input(rewrite, boom).execute(inputRequest()))
                .asInstanceOf(InstanceOfAssertFactories.type(ToolInputGuardrailException.class))
                .returns("Tool 'search': boom", ToolInputGuardrailException::getMessage)
                .extracting(ToolInputGuardrailException::toolExecutionRequest)
                .isEqualTo(
                        Optional.of(EXEC.toBuilder().arguments("{\"q\":\"b\"}").build()));
    }

    @Test
    void input_async_fatal_and_throwing_exceptions_carry_the_call_with_the_arguments_rewritten_before_them() {
        ToolInputGuardrail rewrite = r -> ToolInputGuardrailResult.successWith("{\"q\":\"b\"}");
        ToolInputGuardrail fatal =
                r -> new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("stop"), true);
        ToolInputGuardrail boom = r -> {
            throw new IllegalArgumentException("boom");
        };

        var fatalError = rootOf(input(async(rewrite), async(fatal)).executeAsync(inputRequest()));
        var thrownError = rootOf(input(async(rewrite), async(boom)).executeAsync(inputRequest()));

        assertThat(List.of(fatalError, thrownError))
                .allSatisfy(error -> assertThat(error)
                        .hasMessageStartingWith("Tool 'search': ")
                        .asInstanceOf(InstanceOfAssertFactories.type(ToolInputGuardrailException.class))
                        .extracting(ToolInputGuardrailException::toolExecutionRequest)
                        .isEqualTo(Optional.of(
                                EXEC.toBuilder().arguments("{\"q\":\"b\"}").build())));
    }

    @Test
    void output_fatal_and_throwing_exceptions_carry_the_call_and_name_the_tool() {
        ToolOutputGuardrail fatal =
                r -> new ToolOutputGuardrailResult(new ToolOutputGuardrailResult.Failure("stop"), true);
        ToolOutputGuardrail boom = r -> {
            throw new IllegalArgumentException("boom");
        };

        assertThat(List.of(
                        catchThrowable(() -> output(fatal).execute(outputRequest(false, TextContent.from("x")))),
                        catchThrowable(() -> output(boom).execute(outputRequest(false, TextContent.from("x"))))))
                .allSatisfy(error -> assertThat(error)
                        .hasMessageStartingWith("Tool 'search': ")
                        .asInstanceOf(InstanceOfAssertFactories.type(ToolOutputGuardrailException.class))
                        .extracting(ToolOutputGuardrailException::toolExecutionRequest)
                        .isEqualTo(Optional.of(EXEC)));
    }

    @Test
    void output_async_fatal_and_throwing_exceptions_carry_the_call_and_name_the_tool() {
        ToolOutputGuardrail fatal =
                r -> new ToolOutputGuardrailResult(new ToolOutputGuardrailResult.Failure("stop"), true);
        ToolOutputGuardrail boom = r -> {
            throw new IllegalArgumentException("boom");
        };

        var fatalError = rootOf(output(async(fatal)).executeAsync(outputRequest(false, TextContent.from("x"))));
        var thrownError = rootOf(output(async(boom)).executeAsync(outputRequest(false, TextContent.from("x"))));

        assertThat(List.of(fatalError, thrownError))
                .allSatisfy(error -> assertThat(error)
                        .hasMessageStartingWith("Tool 'search': ")
                        .asInstanceOf(InstanceOfAssertFactories.type(ToolOutputGuardrailException.class))
                        .extracting(ToolOutputGuardrailException::toolExecutionRequest)
                        .isEqualTo(Optional.of(EXEC)));
    }

    @Test
    void exceptions_created_outside_the_executors_have_no_call() {
        assertThat(new ToolInputGuardrailException("stop").toolExecutionRequest())
                .isEmpty();
        assertThat(new ToolOutputGuardrailException("stop", null).toolExecutionRequest())
                .isEmpty();
    }

    @Test
    void exception_with_a_call_is_a_copy_with_the_same_cause_stack_trace_and_suppressed() {
        var cause = new IllegalStateException("cause");
        var suppressed = new IllegalArgumentException("suppressed");
        var original = new ToolInputGuardrailException("stop", cause);
        original.addSuppressed(suppressed);

        var withCall = original.withToolExecutionRequest("Tool 'search': stop", EXEC);

        assertThat(withCall)
                .isNotSameAs(original)
                .hasMessage("Tool 'search': stop")
                .hasCause(cause)
                .returns(Optional.of(EXEC), ToolInputGuardrailException::toolExecutionRequest)
                .returns(original.getStackTrace(), Throwable::getStackTrace)
                .satisfies(exception -> assertThat(exception.getSuppressed()).containsExactly(suppressed));
        assertThat(original.toolExecutionRequest()).isEmpty();
    }

    @Test
    void output_exception_with_a_call_is_a_copy_with_the_same_cause_stack_trace_and_suppressed() {
        var cause = new IllegalStateException("cause");
        var suppressed = new IllegalArgumentException("suppressed");
        var original = new ToolOutputGuardrailException("stop", cause);
        original.addSuppressed(suppressed);

        var withCall = original.withToolExecutionRequest("Tool 'search': stop", EXEC);

        assertThat(withCall)
                .isNotSameAs(original)
                .hasMessage("Tool 'search': stop")
                .hasCause(cause)
                .returns(Optional.of(EXEC), ToolOutputGuardrailException::toolExecutionRequest)
                .returns(original.getStackTrace(), Throwable::getStackTrace)
                .satisfies(exception -> assertThat(exception.getSuppressed()).containsExactly(suppressed));
    }

    @Test
    void input_throwing_guardrail_is_wrapped() {
        ToolInputGuardrail boom = r -> {
            throw new IllegalArgumentException("boom");
        };

        assertThatThrownBy(() -> input(boom).execute(inputRequest()))
                .isExactlyInstanceOf(ToolInputGuardrailException.class)
                .hasMessage("Tool 'search': boom");
    }

    @Test
    void input_arguments_error_of_a_guardrail_is_thrown_as_is_and_stops_the_chain() {
        var calls = new AtomicInteger();
        ToolInputGuardrail parsing = r -> {
            r.argumentsAsMap();
            return ToolInputGuardrailResult.success();
        };
        ToolInputGuardrail never = r -> {
            calls.incrementAndGet();
            return ToolInputGuardrailResult.success();
        };

        assertThatThrownBy(() -> input(parsing, never).execute(malformedInputRequest()))
                .isExactlyInstanceOf(ToolArgumentsException.class)
                .hasMessageStartingWith("Tool arguments are not a valid JSON object");
        assertThat(calls).hasValue(0);
    }

    @Test
    void input_async_arguments_error_of_a_guardrail_fails_the_future_as_is() {
        var calls = new AtomicInteger();
        ToolInputGuardrail parsing = r -> {
            r.argumentsAsMap();
            return ToolInputGuardrailResult.success();
        };
        ToolInputGuardrail never = r -> {
            calls.incrementAndGet();
            return ToolInputGuardrailResult.success();
        };

        assertThat(rootOf(input(async(parsing), async(never)).executeAsync(malformedInputRequest())))
                .isExactlyInstanceOf(ToolArgumentsException.class);
        assertThat(calls).hasValue(0);
    }

    @Test
    void output_arguments_error_of_a_guardrail_is_a_fatal_failure() {
        ToolOutputGuardrail throwing = r -> {
            throw new ToolArgumentsException("bad arguments");
        };

        assertThatThrownBy(() -> output(throwing).execute(outputRequest(false, TextContent.from("x"))))
                .isExactlyInstanceOf(ToolOutputGuardrailException.class)
                .hasCauseExactlyInstanceOf(ToolArgumentsException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "[1,2]", "42", "null", "", "{\"q\":\"a\"} {\"q\":\"b\"}", "{\"q\":\"}\"} x"})
    void input_rewrite_that_is_not_a_json_object_is_a_fatal_failure_and_stops_the_chain(String rewritten) {
        var calls = new AtomicInteger();
        ToolInputGuardrail rewrite = r -> ToolInputGuardrailResult.successWith(rewritten);
        ToolInputGuardrail never = r -> {
            calls.incrementAndGet();
            return ToolInputGuardrailResult.success();
        };

        assertThatThrownBy(() -> input(rewrite, never).execute(inputRequest()))
                .isExactlyInstanceOf(ToolInputGuardrailException.class)
                .hasMessageContaining("not a JSON object")
                .hasMessageStartingWith("Tool 'search': ")
                .asInstanceOf(InstanceOfAssertFactories.type(ToolInputGuardrailException.class))
                .returns(Optional.of(EXEC), ToolInputGuardrailException::toolExecutionRequest);
        assertThat(calls).hasValue(0);
    }

    @Test
    void input_async_rewrite_that_is_not_a_json_object_fails_the_future() {
        ToolInputGuardrail rewrite = r -> ToolInputGuardrailResult.successWith("not json");

        assertThat(rootOf(input(async(rewrite)).executeAsync(inputRequest())))
                .isExactlyInstanceOf(ToolInputGuardrailException.class)
                .hasMessageContaining("not a JSON object");
    }

    @ParameterizedTest
    @ValueSource(strings = {" {\"q\":\"a}\\\"[\"} ", "{\"q\":{\"r\":[1,{}]}}\n"})
    void input_rewrite_to_one_json_object_with_braces_in_strings_or_nested_values_is_valid(String rewritten) {
        ToolInputGuardrail rewrite = r -> ToolInputGuardrailResult.successWith(rewritten);

        assertThat(input(rewrite).execute(inputRequest()).isSuccess()).isTrue();
    }

    @Test
    void input_rewrite_to_an_empty_json_object_is_valid() {
        ToolInputGuardrail rewrite = r -> ToolInputGuardrailResult.successWith("{}");

        assertThat(input(rewrite).execute(inputRequest()))
                .returns(true, ToolInputGuardrailResult::isSuccess)
                .returns("{}", ToolInputGuardrailResult::successfulText);
    }

    @Test
    void input_null_guardrails_are_skipped() {
        var executor = ToolInputGuardrailExecutor.builder()
                .guardrails(Arrays.asList(null, (ToolInputGuardrail) r -> ToolInputGuardrailResult.success()))
                .build();

        assertThat(executor.execute(inputRequest()).isSuccess()).isTrue();
    }

    @Test
    void input_async_matches_sync() throws Exception {
        ToolInputGuardrail rewrite = r -> ToolInputGuardrailResult.successWith("{}");
        ToolInputGuardrail f1 = r -> new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("one"), false);
        ToolInputGuardrail f2 = r -> new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("two"), false);

        var rewritten = input(async(rewrite)).executeAsync(inputRequest()).get();
        var failed = input(async(f1), async(f2)).executeAsync(inputRequest()).get();

        assertThat(rewritten.successfulText()).isEqualTo("{}");
        assertThat(failed.isFatal()).isFalse();
        assertThat(failed.failureMessage()).isEqualTo("one\ntwo");
    }

    @Test
    void input_async_fatal_fails_the_future_with_the_tool_exception() {
        var calls = new AtomicInteger();
        ToolInputGuardrail fatal =
                r -> new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("stop"), true);
        ToolInputGuardrail never = r -> {
            calls.incrementAndGet();
            return ToolInputGuardrailResult.success();
        };

        var future = input(async(fatal), async(never)).executeAsync(inputRequest());

        assertThat(rootOf(future)).isExactlyInstanceOf(ToolInputGuardrailException.class);
        assertThat(calls).hasValue(0);
    }

    @Test
    void input_async_throwing_guardrail_fails_the_future_with_the_tool_exception() {
        ToolInputGuardrail boom = r -> {
            throw new IllegalStateException("boom");
        };

        assertThat(rootOf(input(async(boom)).executeAsync(inputRequest())))
                .isExactlyInstanceOf(ToolInputGuardrailException.class);
    }

    @Test
    void input_async_cancellation_aborts_the_in_flight_validation() {
        var pending = new CompletableFuture<ToolInputGuardrailResult>();
        var guardrail = new ToolInputGuardrail() {
            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                return pending;
            }
        };

        var future = input(guardrail).executeAsync(inputRequest());
        assertThat(pending).isNotDone();

        future.cancel(true);

        assertThat(pending).isCancelled();
    }

    @Test
    void input_events_are_fired_once_per_guardrail_with_the_input_event_class() {
        var inputEvents = new ArrayList<ToolInputGuardrailExecutedEvent>();
        var outputEvents = new ArrayList<ToolOutputGuardrailExecutedEvent>();
        registrar.register((ToolInputGuardrailExecutedListener) inputEvents::add);
        registrar.register((ToolOutputGuardrailExecutedListener) outputEvents::add);
        ToolInputGuardrail a = r -> ToolInputGuardrailResult.success();
        ToolInputGuardrail b = r -> new ToolInputGuardrailResult(new ToolInputGuardrailResult.Failure("no"), false);

        input(a, b).execute(inputRequest());

        assertThat(inputEvents).hasSize(2);
        assertThat(inputEvents.get(0).result().isSuccess()).isTrue();
        assertThat(inputEvents.get(1).result().isSuccess()).isFalse();
        assertThat(outputEvents).isEmpty();
    }

    // ---------- output ----------

    @Test
    void output_builder_works() {
        ToolOutputGuardrail g = r -> ToolOutputGuardrailResult.success();
        var executor = ToolOutputGuardrailExecutor.builder()
                .config(ToolOutputGuardrailsConfig.builder().build())
                .guardrails(g)
                .build();

        assertThat(executor.guardrails()).containsExactly(g);
    }

    @Test
    void output_text_rewrite_followed_by_plain_success_is_kept() {
        ToolOutputGuardrail rewrite = r -> ToolOutputGuardrailResult.successWith("clean");
        ToolOutputGuardrail ok = r -> ToolOutputGuardrailResult.success();
        var request = outputRequest(false, new TextContent("dirty"));

        var result = output(rewrite, ok).execute(request);

        assertThat(result.hasRewrittenResult()).isTrue();
        assertThat(result.rewrittenContents(request)).containsExactly(new TextContent("clean"));
        assertThat(result.rewrittenIsError(request)).isFalse();
    }

    @Test
    void output_contents_rewrite_followed_by_plain_success_is_kept_with_the_error_flag() {
        ToolOutputGuardrail rewrite =
                r -> ToolOutputGuardrailResult.successWith(List.of(new TextContent("blocked")), true);
        ToolOutputGuardrail ok = r -> ToolOutputGuardrailResult.success();
        var request = outputRequest(false, new TextContent("dirty"), IMAGE);

        var result = output(rewrite, ok).execute(request);

        assertThat(result.hasRewrittenContents()).isTrue();
        assertThat(result.rewrittenContents(request)).containsExactly(new TextContent("blocked"));
        assertThat(result.rewrittenIsError(request)).isTrue();
    }

    @Test
    void output_contents_rewrite_is_visible_to_the_next_guardrail() {
        var seen = new ArrayList<Boolean>();
        var seenContents = new ArrayList<List<Content>>();
        ToolOutputGuardrail rewrite =
                r -> ToolOutputGuardrailResult.successWith(List.of(new TextContent("x"), IMAGE), true);
        ToolOutputGuardrail spy = r -> {
            seen.add(r.isError());
            seenContents.add(r.resultContents());
            return ToolOutputGuardrailResult.success();
        };

        output(rewrite, spy).execute(outputRequest(false, new TextContent("dirty")));

        assertThat(seen).containsExactly(true);
        assertThat(seenContents.get(0)).containsExactly(new TextContent("x"), IMAGE);
    }

    @Test
    void output_text_rewrite_after_contents_rewrite_keeps_other_contents_and_error_flag() {
        ToolOutputGuardrail contents =
                r -> ToolOutputGuardrailResult.successWith(List.of(new TextContent("a"), IMAGE), true);
        ToolOutputGuardrail text = r -> ToolOutputGuardrailResult.successWith("b");
        var request = outputRequest(false, new TextContent("dirty"));

        var result = output(contents, text).execute(request);

        assertThat(result.rewrittenContents(request)).containsExactly(new TextContent("b"), IMAGE);
        assertThat(result.rewrittenIsError(request)).isTrue();
        assertThat(result.successfulText()).isEqualTo("b");
    }

    @Test
    void output_contents_rewrite_after_text_rewrite_wins() {
        ToolOutputGuardrail text = r -> ToolOutputGuardrailResult.successWith("a");
        ToolOutputGuardrail contents = r -> ToolOutputGuardrailResult.successWith(List.of(new TextContent("b")), true);
        var request = outputRequest(false, new TextContent("dirty"));

        var result = output(text, contents).execute(request);

        assertThat(result.rewrittenContents(request)).containsExactly(new TextContent("b"));
        assertThat(result.rewrittenIsError(request)).isTrue();
    }

    @Test
    void output_error_flag_can_be_flipped_to_success() {
        ToolOutputGuardrail flip = r -> ToolOutputGuardrailResult.successWith(List.of(new TextContent("fine")), false);
        var request = outputRequest(true, new TextContent("err"));

        var result = output(flip).execute(request);

        assertThat(result.rewrittenIsError(request)).isFalse();
    }

    @Test
    void output_guardrails_see_error_results() {
        var seen = new ArrayList<Boolean>();
        ToolOutputGuardrail spy = r -> {
            seen.add(r.isError());
            return ToolOutputGuardrailResult.success();
        };

        output(spy).execute(outputRequest(true, new TextContent("err")));

        assertThat(seen).containsExactly(true);
    }

    @Test
    void output_non_fatal_failures_are_aggregated_without_throwing_and_chain_continues() {
        var calls = new AtomicInteger();
        ToolOutputGuardrail f1 = r -> {
            calls.incrementAndGet();
            return new ToolOutputGuardrailResult(new ToolOutputGuardrailResult.Failure("one"), false);
        };
        ToolOutputGuardrail f2 = r -> {
            calls.incrementAndGet();
            return new ToolOutputGuardrailResult(new ToolOutputGuardrailResult.Failure("two"), false);
        };

        var result = output(f1, f2).execute(outputRequest(false, new TextContent("x")));

        assertThat(calls).hasValue(2);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.failureMessage()).isEqualTo("one\ntwo");
    }

    @Test
    void output_stop_on_first_failure_skips_later_guardrails() {
        var calls = new AtomicInteger();
        ToolOutputGuardrail f1 = r -> {
            calls.incrementAndGet();
            return new ToolOutputGuardrailResult(new ToolOutputGuardrailResult.Failure("one"), false);
        };
        ToolOutputGuardrail f2 = r -> {
            calls.incrementAndGet();
            return new ToolOutputGuardrailResult(new ToolOutputGuardrailResult.Failure("two"), false);
        };

        var result = outputStoppingOnFirstFailure(f1, f2).execute(outputRequest(false, new TextContent("x")));

        assertThat(calls).hasValue(1);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.failureMessage()).isEqualTo("one");
    }

    @Test
    void output_async_stop_on_first_failure_skips_later_guardrails() throws Exception {
        var calls = new AtomicInteger();
        ToolOutputGuardrail f1 = r -> {
            calls.incrementAndGet();
            return new ToolOutputGuardrailResult(new ToolOutputGuardrailResult.Failure("one"), false);
        };
        ToolOutputGuardrail f2 = r -> {
            calls.incrementAndGet();
            return new ToolOutputGuardrailResult(new ToolOutputGuardrailResult.Failure("two"), false);
        };

        var result = outputStoppingOnFirstFailure(async(f1), async(f2))
                .executeAsync(outputRequest(false, new TextContent("x")))
                .get();

        assertThat(calls).hasValue(1);
        assertThat(result.failureMessage()).isEqualTo("one");
    }

    @Test
    void output_failure_after_rewrite_is_a_failure() {
        ToolOutputGuardrail rewrite = r -> ToolOutputGuardrailResult.successWith("clean");
        ToolOutputGuardrail fail =
                r -> new ToolOutputGuardrailResult(new ToolOutputGuardrailResult.Failure("no"), false);

        var result = output(rewrite, fail).execute(outputRequest(false, new TextContent("x")));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.failureMessage()).isEqualTo("no");
    }

    @Test
    void output_fatal_throws_and_short_circuits() {
        var calls = new AtomicInteger();
        ToolOutputGuardrail fatal =
                r -> new ToolOutputGuardrailResult(new ToolOutputGuardrailResult.Failure("stop"), true);
        ToolOutputGuardrail never = r -> {
            calls.incrementAndGet();
            return ToolOutputGuardrailResult.success();
        };

        assertThatThrownBy(() -> output(fatal, never).execute(outputRequest(false, new TextContent("x"))))
                .isExactlyInstanceOf(ToolOutputGuardrailException.class);
        assertThat(calls).hasValue(0);
    }

    @Test
    void output_throwing_guardrail_is_wrapped() {
        ToolOutputGuardrail boom = r -> {
            throw new IllegalStateException("boom");
        };

        assertThatThrownBy(() -> output(boom).execute(outputRequest(false, new TextContent("x"))))
                .isExactlyInstanceOf(ToolOutputGuardrailException.class);
    }

    @Test
    void output_async_matches_sync_for_rewrites_and_failures() throws Exception {
        ToolOutputGuardrail contents =
                r -> ToolOutputGuardrailResult.successWith(List.of(new TextContent("a"), IMAGE), true);
        ToolOutputGuardrail text = r -> ToolOutputGuardrailResult.successWith("b");
        ToolOutputGuardrail ok = r -> ToolOutputGuardrailResult.success();
        ToolOutputGuardrail f1 =
                r -> new ToolOutputGuardrailResult(new ToolOutputGuardrailResult.Failure("one"), false);
        ToolOutputGuardrail f2 =
                r -> new ToolOutputGuardrailResult(new ToolOutputGuardrailResult.Failure("two"), false);
        var request = outputRequest(false, new TextContent("dirty"));

        var rewritten = output(async(contents), async(text), async(ok))
                .executeAsync(request)
                .get();
        var failed = output(async(f1), async(f2)).executeAsync(request).get();

        assertThat(rewritten.rewrittenContents(request)).containsExactly(new TextContent("b"), IMAGE);
        assertThat(rewritten.rewrittenIsError(request)).isTrue();
        assertThat(failed.failureMessage()).isEqualTo("one\ntwo");
    }

    @Test
    void output_async_fatal_fails_the_future_and_short_circuits() {
        var calls = new AtomicInteger();
        ToolOutputGuardrail fatal =
                r -> new ToolOutputGuardrailResult(new ToolOutputGuardrailResult.Failure("stop"), true);
        ToolOutputGuardrail never = r -> {
            calls.incrementAndGet();
            return ToolOutputGuardrailResult.success();
        };

        var future = output(async(fatal), async(never)).executeAsync(outputRequest(false, new TextContent("x")));

        assertThat(rootOf(future)).isExactlyInstanceOf(ToolOutputGuardrailException.class);
        assertThat(calls).hasValue(0);
    }

    @Test
    void output_async_cancellation_aborts_the_in_flight_validation() {
        var pending = new CompletableFuture<ToolOutputGuardrailResult>();
        var guardrail = new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
                return pending;
            }
        };

        var future = output(guardrail).executeAsync(outputRequest(false, new TextContent("x")));
        future.cancel(true);

        assertThat(pending).isCancelled();
    }

    @Test
    void output_events_are_fired_once_per_guardrail_with_the_output_event_class() {
        var inputEvents = new ArrayList<ToolInputGuardrailExecutedEvent>();
        var outputEvents = new ArrayList<ToolOutputGuardrailExecutedEvent>();
        registrar.register((ToolInputGuardrailExecutedListener) inputEvents::add);
        registrar.register((ToolOutputGuardrailExecutedListener) outputEvents::add);
        ToolOutputGuardrail a = r -> ToolOutputGuardrailResult.success();
        ToolOutputGuardrail b = r -> ToolOutputGuardrailResult.successWith("c");

        output(a, b).execute(outputRequest(false, new TextContent("x")));

        assertThat(outputEvents).hasSize(2);
        assertThat(inputEvents).isEmpty();
    }

    @Test
    void failure_message_is_empty_without_failures() {
        assertThat(ToolInputGuardrailResult.success().failureMessage()).isEmpty();
        assertThat(ToolOutputGuardrailResult.success().failureMessage()).isEmpty();
    }
}
