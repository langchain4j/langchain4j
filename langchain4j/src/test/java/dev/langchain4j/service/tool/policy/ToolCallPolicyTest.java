package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.call;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.request;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.exception.AsyncNotSupportedException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

class ToolCallPolicyTest {

    @Test
    void a_lambda_is_a_policy() {
        ToolCallPolicy policy = request -> ToolCallPolicyResult.from(request.toolExecutionRequests().stream()
                .map(call -> call.name().startsWith("delete")
                        ? ToolCallPolicyDecision.deny("Deleting is not allowed.")
                        : ToolCallPolicyDecision.allow())
                .toList());

        ToolCallPolicyResult result = policy.decide(request(call("1", "deleteAccount"), call("2", "getBalance")));

        assertThat(result.decisions())
                .containsExactly(ToolCallPolicyDecision.deny("Deleting is not allowed."), ToolCallPolicyDecision.allow());
    }

    @Test
    void decide_async_is_not_supported_by_default() {
        ToolCallPolicy policy = request -> ToolCallPolicyResult.from(List.of(ToolCallPolicyDecision.allow()));

        assertThat(policy.decideAsync(request(call("1", "getBalance"))))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(AsyncNotSupportedException.class)
                .withMessageContaining("does not implement decideAsync()");
    }
}
