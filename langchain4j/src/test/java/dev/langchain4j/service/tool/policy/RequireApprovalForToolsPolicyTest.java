package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.call;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class RequireApprovalForToolsPolicyTest {

    private final ToolCallPolicy policy = ToolCallPolicy.requireApprovalFor("transferMoney", "deleteAccount");

    @Test
    void requires_approval_for_the_named_tools_and_allows_the_others() {
        ToolCallPolicyRequest request =
                request(call("1", "getBalance"), call("2", "transferMoney"), call("3", "deleteAccount"));

        assertThat(policy.decide(request).decisions())
                .containsExactly(
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.requireApproval(),
                        ToolCallPolicyDecision.requireApproval());
    }

    @Test
    void decides_asynchronously_without_blocking() {
        ToolCallPolicyRequest request = request(call("1", "transferMoney"), call("2", "getBalance"));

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
    void needs_at_least_one_tool_name() {
        assertThatThrownBy(ToolCallPolicy::requireApprovalFor)
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolNames cannot be null or empty");
        assertThatThrownBy(() -> ToolCallPolicy.requireApprovalFor((String[]) null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolNames cannot be null or empty");
    }

    @Test
    void fails_on_a_null_or_blank_tool_name() {
        assertThatThrownBy(() -> ToolCallPolicy.requireApprovalFor("transferMoney", null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolNames[1] cannot be null or blank");
        assertThatThrownBy(() -> ToolCallPolicy.requireApprovalFor(" "))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolNames[0] cannot be null or blank");
    }

    @Test
    void to_string_names_the_tools() {
        assertThat(policy).hasToString("ToolCallPolicy.requireApprovalFor([transferMoney, deleteAccount])");
    }

    @Nested
    class ApplicationOnly {

        private final ToolCallPolicy applicationPolicy =
                ToolCallPolicy.requireApplicationApprovalFor("transferMoney", "deleteAccount");

        @Test
        void requires_application_approval_for_the_named_tools_and_allows_the_others() {
            ToolCallPolicyRequest request =
                    request(call("1", "getBalance"), call("2", "transferMoney"), call("3", "deleteAccount"));

            assertThat(applicationPolicy.decide(request).decisions())
                    .containsExactly(
                            ToolCallPolicyDecision.allow(),
                            ToolCallPolicyDecision.requireApplicationApproval(),
                            ToolCallPolicyDecision.requireApplicationApproval());
        }

        @Test
        void decides_asynchronously_without_blocking() {
            ToolCallPolicyRequest request = request(call("1", "transferMoney"), call("2", "getBalance"));

            assertThat(applicationPolicy.decideAsync(request))
                    .succeedsWithin(Duration.ofSeconds(1))
                    .extracting(ToolCallPolicyResult::decisions)
                    .isEqualTo(applicationPolicy.decide(request).decisions());
        }

        @Test
        void decide_async_reports_a_null_request_through_the_future() {
            assertThat(applicationPolicy.decideAsync(null))
                    .failsWithin(Duration.ofSeconds(1))
                    .withThrowableOfType(ExecutionException.class)
                    .havingCause()
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .withMessage("request cannot be null");
        }

        @Test
        void needs_at_least_one_tool_name() {
            assertThatThrownBy(ToolCallPolicy::requireApplicationApprovalFor)
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("toolNames cannot be null or empty");
        }

        @Test
        void fails_on_a_null_or_blank_tool_name() {
            assertThatThrownBy(() -> ToolCallPolicy.requireApplicationApprovalFor("transferMoney", null))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("toolNames[1] cannot be null or blank");
            assertThatThrownBy(() -> ToolCallPolicy.requireApplicationApprovalFor(" "))
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessage("toolNames[0] cannot be null or blank");
        }

        @Test
        void to_string_names_the_tools() {
            assertThat(applicationPolicy)
                    .hasToString("ToolCallPolicy.requireApplicationApprovalFor([transferMoney, deleteAccount])");
        }

        @Test
        void can_require_approval() {
            assertThat(applicationPolicy.canRequireApproval()).isTrue();
        }
    }
}
