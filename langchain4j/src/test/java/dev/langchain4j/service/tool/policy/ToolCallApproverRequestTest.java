package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.ALLOWED;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.APPROVAL_REQUIRED;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.BLOCKED_BY_GUARDRAIL;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.DENIED;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.INVOCATION_CONTEXT;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.aiServiceTool;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.call;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class ToolCallApproverRequestTest {

    private static final ToolExecutionRequest BALANCE = call("1", "getBalance");
    private static final ToolExecutionRequest TRANSFER = call("2", "transferMoney");
    private static final ToolExecutionRequest DELETE = call("3", "deleteAccount");
    private static final ToolExecutionRequest PAY = call("4", "payInvoice");
    private static final AiMessage AI_MESSAGE = AiMessage.from(BALANCE, TRANSFER, DELETE, PAY);

    private static final DecidedToolCall ALLOWED_CALL = (DecidedToolCall) pending(BALANCE, ALLOWED);
    private static final PendingToolCall APPROVAL_CALL_1 =
            PendingToolCall.builder().toolExecutionRequest(TRANSFER).build();
    private static final DecidedToolCall DENIED_CALL = (DecidedToolCall) pending(DELETE, DENIED);
    private static final PendingToolCall APPROVAL_CALL_2 =
            PendingToolCall.builder().toolExecutionRequest(PAY).build();

    private static ToolCallWithStatus pending(ToolExecutionRequest request, Status status) {
        return status == APPROVAL_REQUIRED
                ? PendingToolCall.builder().toolExecutionRequest(request).build()
                : DecidedToolCall.builder()
                        .toolExecutionRequest(request)
                        .status(status)
                        .toolResultText(status == DENIED ? "Not allowed." : null)
                        .build();
    }

    private static ToolCallApproverRequest.Builder builder(List<ToolCallWithStatus> calls) {
        return ToolCallApproverRequest.builder()
                .toolCalls(calls)
                .aiMessage(AI_MESSAGE)
                .invocationContext(INVOCATION_CONTEXT);
    }

    @Test
    void holds_what_it_was_built_with() {
        AiServiceTool transferMoney = aiServiceTool("transferMoney");
        List<ChatMessage> messages = List.of(UserMessage.from("Send 10 EUR to Klaus"));

        ToolCallApproverRequest request = builder(List.of(ALLOWED_CALL, APPROVAL_CALL_1))
                .tools(List.of(transferMoney, aiServiceTool("getBalance")))
                .messages(messages)
                .build();

        assertThat(request.toolCalls()).containsExactly(ALLOWED_CALL, APPROVAL_CALL_1);
        assertThat(request.toolByName("transferMoney")).isSameAs(transferMoney);
        assertThat(request.aiMessage()).isSameAs(AI_MESSAGE);
        assertThat(request.messages()).isEqualTo(messages);
        assertThat(request.invocationContext()).isSameAs(INVOCATION_CONTEXT);
    }

    @Test
    void tool_calls_to_approve_are_only_the_calls_that_need_approval_in_order() {
        ToolCallApproverRequest request = builder(List.of(ALLOWED_CALL, APPROVAL_CALL_1, DENIED_CALL, APPROVAL_CALL_2))
                .build();

        assertThat(request.toolCalls()).containsExactly(ALLOWED_CALL, APPROVAL_CALL_1, DENIED_CALL, APPROVAL_CALL_2);
        assertThat(request.pendingToolCalls()).containsExactly(APPROVAL_CALL_1, APPROVAL_CALL_2);
        assertThat(request.decidedToolCalls()).containsExactly(ALLOWED_CALL, DENIED_CALL);
        assertThat(request.positionsToApprove()).containsExactly(1, 3);
    }

    @Test
    void a_call_a_guardrail_blocked_is_seen_but_not_part_of_the_policy_request() {
        DecidedToolCall blocked = DecidedToolCall.builder()
                .toolExecutionRequest(BALANCE)
                .status(BLOCKED_BY_GUARDRAIL)
                .toolResultText("Balances are not shown here.")
                .build();

        ToolCallApproverRequest request = builder(List.of(blocked, APPROVAL_CALL_1, DENIED_CALL))
                .build();

        assertThat(request.toolCalls()).containsExactly(blocked, APPROVAL_CALL_1, DENIED_CALL);
        assertThat(request.pendingToolCalls()).containsExactly(APPROVAL_CALL_1);
        assertThat(request.decidedToolCalls()).containsExactly(blocked, DENIED_CALL);
        assertThat(ToolCallPolicyUtils.policyRequestOf(request).toolCalls())
                .extracting(RequestedToolCall::toolExecutionRequest)
                .containsExactly(TRANSFER, DELETE);
        assertThat(request.positionsToApprove()).containsExactly(0);
    }

    @Test
    void fails_when_every_call_was_blocked_by_a_guardrail() {
        DecidedToolCall blocked = DecidedToolCall.builder()
                .toolExecutionRequest(BALANCE)
                .status(BLOCKED_BY_GUARDRAIL)
                .toolResultText("Balances are not shown here.")
                .build();

        assertThatThrownBy(() -> builder(List.of(blocked)).build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolCalls must contain at least one PendingToolCall");
    }

    @Test
    void all_calls_can_need_approval() {
        ToolCallApproverRequest request = builder(List.of(APPROVAL_CALL_1, APPROVAL_CALL_2)).build();

        assertThat(request.pendingToolCalls()).containsExactly(APPROVAL_CALL_1, APPROVAL_CALL_2);
        assertThat(request.decidedToolCalls()).isEmpty();
        assertThat(request.positionsToApprove()).containsExactly(0, 1);
    }

    @Test
    void fails_when_no_call_needs_approval() {
        assertThatThrownBy(() -> builder(List.of(ALLOWED_CALL, DENIED_CALL)).build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolCalls must contain at least one PendingToolCall");
    }

    @Test
    void fails_without_tool_calls() {
        assertThatThrownBy(() -> ToolCallApproverRequest.builder()
                        .aiMessage(AI_MESSAGE)
                        .invocationContext(INVOCATION_CONTEXT)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolCalls cannot be null or empty");
        assertThatThrownBy(() -> builder(List.of()).build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolCalls cannot be null or empty");
    }

    @Test
    void fails_on_a_null_tool_call() {
        assertThatThrownBy(() -> builder(Arrays.asList(APPROVAL_CALL_1, null)).build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolCalls[1] cannot be null");
    }

    @Test
    void fails_without_ai_message_or_invocation_context() {
        assertThatThrownBy(() -> ToolCallApproverRequest.builder()
                        .toolCalls(List.of(APPROVAL_CALL_1))
                        .invocationContext(INVOCATION_CONTEXT)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("aiMessage cannot be null");
        assertThatThrownBy(() -> ToolCallApproverRequest.builder()
                        .toolCalls(List.of(APPROVAL_CALL_1))
                        .aiMessage(AI_MESSAGE)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("invocationContext cannot be null");
    }

    @Test
    void tool_is_null_for_an_unknown_name_and_without_tools() {
        ToolCallApproverRequest withTools = builder(List.of(APPROVAL_CALL_1))
                .tools(List.of(aiServiceTool("getBalance")))
                .build();
        ToolCallApproverRequest withoutTools = builder(List.of(APPROVAL_CALL_1)).build();

        assertThat(withTools.toolByName("getBalance")).isNotNull();
        assertThat(withTools.toolByName("transferMoney")).isNull();
        assertThat(withoutTools.toolByName("transferMoney")).isNull();
        assertThatThrownBy(() -> withTools.toolByName(null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolName cannot be null");
    }

    @Test
    void messages_are_empty_when_not_set() {
        assertThat(builder(List.of(APPROVAL_CALL_1)).build().messages()).isEmpty();
    }

    @Test
    void copies_the_lists_and_they_cannot_be_modified() {
        List<ToolCallWithStatus> calls = new ArrayList<>(List.of(ALLOWED_CALL, APPROVAL_CALL_1));
        List<ChatMessage> messages = new ArrayList<>(List.of(UserMessage.from("hi")));

        ToolCallApproverRequest request = builder(calls).messages(messages).build();
        calls.add(APPROVAL_CALL_2);
        messages.add(UserMessage.from("again"));

        assertThat(request.toolCalls()).containsExactly(ALLOWED_CALL, APPROVAL_CALL_1);
        assertThat(request.pendingToolCalls()).containsExactly(APPROVAL_CALL_1);
        assertThat(request.messages()).hasSize(1);
        assertThatThrownBy(() -> request.toolCalls().add(APPROVAL_CALL_2))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> request.pendingToolCalls().add(APPROVAL_CALL_2))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> request.decidedToolCalls().clear())
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> request.positionsToApprove().add(0))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> request.messages().add(UserMessage.from("x")))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void to_string_shows_the_tool_calls() {
        ToolCallApproverRequest request = builder(List.of(APPROVAL_CALL_1)).build();

        assertThat(request).hasToString("ToolCallApproverRequest{toolCalls=[" + APPROVAL_CALL_1 + "]}");
    }
}
