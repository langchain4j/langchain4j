package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.ALLOWED;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.APPROVAL_REQUIRED;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.DENIED;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.call;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ToolApprovalRequestTest {

    static final String METHOD_KEY = "com.example.Assistant#chat(java.lang.String)";

    static final DecidedToolCall ALLOWED_CALL = DecidedToolCall.builder()
            .toolExecutionRequest(call("1", "balance"))
            .status(ALLOWED)
            .build();
    static final PendingToolCall TRANSFER = PendingToolCall.builder()
            .toolExecutionRequest(call("2", "transferMoney"))
            .approvalRequiredReason("Moves money.")
            .build();
    static final DecidedToolCall DENIED_CALL = DecidedToolCall.builder()
            .toolExecutionRequest(call("3", "deleteAccount"))
            .status(DENIED)
            .toolResultText("Deleting accounts is not allowed.")
            .build();
    static final PendingToolCall CLOSE = PendingToolCall.builder()
            .toolExecutionRequest(call("4", "closeCard"))
            .build();

    static ToolApprovalRequest request(ToolCallWithStatus... toolCalls) {
        return ToolApprovalRequest.builder()
                .suspendedMethodKey(METHOD_KEY)
                .suspensionId("suspension-1")
                .toolCalls(List.of(toolCalls))
                .build();
    }

    @Test
    void lists_all_calls_and_the_calls_to_approve_in_order() {
        ToolApprovalRequest request = request(ALLOWED_CALL, TRANSFER, DENIED_CALL, CLOSE);

        assertThat(request.suspendedMethodKey()).isEqualTo(METHOD_KEY);
        assertThat(request.toolCalls()).containsExactly(ALLOWED_CALL, TRANSFER, DENIED_CALL, CLOSE);
        assertThat(request.pendingToolCalls()).containsExactly(TRANSFER, CLOSE);
        assertThat(request.decidedToolCalls()).containsExactly(ALLOWED_CALL, DENIED_CALL);
    }

    @Test
    void decided_tool_calls_are_empty_when_every_call_waits_for_a_decision() {
        ToolApprovalRequest request = request(TRANSFER, CLOSE);

        assertThat(request.decidedToolCalls()).isEmpty();
    }

    @Test
    void lists_cannot_be_modified() {
        List<ToolCallWithStatus> toolCalls = new ArrayList<>(List.of(ALLOWED_CALL, TRANSFER));
        ToolApprovalRequest request = ToolApprovalRequest.builder()
                .suspendedMethodKey(METHOD_KEY)
                .toolCalls(toolCalls)
                .build();

        toolCalls.clear();

        assertThat(request.toolCalls()).containsExactly(ALLOWED_CALL, TRANSFER);
        assertThatThrownBy(() -> request.toolCalls().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> request.pendingToolCalls().clear())
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> request.decidedToolCalls().clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" "})
    void needs_a_suspended_method_key(String suspendedMethodKey) {
        assertThatThrownBy(() -> ToolApprovalRequest.builder()
                        .suspendedMethodKey(suspendedMethodKey)
                        .toolCalls(List.of(TRANSFER))
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("suspendedMethodKey cannot be null or blank");
    }

    @Test
    void needs_tool_calls() {
        assertThatThrownBy(() -> ToolApprovalRequest.builder()
                        .suspendedMethodKey(METHOD_KEY)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolCalls cannot be null or empty");
        assertThatThrownBy(() -> request())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolCalls cannot be null or empty");
    }

    @Test
    void tool_calls_cannot_contain_null() {
        assertThatThrownBy(() -> ToolApprovalRequest.builder()
                        .suspendedMethodKey(METHOD_KEY)
                        .toolCalls(Arrays.asList(TRANSFER, null))
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolCalls[1] cannot be null");
    }

    @Test
    void needs_a_call_to_approve() {
        assertThatThrownBy(() -> request(ALLOWED_CALL, DENIED_CALL))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolCalls must contain at least one PendingToolCall");
    }

    @Test
    void decide_asks_once_per_call_to_approve_in_order() {
        ToolApprovalRequest request = request(ALLOWED_CALL, TRANSFER, DENIED_CALL, CLOSE);
        List<ToolCallWithStatus> asked = new ArrayList<>();

        ToolApprovalResponse response = request.decide(call -> {
            asked.add(call);
            return call == TRANSFER ? ToolApprovalDecision.approve() : ToolApprovalDecision.reject("No.");
        });

        assertThat(asked).containsExactly(TRANSFER, CLOSE);
        assertThat(response.toolApprovalRequest()).isSameAs(request);
        assertThat(response.decisions())
                .containsExactly(ToolApprovalDecision.approve(), ToolApprovalDecision.reject("No."));
        assertThatThrownBy(() -> response.decisions().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void decide_needs_a_decider() {
        assertThatThrownBy(() -> request(TRANSFER).decide(null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decider cannot be null");
    }

    @Test
    void decide_fails_when_the_decider_returns_null() {
        Function<PendingToolCall, ToolApprovalDecision> decider = call -> null;

        assertThatThrownBy(() -> request(ALLOWED_CALL, TRANSFER).decide(decider))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("The decider returned null for the call of the tool 'transferMoney' (id 2). Return"
                        + " ToolApprovalDecision.approve() or ToolApprovalDecision.reject(...) instead.");
    }

    @Test
    void decide_lets_an_exception_of_the_decider_through() {
        RuntimeException failure = new RuntimeException("UI is down");

        assertThatThrownBy(() -> request(TRANSFER).decide(call -> {
                    throw failure;
                }))
                .isSameAs(failure);
    }

    @Test
    void approve_all() {
        ToolApprovalResponse response = request(ALLOWED_CALL, TRANSFER, CLOSE).approveAll();

        assertThat(response.decisions()).containsExactly(ToolApprovalDecision.approve(), ToolApprovalDecision.approve());
    }

    @Test
    void reject_all() {
        ToolApprovalResponse response = request(TRANSFER, DENIED_CALL, CLOSE).rejectAll("The user is away.");

        assertThat(response.decisions())
                .containsExactly(
                        ToolApprovalDecision.reject("The user is away."),
                        ToolApprovalDecision.reject("The user is away."));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" "})
    void reject_all_needs_a_result_text(String toolResultText) {
        assertThatThrownBy(() -> request(TRANSFER).rejectAll(toolResultText))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolResultText cannot be null or blank");
    }

    @Test
    void equals_hash_code_and_to_string() {
        ToolApprovalRequest request = request(ALLOWED_CALL, TRANSFER);

        assertThat(request)
                .isEqualTo(request(ALLOWED_CALL, TRANSFER))
                .hasSameHashCodeAs(request(ALLOWED_CALL, TRANSFER))
                .isNotEqualTo(request(TRANSFER))
                .isNotEqualTo(ToolApprovalRequest.builder()
                        .suspendedMethodKey("com.example.Assistant#other()")
                        .suspensionId("suspension-1")
                        .toolCalls(List.of(ALLOWED_CALL, TRANSFER))
                        .build());
        assertThat(request)
                .hasToString("ToolApprovalRequest{suspendedMethodKey=" + METHOD_KEY + ", suspensionId=suspension-1, toolCalls=["
                        + ALLOWED_CALL + ", " + TRANSFER + "]}");
    }

    @Test
    void every_suspension_is_unique_even_with_the_same_calls() {
        ToolApprovalRequest first = ToolApprovalRequest.builder()
                .suspendedMethodKey(METHOD_KEY)
                .toolCalls(List.of(TRANSFER))
                .build();
        ToolApprovalRequest second = ToolApprovalRequest.builder()
                .suspendedMethodKey(METHOD_KEY)
                .toolCalls(List.of(TRANSFER))
                .build();

        assertThat(first).isNotEqualTo(second);
        assertThat(ToolApprovalRequest.fromJson(first.toJson())).isEqualTo(first);
    }
}
