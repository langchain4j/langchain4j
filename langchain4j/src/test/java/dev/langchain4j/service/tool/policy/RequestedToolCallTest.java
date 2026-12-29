package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.INVOCATION_CONTEXT;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.aiServiceTool;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.service.tool.AiServiceTool;
import java.util.List;
import org.junit.jupiter.api.Test;

class RequestedToolCallTest {

    static final ToolExecutionRequest TRANSFER = ToolExecutionRequest.builder()
            .id("1")
            .name("transferMoney")
            .arguments("{\"to\": \"Bob\", \"amount\": 50}")
            .build();

    static List<RequestedToolCall> toolCalls(List<AiServiceTool> tools, ToolExecutionRequest... calls) {
        return ToolCallPolicyRequest.builder()
                .toolExecutionRequests(List.of(calls))
                .tools(tools)
                .aiMessage(AiMessage.from(List.of(calls)))
                .invocationContext(INVOCATION_CONTEXT)
                .build()
                .toolCalls();
    }

    @Test
    void reads_the_name_the_arguments_and_the_tool_of_the_call() {
        AiServiceTool transferMoney = aiServiceTool("transferMoney");

        RequestedToolCall call = toolCalls(List.of(transferMoney), TRANSFER).get(0);

        assertThat(call.toolName()).isEqualTo("transferMoney");
        assertThat(call.toolArguments()).isEqualTo("{\"to\": \"Bob\", \"amount\": 50}");
        assertThat(call.toolArgumentsAsMap()).containsEntry("to", "Bob").containsKey("amount");
        assertThat(((Number) call.toolArgumentsAsMap().get("amount")).intValue()).isEqualTo(50);
        assertThat(call.tool()).isSameAs(transferMoney);
        assertThat(call.toolExecutionRequest()).isSameAs(TRANSFER);
    }

    @Test
    void a_call_of_a_tool_the_round_does_not_have_has_no_tool() {
        ToolExecutionRequest madeUp =
                ToolExecutionRequest.builder().id("1").name("launchRocket").build();

        RequestedToolCall call = toolCalls(List.of(aiServiceTool("transferMoney")), madeUp).get(0);

        assertThat(call.tool()).isNull();
        assertThat(call.toolArguments()).isNull();
        assertThat(call.toolArgumentsAsMap()).isEmpty();
    }

    @Test
    void arguments_that_are_not_a_json_object_fail_only_when_parsed() {
        ToolExecutionRequest broken = ToolExecutionRequest.builder()
                .id("1")
                .name("transferMoney")
                .arguments("[1, 2]")
                .build();

        RequestedToolCall call = toolCalls(List.of(), broken).get(0);

        assertThat(call.toolArguments()).isEqualTo("[1, 2]");
        assertThatThrownBy(call::toolArgumentsAsMap).isInstanceOf(ToolArgumentsException.class);
    }

    @Test
    void calls_with_the_same_request_and_tool_are_equal() {
        AiServiceTool transferMoney = aiServiceTool("transferMoney");

        assertThat(toolCalls(List.of(transferMoney), TRANSFER).get(0))
                .isEqualTo(toolCalls(List.of(transferMoney), TRANSFER).get(0))
                .hasSameHashCodeAs(toolCalls(List.of(transferMoney), TRANSFER).get(0))
                .isNotEqualTo(toolCalls(List.of(), TRANSFER).get(0));
        assertThat(toolCalls(List.of(transferMoney), TRANSFER).get(0).toString())
                .contains("transferMoney")
                .startsWith("RequestedToolCall{");
    }

    @Test
    void a_policy_for_each_call_reads_the_arguments_and_the_tool() {
        AiServiceTool transferMoney = aiServiceTool("transferMoney");
        ToolCallPolicy policy = ToolCallPolicy.forEachToolCall((call, request) -> call.tool() == transferMoney
                        && ((Number) call.toolArgumentsAsMap().get("amount")).doubleValue() > 10
                ? ToolCallPolicyDecision.requireApproval("Over 10 EUR")
                : ToolCallPolicyDecision.allow());
        ToolCallPolicyRequest request = ToolCallPolicyRequest.builder()
                .toolExecutionRequests(List.of(TRANSFER))
                .tools(List.of(transferMoney))
                .aiMessage(AiMessage.from(TRANSFER))
                .invocationContext(INVOCATION_CONTEXT)
                .build();

        assertThat(policy.decide(request).decisions())
                .containsExactly(ToolCallPolicyDecision.requireApproval("Over 10 EUR"));
    }
}
