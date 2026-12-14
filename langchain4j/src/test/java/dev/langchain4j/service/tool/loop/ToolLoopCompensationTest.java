package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.observability.api.event.CompensationReason.TOOL_EXECUTION_FAILED;
import static dev.langchain4j.observability.api.event.CompensationReason.TOOL_INPUT_GUARDRAIL_FAILED;
import static dev.langchain4j.observability.api.event.CompensationReason.TOOL_OUTPUT_GUARDRAIL_FAILED;
import static dev.langchain4j.service.tool.loop.ScriptedModel.ANSWER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.USER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.call;
import static dev.langchain4j.service.tool.loop.ScriptedModel.calls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.tool;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailException;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.ToolCompensatedEvent;
import dev.langchain4j.observability.api.listener.ToolCompensatedEventListener;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.CompensatedToolExecution;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedApprover;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedInput;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedOutput;
import dev.langchain4j.service.tool.loop.ScriptedModel.ScriptedPolicy;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolCallApproverDecision;
import dev.langchain4j.service.tool.policy.ToolCallApproverResult;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@ParameterizedClass
@MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#profiles")
class ToolLoopCompensationTest {

    @Parameter
    ToolLoopExecutionProfile profile;

    private final ToolLoopRunner runner = ToolLoopRunner.instance();
    private final MessageWindowChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
    private final List<String> events = new ArrayList<>();
    private final List<ToolCompensatedEvent> reported = new ArrayList<>();
    private final List<CompensatedToolExecution> compensated = new ArrayList<>();
    private final List<Registration> registrations = new ArrayList<>();
    private final ToolLoopConfig.Builder config = ToolLoopConfig.builder()
            .compensateOnToolErrors(true)
            .executionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm())
            .toolGuardrailService(
                    ToolGuardrailService.builder(ToolLoopCompensationTest.class).build());
    private final IllegalStateException failure = new IllegalStateException("unavailable");
    private final AiServiceTool failing = tool("fail", (call, id) -> {
                throw failure;
            })
            .toBuilder()
            .compensatingAction(ToolCompensatingAction.from(execution -> events.add("unexpected undo")))
            .build();

    ToolLoopCompensationTest() {
        memory.add(USER);
        var registrar = AiServiceListenerRegistrar.newInstance();
        registrar.register((ToolCompensatedEventListener) reported::add);
        config.eventListenerRegistrar(registrar);
    }

    private ToolLoopRequest.Builder request(ScriptedModel model, AiServiceTool... tools) {
        config.toolExecutionObserver(new ToolExecutionObserver() {
            @Override
            public void onCompensableToolExecution(ToolExecution execution, ToolCompensatingAction action) {
                registrations.add(new Registration(execution, action));
                events.add("register %s".formatted(execution.result()));
            }

            @Override
            public void onToolExecutionError(InvocationContext context) {
                assertThat(context).isSameAs(model.invocation);
                events.add("error");
            }
        });
        return model.request(config.build(), profile)
                .staticToolResolver(() -> List.of(tools))
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onToolCompensated(CompensatedToolExecution result) {
                        compensated.add(result);
                    }
                });
    }

    private AiServiceTool credit() {
        return tool("credit", (call, id) -> "raw %s".formatted(call.id())).toBuilder()
                .toolOutputGuardrails((ScriptedOutput) output -> ToolOutputGuardrailResult.successWith("redacted"))
                .compensatingAction(ToolCompensatingAction.from(execution -> {
                    assertThat(CurrentInvocation.invocationId())
                            .isEqualTo(execution.invocationContext().invocationId());
                    events.add("undo %s".formatted(execution.result()));
                }))
                .build();
    }

    private static List<String> resultTexts(List<ChatMessage> messages) {
        return messages.stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .map(ToolExecutionResultMessage::text)
                .toList();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void a_handled_error_undoes_current_and_earlier_successes_once_before_the_next_request(boolean withMemory) {
        var model = new ScriptedModel(
                calls(call("1", "credit")),
                calls(call("2", "fail"), call("3", "credit")),
                calls(call("4", "fail")),
                ANSWER);
        var request = request(model, credit(), failing)
                .chatMemory(withMemory ? memory : null)
                .build();

        var result = (ToolLoopResult.Completed) runner.run(request).join();

        assertThat(events)
                .containsExactly("register raw 1", "register raw 3", "error", "undo raw 3", "undo raw 1", "error");
        assertThat(compensated)
                .allSatisfy(event -> assertThat(event)
                        .returns(TOOL_EXECUTION_FAILED, CompensatedToolExecution::reason)
                        .returns(Optional.empty(), CompensatedToolExecution::compensationError)
                        .extracting(CompensatedToolExecution::toolExecution)
                        .returns("redacted", ToolExecution::result)
                        .returns(true, ToolExecution::isResultReplaced))
                .extracting(event -> event.toolExecution().request().id())
                .containsExactly("1", "3");
        assertThat(reported)
                .allSatisfy(event -> assertThat(event)
                        .returns(TOOL_EXECUTION_FAILED, ToolCompensatedEvent::reason)
                        .returns("redacted", ToolCompensatedEvent::resultText)
                        .returns(model.invocation, ToolCompensatedEvent::invocationContext))
                .extracting(event -> event.request().id())
                .containsExactly("1", "3");
        var rewritten = "Tool 'credit' was executed successfully but was rolled back because tool 'fail' failed";
        assertThat(resultTexts(model.requests.get(2).messages())).containsExactly(rewritten, "unavailable", rewritten);
        assertThat(resultTexts(withMemory ? memory.messages() : result.messages()))
                .containsExactly(rewritten, "unavailable", rewritten, "unavailable");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cross_agent_registration_precedes_the_error_and_leaves_rollback_to_the_workflow(boolean rethrow) {
        config.compensateOnToolErrors(false);
        if (rethrow) {
            config.executionErrorHandler(ToolExecutionErrorHandler.failInvocation());
        }
        var model = new ScriptedModel(calls(call("1", "credit"), call("2", "fail")), ANSWER);
        var pending = new CompletableFuture<Void>().orTimeout(5, TimeUnit.SECONDS);
        var credit = credit().toBuilder()
                .compensatingAction(execution -> {
                    events.add("undo %s".formatted(execution.result()));
                    return pending;
                })
                .build();
        var request = request(model, credit, failing).build();

        var result = runner.run(request);

        if (rethrow) {
            assertThatThrownBy(result::join).cause().isSameAs(failure);
        } else {
            assertThat(result.join().toolExecutions())
                    .extracting(ToolExecution::result)
                    .containsExactly("redacted", "unavailable");
        }
        assertThat(events).containsExactly("register raw 1", "error");
        assertThat(registrations)
                .singleElement()
                .extracting(Registration::execution)
                .returns(model.invocation, ToolExecution::invocationContext)
                .returns("raw 1", ToolExecution::result);
        assertThat(reported).isEmpty();
        assertThat(compensated).isEmpty();

        var saved = registrations.get(0);
        var rollback = saved.action().compensate(saved.execution());
        assertThat(rollback).isNotDone();
        pending.complete(null);
        assertThat(rollback).isCompleted();
        assertThat(events).endsWith("undo raw 1");
    }

    @Test
    void a_rethrown_error_preserves_the_cause_and_reports_a_failed_undo_without_stopping_rollback() {
        var undoError = new IllegalArgumentException("private details");
        var debit = tool("debit", (call, id) -> "debited").toBuilder()
                .compensatingAction(execution -> {
                    events.add("undo debit");
                    return CompletableFuture.failedFuture(undoError);
                })
                .build();
        config.executionErrorHandler(ToolExecutionErrorHandler.failInvocation());
        var model = new ScriptedModel(calls(call("1", "credit")), calls(call("2", "debit"), call("3", "fail")));
        var request =
                request(model, credit(), debit, failing).chatMemory(memory).build();

        assertThatThrownBy(() -> runner.run(request).join()).cause().isSameAs(failure);
        assertThat(failure.getSuppressed()).containsExactly(undoError);
        assertThat(events).containsExactly("register raw 1", "register debited", "error", "undo debit", "undo raw 1");
        assertThat(compensated)
                .extracting(CompensatedToolExecution::compensationError)
                .containsExactly(Optional.empty(), Optional.of(undoError));
        assertThat(reported).extracting(ToolCompensatedEvent::compensationError).containsExactly(null, undoError);
        assertThat(resultTexts(memory.messages()))
                .hasSize(3)
                .satisfiesExactly(
                        text -> assertThat(text).contains("was rolled back"),
                        text -> assertThat(text).contains("rollback failed").doesNotContain("private details"),
                        text -> assertThat(text).isEqualTo("Tool 'fail' failed, so the request was stopped"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void a_rethrown_tool_error_respects_the_compensation_flag_without_observers(boolean enabled) {
        config.compensateOnToolErrors(enabled).executionErrorHandler(ToolExecutionErrorHandler.failInvocation());
        var model = new ScriptedModel(calls(call("1", "credit"), call("2", "fail")));
        var request = model.request(config.build(), profile)
                .staticToolResolver(() -> List.of(credit(), failing))
                .chatMemory(memory)
                .build();

        assertThatThrownBy(() -> runner.run(request).join()).cause().isSameAs(failure);

        assertThat(resultTexts(memory.messages())).hasSize(2);
        if (enabled) {
            assertThat(events).containsExactly("undo raw 1");
            assertThat(reported).singleElement().returns(TOOL_EXECUTION_FAILED, ToolCompensatedEvent::reason);
            assertThat(resultTexts(memory.messages())).first().asString().contains("was rolled back");
        } else {
            assertThat(events).isEmpty();
            assertThat(reported).isEmpty();
            assertThat(resultTexts(memory.messages())).first().isEqualTo("redacted");
        }
    }

    @Test
    void a_gatekeeper_failure_leaves_earlier_tools_in_place_without_reporting_a_tool_error() {
        config.gatekeepers(List.of(new ToolRoundGatekeeper() {
            @Override
            public ToolCallResponseVerdict decideOnResponse(ToolCallResponse response) {
                return (response.round() == 2)
                        ? ToolCallResponseVerdict.fail(failure)
                        : ToolCallResponseVerdict.proceed();
            }
        }));
        var model = new ScriptedModel(calls(call("1", "credit")), calls(call("2", "credit")));
        var request = request(model, credit()).chatMemory(memory).build();

        assertThatThrownBy(() -> runner.run(request).join()).cause().isSameAs(failure);

        assertOnlyFirstToolRegistered();
    }

    @Test
    void the_round_limit_leaves_earlier_tools_in_place_without_reporting_a_tool_error() {
        config.maxToolCallingRoundTrips(1);
        var model = new ScriptedModel(calls(call("1", "credit")), calls(call("2", "credit")));
        var request = request(model, credit()).chatMemory(memory).build();

        assertThatThrownBy(() -> runner.run(request).join()).cause().hasMessageContaining("maxToolCallingRoundTrips");

        assertOnlyFirstToolRegistered();
    }

    @Test
    void a_failed_follow_up_model_call_leaves_earlier_tools_in_place_without_reporting_a_tool_error() {
        var model = new ScriptedModel(calls(call("1", "credit")));
        var request = request(model, credit())
                .chatMemory(memory)
                .modelInvoker(input ->
                        model.requests.isEmpty() ? model.invoke(input) : CompletableFuture.failedFuture(failure))
                .build();

        assertThatThrownBy(() -> runner.run(request).join()).cause().isSameAs(failure);

        assertOnlyFirstToolRegistered();
    }

    private void assertOnlyFirstToolRegistered() {
        assertThat(events).containsExactly("register raw 1");
        assertThat(reported).isEmpty();
        assertThat(compensated).isEmpty();
        assertThat(memory.messages()).hasSize(3);
        assertThat(resultTexts(memory.messages())).containsExactly("redacted");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_throwing_intermediate_observer_fails_the_stored_round_and_clears_any_suspension(boolean suspend) {
        var first = calls(call("1", "credit"));
        var second = calls(call("2", "credit"), call("3", "credit"));
        var model = new ScriptedModel(first, second);
        var decision = suspend ? ToolCallApproverDecision.escalate() : ToolCallApproverDecision.approve();
        config.toolCallPolicy((ScriptedPolicy) input -> (input.aiMessage() == first.aiMessage())
                        ? ToolCallPolicyResult.from(ToolCallPolicyDecision.allow())
                        : ToolCallPolicyResult.from(
                                ToolCallPolicyDecision.requireApproval(), ToolCallPolicyDecision.deny("denied")))
                .toolCallApprover((ScriptedApprover) input -> ToolCallApproverResult.from(decision));
        var request = request(model, credit())
                .methodKey("transfer")
                .chatMemory(memory)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onIntermediateResponse(ChatResponse response) {
                        if (response == second) {
                            assertThat(ToolApprovalMarker.suspendedRound(memory.messages())
                                            .isPresent())
                                    .isEqualTo(suspend);
                            throw failure;
                        }
                    }
                })
                .build();

        assertThatThrownBy(() -> runner.run(request).join()).cause().isSameAs(failure);

        assertThat(failure.getSuppressed()).isEmpty();
        assertThat(events).containsExactly("register raw 1", "error", "undo raw 1");
        assertThat(model.requests).hasSize(2);
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).isEmpty();
        assertThat(memory.messages())
                .hasSize(6)
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id)
                .containsExactly("1", "2", "3");
        assertThat(resultTexts(memory.messages()))
                .satisfiesExactly(
                        text -> assertThat(text).contains("was rolled back"),
                        text -> assertThat(text).contains("not executed").doesNotContain(failure.getMessage()),
                        text -> assertThat(text).isEqualTo("denied"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void compensation_observer_failures_preserve_the_primary_error_and_allow_every_report_and_result(boolean rethrow) {
        var model = new ScriptedModel(calls(call("1", "credit"), call("2", "credit"), call("3", "fail")));
        var firstError = new IllegalArgumentException("first report");
        var secondError = new IllegalStateException("second report");
        if (rethrow) {
            config.executionErrorHandler(ToolExecutionErrorHandler.failInvocation());
        }
        var request = request(model, credit(), failing)
                .chatMemory(memory)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onToolCompensated(CompensatedToolExecution execution) {
                        compensated.add(execution);
                        throw (compensated.size() == 1) ? firstError : secondError;
                    }
                })
                .build();

        assertThatThrownBy(() -> runner.run(request).join()).cause().isSameAs(rethrow ? failure : firstError);

        if (rethrow) {
            assertThat(failure.getSuppressed()).containsExactly(firstError, secondError);
        } else {
            assertThat(firstError.getSuppressed()).containsExactly(secondError);
        }
        assertThat(events).containsExactly("register raw 1", "register raw 2", "error", "undo raw 2", "undo raw 1");
        assertThat(compensated)
                .extracting(event -> event.toolExecution().request().id())
                .containsExactly("1", "2");
        assertThat(reported).extracting(event -> event.request().id()).containsExactly("1", "2");
        assertThat(model.requests).hasSize(1);
        assertThat(resultTexts(memory.messages()))
                .satisfiesExactly(
                        text -> assertThat(text).contains("was rolled back"),
                        text -> assertThat(text).contains("was rolled back"),
                        text -> assertThat(text)
                                .isEqualTo(rethrow ? "Tool 'fail' failed, so the request was stopped" : "unavailable"));
    }

    @Test
    void a_virtual_machine_error_during_a_decision_skips_round_failure_handling() {
        var fatal = new StackOverflowError("decision failed");
        var first = calls(call("1", "credit"));
        var model = new ScriptedModel(first, calls(call("2", "credit")));
        config.toolCallPolicy((ScriptedPolicy) input -> {
            if (input.aiMessage() != first.aiMessage()) {
                throw fatal;
            }
            return ToolCallPolicyResult.from(ToolCallPolicyDecision.allow());
        });
        var request = request(model, credit())
                .methodKey("transfer")
                .chatMemory(memory)
                .build();

        assertThatThrownBy(() -> runner.run(request).join()).cause().isSameAs(fatal);

        assertOnlyFirstToolRegistered();
    }

    @Test
    void a_policy_failure_rolls_back_the_previous_round_without_storing_the_undecided_response() {
        var first = calls(call("1", "credit"));
        var model = new ScriptedModel(first, calls(call("2", "credit")));
        config.toolCallPolicy((ScriptedPolicy) input -> {
            if (input.aiMessage() != first.aiMessage()) {
                throw failure;
            }
            return ToolCallPolicyResult.from(ToolCallPolicyDecision.allow());
        });
        var request = request(model, credit())
                .methodKey("transfer")
                .chatMemory(memory)
                .build();

        assertThatThrownBy(() -> runner.run(request).join()).cause().isSameAs(failure);
        assertThat(events).containsExactly("register raw 1", "error", "undo raw 1");
        assertThat(memory.messages()).hasSize(3).startsWith(USER, first.aiMessage());
        assertThat(resultTexts(memory.messages())).singleElement().asString().contains("was rolled back");
        assertThat(compensated).singleElement().returns(TOOL_EXECUTION_FAILED, CompensatedToolExecution::reason);
    }

    @Test
    void input_rejection_compensates_only_the_earlier_execution() {
        ToolInputGuardrail guardrail = input -> ToolInputGuardrailResult.success();
        var blocked = credit().toBuilder()
                .toolInputGuardrails((ScriptedInput) input -> guardrail.failure("denied"))
                .build();
        var payment = tool("payment", (call, id) -> "paid").toBuilder()
                .compensatingAction(ToolCompensatingAction.from(execution -> events.add("undo payment")))
                .build();
        var model = new ScriptedModel(calls(call("1", "payment")), calls(call("2", "credit")), ANSWER);
        var request = request(model, payment, blocked).build();

        var result = (ToolLoopResult.Completed) runner.run(request).join();

        assertThat(events).containsExactly("register paid", "error", "undo payment");
        assertThat(compensated).singleElement().returns(TOOL_INPUT_GUARDRAIL_FAILED, CompensatedToolExecution::reason);
        assertThat(reported).singleElement().returns(TOOL_INPUT_GUARDRAIL_FAILED, ToolCompensatedEvent::reason);
        assertThat(resultTexts(result.messages()))
                .satisfiesExactly(
                        text -> assertThat(text).contains("was rolled back"),
                        text -> assertThat(text).isEqualTo("denied"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void output_rejection_rolls_back_the_original_execution_and_reports_only_the_guarded_result(boolean fatal) {
        ToolOutputGuardrail guardrail = output -> ToolOutputGuardrailResult.success();
        var credit = credit().toBuilder()
                .toolOutputGuardrails(
                        (ScriptedOutput) output -> fatal ? guardrail.fatal("blocked") : guardrail.failure("blocked"))
                .build();
        var model = new ScriptedModel(calls(call("1", "credit")), ANSWER);
        var request = request(model, credit).chatMemory(memory).build();

        var result = runner.run(request);

        if (fatal) {
            assertThatThrownBy(result::join).cause().isInstanceOf(ToolOutputGuardrailException.class);
            assertThat(model.requests).hasSize(1);
        } else {
            assertThat(result.join()).isInstanceOf(ToolLoopResult.Completed.class);
            assertThat(resultTexts(model.requests.get(1).messages())).containsExactly("blocked");
        }
        assertThat(events).containsExactly("register raw 1", "error", "undo raw 1");
        assertThat(compensated)
                .singleElement()
                .returns(TOOL_OUTPUT_GUARDRAIL_FAILED, CompensatedToolExecution::reason)
                .extracting(CompensatedToolExecution::toolExecution)
                .returns(true, ToolExecution::hasFailed)
                .returns(!fatal, ToolExecution::isResultReplaced);
        assertThat(reported)
                .singleElement()
                .returns(TOOL_OUTPUT_GUARDRAIL_FAILED, ToolCompensatedEvent::reason)
                .returns(compensated.get(0).toolExecution().result(), ToolCompensatedEvent::resultText)
                .extracting(ToolCompensatedEvent::resultText)
                .asString()
                .doesNotContain("raw 1");
        assertThat(resultTexts(memory.messages())).singleElement().asString().doesNotContain("raw 1");
    }

    private record Registration(ToolExecution execution, ToolCompensatingAction action) {}
}
