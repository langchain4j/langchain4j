package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.ALLOWED;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.APPROVAL_REQUIRED;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.INVOCATION_CONTEXT;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.call;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class PerCallApproverTest {

    private static ToolCallWithStatus pending(ToolExecutionRequest request, Status status) {
        return status == APPROVAL_REQUIRED
                ? PendingToolCall.builder().toolExecutionRequest(request).build()
                : DecidedToolCall.builder().toolExecutionRequest(request).status(status).build();
    }

    private static ToolCallApproverRequest request(ToolCallWithStatus... calls) {
        return ToolCallApproverRequest.builder()
                .toolCalls(List.of(calls))
                .aiMessage(AiMessage.from(
                        List.of(calls).stream().map(ToolCallWithStatus::toolExecutionRequest).toList()))
                .invocationContext(INVOCATION_CONTEXT)
                .build();
    }

    @Test
    void decides_only_the_calls_to_approve_in_order_and_sees_the_whole_request() {
        List<ToolCallWithStatus> seen = new CopyOnWriteArrayList<>();
        ToolCallApproverRequest request = request(
                pending(call("1", "getBalance"), ALLOWED),
                pending(call("2", "transferMoney"), APPROVAL_REQUIRED),
                pending(call("3", "payInvoice"), APPROVAL_REQUIRED));
        ToolCallApprover approver = ToolCallApprover.forEachToolCall((call, whole) -> {
            seen.add(call);
            assertThat(whole).isSameAs(request);
            return call.toolName().equals("transferMoney")
                    ? ToolCallApproverDecision.approve()
                    : ToolCallApproverDecision.escalate("Needs a person.");
        });

        assertThat(approver.decide(request).decisions())
                .containsExactly(
                        ToolCallApproverDecision.approve(), ToolCallApproverDecision.escalate("Needs a person."));
        assertThat(seen).containsExactlyElementsOf(request.toolCallsRequiringApproval());
        assertThat(seen)
                .extracting(call -> call.toolExecutionRequest().id())
                .containsExactly("2", "3");
    }

    @Test
    void works_asynchronously() throws Exception {
        ToolCallApprover approver =
                ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.reject("No."));
        ToolCallApproverRequest request = request(
                pending(call("1", "getBalance"), ALLOWED), pending(call("2", "transferMoney"), APPROVAL_REQUIRED));

        assertThat(approver.decideAsync(request).get(5, SECONDS).decisions())
                .containsExactly(ToolCallApproverDecision.reject("No."));
        assertThat(approver.decideAsync(request).get(5, SECONDS)).isEqualTo(approver.decide(request));
    }

    @Test
    void a_null_decision_fails_and_names_the_tool() {
        ToolCallApprover approver = ToolCallApprover.forEachToolCall((call, request) -> null);

        assertThatThrownBy(() -> approver.decide(request(pending(call("1", "transferMoney"), APPROVAL_REQUIRED))))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("The function of ToolCallApprover.forEachToolCall(...) returned null for transferMoney:"
                        + " return ToolCallApproverDecision.escalate() or another decision instead");
    }

    @Test
    void asynchronously_a_null_decision_completes_the_future_instead_of_being_thrown() {
        ToolCallApprover approver = ToolCallApprover.forEachToolCall((call, request) -> null);

        CompletableFuture<ToolCallApproverResult> result =
                approver.decideAsync(request(pending(call("1", "transferMoney"), APPROVAL_REQUIRED)));

        assertThat(result)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .withCauseExactlyInstanceOf(IllegalStateException.class)
                .withMessageContaining("returned null for transferMoney");
    }

    @Test
    void asynchronously_a_failure_completes_the_future_instead_of_being_thrown() {
        ToolCallApprover approver = ToolCallApprover.forEachToolCall((call, request) -> {
            throw new IllegalArgumentException("broken");
        });

        CompletableFuture<ToolCallApproverResult> result =
                approver.decideAsync(request(pending(call("1", "transferMoney"), APPROVAL_REQUIRED)));

        assertThat(result)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .withCauseExactlyInstanceOf(IllegalArgumentException.class)
                .withMessageContaining("broken");
    }

    @Test
    void asynchronously_a_null_request_completes_the_future_instead_of_being_thrown() {
        ToolCallApprover approver =
                ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.approve());

        assertThat(approver.decideAsync(null))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .withCauseExactlyInstanceOf(IllegalArgumentException.class)
                .withMessageContaining("request cannot be null");
    }

    @Test
    void a_null_request_is_rejected() {
        ToolCallApprover approver =
                ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.approve());

        assertThatThrownBy(() -> approver.decide(null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("request cannot be null");
    }

    @Test
    void a_null_function_is_rejected() {
        assertThatThrownBy(() -> ToolCallApprover.forEachToolCall(null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decision cannot be null");
    }

    @Test
    void to_string_shows_the_function() {
        ToolCallApprover approver =
                ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.approve());

        assertThat(approver.toString()).startsWith("ToolCallApprover.forEachToolCall(").endsWith(")");
    }
}
