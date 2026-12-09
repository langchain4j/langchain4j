package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.call;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.APPROVAL_REQUIRED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.exception.ToolArgumentsException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class PendingToolCallTest {

    private static final ToolExecutionRequest CALL = call("1", "transferMoney");

    @Test
    void approval_required() {
        PendingToolCall call = PendingToolCall.builder().toolExecutionRequest(CALL).build();

        assertThat(call.toolExecutionRequest()).isEqualTo(CALL);
        assertThat(call.status()).isEqualTo(APPROVAL_REQUIRED);
        assertThat(call.approvalRequiredReason()).isNull();
    }

    @Test
    void approval_required_with_reason() {
        PendingToolCall call = PendingToolCall.builder()
                .toolExecutionRequest(CALL)
                .approvalRequiredReason("Moves money.")
                .build();

        assertThat(call.status()).isEqualTo(APPROVAL_REQUIRED);
        assertThat(call.approvalRequiredReason()).isEqualTo("Moves money.");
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
                .build();
    }

    @Test
    void needs_a_tool_execution_request() {
        assertThatThrownBy(() -> PendingToolCall.builder().build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolExecutionRequest cannot be null");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t"})
    void approval_reason_cannot_be_blank(String approvalRequiredReason) {
        assertThatThrownBy(() -> PendingToolCall.builder()
                        .toolExecutionRequest(CALL)
                        .approvalRequiredReason(approvalRequiredReason)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("approvalRequiredReason cannot be null or blank");
    }

    @Test
    void is_a_tool_call_with_status() {
        ToolCallWithStatus call = PendingToolCall.builder().toolExecutionRequest(CALL).build();

        assertThat(call).isInstanceOf(PendingToolCall.class).isNotInstanceOf(DecidedToolCall.class);
    }

    @Test
    void equals_hash_code_and_to_string() {
        PendingToolCall pending = PendingToolCall.builder()
                .toolExecutionRequest(CALL)
                .approvalRequiredReason("Moves money.")
                .build();
        PendingToolCall samePending = PendingToolCall.builder()
                .toolExecutionRequest(call("1", "transferMoney"))
                .approvalRequiredReason("Moves money.")
                .build();
        PendingToolCall otherReason = PendingToolCall.builder()
                .toolExecutionRequest(CALL)
                .approvalRequiredReason("Moves a lot of money.")
                .build();
        PendingToolCall otherSource = ToolApprovalMarker.toolSource(PendingToolCall.builder(), "programmatic")
                .toolExecutionRequest(CALL)
                .approvalRequiredReason("Moves money.")
                .build();

        assertThat(pending)
                .isEqualTo(samePending)
                .hasSameHashCodeAs(samePending)
                .isNotEqualTo(otherReason)
                .isNotEqualTo(otherSource);
        assertThat(pending)
                .hasToString("PendingToolCall{toolExecutionRequest=" + CALL
                        + ", approvalRequiredReason=\"Moves money.\", toolSource=null}");
        assertThat(otherSource)
                .hasToString("PendingToolCall{toolExecutionRequest=" + CALL
                        + ", approvalRequiredReason=\"Moves money.\", toolSource=\"programmatic\"}");
    }
}
