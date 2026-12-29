package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.INVOCATION_CONTEXT;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.call;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

class LimitCallsPolicyTest {

    private static final String OVER_THE_LIMIT =
            "The tool 'searchWeb' was not called: it can be called at most 2 times per user message.";

    private final ToolCallPolicy policy = ToolCallPolicy.limitCalls("searchWeb", 2);

    private static ToolCallPolicyRequest requestAfter(List<ChatMessage> messages, ToolExecutionRequest... calls) {
        return ToolCallPolicyRequest.builder()
                .toolExecutionRequests(List.of(calls))
                .aiMessage(AiMessage.from(List.of(calls)))
                .messages(messages)
                .invocationContext(INVOCATION_CONTEXT)
                .build();
    }

    private static List<ChatMessage> turn(String userMessage, ToolExecutionRequest... earlierCalls) {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(UserMessage.from(userMessage));
        for (ToolExecutionRequest call : earlierCalls) {
            messages.add(AiMessage.from(call));
            messages.add(ToolExecutionResultMessage.from(call, "result"));
        }
        return messages;
    }

    @Test
    void allows_calls_up_to_the_limit_within_one_reply_and_denies_the_others() {
        ToolCallPolicyRequest request = request(
                call("1", "searchWeb"), call("2", "getWeather"), call("3", "searchWeb"), call("4", "searchWeb"));

        assertThat(policy.decide(request).decisions())
                .containsExactly(
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.deny(OVER_THE_LIMIT));
    }

    @Test
    void counts_the_calls_of_earlier_rounds_since_the_last_user_message() {
        List<ChatMessage> messages = turn("Find the news", call("1", "searchWeb"), call("2", "getWeather"));

        assertThat(policy.decide(requestAfter(messages, call("3", "searchWeb"), call("4", "searchWeb")))
                        .decisions())
                .containsExactly(ToolCallPolicyDecision.allow(), ToolCallPolicyDecision.deny(OVER_THE_LIMIT));
    }

    @Test
    void does_not_count_the_calls_before_the_last_user_message() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(SystemMessage.from("You are a helpful assistant"));
        messages.addAll(turn("Find the news", call("1", "searchWeb"), call("2", "searchWeb")));
        messages.add(AiMessage.from("Here is the news"));
        messages.addAll(turn("And the weather?"));

        assertThat(policy.decide(requestAfter(messages, call("3", "searchWeb"), call("4", "searchWeb")))
                        .decisions())
                .containsExactly(ToolCallPolicyDecision.allow(), ToolCallPolicyDecision.allow());
    }

    @Test
    void counts_several_calls_of_one_earlier_reply() {
        List<ChatMessage> messages = List.of(
                UserMessage.from("Find the news"),
                AiMessage.from(call("1", "searchWeb"), call("2", "searchWeb")),
                ToolExecutionResultMessage.from(call("1", "searchWeb"), "result"),
                ToolExecutionResultMessage.from(call("2", "searchWeb"), "result"));

        assertThat(policy.decide(requestAfter(messages, call("3", "searchWeb"))).decisions())
                .containsExactly(ToolCallPolicyDecision.deny(OVER_THE_LIMIT));
    }

    @Test
    void allows_every_call_of_other_tools() {
        List<ChatMessage> messages = turn("Weather?", call("1", "getWeather"), call("2", "getWeather"));

        assertThat(policy.decide(requestAfter(messages, call("3", "getWeather"), call("4", "getWeather")))
                        .decisions())
                .containsOnly(ToolCallPolicyDecision.allow());
    }

    @Test
    void the_result_text_can_be_overridden() {
        ToolCallPolicy policy = ToolCallPolicy.limitCalls("searchWeb", 1, "No more searches. Answer with what you have.");

        assertThat(policy.decide(request(call("1", "searchWeb"), call("2", "searchWeb")))
                        .decisions())
                .containsExactly(
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.deny("No more searches. Answer with what you have."));
    }

    @Test
    void the_default_result_text_of_a_limit_of_one_says_time_not_times() {
        ToolCallPolicy policy = ToolCallPolicy.limitCalls("searchWeb", 1);

        assertThat(policy.decide(request(call("1", "searchWeb"), call("2", "searchWeb")))
                        .decisions())
                .containsExactly(
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.deny(
                                "The tool 'searchWeb' was not called: it can be called at most 1 time per user message."));
    }

    @Test
    void decides_asynchronously_without_blocking() {
        ToolCallPolicyRequest request = request(call("1", "searchWeb"), call("2", "searchWeb"), call("3", "searchWeb"));

        assertThat(policy.decideAsync(request))
                .succeedsWithin(Duration.ofSeconds(1))
                .extracting(ToolCallPolicyResult::decisions)
                .isEqualTo(policy.decide(request).decisions());
    }

    @Test
    void decide_async_reports_a_null_request_through_the_future() {
        assertThat(policy.decideAsync(null))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .withMessage("request cannot be null");
    }

    @Test
    void decide_fails_on_a_null_request() {
        assertThatThrownBy(() -> policy.decide(null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("request cannot be null");
    }

    @Test
    void validates_its_arguments() {
        assertThatThrownBy(() -> ToolCallPolicy.limitCalls(" ", 1))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolName cannot be null or blank");
        assertThatThrownBy(() -> ToolCallPolicy.limitCalls(null, 1))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolName cannot be null or blank");
        assertThatThrownBy(() -> ToolCallPolicy.limitCalls("searchWeb", 0))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxCalls must be greater than zero, but is: 0");
        assertThatThrownBy(() -> ToolCallPolicy.limitCalls("searchWeb", 1, " "))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolResultText cannot be null or blank");
    }

    @Test
    void to_string_names_the_tool_and_the_limit() {
        assertThat(policy).hasToString("ToolCallPolicy.limitCalls(searchWeb, 2)");
    }

    @Test
    void request_without_messages_counts_only_the_current_reply() {
        assertThat(policy.decide(request(call("1", "searchWeb"))).decisions())
                .containsExactly(ToolCallPolicyDecision.allow());
    }
}
