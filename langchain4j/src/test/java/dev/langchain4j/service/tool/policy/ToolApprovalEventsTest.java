package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.policy;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.observability.api.event.AiServiceCompletedEvent;
import dev.langchain4j.observability.api.event.AiServiceErrorEvent;
import dev.langchain4j.observability.api.event.AiServiceStartedEvent;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent;
import dev.langchain4j.observability.api.event.ToolCallEscalatedEvent;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.observability.api.listener.AiServiceCompletedListener;
import dev.langchain4j.observability.api.listener.AiServiceErrorListener;
import dev.langchain4j.observability.api.listener.AiServiceStartedListener;
import dev.langchain4j.observability.api.listener.ToolCallDecidedListener;
import dev.langchain4j.observability.api.listener.ToolCallEscalatedListener;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.AfterToolExecutionEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.BeforeToolExecutionEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.FinalResponseEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.IntermediateResponseEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.ToolApprovalRequestedEvent;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.StreamingAssistant;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The events of an invocation that suspends for approval and of its resume: a {@link ToolCallDecidedEvent} for each
 * outcome, a {@link ToolExecutedEvent} only for the calls that ran, the start and the completion of each invocation,
 * and the events of a reactive stream. Every scenario runs in the 4 modes of an AI Service, unless it cannot differ by
 * mode.
 */
class ToolApprovalEventsTest {

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }

        @Tool
        String deleteAccount() {
            calls.add("deleteAccount");
            return "deleted";
        }

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to) {
            calls.add("transfer " + to);
            return "transferred";
        }
    }

    final Bank bank = new Bank();
    final List<ToolCallDecidedEvent> decided = new CopyOnWriteArrayList<>();
    final List<ToolCallEscalatedEvent> escalated = new CopyOnWriteArrayList<>();
    final List<ToolExecutedEvent> executed = new CopyOnWriteArrayList<>();
    final List<AiServiceStartedEvent> started = new CopyOnWriteArrayList<>();
    final List<AiServiceCompletedEvent> completed = new CopyOnWriteArrayList<>();
    final List<AiServiceErrorEvent> errors = new CopyOnWriteArrayList<>();

    Service service(Mode mode, Model model, ToolCallPolicy policy) {
        return service(mode, model, policy, null);
    }

    Service service(Mode mode, Model model, ToolCallPolicy policy, ToolCallApprover approver) {
        return ToolApprovalHarness.service(mode, model, services -> services.tools(bank)
                .toolCallPolicy(policy)
                .toolCallApprover(approver)
                .registerListeners(
                        (ToolCallDecidedListener) decided::add,
                        (ToolCallEscalatedListener) escalated::add,
                        (ToolExecutedEventListener) executed::add,
                        (AiServiceStartedListener) started::add,
                        (AiServiceCompletedListener) completed::add,
                        (AiServiceErrorListener) errors::add));
    }

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"BLOCKING", "ASYNC"})
    void a_resume_that_fails_its_claim_reports_the_start_before_the_error(Mode mode) {
        var model = model(mode, AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))));
        var events = new CopyOnWriteArrayList<String>();
        var service = ToolApprovalHarness.service(mode, model, services -> services.tools(bank)
                .registerListeners(
                        (AiServiceStartedListener) event -> events.add("started"),
                        (AiServiceErrorListener) event -> events.add("error")));
        var response = service.chat("Pay Bob")
                .suspension()
                .approveAll();
        events.clear();

        var attempt = ToolRoundDecider.whileClaimed(response, () -> service.resume(response));

        assertThat(attempt.failure())
                .isInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("Another resume");
        assertThat(events).containsExactly("started", "error");
        assertThat(bank.calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void each_outcome_is_reported_with_its_texts_and_only_the_calls_that_ran_are_reported_as_executed(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(
                        toolCall("balance", Map.of()),
                        toolCall("deleteAccount", Map.of()),
                        toolCall("transfer", Map.of("to", "Ann")),
                        toolCall("transfer", Map.of("to", "Bob"))),
                AiMessage.from("Done."));
        ToolCallPolicy policy = policy(call -> switch (call.name()) {
            case "deleteAccount" -> ToolCallPolicyDecision.deny("No deletes.");
            case "transfer" -> ToolCallPolicyDecision.requireApproval("A payment.");
            default -> ToolCallPolicyDecision.allow();
        });
        Service service = service(mode, model, policy);

        ToolApprovalRequest suspended = service.chat("Do it all").suspension();

        // the calls the policy settled are reported when it decides; the calls that wait, once they are answered
        assertThat(decided)
                .extracting(
                        event -> event.toolExecutionRequest().name(),
                        ToolCallDecidedEvent::outcome,
                        ToolCallDecidedEvent::toolResultText,
                        ToolCallDecidedEvent::approvalRequiredReason)
                .containsExactly(
                        tuple("balance", ToolCallDecidedEvent.Outcome.ALLOWED, null, null),
                        tuple("deleteAccount", ToolCallDecidedEvent.Outcome.DENIED, "No deletes.", null));
        assertThat(executed).isEmpty();

        ToolApprovalResponse response = suspended.decide(call ->
                call.toolExecutionRequest().arguments().contains("Ann")
                        ? ToolApprovalDecision.approve()
                        : ToolApprovalDecision.reject("Not Bob."));
        assertThat(service.resume(response).answer()).isEqualTo("Done.");

        assertThat(decided.subList(2, decided.size()))
                .extracting(
                        event -> event.toolExecutionRequest().arguments(),
                        ToolCallDecidedEvent::outcome,
                        ToolCallDecidedEvent::toolResultText,
                        ToolCallDecidedEvent::approvalRequiredReason)
                .containsExactly(
                        tuple("{\"to\":\"Ann\"}", ToolCallDecidedEvent.Outcome.APPROVED, null, "A payment."),
                        tuple("{\"to\":\"Bob\"}", ToolCallDecidedEvent.Outcome.REJECTED, "Not Bob.", "A payment."));
        assertThat(executed)
                .extracting(event -> event.request().name() + " " + event.request().arguments())
                .containsExactlyInAnyOrder("balance {}", "transfer {\"to\":\"Ann\"}");
        assertThat(bank.calls).containsExactlyInAnyOrder("balance", "transfer Ann");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void each_event_says_who_decided_and_carries_the_attributes_of_the_deciding_decision(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(
                        toolCall("balance", Map.of()),
                        toolCall("deleteAccount", Map.of()),
                        toolCall("transfer", Map.of("to", "Ann")),
                        toolCall("transfer", Map.of("to", "Bob"))),
                AiMessage.from("Done."));
        ToolCallPolicy policy = policy(call -> switch (call.name()) {
            case "balance" -> ToolCallPolicyDecision.allow().withAttributes(Map.of("rule", "read-only"));
            case "deleteAccount" ->
                ToolCallPolicyDecision.deny("No deletes.").withAttributes(Map.of("rule", "no deletes"));
            default -> ToolCallPolicyDecision.requireApproval().withAttributes(Map.of("score", 0.9));
        });
        ToolCallApprover approver = ToolCallApprover.forEachToolCall((call, request) -> call.toolArguments().contains("Ann")
                ? ToolCallApproverDecision.approve().withAttributes(Map.of("rule", "known payee"))
                : ToolCallApproverDecision.escalate());
        Service service = service(mode, model, policy, approver);
        ToolApprovalRequest suspended = service.chat("Do it all").suspension();

        service.resume(suspended.decide(call -> ToolApprovalDecision.approve()
                        .withAttributes(Map.of("approvedBy", "alice", "approvedAt", "2026-12-02T10:00:00Z"))))
                .answer();

        assertThat(decided)
                .extracting(
                        event -> event.toolExecutionRequest().name() + " " + event.toolExecutionRequest().arguments(),
                        ToolCallDecidedEvent::outcome,
                        ToolCallDecidedEvent::decidedBy,
                        ToolCallDecidedEvent::attributes)
                .containsExactlyInAnyOrder(
                        tuple(
                                "balance {}",
                                ToolCallDecidedEvent.Outcome.ALLOWED,
                                ToolCallDecidedEvent.DecidedBy.POLICY,
                                Map.of("rule", "read-only")),
                        tuple(
                                "deleteAccount {}",
                                ToolCallDecidedEvent.Outcome.DENIED,
                                ToolCallDecidedEvent.DecidedBy.POLICY,
                                Map.of("rule", "no deletes")),
                        tuple(
                                "transfer {\"to\":\"Ann\"}",
                                ToolCallDecidedEvent.Outcome.APPROVED,
                                ToolCallDecidedEvent.DecidedBy.APPROVER,
                                Map.of("rule", "known payee")),
                        // the attributes of the policy's "require approval" are not kept while the invocation waits
                        tuple(
                                "transfer {\"to\":\"Bob\"}",
                                ToolCallDecidedEvent.Outcome.APPROVED,
                                ToolCallDecidedEvent.DecidedBy.APPLICATION,
                                Map.of("approvedBy", "alice", "approvedAt", "2026-12-02T10:00:00Z")));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_suspended_invocation_and_the_resume_each_report_their_start_and_completion(Mode mode) {
        Model model = model(mode, AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))), AiMessage.from("Done."));
        Service service = service(mode, model, null);

        ToolApprovalRequest suspended = service.chat("Pay Bob").suspension();

        assertThat(started).hasSize(1);
        assertThat(completed).hasSize(1);
        assertThat(errors).isEmpty();
        if (!mode.isStreaming()) {
            assertThat(completed.get(0).result())
                    .get()
                    .satisfies(result -> assertThat(((Result<?>) result).toolApprovalRequest()).isEqualTo(suspended));
        }

        service.resume(suspended.approveAll()).answer();

        assertThat(started).hasSize(2);
        assertThat(completed).hasSize(2);
        assertThat(errors).isEmpty();
        // the resume reports the user message of the conversation it continues
        assertThat(started.get(1).userMessage().singleText()).isEqualTo("Pay Bob");
        assertThat(started.get(1).invocationContext().invocationId())
                .isNotEqualTo(started.get(0).invocationContext().invocationId());
        assertThat(completed.get(1).invocationContext().invocationId())
                .isEqualTo(started.get(1).invocationContext().invocationId());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_resume_that_finds_nothing_to_resume_reports_an_error_but_no_start_in_every_mode(Mode mode) {
        Model model = model(mode, AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))), AiMessage.from("Done."));
        Service service = service(mode, model, null);
        ToolApprovalResponse approval = service.chat("Pay Bob").suspension().approveAll();
        service.resume(approval).answer();

        End second = service.resume(approval);

        assertThat(second.failure()).isExactlyInstanceOf(ToolApprovalStateException.class);
        assertThat(started).hasSize(2);
        assertThat(completed).hasSize(2);
        // the blocking, asynchronous and TokenStream modes report the failure as an error event
        assertThat(errors)
                .singleElement()
                .satisfies(error -> assertThat(error.error()).isExactlyInstanceOf(ToolApprovalStateException.class));
    }

    /**
     * The whole route of the calls, in order: the escalations (who escalated, why) and the final decisions (outcome,
     * who decided, the tool result text).
     */
    private final List<String> route = new CopyOnWriteArrayList<>();

    private Service routedService(Mode mode, Model model, ToolCallPolicy policy, ToolCallApprover approver) {
        return ToolApprovalHarness.service(mode, model, services -> services.tools(bank)
                .toolCallPolicy(policy)
                .toolCallApprover(approver)
                .registerListeners(
                        (ToolCallEscalatedListener) event -> {
                            escalated.add(event);
                            route.add("escalated by " + event.escalatedBy() + " (" + event.approvalRequiredReason() + ")");
                        },
                        (ToolCallDecidedListener) event -> {
                            decided.add(event);
                            route.add("decided " + event.outcome() + " by " + event.decidedBy()
                                    + (event.toolResultText() == null ? "" : " (" + event.toolResultText() + ")"));
                        }));
    }

    private Model transferModel(Mode mode) {
        return model(mode, AiMessage.from(toolCall("transfer", Map.of("to", "Ann"))), AiMessage.from("Done."));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_allowed_call_reports_one_decision_and_no_escalation(Mode mode) {
        Model model = model(mode, AiMessage.from(toolCall("balance", Map.of())), AiMessage.from("Done."));
        Service service = routedService(mode, model, policy(call -> ToolCallPolicyDecision.allow()), null);

        assertThat(service.chat("Balance?").answer()).isEqualTo("Done.");

        assertThat(route).containsExactly("decided ALLOWED by POLICY");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_denied_call_reports_one_decision_and_no_escalation(Mode mode) {
        Model model = model(mode, AiMessage.from(toolCall("deleteAccount", Map.of())), AiMessage.from("Done."));
        Service service = routedService(
                mode, model, policy(call -> ToolCallPolicyDecision.deny("No deletes.")), null);

        assertThat(service.chat("Delete it").answer()).isEqualTo("Done.");

        assertThat(route).containsExactly("decided DENIED by POLICY (No deletes.)");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_call_the_policy_requires_approval_for_and_the_approver_approves_reports_the_whole_route(Mode mode) {
        Service service = routedService(
                mode,
                transferModel(mode),
                policy(call -> ToolCallPolicyDecision.requireApproval("A payment.")),
                ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.approve()));

        assertThat(service.chat("Pay Ann").answer()).isEqualTo("Done.");

        assertThat(route).containsExactly("escalated by POLICY (A payment.)", "decided APPROVED by APPROVER");
        assertThat(bank.calls).containsExactly("transfer Ann");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_call_the_policy_requires_approval_for_and_the_approver_rejects_reports_the_whole_route(Mode mode) {
        Service service = routedService(
                mode,
                transferModel(mode),
                policy(call -> ToolCallPolicyDecision.requireApproval("A payment.")),
                ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.reject("Not Ann.")));

        assertThat(service.chat("Pay Ann").answer()).isEqualTo("Done.");

        assertThat(route)
                .containsExactly("escalated by POLICY (A payment.)", "decided REJECTED by APPROVER (Not Ann.)");
        assertThat(bank.calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_call_the_approver_escalates_reports_the_whole_route_until_the_application_approves(Mode mode) {
        Service service = routedService(
                mode,
                transferModel(mode),
                policy(call -> ToolCallPolicyDecision.requireApproval("A payment.")),
                ToolCallApprover.forEachToolCall((call, request) ->
                        ToolCallApproverDecision.escalate("Large amount").withAttributes(Map.of("score", 0.7))));

        ToolApprovalRequest suspended = service.chat("Pay Ann").suspension();

        assertThat(route).containsExactly("escalated by POLICY (A payment.)", "escalated by APPROVER (Large amount)");
        assertThat(escalated).extracting(ToolCallEscalatedEvent::attributes).containsExactly(Map.of(), Map.of("score", 0.7));

        service.resume(suspended.approveAll()).answer();

        assertThat(route)
                .containsExactly(
                        "escalated by POLICY (A payment.)",
                        "escalated by APPROVER (Large amount)",
                        "decided APPROVED by APPLICATION");
        assertThat(decided).extracting(ToolCallDecidedEvent::approvalRequiredReason).containsExactly("Large amount");
        assertThat(bank.calls).containsExactly("transfer Ann");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_call_the_approver_escalates_reports_the_whole_route_until_the_application_rejects(Mode mode) {
        Service service = routedService(
                mode,
                transferModel(mode),
                policy(call -> ToolCallPolicyDecision.requireApproval("A payment.")),
                ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.escalate()));

        ToolApprovalRequest suspended = service.chat("Pay Ann").suspension();
        service.resume(suspended.rejectAll("The user said no.")).answer();

        assertThat(route)
                .containsExactly(
                        "escalated by POLICY (A payment.)",
                        "escalated by APPROVER (null)",
                        "decided REJECTED by APPLICATION (The user said no.)");
        assertThat(bank.calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_tool_that_requires_approval_without_a_policy_reports_the_requirement_then_the_application(Mode mode) {
        Service service = routedService(mode, transferModel(mode), null, null);

        ToolApprovalRequest suspended = service.chat("Pay Ann").suspension();

        assertThat(route).containsExactly("escalated by POLICY (null)");

        service.resume(suspended.approveAll()).answer();

        assertThat(route).containsExactly("escalated by POLICY (null)", "decided APPROVED by APPLICATION");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_tool_that_requires_approval_without_a_policy_reports_the_requirement_then_the_rejection(Mode mode) {
        Service service = routedService(mode, transferModel(mode), null, null);

        ToolApprovalRequest suspended = service.chat("Pay Ann").suspension();
        service.resume(suspended.rejectAll("No.")).answer();

        assertThat(route).containsExactly("escalated by POLICY (null)", "decided REJECTED by APPLICATION (No.)");
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void a_reactive_stream_reports_the_suspension_last_and_its_resume_reports_only_the_calls_that_ran() {
        Model model = model(
                Mode.REACTIVE,
                AiMessage.from(toolCall("deleteAccount", Map.of()), toolCall("transfer", Map.of("to", "Bob"))),
                AiMessage.from("Done."));
        Service service = service(
                Mode.REACTIVE,
                model,
                policy(call -> call.name().equals("deleteAccount")
                        ? ToolCallPolicyDecision.deny("No deletes.")
                        : ToolCallPolicyDecision.allow()));

        End suspended = service.chat("Delete and pay");

        List<AiServiceStreamingEvent> suspendedEvents = suspended.events();
        assertThat(suspendedEvents.get(suspendedEvents.size() - 1)).isInstanceOf(ToolApprovalRequestedEvent.class);
        assertThat(suspendedEvents.get(suspendedEvents.size() - 2))
                .isInstanceOfSatisfying(IntermediateResponseEvent.class, event -> assertThat(
                                event.chatResponse().aiMessage().toolExecutionRequests())
                        .hasSize(2));
        assertThat(suspendedEvents)
                .noneMatch(event -> event instanceof BeforeToolExecutionEvent
                        || event instanceof AfterToolExecutionEvent
                        || event instanceof FinalResponseEvent);

        End resumed = service.resume(suspended.suspension().approveAll());

        List<AiServiceStreamingEvent> resumedEvents = resumed.events();
        assertThat(resumedEvents.get(resumedEvents.size() - 1)).isInstanceOf(FinalResponseEvent.class);
        assertThat(resumedEvents)
                .filteredOn(AfterToolExecutionEvent.class::isInstance)
                .extracting(event -> ((AfterToolExecutionEvent) event).toolExecution().request().name())
                .containsExactly("transfer");
        assertThat(resumedEvents)
                .filteredOn(BeforeToolExecutionEvent.class::isInstance)
                .extracting(event -> ((BeforeToolExecutionEvent) event).beforeToolExecution().request().name())
                .containsExactly("transfer");
        // the suspended response was reported by the suspended stream
        assertThat(resumedEvents)
                .filteredOn(IntermediateResponseEvent.class::isInstance)
                .isEmpty();
    }

    @Test
    void a_token_stream_reports_the_suspension_last_and_its_resume_reports_only_the_calls_that_ran() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolCall("deleteAccount", Map.of()), toolCall("transfer", Map.of("to", "Bob"))),
                AiMessage.from("Done."));
        StreamingAssistant assistant = AiServices.builder(StreamingAssistant.class)
                .streamingChatModel(model)
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(100))
                .tools(bank)
                .toolCallPolicy(policy(call -> call.name().equals("deleteAccount")
                        ? ToolCallPolicyDecision.deny("No deletes.")
                        : ToolCallPolicyDecision.allow()))
                .build();

        List<String> suspended = callbacks(assistant.chat("default", "Delete and pay", new InvocationParameters()));

        assertThat(suspended).containsExactly("intermediate response with 2 calls", "approval requested for transfer");

        List<String> resumed =
                callbacks(assistant.resume("default", suspendedRequest.approveAll(), new InvocationParameters()));

        assertThat(resumed.subList(0, 2)).containsExactly("before transfer", "executed transfer");
        assertThat(resumed.get(resumed.size() - 1)).isEqualTo("complete Done.");
        assertThat(resumed.subList(2, resumed.size() - 1)).allMatch(callback -> callback.startsWith("partial "));
        assertThat(String.join("", resumed.subList(2, resumed.size() - 1).stream()
                        .map(callback -> callback.substring("partial ".length()))
                        .toList()))
                .isEqualTo("Done.");
        assertThat(bank.calls).containsExactly("transfer Bob");
    }

    private ToolApprovalRequest suspendedRequest;

    /**
     * Starts the stream and returns its callbacks, in order, once it suspended, completed or failed.
     */
    private List<String> callbacks(TokenStream stream) throws Exception {
        List<String> callbacks = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> end = new CompletableFuture<>();
        stream.onPartialResponse(text -> callbacks.add("partial " + text))
                .onIntermediateResponse(response -> callbacks.add("intermediate response with "
                        + response.aiMessage().toolExecutionRequests().size() + " calls"))
                .beforeToolExecution(before -> callbacks.add("before " + before.request().name()))
                .onToolExecuted(execution -> callbacks.add("executed " + execution.request().name()))
                .onToolApprovalRequested(request -> {
                    suspendedRequest = request;
                    callbacks.add("approval requested for "
                            + String.join(",", request.pendingToolCalls().stream()
                                    .map(call -> call.toolExecutionRequest().name())
                                    .toList()));
                    end.complete(null);
                })
                .onCompleteResponse(response -> {
                    callbacks.add("complete " + response.aiMessage().text());
                    end.complete(null);
                })
                .onError(error -> {
                    callbacks.add("error " + error);
                    end.complete(null);
                })
                .start();
        end.get(ToolApprovalHarness.TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        return callbacks;
    }
}
