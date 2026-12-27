package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.call;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.ALLOWED;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.APPROVAL_REQUIRED;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.APPROVED;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.BLOCKED_BY_GUARDRAIL;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.DENIED;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.REJECTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class DecidedToolCallTest {

    private static final ToolExecutionRequest CALL = call("1", "transferMoney");

    @ParameterizedTest
    @EnumSource(
            value = ToolCallWithStatus.Status.class,
            names = {"ALLOWED", "APPROVED"})
    void allowed_or_approved(ToolCallWithStatus.Status status) {
        DecidedToolCall call =
                DecidedToolCall.builder().toolExecutionRequest(CALL).status(status).build();

        assertThat(call.toolExecutionRequest()).isEqualTo(CALL);
        assertThat(call.toolName()).isEqualTo("transferMoney");
        assertThat(call.status()).isEqualTo(status);
        assertThat(call.toolResultText()).isNull();
    }

    @ParameterizedTest
    @EnumSource(
            value = ToolCallWithStatus.Status.class,
            names = {"DENIED", "REJECTED"})
    void denied_or_rejected(ToolCallWithStatus.Status status) {
        DecidedToolCall call = DecidedToolCall.builder()
                .toolExecutionRequest(CALL)
                .status(status)
                .toolResultText("Not allowed.")
                .build();

        assertThat(call.status()).isEqualTo(status);
        assertThat(call.toolResultText()).isEqualTo("Not allowed.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Blocked by a guardrail.", ""})
    void blocked_by_guardrail(String failureMessage) {
        DecidedToolCall call = DecidedToolCall.builder()
                .toolExecutionRequest(CALL)
                .status(BLOCKED_BY_GUARDRAIL)
                .toolResultText(failureMessage)
                .build();

        assertThat(call.status()).isEqualTo(BLOCKED_BY_GUARDRAIL);
        assertThat(call.toolResultText()).isEqualTo(failureMessage);
    }

    @Test
    void cannot_wait_for_approval() {
        assertThatThrownBy(() -> DecidedToolCall.builder()
                        .toolExecutionRequest(CALL)
                        .status(APPROVAL_REQUIRED)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("A DecidedToolCall cannot have the status APPROVAL_REQUIRED: use a PendingToolCall for a call"
                        + " that waits for a decision");
    }

    @Test
    void needs_a_tool_execution_request() {
        assertThatThrownBy(() -> DecidedToolCall.builder().status(ALLOWED).build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolExecutionRequest cannot be null");
    }

    @Test
    void needs_a_status() {
        assertThatThrownBy(() -> DecidedToolCall.builder().toolExecutionRequest(CALL).build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("status cannot be null");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void denied_needs_a_result_text(String toolResultText) {
        assertThatThrownBy(() -> DecidedToolCall.builder()
                        .toolExecutionRequest(CALL)
                        .status(DENIED)
                        .toolResultText(toolResultText)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolResultText cannot be null or blank when status is DENIED");
    }

    @Test
    void rejected_needs_a_result_text() {
        assertThatThrownBy(() -> DecidedToolCall.builder()
                        .toolExecutionRequest(CALL)
                        .status(REJECTED)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolResultText cannot be null or blank when status is REJECTED");
    }

    @Test
    void blocked_by_guardrail_needs_a_result_text() {
        assertThatThrownBy(() -> DecidedToolCall.builder()
                        .toolExecutionRequest(CALL)
                        .status(BLOCKED_BY_GUARDRAIL)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolResultText cannot be null when status is BLOCKED_BY_GUARDRAIL");
    }

    @ParameterizedTest
    @EnumSource(
            value = ToolCallWithStatus.Status.class,
            names = {"ALLOWED", "APPROVED"})
    void result_text_only_for_calls_that_do_not_run(ToolCallWithStatus.Status status) {
        assertThatThrownBy(() -> DecidedToolCall.builder()
                        .toolExecutionRequest(CALL)
                        .status(status)
                        .toolResultText("text")
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolResultText must be null when status is " + status);
    }

    @Test
    void equals_hash_code_and_to_string() {
        DecidedToolCall denied = DecidedToolCall.builder()
                .toolExecutionRequest(CALL)
                .status(DENIED)
                .toolResultText("no")
                .build();
        DecidedToolCall sameDenied = DecidedToolCall.builder()
                .toolExecutionRequest(call("1", "transferMoney"))
                .status(DENIED)
                .toolResultText("no")
                .build();
        DecidedToolCall otherText = DecidedToolCall.builder()
                .toolExecutionRequest(CALL)
                .status(DENIED)
                .toolResultText("never")
                .build();
        DecidedToolCall blocked = DecidedToolCall.builder()
                .toolExecutionRequest(CALL)
                .status(BLOCKED_BY_GUARDRAIL)
                .toolResultText("no")
                .build();
        DecidedToolCall approved = DecidedToolCall.builder()
                .toolExecutionRequest(CALL)
                .status(APPROVED)
                .build();

        assertThat(denied)
                .isEqualTo(sameDenied)
                .hasSameHashCodeAs(sameDenied)
                .isNotEqualTo(otherText)
                .isNotEqualTo(blocked)
                .isNotEqualTo(approved);
        assertThat(denied)
                .hasToString("DecidedToolCall{toolExecutionRequest=" + CALL
                        + ", status=DENIED, toolResultText=\"no\", toolSource=null}");
    }
}
