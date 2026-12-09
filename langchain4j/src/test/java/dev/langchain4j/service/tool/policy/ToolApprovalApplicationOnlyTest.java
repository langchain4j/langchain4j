package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent;
import dev.langchain4j.observability.api.event.ToolCallEscalatedEvent;
import dev.langchain4j.observability.api.listener.ToolCallDecidedEventListener;
import dev.langchain4j.observability.api.listener.ToolCallEscalatedEventListener;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A call that only the application may decide ({@link ToolCallPolicyDecision#requireApplicationApproval()}) is not
 * decided by the {@link ToolCallApprover}: the approver sees it, but it goes to the application like an escalated call.
 * Every scenario runs in the 4 modes of an AI Service.
 */
class ToolApprovalApplicationOnlyTest {

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }

        @Tool
        String transferMoney(@P(name = "to") String to) {
            calls.add("transferMoney " + to);
            return "transferred";
        }

        @Tool
        String deleteAccount() {
            calls.add("deleteAccount");
            return "deleted";
        }

        @Tool(requiresApproval = true)
        String closeAccount() {
            calls.add("closeAccount");
            return "closed";
        }
    }

    interface Assistant {

        Result<String> chat(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    static class Transfers {

        @Tool
        String transferMoney(@P(name = "to") String to) {
            return "transferred";
        }
    }

    static final ToolCallPolicy POLICY = ToolCallPolicy.strictest(
            ToolCallPolicy.requireApprovalFor("transferMoney"),
            ToolCallPolicy.requireApplicationApprovalFor("deleteAccount"));

    final Bank bank = new Bank();
    final List<ToolCallApproverRequest> approverRequests = new CopyOnWriteArrayList<>();
    final List<ToolCallEscalatedEvent> escalated = new CopyOnWriteArrayList<>();
    final List<ToolCallDecidedEvent> decided = new CopyOnWriteArrayList<>();

    /**
     * Approves everything it is asked to decide about, and records what it was asked.
     */
    final ToolCallApprover approvingEverything = ToolCallApprover.forEachToolCall((call, request) -> {
        approverRequests.add(request);
        return ToolCallApproverDecision.approve();
    });

    Service service(Mode mode, Model model, ToolCallPolicy policy, ToolCallApprover approver) {
        return ToolApprovalHarness.service(mode, model, services -> services.tools(bank)
                .toolCallPolicy(policy)
                .toolCallApprover(approver)
                .registerListeners(
                        (ToolCallEscalatedEventListener) escalated::add, (ToolCallDecidedEventListener) decided::add));
    }

    static Model deleteModel(Mode mode) {
        return model(mode, AiMessage.from(toolCall("deleteAccount", Map.of())), AiMessage.from("Done."));
    }

    static Model transferAndDeleteModel(Mode mode) {
        return model(
                mode,
                AiMessage.from(
                        toolCall("transferMoney", Map.of("to", "Ann")),
                        toolCall("deleteAccount", Map.of()),
                        toolCall("balance", Map.of())),
                AiMessage.from("Done."));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_call_that_only_the_application_decides_suspends_and_the_approver_is_not_asked(Mode mode) {
        Service service = service(mode, deleteModel(mode), POLICY, approvingEverything);

        ToolApprovalRequest suspended = service.chat("Delete my account").suspension();

        assertThat(approverRequests).isEmpty();
        assertThat(suspended.toolCalls())
                .extracting(ToolCallWithStatus::toolName, ToolCallWithStatus::status)
                .containsExactly(tuple("deleteAccount", ToolCallWithStatus.Status.APPROVAL_REQUIRED));
        assertThat(suspended.pendingToolCalls())
                .extracting(ToolCallWithStatus::toolName)
                .containsExactly("deleteAccount");
        assertThat(bank.calls).isEmpty();
        assertThat(decided).isEmpty();
        assertThat(escalated)
                .extracting(event -> event.toolExecutionRequest().name(), ToolCallEscalatedEvent::escalatedBy)
                .containsExactly(tuple("deleteAccount", ToolCallEscalatedEvent.EscalatedBy.POLICY));

        End resumed = service.resume(suspended.approveAll());

        assertThat(resumed.answer()).isEqualTo("Done.");
        assertThat(bank.calls).containsExactly("deleteAccount");
        assertThat(decided)
                .extracting(ToolCallDecidedEvent::outcome, ToolCallDecidedEvent::decidedBy)
                .containsExactly(tuple(ToolCallDecidedEvent.Outcome.APPROVED, ToolCallDecidedEvent.DecidedBy.APPLICATION));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_approver_sees_the_call_with_its_reason_but_does_not_decide_about_it(Mode mode) {
        ToolCallPolicy policy = ToolCallPolicy.strictest(
                ToolCallPolicy.requireApprovalFor("transferMoney"),
                ToolCallPolicy.forEachToolCall((call, request) -> call.toolName().equals("deleteAccount")
                        ? ToolCallPolicyDecision.requireApplicationApproval("Only the owner may delete")
                        : ToolCallPolicyDecision.allow()));
        Service service = service(mode, transferAndDeleteModel(mode), policy, approvingEverything);

        ToolApprovalRequest suspended = service.chat("Pay Ann and delete my account").suspension();

        assertThat(approverRequests).isNotEmpty();
        ToolCallApproverRequest request = approverRequests.get(0);
        assertThat(request.toolCalls())
                .extracting(ToolCallWithStatus::toolName, ToolCallWithStatus::status, ToolCallPolicyTestData::approvalRequiredReasonOf)
                .containsExactly(
                        tuple("transferMoney", ToolCallWithStatus.Status.APPROVAL_REQUIRED, null),
                        tuple(
                                "deleteAccount",
                                ToolCallWithStatus.Status.APPROVAL_REQUIRED,
                                "Only the owner may delete"),
                        tuple("balance", ToolCallWithStatus.Status.ALLOWED, null));
        assertThat(request.pendingToolCalls())
                .extracting(ToolCallWithStatus::toolName)
                .containsExactly("transferMoney");
        // the call only the application decides is in neither list of the approver
        assertThat(request.decidedToolCalls())
                .extracting(ToolCallWithStatus::toolName)
                .containsExactly("balance");
        assertThat(suspended.pendingToolCalls())
                .extracting(ToolCallWithStatus::toolName, ToolCallPolicyTestData::approvalRequiredReasonOf)
                .containsExactly(tuple("deleteAccount", "Only the owner may delete"));
        assertThat(suspended.decidedToolCalls())
                .extracting(ToolCallWithStatus::toolName, ToolCallWithStatus::status)
                .containsExactly(
                        tuple("transferMoney", ToolCallWithStatus.Status.APPROVED),
                        tuple("balance", ToolCallWithStatus.Status.ALLOWED));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void in_a_mixed_round_the_approver_decides_the_call_that_requires_approval_and_the_application_the_other(
            Mode mode) {
        Service service = service(mode, transferAndDeleteModel(mode), POLICY, approvingEverything);

        ToolApprovalRequest suspended = service.chat("Pay Ann and delete my account").suspension();

        assertThat(suspended.toolCalls())
                .extracting(ToolCallWithStatus::toolName, ToolCallWithStatus::status)
                .containsExactly(
                        tuple("transferMoney", ToolCallWithStatus.Status.APPROVED),
                        tuple("deleteAccount", ToolCallWithStatus.Status.APPROVAL_REQUIRED),
                        tuple("balance", ToolCallWithStatus.Status.ALLOWED));
        assertThat(suspended.pendingToolCalls())
                .extracting(ToolCallWithStatus::toolName)
                .containsExactly("deleteAccount");
        assertThat(bank.calls).isEmpty();
        assertThat(escalated)
                .extracting(event -> event.toolExecutionRequest().name(), ToolCallEscalatedEvent::escalatedBy)
                .containsExactly(
                        tuple("transferMoney", ToolCallEscalatedEvent.EscalatedBy.POLICY),
                        tuple("deleteAccount", ToolCallEscalatedEvent.EscalatedBy.POLICY));
        assertThat(decided)
                .extracting(event -> event.toolExecutionRequest().name(), ToolCallDecidedEvent::decidedBy)
                .containsExactly(
                        tuple("transferMoney", ToolCallDecidedEvent.DecidedBy.APPROVER),
                        tuple("balance", ToolCallDecidedEvent.DecidedBy.POLICY));

        End resumed = service.resume(suspended.rejectAll("The owner said no."));

        assertThat(resumed.answer()).isEqualTo("Done.");
        assertThat(bank.calls).containsExactlyInAnyOrder("transferMoney Ann", "balance");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_approver_that_gives_a_decision_for_the_call_that_only_the_application_decides_fails_the_invocation(
            Mode mode) {
        ToolCallApprover decidesForEveryCall = new ToolCallApprover() {
            @Override
            public ToolCallApproverResult decide(ToolCallApproverRequest request) {
                return ToolCallApproverResult.from(request.toolCalls().stream()
                        .filter(call -> call.status() == ToolCallWithStatus.Status.APPROVAL_REQUIRED)
                        .map(call -> ToolCallApproverDecision.approve())
                        .toList());
            }

            @Override
            public CompletableFuture<ToolCallApproverResult> decideAsync(ToolCallApproverRequest request) {
                return CompletableFuture.completedFuture(decide(request));
            }
        };
        Service service = service(mode, transferAndDeleteModel(mode), POLICY, decidesForEveryCall);

        End end = service.chat("Pay Ann and delete my account");

        assertThat(end.failure())
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageContaining("returned 2 decisions for 1 tool calls")
                .hasMessageContaining("ToolCallApproverRequest.pendingToolCalls()");
        assertThat(bank.calls).isEmpty();
        assertThat(decided.stream()
                        .filter(event -> event.toolExecutionRequest().name().equals("deleteAccount")))
                .isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void without_an_approver_it_works_like_require_approval(Mode mode) {
        Service service = service(mode, transferAndDeleteModel(mode), POLICY, null);

        ToolApprovalRequest suspended = service.chat("Pay Ann and delete my account").suspension();

        assertThat(suspended.toolCalls())
                .extracting(ToolCallWithStatus::toolName, ToolCallWithStatus::status)
                .containsExactly(
                        tuple("transferMoney", ToolCallWithStatus.Status.APPROVAL_REQUIRED),
                        tuple("deleteAccount", ToolCallWithStatus.Status.APPROVAL_REQUIRED),
                        tuple("balance", ToolCallWithStatus.Status.ALLOWED));
        assertThat(suspended.pendingToolCalls())
                .extracting(ToolCallWithStatus::toolName)
                .containsExactly("transferMoney", "deleteAccount");
        assertThat(escalated)
                .extracting(event -> event.toolExecutionRequest().name(), ToolCallEscalatedEvent::escalatedBy)
                .containsExactly(
                        tuple("transferMoney", ToolCallEscalatedEvent.EscalatedBy.POLICY),
                        tuple("deleteAccount", ToolCallEscalatedEvent.EscalatedBy.POLICY));

        End resumed = service.resume(suspended.approveAll());

        assertThat(resumed.answer()).isEqualTo("Done.");
        assertThat(bank.calls).containsExactlyInAnyOrder("transferMoney Ann", "deleteAccount", "balance");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_reason_of_the_policy_reaches_the_application_and_the_escalated_event(Mode mode) {
        ToolCallPolicy policy = ToolApprovalHarness.policy(
                call -> ToolCallPolicyDecision.requireApplicationApproval("Only the owner may delete"));
        Service service = service(mode, deleteModel(mode), policy, approvingEverything);

        ToolApprovalRequest suspended = service.chat("Delete my account").suspension();

        assertThat(suspended.pendingToolCalls())
                .extracting(ToolCallPolicyTestData::approvalRequiredReasonOf)
                .containsExactly("Only the owner may delete");
        assertThat(escalated)
                .extracting(ToolCallEscalatedEvent::approvalRequiredReason)
                .containsExactly("Only the owner may delete");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_application_only_decision_wins_over_a_tool_that_requires_approval(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("closeAccount", Map.of()), toolCall("deleteAccount", Map.of())),
                AiMessage.from("Done."));
        Service service = service(mode, model, POLICY, approvingEverything);

        ToolApprovalRequest suspended = service.chat("Close and delete my account").suspension();

        // the approver may decide about the call of the tool that requires approval, not about the other call
        assertThat(approverRequests).isNotEmpty();
        assertThat(approverRequests.get(0).pendingToolCalls())
                .extracting(ToolCallWithStatus::toolName)
                .containsExactly("closeAccount");
        assertThat(suspended.toolCalls())
                .extracting(ToolCallWithStatus::toolName, ToolCallWithStatus::status)
                .containsExactly(
                        tuple("closeAccount", ToolCallWithStatus.Status.APPROVED),
                        tuple("deleteAccount", ToolCallWithStatus.Status.APPROVAL_REQUIRED));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_tool_that_requires_approval_is_left_to_the_application_by_a_policy_that_says_so(Mode mode) {
        Model model = model(mode, AiMessage.from(toolCall("closeAccount", Map.of())), AiMessage.from("Done."));
        ToolCallPolicy policy = ToolCallPolicy.strictest(
                ToolCallPolicy.requireApprovalFor("transferMoney"),
                ToolCallPolicy.requireApplicationApprovalFor("closeAccount"));
        Service service = service(mode, model, policy, approvingEverything);

        ToolApprovalRequest suspended = service.chat("Close my account").suspension();

        assertThat(approverRequests).isEmpty();
        assertThat(suspended.pendingToolCalls())
                .extracting(ToolCallWithStatus::toolName)
                .containsExactly("closeAccount");
    }

    @Test
    void an_approver_is_never_asked_when_every_tool_that_requires_approval_is_left_to_the_application() {
        assertThatThrownBy(() -> ToolApprovalHarness.service(
                        Mode.BLOCKING,
                        deleteModel(Mode.BLOCKING),
                        services -> services.tools(bank)
                                .toolCallPolicy(ToolCallPolicy.requireApplicationApprovalFor("closeAccount"))
                                .toolCallApprover(approvingEverything)))
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("no tool call can require approval that the approver decides");
    }

    @Test
    void an_approver_is_never_asked_when_the_application_decides_every_tool_the_policy_requires_approval_for() {
        assertThatThrownBy(() -> ToolApprovalHarness.service(
                        Mode.BLOCKING,
                        deleteModel(Mode.BLOCKING),
                        services -> services.tools(new Transfers())
                                .toolCallPolicy(ToolCallPolicy.strictest(
                                        ToolCallPolicy.requireApprovalFor("transferMoney"),
                                        ToolCallPolicy.requireApplicationApprovalFor("transferMoney")))
                                .toolCallApprover(approvingEverything)))
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("no tool call can require approval that the approver decides");
    }

    @Test
    void a_policy_that_only_leaves_calls_to_the_application_is_named_in_build_errors() {
        assertThatThrownBy(() -> AiServices.builder(Assistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .tools(new Transfers())
                        .toolCallPolicy(ToolCallPolicy.requireApplicationApprovalFor("transferMoney"))
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("has a tool call policy, so an invocation can suspend")
                .hasMessageContaining("configure a chat memory")
                .message()
                .doesNotContain("null");
    }

    @Test
    void a_tool_name_the_ai_service_does_not_have_fails_the_build() {
        assertThatThrownBy(() -> ToolApprovalHarness.service(
                        Mode.BLOCKING,
                        deleteModel(Mode.BLOCKING),
                        services -> services.tools(bank)
                                .toolCallPolicy(ToolCallPolicy.requireApplicationApprovalFor("deleteAcount"))))
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("ToolCallPolicy.requireApplicationApprovalFor([deleteAcount])")
                .hasMessageContaining("names the tool 'deleteAcount'");
    }

    @Test
    void a_tool_name_the_ai_service_does_not_have_fails_the_build_also_inside_strictest() {
        assertThatThrownBy(() -> ToolApprovalHarness.service(
                        Mode.BLOCKING,
                        deleteModel(Mode.BLOCKING),
                        services -> services.tools(bank)
                                .toolCallPolicy(ToolCallPolicy.strictest(
                                        ToolCallPolicy.requireApprovalFor("transferMoney"),
                                        ToolCallPolicy.requireApplicationApprovalFor("deleteAcount")))))
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("names the tool 'deleteAcount'");
    }
}
