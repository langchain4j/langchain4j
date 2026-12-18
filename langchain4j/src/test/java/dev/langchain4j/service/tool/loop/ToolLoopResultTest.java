package dev.langchain4j.service.tool.loop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.CompensatedToolExecution;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.policy.PendingToolCall;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolLoopResultTest {

    private final InvocationContext context = InvocationContext.builder().build();
    private final ToolExecutionRequest call =
            ToolExecutionRequest.builder().name("weather").build();
    private final ChatResponse tools = ChatResponse.builder()
            .aiMessage(AiMessage.from(call))
            .id("tools")
            .tokenUsage(new TokenUsage(2, 3))
            .build();
    private final ChatResponse answer = ChatResponse.builder()
            .aiMessage(AiMessage.from("Rain"))
            .id("answer")
            .tokenUsage(new TokenUsage(4, 5))
            .build();
    private final ToolExecution execution = createWeatherExecution(call, context);

    private static ToolExecution createWeatherExecution(
            ToolExecutionRequest weatherCall, InvocationContext invocation) {
        return ToolExecution.builder()
                .request(weatherCall)
                .result(ToolExecutionResult.builder().resultText("Rain").build())
                .invocationContext(invocation)
                .build();
    }

    private static ToolApprovalRequest createApprovalRequest(ToolExecutionRequest weatherCall) {
        return ToolApprovalRequest.builder()
                .suspendedMethodKey("weather")
                .toolCalls(List.of(PendingToolCall.builder()
                        .toolExecutionRequest(weatherCall)
                        .build()))
                .build();
    }

    @Test
    void requires_the_fields_specific_to_each_ending() {
        assertThatIllegalArgumentException()
                .isThrownBy(ToolLoopResult.Completed.builder()::build)
                .withMessageContaining("finalResponse");
        assertThatIllegalArgumentException()
                .isThrownBy(ToolLoopResult.ReturnedImmediately.builder()::build)
                .withMessageContaining("finalResponse");
        var immediate = ToolLoopResult.ReturnedImmediately.builder().finalResponse(tools);
        assertThatIllegalArgumentException()
                .isThrownBy(immediate::build)
                .withMessageContaining("lastRoundToolExecutions");
        var emptyLastRound = ToolLoopResult.ReturnedImmediately.builder()
                .finalResponse(tools)
                .lastRoundToolExecutions(List.of());
        assertThatIllegalArgumentException().isThrownBy(emptyLastRound::build).withMessageContaining("empty");
        assertThatIllegalArgumentException()
                .isThrownBy(ToolLoopResult.Suspended.builder()::build)
                .withMessageContaining("suspendedResponse");
        assertThatIllegalArgumentException()
                .isThrownBy(ToolLoopResult.Suspended.builder().suspendedResponse(tools)::build)
                .withMessageContaining("toolApprovalRequest");
    }

    private static Stream<Arguments> nullResultEntries() {
        var weatherCall = ScriptedModel.toolCall("1", "weather");
        var toolResponse = ScriptedModel.responseWithToolCalls(weatherCall);
        var weatherExecution =
                createWeatherExecution(weatherCall, InvocationContext.builder().build());
        var approval = createApprovalRequest(weatherCall);
        var completed = ToolLoopResult.Completed.builder()
                .finalResponse(ScriptedModel.ANSWER)
                .build();
        var immediate = ToolLoopResult.ReturnedImmediately.builder()
                .finalResponse(toolResponse)
                .lastRoundToolExecutions(List.of(weatherExecution))
                .build();
        var suspended = ToolLoopResult.Suspended.builder()
                .suspendedResponse(toolResponse)
                .toolApprovalRequest(approval)
                .build();
        var nullKey = new HashMap<String, ReturnBehavior>();
        nullKey.put(null, ReturnBehavior.IMMEDIATE);
        var nullValue = new HashMap<String, ReturnBehavior>();
        nullValue.put("weather", null);

        return Stream.of(
                createNullEntryCase(
                        "intermediateResponses",
                        "completed with a null intermediate response",
                        completed.toBuilder().intermediateResponses(Collections.singletonList(null))::build),
                createNullEntryCase(
                        "toolExecutions",
                        "completed with a null tool execution",
                        completed.toBuilder().toolExecutions(Collections.singletonList(null))::build),
                createNullEntryCase(
                        "messages",
                        "completed with a null message",
                        completed.toBuilder().messages(Collections.singletonList(null))::build),
                createNullEntryCase(
                        "intermediateResponses",
                        "returned immediately with a null intermediate response",
                        immediate.toBuilder().intermediateResponses(Collections.singletonList(null))::build),
                createNullEntryCase(
                        "toolExecutions",
                        "returned immediately with a null tool execution",
                        immediate.toBuilder().toolExecutions(Collections.singletonList(null))::build),
                createNullEntryCase(
                        "lastRoundToolExecutions",
                        "returned immediately with a null last-round execution",
                        immediate.toBuilder().lastRoundToolExecutions(Collections.singletonList(null))::build),
                createNullEntryCase(
                        "intermediateResponses",
                        "suspended with a null intermediate response",
                        suspended.toBuilder().intermediateResponses(Collections.singletonList(null))::build),
                createNullEntryCase(
                        "toolExecutions",
                        "suspended with a null tool execution",
                        suspended.toBuilder().toolExecutions(Collections.singletonList(null))::build),
                createNullEntryCase(
                        "messages",
                        "suspended with a null message",
                        suspended.toBuilder().messages(Collections.singletonList(null))::build),
                createNullEntryCase(
                        "returnBehaviors",
                        "completed with a null tool name",
                        completed.toBuilder().returnBehaviors(nullKey)::build),
                createNullEntryCase(
                        "returnBehaviors",
                        "completed with a null return behavior",
                        completed.toBuilder().returnBehaviors(nullValue)::build));
    }

    private static Arguments createNullEntryCase(String field, String description, ThrowingCallable buildResult) {
        return arguments(field, named(description, buildResult));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("nullResultEntries")
    void rejects_a_null_list_element_or_map_entry(String field, ThrowingCallable buildResult) {
        assertThatIllegalArgumentException().isThrownBy(buildResult).withMessageContaining(field);
    }

    @Test
    void a_copy_of_a_runner_result_keeps_the_tools_for_a_reprompt() {
        var model = new ScriptedModel(answer, answer);
        var runner = ToolLoopRunner.instance();
        var original = model.requestBuilder(ToolLoopConfig.builder().build(), ToolLoopExecutionProfile.sync())
                .build();
        var completed = (ToolLoopResult.Completed) runner.run(original).join();
        var copy = completed.toBuilder().build();
        var reprompt = original.toBuilder()
                .firstRequest(null)
                .firstResponse(ScriptedModel.responseWithToolCalls(ScriptedModel.toolCall("1", "weather")))
                .staticToolResolver(null)
                .reusingToolsOf(copy)
                .build();

        var result = runner.run(reprompt).join();

        assertThat(result.toolExecutions()).singleElement().returns("rain", ToolExecution::result);
    }

    @Test
    void derives_the_aggregate_answer_without_changing_the_final_response() {
        var result = ToolLoopResult.Completed.builder()
                .intermediateResponses(List.of(tools))
                .toolExecutions(List.of(execution))
                .finalResponse(answer)
                .build();

        assertThat(result.finalResponse()).isSameAs(answer);
        assertThat(result.finalResponse().tokenUsage()).isEqualTo(new TokenUsage(4, 5));
        assertThat(result.aggregateResponse())
                .extracting(ChatResponse::aiMessage, ChatResponse::id, ChatResponse::tokenUsage)
                .containsExactly(answer.aiMessage(), "answer", new TokenUsage(6, 8));
        assertThat(result.toBuilder().build()).isEqualTo(result);
    }

    @Test
    void a_copy_sums_the_usage_of_its_own_responses_unless_the_usage_was_set() {
        var original = ToolLoopResult.Completed.builder()
                .intermediateResponses(List.of(tools))
                .finalResponse(answer)
                .build();

        var copy = original.toBuilder().finalResponse(tools).build();

        assertThat(original.aggregateTokenUsage()).contains(new TokenUsage(6, 8));
        assertThat(copy.aggregateTokenUsage()).contains(new TokenUsage(4, 6));
    }

    @Test
    void a_copy_keeps_a_usage_that_was_set_and_a_new_value_replaces_it() {
        var set = new TokenUsage(100, 200);
        var original = ToolLoopResult.Completed.builder()
                .finalResponse(answer)
                .aggregateTokenUsage(set)
                .build();

        var copy = original.toBuilder().finalResponse(tools).build();
        var replaced =
                original.toBuilder().aggregateTokenUsage(new TokenUsage(1, 1)).build();

        assertThat(copy.aggregateTokenUsage()).contains(set);
        assertThat(replaced.aggregateTokenUsage()).contains(new TokenUsage(1, 1));
        assertThat(copy.toBuilder().build().aggregateTokenUsage()).contains(set);
    }

    @Test
    void a_copy_of_a_suspension_or_an_immediate_return_sums_its_own_responses() {
        var suspended = ToolLoopResult.Suspended.builder()
                .suspendedResponse(tools)
                .toolApprovalRequest(createApprovalRequest(call))
                .build();
        var immediate = ToolLoopResult.ReturnedImmediately.builder()
                .finalResponse(tools)
                .toolExecutions(List.of(execution))
                .lastRoundToolExecutions(List.of(execution))
                .returnBehaviors(Map.of("weather", ReturnBehavior.IMMEDIATE))
                .build();

        var suspendedCopy = suspended.toBuilder().suspendedResponse(answer).build();
        var immediateCopy = immediate.toBuilder().finalResponse(answer).build();

        assertThat(suspendedCopy.aggregateTokenUsage()).contains(answer.tokenUsage());
        assertThat(immediateCopy.aggregateTokenUsage()).contains(answer.tokenUsage());
    }

    @Test
    void derives_the_aggregate_immediate_response_from_the_last_tool_round() {
        var usage = new TokenUsage(8, 10);
        var result = ToolLoopResult.ReturnedImmediately.builder()
                .finalResponse(tools)
                .aggregateTokenUsage(usage)
                .toolExecutions(List.of(execution))
                .lastRoundToolExecutions(List.of(execution))
                .returnBehaviors(Map.of("weather", ReturnBehavior.IMMEDIATE))
                .build();

        assertThat(result.finalResponse()).isSameAs(tools);
        assertThat(result.intermediateResponses()).isEmpty();
        assertThat(result.lastRoundToolExecutions()).containsExactly(execution);
        assertThat(result.aggregateResponse())
                .extracting(ChatResponse::aiMessage, ChatResponse::id, ChatResponse::tokenUsage)
                .containsExactly(tools.aiMessage(), "tools", usage);
        assertThat(result.returnBehavior("weather")).isEqualTo(ReturnBehavior.IMMEDIATE);
        assertThat(result.returnBehavior("unknown")).isEqualTo(ReturnBehavior.TO_LLM);
        assertThat(result.toBuilder().build()).isEqualTo(result);
    }

    @Test
    void keeps_the_suspended_response_and_the_approval_request() {
        var approval = createApprovalRequest(call);
        var result = ToolLoopResult.Suspended.builder()
                .suspendedResponse(tools)
                .toolApprovalRequest(approval)
                .build();

        assertThat(result.toBuilder().build())
                .extracting(ToolLoopResult.Suspended::suspendedResponse, ToolLoopResult.Suspended::toolApprovalRequest)
                .containsExactly(tools, approval);
    }

    @Test
    void the_default_service_observer_ignores_notifications_and_never_runs_compensation() {
        var observer = ToolLoopConfig.builder().build().toolExecutionObserver();
        var before = BeforeToolExecution.builder()
                .request(call)
                .invocationContext(context)
                .build();
        var compensated = new ArrayList<ToolExecution>();

        observer.onBeforeToolExecution(before);
        observer.onToolExecuted(execution);
        observer.onCompensableToolExecution(execution, ToolCompensatingAction.from(compensated::add));
        observer.onToolExecutionError(context);

        assertThat(compensated).isEmpty();
    }

    @Test
    void requires_a_compensated_execution_and_reason_but_allows_success() {
        var builder = CompensatedToolExecution.builder();
        assertThatIllegalArgumentException().isThrownBy(builder::build).withMessageContaining("toolExecution");
        assertThatIllegalArgumentException()
                .isThrownBy(builder.toolExecution(execution)::build)
                .withMessageContaining("reason");
        var success = builder.reason(CompensationReason.TOOL_EXECUTION_FAILED).build();
        var error = new IllegalStateException("rollback failed");
        var failure = success.toBuilder().compensationError(error).build();

        assertThat(success.compensationError()).isEmpty();
        assertThat(failure.compensationError()).containsSame(error);
    }

    @Test
    void validates_the_inputs_to_the_gatekeepers() {
        var announced = AnnouncedToolCall.builder().request(call).round(1).invocationContext(context);
        assertThatIllegalArgumentException().isThrownBy(announced::build).withMessageContaining("position");
        var input = announced.position(0).build();
        assertThatIllegalArgumentException()
                .isThrownBy(input.toBuilder().round(0)::build)
                .withMessageContaining("round");
        var response = ToolCallResponse.builder()
                .response(tools)
                .round(1)
                .invocationContext(context)
                .build();
        assertThatIllegalArgumentException()
                .isThrownBy(response.toBuilder().response(answer)::build)
                .withMessageContaining("response");
        var gatekeeper = new ToolRoundGatekeeper() {};
        assertThat(gatekeeper.decideOnAnnouncedCall(input)).isSameAs(AnnouncedToolCallVerdict.waitForResponse());
        assertThat(gatekeeper.decideOnResponse(response)).isSameAs(ToolCallResponseVerdict.proceed());
    }

    @Test
    void shares_stateless_verdicts_and_preserves_the_failure_cause() {
        assertThat(AnnouncedToolCallVerdict.start()).isSameAs(AnnouncedToolCallVerdict.start());
        assertThat(AnnouncedToolCallVerdict.waitForResponse()).isSameAs(AnnouncedToolCallVerdict.waitForResponse());
        assertThat(ToolCallResponseVerdict.proceed()).isSameAs(ToolCallResponseVerdict.proceed());

        var error = new IllegalArgumentException("round rejected");
        assertThat(ToolCallResponseVerdict.fail(error))
                .isEqualTo(ToolCallResponseVerdict.fail(error))
                .isInstanceOfSatisfying(
                        FailVerdict.class,
                        failure -> assertThat(failure.error()).isSameAs(error));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ToolCallResponseVerdict.fail(null))
                .withMessageContaining("error");
    }
}
