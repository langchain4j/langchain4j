package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.INVOCATION_CONTEXT;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.call;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.aiServiceTool;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.service.tool.AiServiceTool;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class ToolCallPolicyRequestTest {

    private static final ToolExecutionRequest TRANSFER = call("1", "transferMoney");
    private static final AiMessage AI_MESSAGE = AiMessage.from(TRANSFER);

    @Test
    void holds_what_it_was_built_with() {
        AiServiceTool transferMoney = aiServiceTool("transferMoney");
        List<ChatMessage> messages = List.of(UserMessage.from("Send 10 EUR to Klaus"));

        ToolCallPolicyRequest request = ToolCallPolicyRequest.builder()
                .toolExecutionRequests(List.of(TRANSFER))
                .tools(List.of(transferMoney, aiServiceTool("getBalance")))
                .aiMessage(AI_MESSAGE)
                .messages(messages)
                .invocationContext(INVOCATION_CONTEXT)
                .build();

        assertThat(request.toolCalls())
                .singleElement()
                .satisfies(call -> {
                    assertThat(call.toolExecutionRequest()).isSameAs(TRANSFER);
                    assertThat(call.tool()).isSameAs(transferMoney);
                });
        assertThat(request.toolByName("transferMoney")).isSameAs(transferMoney);
        assertThat(request.aiMessage()).isSameAs(AI_MESSAGE);
        assertThat(request.messages()).isEqualTo(messages);
        assertThat(request.invocationContext()).isSameAs(INVOCATION_CONTEXT);
    }

    @Test
    void tool_is_null_for_an_unknown_name_and_without_tools() {
        ToolCallPolicyRequest withTools = ToolCallPolicyRequest.builder()
                .toolExecutionRequests(List.of(TRANSFER))
                .tools(List.of(aiServiceTool("getBalance")))
                .aiMessage(AI_MESSAGE)
                .invocationContext(INVOCATION_CONTEXT)
                .build();
        ToolCallPolicyRequest withoutTools = ToolCallPolicyTestData.request(TRANSFER);

        assertThat(withTools.toolByName("transferMoney")).isNull();
        assertThat(withoutTools.toolByName("transferMoney")).isNull();
        assertThatThrownBy(() -> withTools.toolByName(null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolName cannot be null");
    }

    @Test
    void messages_are_empty_when_not_set() {
        assertThat(ToolCallPolicyTestData.request(TRANSFER).messages()).isEmpty();
    }

    @Test
    void copies_the_lists() {
        List<ToolExecutionRequest> calls = new ArrayList<>(List.of(TRANSFER));
        List<ChatMessage> messages = new ArrayList<>(List.of(UserMessage.from("hi")));

        ToolCallPolicyRequest request = ToolCallPolicyRequest.builder()
                .toolExecutionRequests(calls)
                .aiMessage(AI_MESSAGE)
                .messages(messages)
                .invocationContext(INVOCATION_CONTEXT)
                .build();
        calls.add(call("2", "getBalance"));
        messages.add(UserMessage.from("again"));

        assertThat(request.toolCalls()).extracting(RequestedToolCall::toolExecutionRequest).containsExactly(TRANSFER);
        assertThat(request.messages()).hasSize(1);
        assertThatThrownBy(() -> request.toolCalls().add(request.toolCalls().get(0)))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> request.messages().add(UserMessage.from("x")))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void fails_without_tool_calls() {
        assertThatThrownBy(() -> ToolCallPolicyRequest.builder()
                        .aiMessage(AI_MESSAGE)
                        .invocationContext(INVOCATION_CONTEXT)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolExecutionRequests cannot be null or empty");
        assertThatThrownBy(() -> ToolCallPolicyRequest.builder()
                        .toolExecutionRequests(List.of())
                        .aiMessage(AI_MESSAGE)
                        .invocationContext(INVOCATION_CONTEXT)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolExecutionRequests cannot be null or empty");
    }

    @Test
    void fails_on_a_null_tool_call() {
        assertThatThrownBy(() -> ToolCallPolicyRequest.builder()
                        .toolExecutionRequests(Arrays.asList(TRANSFER, null))
                        .aiMessage(AI_MESSAGE)
                        .invocationContext(INVOCATION_CONTEXT)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolExecutionRequests[1] cannot be null");
    }

    @Test
    void fails_without_ai_message_or_invocation_context() {
        assertThatThrownBy(() -> ToolCallPolicyRequest.builder()
                        .toolExecutionRequests(List.of(TRANSFER))
                        .invocationContext(INVOCATION_CONTEXT)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("aiMessage cannot be null");
        assertThatThrownBy(() -> ToolCallPolicyRequest.builder()
                        .toolExecutionRequests(List.of(TRANSFER))
                        .aiMessage(AI_MESSAGE)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("invocationContext cannot be null");
    }

    @Test
    void fails_on_a_null_tool_or_two_tools_with_the_same_name() {
        assertThatThrownBy(() -> ToolCallPolicyRequest.builder()
                        .toolExecutionRequests(List.of(TRANSFER))
                        .tools(Arrays.asList(aiServiceTool("transferMoney"), null))
                        .aiMessage(AI_MESSAGE)
                        .invocationContext(INVOCATION_CONTEXT)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("tools[1] cannot be null");
        assertThatThrownBy(() -> ToolCallPolicyRequest.builder()
                        .toolExecutionRequests(List.of(TRANSFER))
                        .tools(List.of(aiServiceTool("transferMoney"), aiServiceTool("transferMoney")))
                        .aiMessage(AI_MESSAGE)
                        .invocationContext(INVOCATION_CONTEXT)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("tools contains more than one tool named 'transferMoney'");
    }

    @Test
    void to_builder_keeps_everything_also_what_ai_services_add_for_reviewers() {
        ToolExecutionRequest balance = call("2", "getBalance");
        AiMessage reply = AiMessage.from(TRANSFER, balance);
        UserMessage asWritten = UserMessage.from("Send 10 EUR to Klaus");
        List<ToolExecutionRequest> earlierCalls = List.of(call("0", "getBalance"));
        ToolCallPolicyRequest.Builder builder = ToolCallPolicyRequest.builder()
                .toolExecutionRequests(List.of(balance))
                .tools(List.of(aiServiceTool("getBalance")))
                .aiMessage(reply)
                .messages(List.of(UserMessage.from("Send 10 EUR to Klaus <retrieved>")))
                .invocationContext(INVOCATION_CONTEXT);
        ToolCallPolicyRequests.positionsInAiMessage(builder, List.of(1));
        ToolCallPolicyRequests.userMessageForReview(builder, asWritten);
        ToolCallPolicyRequests.retrievedTextsForReview(builder, List.of("a document"));
        ToolCallPolicyRequests.callsOfTheTurn(builder, earlierCalls);
        ToolCallPolicyRequest request = builder.build();

        ToolCallPolicyRequest copy = request.toBuilder().build();

        assertThat(copy.toolCalls()).isEqualTo(request.toolCalls());
        assertThat(copy.toolByName("getBalance")).isSameAs(request.toolByName("getBalance"));
        assertThat(copy.aiMessage()).isSameAs(reply);
        assertThat(copy.messages()).isEqualTo(request.messages());
        assertThat(copy.invocationContext()).isSameAs(INVOCATION_CONTEXT);
        assertThat(copy.positionsInAiMessage()).containsExactly(1);
        assertThat(copy.userMessageForReview()).isSameAs(asWritten);
        assertThat(copy.retrievedTextsForReview()).containsExactly("a document");
        assertThat(copy.callsOfTheTurn()).isEqualTo(earlierCalls);
        assertThat(ToolCallPolicyUtils.positionInLlmReply(copy, 0)).isEqualTo(2);
    }

    @Test
    void to_builder_drops_the_positions_when_the_calls_change_so_that_calls_are_matched_by_id() {
        ToolExecutionRequest first = ToolExecutionRequest.builder()
                .name("sendEmail")
                .arguments("{\"to\":\"bob@example.com\"}")
                .build();
        ToolExecutionRequest second = ToolExecutionRequest.builder()
                .name("sendEmail")
                .arguments("{\"to\":\"bob@example.com\"}")
                .build();
        ToolExecutionRequest third = ToolExecutionRequest.builder()
                .name("sendEmail")
                .arguments("{\"to\":\"eve@example.com\"}")
                .build();
        ToolCallPolicyRequest.Builder builder = ToolCallPolicyRequest.builder()
                .toolExecutionRequests(List.of(second, third))
                .aiMessage(AiMessage.from(first, second, third))
                .invocationContext(INVOCATION_CONTEXT);
        ToolCallPolicyRequest request =
                ToolCallPolicyRequests.positionsInAiMessage(builder, List.of(1, 2)).build();

        ToolCallPolicyRequest onlyTheFirstAskedCall =
                request.toBuilder().toolExecutionRequests(List.of(second)).build();
        ToolCallPolicyRequest otherReply = request.toBuilder()
                .aiMessage(AiMessage.from(second, third))
                .build();

        assertThat(onlyTheFirstAskedCall.positionsInAiMessage()).isNull();
        assertThat(otherReply.positionsInAiMessage()).isNull();
        // without ids, the call cannot be told apart from the equal first call of the reply: a reviewer must not guess
        assertThatThrownBy(() -> ToolCallPolicyUtils.positionInLlmReply(onlyTheFirstAskedCall, 0))
                .isExactlyInstanceOf(IllegalStateException.class);
        assertThat(ToolCallPolicyUtils.positionInLlmReply(otherReply, 1)).isEqualTo(2);
        assertThat(ToolCallPolicyUtils.positionInLlmReply(request.toBuilder().build(), 0)).isEqualTo(2);
    }

    @Test
    void to_builder_matches_changed_calls_by_their_ids() {
        ToolExecutionRequest balance = call("2", "getBalance");
        ToolCallPolicyRequest.Builder builder = ToolCallPolicyRequest.builder()
                .toolExecutionRequests(List.of(TRANSFER, balance))
                .aiMessage(AiMessage.from(TRANSFER, balance))
                .invocationContext(INVOCATION_CONTEXT);
        ToolCallPolicyRequest request =
                ToolCallPolicyRequests.positionsInAiMessage(builder, List.of(0, 1)).build();

        ToolCallPolicyRequest onlyBalance =
                request.toBuilder().toolExecutionRequests(List.of(balance)).build();

        assertThat(ToolCallPolicyUtils.positionInLlmReply(onlyBalance, 0)).isEqualTo(2);
    }

    @Test
    void changing_the_builder_of_to_builder_does_not_change_the_request() {
        ToolCallPolicyRequest request = ToolCallPolicyTestData.request(TRANSFER);

        request.toBuilder().toolExecutionRequests(List.of(call("2", "getBalance"))).build();

        assertThat(request.toolCalls()).extracting(RequestedToolCall::toolExecutionRequest).containsExactly(TRANSFER);
    }
}
