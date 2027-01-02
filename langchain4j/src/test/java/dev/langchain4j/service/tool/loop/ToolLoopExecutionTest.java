package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE;
import static dev.langchain4j.service.tool.loop.ScriptedModel.ANSWER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.USER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.WEATHER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.createMemoryWithUserMessage;
import static dev.langchain4j.service.tool.loop.ScriptedModel.responseWithToolCalls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.scriptedTool;
import static dev.langchain4j.service.tool.loop.ScriptedModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.exception.LlmVisibleToolExecutionException;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailException;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.observability.api.event.ToolInputGuardrailExecutedEvent;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.observability.api.listener.ToolInputGuardrailExecutedListener;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedInput;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedOutput;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@ParameterizedClass
@MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#executionProfiles")
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolLoopExecutionTest {

    @Parameter
    ToolLoopExecutionProfile profile;

    private final ToolLoopRunner runner = ToolLoopRunner.instance();
    private final AiServiceListenerRegistrar registrar = AiServiceListenerRegistrar.newInstance();
    private final List<ToolExecutedEvent> events = new ArrayList<>();
    private final ToolLoopConfig.Builder config = ToolLoopConfig.builder()
            .eventListenerRegistrar(registrar)
            .toolGuardrailService(
                    ToolGuardrailService.builder(ToolLoopExecutionTest.class).build());

    @BeforeEach
    void registerToolExecutionListener() {
        registrar.register((ToolExecutedEventListener) events::add);
    }

    @Test
    void input_and_output_rewrites_reach_the_tool_observers_result_events_and_model() {
        var response = responseWithToolCalls(toolCall("1", "weather"));
        var model = new ScriptedModel(response, ANSWER);
        var guardrailEvents = new ArrayList<ToolInputGuardrailExecutedEvent>();
        registrar.register((ToolInputGuardrailExecutedListener) guardrailEvents::add);
        var params = GuardrailRequestParams.builder()
                .variables(Map.of())
                .userMessageTemplate("forecast")
                .invocationContext(model.invocation)
                .build();
        var guarded = scriptedTool("weather", (call, id) -> call.arguments()).toBuilder()
                .toolInputGuardrails((ScriptedInput) input -> {
                    assertThat(input.requestParams().userMessageTemplate()).isEqualTo("forecast");
                    return ToolInputGuardrailResult.successWith("{\"city\":\"Boston\"}");
                })
                .toolOutputGuardrails((ScriptedOutput) output -> {
                    assertThat(output.text()).isEqualTo("{\"city\":\"Boston\"}");
                    return ToolOutputGuardrailResult.successWith("sanitized");
                })
                .build();
        var reported = new ArrayList<ToolExecution>();
        var request = model.requestBuilder(config.build(), profile)
                .staticToolResolver(() -> List.of(guarded))
                .guardrailRequestParams(params)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onBeforeToolExecution(BeforeToolExecution execution) {
                        assertThat(execution.request().arguments()).isEqualTo("{}");
                    }

                    @Override
                    public void onToolExecuted(ToolExecution execution) {
                        reported.add(execution);
                    }
                })
                .build();

        var result = runner.run(request).join();

        assertThat(guardrailEvents).hasSize(1);
        assertThat(events)
                .singleElement()
                .returns("sanitized", ToolExecutedEvent::resultText)
                .returns("{\"city\":\"Boston\"}", event -> event.request().arguments());
        assertThat(reported).hasSize(1);
        assertThat(result.toolExecutions()).hasSize(1);
        assertThat(List.of(reported, result.toolExecutions()))
                .flatExtracting(list -> list)
                .allSatisfy(execution -> assertThat(execution)
                        .returns("sanitized", ToolExecution::result)
                        .returns(true, ToolExecution::isResultReplaced)
                        .returns(false, ToolExecution::hasFailed)
                        .returns("{\"city\":\"Boston\"}", e -> e.request().arguments()));
        assertThat(model.requests.get(1).messages())
                .startsWith(USER, response.aiMessage())
                .last()
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        message -> assertThat(message.text()).isEqualTo("sanitized"));
    }

    @ParameterizedTest(name = "dynamic provider = {0}, input guardrail = {1}")
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void without_a_guardrail_service_a_guarded_tool_fails_the_run_before_the_model_is_called(
            boolean isDynamic, boolean isInput) {
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "weather")), ANSWER);
        var guarded = guardedTool("weather", isInput);
        var requestBuilder =
                model.requestBuilder(config.toolGuardrailService(null).build(), profile);
        if (isDynamic) {
            requestBuilder
                    .staticToolResolver(List::of)
                    .dynamicToolProviders(List.of(input -> new ToolProviderResult(List.of(guarded))));
        } else {
            requestBuilder.staticToolResolver(() -> List.of(guarded));
        }

        var result = runner.run(requestBuilder.build());

        assertMissingGuardrailService(result, "weather");
        assertThat(model.requests).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void without_a_guardrail_service_a_guarded_tool_added_between_rounds_fails_the_run() {
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "weather")), ANSWER);
        var guarded = guardedTool("late", false);
        var request = model.requestBuilder(config.toolGuardrailService(null).build(), profile)
                .dynamicToolProviders(
                        List.of(input -> new ToolProviderResult(events.isEmpty() ? List.of() : List.of(guarded))))
                .build();

        var result = runner.run(request);

        assertMissingGuardrailService(result, "late");
        assertThat(model.requests).hasSize(1);
        assertThat(events).singleElement().returns("rain", ToolExecutedEvent::resultText);
    }

    private static AiServiceTool guardedTool(String name, boolean isInput) {
        var builder = ScriptedModel.scriptedTool(name, (call, id) -> "raw").toBuilder();
        return (isInput
                        ? builder.toolInputGuardrails((ScriptedInput) input -> ToolInputGuardrailResult.success())
                        : builder.toolOutputGuardrails((ScriptedOutput) output -> ToolOutputGuardrailResult.success()))
                .build();
    }

    private static void assertMissingGuardrailService(CompletableFuture<ToolLoopResult> result, String toolName) {
        assertThatThrownBy(result::join)
                .cause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContainingAll("'%s'".formatted(toolName), "toolGuardrailService");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nonfatal_guardrail_errors_go_to_the_model_and_only_output_rejections_replace_results(boolean input) {
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "weather")), ANSWER);
        var executions = new AtomicInteger();
        var builder = scriptedTool("weather", (call, id) -> {
                    executions.incrementAndGet();
                    return "rain";
                })
                .toBuilder()
                .returnBehavior(IMMEDIATE);
        if (input) {
            ToolInputGuardrail guardrail = request -> ToolInputGuardrailResult.success();
            builder.toolInputGuardrails((ScriptedInput) request -> guardrail.failure("blocked"));
        } else {
            ToolOutputGuardrail guardrail = request -> ToolOutputGuardrailResult.success();
            builder.toolOutputGuardrails((ScriptedOutput) request -> guardrail.failure("blocked"));
        }
        var request = model.requestBuilder(config.build(), profile)
                .staticToolResolver(() -> List.of(builder.build()))
                .build();

        var result = runner.run(request).join();

        assertThat(executions).hasValue(input ? 0 : 1);
        assertThat(result.toolExecutions())
                .singleElement()
                .returns(true, ToolExecution::hasFailed)
                .returns(!input, ToolExecution::isResultReplaced);
        assertThat(model.requests.get(1).messages())
                .last()
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        message -> assertThat(message)
                                .returns(true, ToolExecutionResultMessage::isError)
                                .returns("blocked", ToolExecutionResultMessage::text));
    }

    @Test
    void fatal_guardrail_failure_bypasses_the_error_handler_and_stops_the_model() {
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "weather")));
        ToolOutputGuardrail guardrail = request -> ToolOutputGuardrailResult.success();
        var guarded = WEATHER.toBuilder()
                .toolOutputGuardrails((ScriptedOutput) output -> guardrail.fatal("stop"))
                .build();
        config.executionErrorHandler((error, context) -> {
            throw new AssertionError("Unexpected tool error handler");
        });
        var request = model.requestBuilder(config.build(), profile)
                .staticToolResolver(() -> List.of(guarded))
                .build();

        assertThatThrownBy(() -> runner.run(request).join()).cause().isInstanceOf(ToolOutputGuardrailException.class);
        assertThat(model.requests).hasSize(1);
        assertThat(events).singleElement().returns(true, ToolExecutedEvent::isError);
    }

    @Test
    void default_execution_handler_fails_only_async_invocations_for_unexpected_errors() {
        var error = new IllegalStateException("unavailable");
        assertDefaultToolErrorHandling(error, profile == ToolLoopExecutionProfile.async(), error);
    }

    @Test
    void default_arguments_handler_sends_the_error_to_the_model_only_on_async() {
        var cause = new IllegalArgumentException("missing city");
        assertDefaultToolErrorHandling(
                new ToolArgumentsException(cause), profile != ToolLoopExecutionProfile.async(), cause);
    }

    @Test
    void default_execution_handler_sends_only_the_authored_message_for_visible_errors() {
        var error = new LlmVisibleToolExecutionException("unknown city", new IllegalArgumentException("internal"));
        assertDefaultToolErrorHandling(error, false, error);
    }

    private void assertDefaultToolErrorHandling(RuntimeException error, boolean shouldFail, Throwable expected) {
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "weather")), ANSWER);
        var weather = scriptedTool("weather", (call, id) -> {
            throw error;
        });
        var request = model.requestBuilder(config.build(), profile)
                .staticToolResolver(() -> List.of(weather))
                .build();

        var result = runner.run(request);

        if (shouldFail) {
            assertThatThrownBy(result::join).cause().isSameAs(expected);
            assertThat(model.requests).hasSize(1);
        } else {
            assertThat(result.join()).isInstanceOf(ToolLoopResult.Completed.class);
            assertThat(model.requests.get(1).messages())
                    .last()
                    .isInstanceOfSatisfying(
                            ToolExecutionResultMessage.class,
                            message -> assertThat(message)
                                    .returns(true, ToolExecutionResultMessage::isError)
                                    .returns(expected.getMessage(), ToolExecutionResultMessage::text));
        }
    }

    @Test
    void reports_handled_errors_and_unknown_tools_in_call_order_and_continues_after_errors() {
        var model = new ScriptedModel(
                responseWithToolCalls(toolCall("1", "badArgs"), toolCall("2", "offline"), toolCall("3", "missing")),
                ANSWER);
        var badArgs = scriptedTool("badArgs", (call, id) -> {
            throw new ToolArgumentsException("invalid");
        });
        var offline = scriptedTool("offline", (call, id) -> {
            throw new IllegalStateException("unavailable");
        });
        var errors = new ArrayList<InvocationContext>();
        config.argumentsErrorHandler((error, context) -> ToolErrorHandlerResult.text("check arguments"))
                .executionErrorHandler((error, context) -> ToolErrorHandlerResult.text("retry later"))
                .unknownToolHandler(call -> ToolExecutionResultMessage.from(call, "unknown"))
                .toolExecutionObserver(new ToolExecutionObserver() {
                    @Override
                    public void onToolExecutionError(InvocationContext context) {
                        errors.add(context);
                    }
                });
        var request = model.requestBuilder(config.build(), profile)
                .staticToolResolver(() -> List.of(badArgs, offline))
                .build();

        var result = runner.run(request).join();

        assertThat(errors).containsExactly(model.invocation);
        assertThat(result.toolExecutions())
                .allSatisfy(
                        execution -> assertThat(execution.isResultReplaced()).isFalse())
                .extracting(ToolExecution::result)
                .containsExactly("check arguments", "retry later", "unknown");
        assertThat(events)
                .extracting(ToolExecutedEvent::resultText)
                .containsExactly("check arguments", "retry later", "unknown");
        assertThat(events).extracting(ToolExecutedEvent::isError).containsExactly(true, true, false);
        assertThat(model.requests.get(1).messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::text)
                .containsExactly("check arguments", "retry later", "unknown");
    }

    @Test
    void a_throwing_error_handler_preserves_the_failure_and_reports_it_to_listeners() {
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "weather")));
        var failure = new IllegalStateException("handler failed");
        config.executionErrorHandler((error, context) -> {
            throw failure;
        });
        var request = model.requestBuilder(config.build(), profile)
                .staticToolResolver(() -> List.of(scriptedTool("weather", (call, id) -> {
                    throw new IllegalArgumentException("offline");
                })))
                .build();

        assertThatThrownBy(() -> runner.run(request).join()).cause().isSameAs(failure);
        assertThat(events)
                .singleElement()
                .returns(true, ToolExecutedEvent::isError)
                .extracting(ToolExecutedEvent::resultText)
                .asString()
                .contains("handler failed");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void a_throwing_callback_stops_sequential_calls_and_settles_all_dispatched_calls(boolean before) {
        var failure = new IllegalStateException("callback failed");
        var response = responseWithToolCalls(toolCall("1", "weather"), toolCall("2", "weather"));
        var model = new ScriptedModel(response);
        var memory = createMemoryWithUserMessage();
        var executed = new CopyOnWriteArrayList<String>();
        var weather = scriptedTool("weather", (call, id) -> {
            executed.add(call.id());
            return "rain";
        });
        var request = model.requestBuilder(config.build(), profile)
                .chatMemory(memory)
                .staticToolResolver(() -> List.of(weather))
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onBeforeToolExecution(BeforeToolExecution execution) {
                        if (before) {
                            throw failure;
                        }
                    }

                    @Override
                    public void onToolExecuted(ToolExecution execution) {
                        throw failure;
                    }
                })
                .build();

        assertThatThrownBy(() -> runner.run(request).join()).cause().isSameAs(failure);
        var dispatched = (profile == ToolLoopExecutionProfile.async()) ? List.of("1", "2") : List.of("1");
        assertThat(executed).containsExactlyInAnyOrderElementsOf(before ? List.of() : dispatched);
        assertThat(events)
                .hasSize(dispatched.size())
                .allSatisfy(event -> assertThat(event)
                        .returns(true, ToolExecutedEvent::isError)
                        .extracting(ToolExecutedEvent::resultText)
                        .asString()
                        .contains("callback failed"));
        assertThat(memory.messages())
                .hasSize(4)
                .startsWith(USER, response.aiMessage())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id)
                .containsExactly("1", "2");
    }
}
