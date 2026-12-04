package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.PendingToolCall.Outcome.ALLOWED;
import static dev.langchain4j.service.tool.policy.PendingToolCall.Outcome.APPROVAL_REQUIRED;
import static dev.langchain4j.service.tool.policy.PendingToolCall.Outcome.BLOCKED_BY_GUARDRAIL;
import static dev.langchain4j.service.tool.policy.PendingToolCall.Outcome.DENIED;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.call;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.exception.ToolArgumentsException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class PendingToolCallTest {

    private static final ToolExecutionRequest CALL = call("1", "transferMoney");

    @Test
    void allowed() {
        PendingToolCall call = PendingToolCall.builder()
                .toolExecutionRequest(CALL)
                .outcome(ALLOWED)
                .build();

        assertThat(call.toolExecutionRequest()).isEqualTo(CALL);
        assertThat(call.outcome()).isEqualTo(ALLOWED);
        assertThat(call.toolResultText()).isNull();
        assertThat(call.approvalRequiredReason()).isNull();
    }

    @Test
    void gives_the_tool_name_and_the_arguments() {
        PendingToolCall call = callWithArguments("{\"recipient\":\"Bob\",\"note\":{\"text\":\"Rent\"}}");

        assertThat(call.toolName()).isEqualTo("transferMoney");
        assertThat(call.toolArguments()).isEqualTo("{\"recipient\":\"Bob\",\"note\":{\"text\":\"Rent\"}}");
        assertThat(call.toolArgumentsAsMap()).containsExactly(entry("recipient", "Bob"), entry("note", Map.of("text", "Rent")));
        assertThatThrownBy(() -> call.toolArgumentsAsMap().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "null"})
    void gives_an_empty_map_for_a_call_without_arguments(String arguments) {
        PendingToolCall call = callWithArguments(arguments);

        assertThat(call.toolArguments()).isEqualTo(arguments);
        assertThat(call.toolArgumentsAsMap()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"recipient\":", "[\"Bob\"]"})
    void fails_to_parse_arguments_that_are_not_a_JSON_object(String arguments) {
        PendingToolCall call = callWithArguments(arguments);

        assertThat(call.toolArguments()).isEqualTo(arguments);
        assertThatThrownBy(call::toolArgumentsAsMap)
                .isInstanceOf(ToolArgumentsException.class)
                .hasMessageStartingWith("Tool arguments are not a valid JSON object");
    }

    private static PendingToolCall callWithArguments(String arguments) {
        return PendingToolCall.builder()
                .toolExecutionRequest(ToolExecutionRequest.builder()
                        .id("1")
                        .name("transferMoney")
                        .arguments(arguments)
                        .build())
                .outcome(APPROVAL_REQUIRED)
                .build();
    }

    @Test
    void denied() {
        PendingToolCall call = PendingToolCall.builder()
                .toolExecutionRequest(CALL)
                .outcome(DENIED)
                .toolResultText("Not allowed.")
                .build();

        assertThat(call.outcome()).isEqualTo(DENIED);
        assertThat(call.toolResultText()).isEqualTo("Not allowed.");
        assertThat(call.approvalRequiredReason()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Blocked by a guardrail.", ""})
    void blocked_by_guardrail(String failureMessage) {
        PendingToolCall call = PendingToolCall.builder()
                .toolExecutionRequest(CALL)
                .outcome(BLOCKED_BY_GUARDRAIL)
                .toolResultText(failureMessage)
                .build();

        assertThat(call.outcome()).isEqualTo(BLOCKED_BY_GUARDRAIL);
        assertThat(call.toolResultText()).isEqualTo(failureMessage);
        assertThat(call.approvalRequiredReason()).isNull();
    }

    @Test
    void approval_required() {
        PendingToolCall call = PendingToolCall.builder()
                .toolExecutionRequest(CALL)
                .outcome(APPROVAL_REQUIRED)
                .build();

        assertThat(call.outcome()).isEqualTo(APPROVAL_REQUIRED);
        assertThat(call.toolResultText()).isNull();
        assertThat(call.approvalRequiredReason()).isNull();
    }

    @Test
    void approval_required_with_reason() {
        PendingToolCall call = PendingToolCall.builder()
                .toolExecutionRequest(CALL)
                .outcome(APPROVAL_REQUIRED)
                .approvalRequiredReason("Moves money.")
                .build();

        assertThat(call.approvalRequiredReason()).isEqualTo("Moves money.");
        assertThat(call.toolResultText()).isNull();
    }

    @Test
    void needs_a_tool_execution_request() {
        assertThatThrownBy(() -> PendingToolCall.builder().outcome(ALLOWED).build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolExecutionRequest cannot be null");
    }

    @Test
    void needs_an_outcome() {
        assertThatThrownBy(() ->
                        PendingToolCall.builder().toolExecutionRequest(CALL).build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("outcome cannot be null");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void denied_needs_a_result_text(String toolResultText) {
        assertThatThrownBy(() -> PendingToolCall.builder()
                        .toolExecutionRequest(CALL)
                        .outcome(DENIED)
                        .toolResultText(toolResultText)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolResultText cannot be null or blank when outcome is DENIED");
    }

    @Test
    void blocked_by_guardrail_needs_a_result_text() {
        assertThatThrownBy(() -> PendingToolCall.builder()
                        .toolExecutionRequest(CALL)
                        .outcome(BLOCKED_BY_GUARDRAIL)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolResultText cannot be null when outcome is BLOCKED_BY_GUARDRAIL");
    }

    @ParameterizedTest
    @EnumSource(
            value = PendingToolCall.Outcome.class,
            names = {"ALLOWED", "APPROVAL_REQUIRED"})
    void result_text_only_for_calls_that_do_not_run(PendingToolCall.Outcome outcome) {
        assertThatThrownBy(() -> PendingToolCall.builder()
                        .toolExecutionRequest(CALL)
                        .outcome(outcome)
                        .toolResultText("text")
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolResultText must be null when outcome is " + outcome);
    }

    @ParameterizedTest
    @EnumSource(
            value = PendingToolCall.Outcome.class,
            names = {"ALLOWED", "DENIED", "BLOCKED_BY_GUARDRAIL"})
    void approval_reason_only_for_calls_that_must_be_approved(PendingToolCall.Outcome outcome) {
        assertThatThrownBy(() -> PendingToolCall.builder()
                        .toolExecutionRequest(CALL)
                        .outcome(outcome)
                        .toolResultText(outcome == ALLOWED ? null : "text")
                        .approvalRequiredReason("reason")
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("approvalRequiredReason must be null when outcome is " + outcome);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t"})
    void approval_reason_cannot_be_blank(String approvalRequiredReason) {
        assertThatThrownBy(() -> PendingToolCall.builder()
                        .toolExecutionRequest(CALL)
                        .outcome(APPROVAL_REQUIRED)
                        .approvalRequiredReason(approvalRequiredReason)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("approvalRequiredReason cannot be null or blank");
    }

    @Test
    void equals_hash_code_and_to_string() {
        PendingToolCall denied = PendingToolCall.builder()
                .toolExecutionRequest(CALL)
                .outcome(DENIED)
                .toolResultText("no")
                .build();
        PendingToolCall sameDenied = PendingToolCall.builder()
                .toolExecutionRequest(call("1", "transferMoney"))
                .outcome(DENIED)
                .toolResultText("no")
                .build();
        PendingToolCall otherText = PendingToolCall.builder()
                .toolExecutionRequest(CALL)
                .outcome(DENIED)
                .toolResultText("never")
                .build();
        PendingToolCall blocked = PendingToolCall.builder()
                .toolExecutionRequest(CALL)
                .outcome(BLOCKED_BY_GUARDRAIL)
                .toolResultText("no")
                .build();

        assertThat(denied)
                .isEqualTo(sameDenied)
                .hasSameHashCodeAs(sameDenied)
                .isNotEqualTo(otherText)
                .isNotEqualTo(blocked);
        assertThat(denied)
                .hasToString("PendingToolCall{toolExecutionRequest=" + CALL
                        + ", outcome=DENIED, toolResultText=\"no\", approvalRequiredReason=null}");
    }
}
