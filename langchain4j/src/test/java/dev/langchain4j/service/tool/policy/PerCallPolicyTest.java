package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.call;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.request;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

class PerCallPolicyTest {

    @Test
    void decides_each_call_in_order_and_sees_the_whole_request() {
        List<RequestedToolCall> seen = new CopyOnWriteArrayList<>();
        ToolCallPolicyRequest request =
                request(call("1", "getBalance"), call("2", "transferMoney"), call("3", "deleteAccount"));
        ToolCallPolicy policy = ToolCallPolicy.forEachToolCall((call, whole) -> {
            seen.add(call);
            assertThat(whole).isSameAs(request);
            return switch (call.toolName()) {
                case "transferMoney" -> ToolCallPolicyDecision.requireApproval("Money leaves the account.");
                case "deleteAccount" -> ToolCallPolicyDecision.deny("Accounts are closed by the bank staff.");
                default -> ToolCallPolicyDecision.allow();
            };
        });

        assertThat(policy.decide(request).decisions())
                .containsExactly(
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.requireApproval("Money leaves the account."),
                        ToolCallPolicyDecision.deny("Accounts are closed by the bank staff."));
        assertThat(seen)
                .extracting(call -> call.toolExecutionRequest().id())
                .containsExactly("1", "2", "3");
    }

    @Test
    void works_asynchronously() throws Exception {
        ToolCallPolicy policy = ToolCallPolicy.forEachToolCall((call, request) -> ToolCallPolicyDecision.deny("No."));

        assertThat(policy.decideAsync(request(call("1", "getBalance")))
                        .get(5, SECONDS)
                        .decisions())
                .containsExactly(ToolCallPolicyDecision.deny("No."));
    }

    @Test
    void a_null_decision_fails_and_names_the_tool() {
        ToolCallPolicy policy = ToolCallPolicy.forEachToolCall((call, request) -> null);

        assertThatThrownBy(() -> policy.decide(request(call("1", "transferMoney"))))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageContaining("returned null for transferMoney");
    }

    @Test
    void asynchronously_a_failure_completes_the_future_instead_of_being_thrown() {
        ToolCallPolicy policy = ToolCallPolicy.forEachToolCall((call, request) -> {
            throw new IllegalArgumentException("broken");
        });

        CompletableFuture<ToolCallPolicyResult> result = policy.decideAsync(request(call("1", "transferMoney")));

        assertThat(result)
                .failsWithin(5, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void a_null_function_is_rejected() {
        assertThatThrownBy(() -> ToolCallPolicy.forEachToolCall(null)).isExactlyInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void can_require_approval() {
        assertThat(ToolCallPolicy.forEachToolCall((call, request) -> ToolCallPolicyDecision.allow())
                        .canRequireApproval())
                .isTrue();
    }
}
