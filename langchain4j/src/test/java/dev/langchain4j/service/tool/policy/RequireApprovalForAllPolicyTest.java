package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.call;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

class RequireApprovalForAllPolicyTest {

    private final ToolCallPolicy policy = ToolCallPolicy.requireApprovalForAll();

    @Test
    void requires_approval_for_every_call() {
        assertThat(policy.decide(request(call("1", "getBalance"), call("2", "transferMoney")))
                        .decisions())
                .containsExactly(ToolCallPolicyDecision.requireApproval(), ToolCallPolicyDecision.requireApproval());
    }

    @Test
    void decides_asynchronously_without_blocking() {
        assertThat(policy.decideAsync(request(call("1", "getBalance"))))
                .succeedsWithin(Duration.ofSeconds(1))
                .extracting(ToolCallPolicyResult::decisions)
                .asList()
                .containsExactly(ToolCallPolicyDecision.requireApproval());
    }

    @Test
    void reports_a_null_request() {
        assertThatThrownBy(() -> policy.decide(null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("request cannot be null");
        assertThat(policy.decideAsync(null))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isExactlyInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void to_string() {
        assertThat(policy).hasToString("ToolCallPolicy.requireApprovalForAll()");
    }
}
