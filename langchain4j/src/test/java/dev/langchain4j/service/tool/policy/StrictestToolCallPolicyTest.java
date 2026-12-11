package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.call;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.exception.AsyncNotSupportedException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class StrictestToolCallPolicyTest {

    private static final ToolCallPolicyRequest THREE_CALLS =
            request(call("1", "getBalance"), call("2", "transferMoney"), call("3", "deleteAccount"));

    @Test
    void the_strictest_decision_wins_for_each_call() {
        ToolCallPolicy first = fixed(
                ToolCallPolicyDecision.allow(),
                ToolCallPolicyDecision.requireApproval("over the limit"),
                ToolCallPolicyDecision.requireApproval());
        ToolCallPolicy second = fixed(
                ToolCallPolicyDecision.allow(),
                ToolCallPolicyDecision.allow(),
                ToolCallPolicyDecision.deny("Deleting is not allowed."));

        ToolCallPolicyResult result = ToolCallPolicy.strictest(first, second).decide(THREE_CALLS);

        assertThat(result.decisions())
                .containsExactly(
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.requireApproval("over the limit"),
                        ToolCallPolicyDecision.deny("Deleting is not allowed."));
    }

    @Test
    void the_first_of_equally_strict_decisions_wins() {
        ToolCallPolicy first = fixed(
                ToolCallPolicyDecision.deny("first"),
                ToolCallPolicyDecision.requireApproval(),
                ToolCallPolicyDecision.requireApproval("first reason"));
        ToolCallPolicy second = fixed(
                ToolCallPolicyDecision.deny("second"),
                ToolCallPolicyDecision.requireApproval("second reason"),
                ToolCallPolicyDecision.requireApproval("second reason"));

        ToolCallPolicyResult result = ToolCallPolicy.strictest(first, second).decide(THREE_CALLS);

        assertThat(result.decisions())
                .containsExactly(
                        ToolCallPolicyDecision.deny("first"),
                        ToolCallPolicyDecision.requireApproval(),
                        ToolCallPolicyDecision.requireApproval("first reason"));
    }

    @Test
    void deny_beats_application_approval_which_beats_approval_which_beats_allow() {
        ToolCallPolicy first = fixed(
                ToolCallPolicyDecision.allow(),
                ToolCallPolicyDecision.requireApproval("approver may decide"),
                ToolCallPolicyDecision.requireApplicationApproval("only the application"));
        ToolCallPolicy second = fixed(
                ToolCallPolicyDecision.requireApplicationApproval("only the application"),
                ToolCallPolicyDecision.requireApplicationApproval("only the application"),
                ToolCallPolicyDecision.deny("Deleting is not allowed."));
        ToolCallPolicy third = fixed(
                ToolCallPolicyDecision.requireApproval("approver may decide"),
                ToolCallPolicyDecision.allow(),
                ToolCallPolicyDecision.requireApproval("approver may decide"));

        ToolCallPolicyResult result = ToolCallPolicy.strictest(first, second, third).decide(THREE_CALLS);

        assertThat(result.decisions())
                .containsExactly(
                        ToolCallPolicyDecision.requireApplicationApproval("only the application"),
                        ToolCallPolicyDecision.requireApplicationApproval("only the application"),
                        ToolCallPolicyDecision.deny("Deleting is not allowed."));
    }

    @Test
    void application_approval_wins_over_approval_whatever_the_order() {
        ToolCallPolicy approval = ToolCallPolicy.requireApprovalFor("transferMoney");
        ToolCallPolicy applicationApproval = ToolCallPolicy.requireApplicationApprovalFor("transferMoney");

        assertThat(ToolCallPolicy.strictest(approval, applicationApproval)
                        .decide(THREE_CALLS)
                        .decisions())
                .containsExactly(
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.requireApplicationApproval(),
                        ToolCallPolicyDecision.allow());
        assertThat(ToolCallPolicy.strictest(applicationApproval, approval)
                        .decide(THREE_CALLS)
                        .decisions())
                .containsExactly(
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.requireApplicationApproval(),
                        ToolCallPolicyDecision.allow());
    }

    @Test
    void the_first_of_equally_strict_application_approvals_wins() {
        ToolCallPolicy first = fixed(
                ToolCallPolicyDecision.requireApplicationApproval(),
                ToolCallPolicyDecision.requireApplicationApproval("first reason"),
                ToolCallPolicyDecision.requireApplicationApproval("first reason"));
        ToolCallPolicy second = fixed(
                ToolCallPolicyDecision.requireApplicationApproval("second reason"),
                ToolCallPolicyDecision.requireApplicationApproval("second reason"),
                ToolCallPolicyDecision.requireApplicationApproval("second reason"));

        assertThat(ToolCallPolicy.strictest(first, second).decide(THREE_CALLS).decisions())
                .containsExactly(
                        ToolCallPolicyDecision.requireApplicationApproval(),
                        ToolCallPolicyDecision.requireApplicationApproval("first reason"),
                        ToolCallPolicyDecision.requireApplicationApproval("first reason"));
    }

    @Test
    void decide_async_gives_the_same_order_of_strictness() {
        ToolCallPolicy policy = ToolCallPolicy.strictest(
                ToolCallPolicy.requireApprovalFor("transferMoney", "deleteAccount"),
                ToolCallPolicy.requireApplicationApprovalFor("deleteAccount"));

        assertThat(policy.decideAsync(THREE_CALLS))
                .succeedsWithin(Duration.ofSeconds(1))
                .extracting(ToolCallPolicyResult::decisions)
                .isEqualTo(List.of(
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.requireApproval(),
                        ToolCallPolicyDecision.requireApplicationApproval()));
    }

    @Test
    void can_require_approval_with_an_application_approval_policy() {
        assertThat(ToolCallPolicy.strictest(ToolCallPolicy.requireApplicationApprovalFor("deleteAccount"))
                        .canRequireApproval())
                .isTrue();
    }

    @Test
    void to_string_shows_the_application_approval_policy() {
        assertThat(ToolCallPolicy.strictest(ToolCallPolicy.requireApplicationApprovalFor("deleteAccount")))
                .hasToString("ToolCallPolicy.strictest([ToolCallPolicy.requireApplicationApprovalFor([deleteAccount])])");
    }

    @Test
    void one_policy_gives_its_own_decisions() {
        ToolCallPolicy policy = ToolCallPolicy.strictest(ToolCallPolicy.requireApprovalFor("transferMoney"));

        assertThat(policy.decide(THREE_CALLS).decisions())
                .containsExactly(
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.requireApproval(),
                        ToolCallPolicyDecision.allow());
    }

    @Test
    void decide_fails_when_a_policy_throws() {
        RuntimeException failure = new RuntimeException("policy failed");
        ToolCallPolicy failing = request -> {
            throw failure;
        };

        assertThatThrownBy(() -> ToolCallPolicy.strictest(allowAll(), failing).decide(THREE_CALLS))
                .isSameAs(failure);
    }

    @Test
    void decide_fails_when_a_policy_returns_null() {
        ToolCallPolicy returnsNull = request -> null;

        assertThatThrownBy(() -> ToolCallPolicy.strictest(returnsNull).decide(THREE_CALLS))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageEndingWith(".decide(ToolCallPolicyRequest) returned a null result");
    }

    @Test
    void decide_fails_when_a_policy_returns_a_different_number_of_decisions() {
        ToolCallPolicy tooFew = request -> ToolCallPolicyResult.from(List.of(ToolCallPolicyDecision.allow()));

        assertThatThrownBy(() -> ToolCallPolicy.strictest(tooFew).decide(THREE_CALLS))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageEndingWith(".decide(ToolCallPolicyRequest) returned 1 decisions for 3 tool calls");
    }

    @Test
    void decide_async_combines_without_blocking() {
        CompletableFuture<ToolCallPolicyResult> firstResult = new CompletableFuture<>();
        CompletableFuture<ToolCallPolicyResult> secondResult = new CompletableFuture<>();
        ToolCallPolicy first = async(firstResult);
        ToolCallPolicy second = async(secondResult);

        CompletableFuture<ToolCallPolicyResult> combined =
                ToolCallPolicy.strictest(first, second).decideAsync(THREE_CALLS);

        assertThat(combined).isNotDone();
        secondResult.complete(ToolCallPolicyResult.from(List.of(
                ToolCallPolicyDecision.allow(),
                ToolCallPolicyDecision.deny("no"),
                ToolCallPolicyDecision.allow())));
        assertThat(combined).isNotDone();
        firstResult.complete(ToolCallPolicyResult.from(List.of(
                ToolCallPolicyDecision.requireApproval(),
                ToolCallPolicyDecision.requireApproval(),
                ToolCallPolicyDecision.allow())));

        assertThat(combined)
                .succeedsWithin(Duration.ofSeconds(1))
                .extracting(ToolCallPolicyResult::decisions)
                .isEqualTo(List.of(
                        ToolCallPolicyDecision.requireApproval(),
                        ToolCallPolicyDecision.deny("no"),
                        ToolCallPolicyDecision.allow()));
    }

    @Test
    void decide_async_asks_all_policies_at_once() {
        AtomicInteger asked = new AtomicInteger();
        CompletableFuture<ToolCallPolicyResult> neverDone = new CompletableFuture<>();
        ToolCallPolicy first = countingAsync(asked, neverDone);
        ToolCallPolicy second = countingAsync(asked, neverDone);

        ToolCallPolicy.strictest(first, second).decideAsync(THREE_CALLS);

        assertThat(asked).hasValue(2);
    }

    @Test
    void decide_async_fails_when_a_policy_does_not_support_it() {
        ToolCallPolicy syncOnly = request -> ToolCallPolicyResult.from(List.of(
                ToolCallPolicyDecision.allow(), ToolCallPolicyDecision.allow(), ToolCallPolicyDecision.allow()));

        assertThat(ToolCallPolicy.strictest(ToolCallPolicy.requireApprovalFor("transferMoney"), syncOnly)
                        .decideAsync(THREE_CALLS))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(AsyncNotSupportedException.class);
    }

    @Test
    void decide_async_reports_a_policy_that_throws_through_the_future() {
        RuntimeException failure = new RuntimeException("policy failed");
        ToolCallPolicy throwing = new ToolCallPolicy() {
            @Override
            public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                throw failure;
            }

            @Override
            public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
                throw failure;
            }
        };

        assertThat(ToolCallPolicy.strictest(throwing).decideAsync(THREE_CALLS))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isSameAs(failure);
    }

    @Test
    void decide_async_fails_when_a_policy_returns_a_null_future_or_result() {
        ToolCallPolicy nullFuture = async(null);
        ToolCallPolicy nullResult = async(CompletableFuture.completedFuture(null));

        assertThat(ToolCallPolicy.strictest(nullFuture).decideAsync(THREE_CALLS))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isExactlyInstanceOf(IllegalStateException.class)
                .withMessageEndingWith(".decideAsync(ToolCallPolicyRequest) returned null");
        assertThat(ToolCallPolicy.strictest(nullResult).decideAsync(THREE_CALLS))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isExactlyInstanceOf(IllegalStateException.class)
                .withMessageEndingWith(".decideAsync(ToolCallPolicyRequest) returned a null result");
    }

    @Test
    void decide_async_fails_when_a_policy_returns_a_different_number_of_decisions() {
        ToolCallPolicy tooFew =
                async(CompletableFuture.completedFuture(ToolCallPolicyResult.from(List.of(ToolCallPolicyDecision.allow()))));

        assertThat(ToolCallPolicy.strictest(tooFew).decideAsync(THREE_CALLS))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isExactlyInstanceOf(IllegalStateException.class)
                .withMessageEndingWith(".decideAsync(ToolCallPolicyRequest) returned 1 decisions for 3 tool calls");
    }

    @Test
    void decide_async_reports_a_null_request_through_the_future() {
        assertThat(ToolCallPolicy.strictest(allowAll()).decideAsync(null))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .withMessage("request cannot be null");
    }

    @Test
    void decide_fails_on_a_null_request() {
        assertThatThrownBy(() -> ToolCallPolicy.strictest(allowAll()).decide(null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("request cannot be null");
    }

    @Test
    void needs_at_least_one_policy_and_no_null() {
        assertThatThrownBy(ToolCallPolicy::strictest)
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("policies cannot be null or empty");
        assertThatThrownBy(() -> ToolCallPolicy.strictest((ToolCallPolicy[]) null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("policies cannot be null or empty");
        assertThatThrownBy(() -> ToolCallPolicy.strictest(allowAll(), null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("policies[1] cannot be null");
    }

    private static ToolCallPolicy fixed(ToolCallPolicyDecision... decisions) {
        return request -> ToolCallPolicyResult.from(List.of(decisions));
    }

    private static ToolCallPolicy allowAll() {
        return request -> ToolCallPolicyResult.from(request.toolCalls().stream()
                .map(call -> ToolCallPolicyDecision.allow())
                .toList());
    }

    private static ToolCallPolicy async(CompletableFuture<ToolCallPolicyResult> result) {
        return new ToolCallPolicy() {
            @Override
            public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                throw new UnsupportedOperationException("only async");
            }

            @Override
            public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
                return result;
            }
        };
    }

    private static ToolCallPolicy countingAsync(AtomicInteger asked, CompletableFuture<ToolCallPolicyResult> result) {
        return new ToolCallPolicy() {
            @Override
            public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                throw new UnsupportedOperationException("only async");
            }

            @Override
            public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
                asked.incrementAndGet();
                return result;
            }
        };
    }
}
