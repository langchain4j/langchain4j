package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.model.output.FinishReason.TOOL_EXECUTION;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.type;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.observability.api.listener.ToolCallDecidedListener;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException.Kind;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolApprovalBlockingTest {

    interface Assistant {

        Result<String> chat(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    static class Bank {

        final List<String> calls = new ArrayList<>();

        @Tool
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to, @P(name = "amount") int amount) {
            calls.add("transfer " + to + " " + amount);
            return "transferred";
        }

        @Tool
        String deleteAccount() {
            calls.add("deleteAccount");
            return "deleted";
        }
    }

    final Bank bank = new Bank();
    final MessageWindowChatMemory memory = MessageWindowChatMemory.withMaxMessages(50);
    final List<ToolCallDecidedEvent> decidedEvents = new ArrayList<>();
    final List<ToolExecutedEvent> executedEvents = new ArrayList<>();

    Assistant assistant(MockChatModel model, ToolCallPolicy policy) {
        return AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .toolCallPolicy(policy)
                .registerListeners(
                        (ToolCallDecidedListener) decidedEvents::add,
                        (ToolExecutedEventListener) executedEvents::add)
                .build();
    }

    static MockChatModel balanceAndTransferThen(String answer) {
        return MockChatModel.thatResponds(AiMessage.from(
                        toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob", "amount", 5))))
                .thenResponds(answer);
    }

    @Test
    void suspends_without_running_any_call_of_the_round_then_resumes_with_the_approved_calls() {
        MockChatModel model = balanceAndTransferThen("Done: 5 EUR sent to Bob.");
        Assistant assistant = assistant(model, null);

        Result<String> suspended = assistant.chat("Pay Bob 5 EUR if I have enough money");

        assertThat(suspended.content()).isNull();
        assertThat(suspended.finalResponse()).isNull();
        assertThat(suspended.finishReason()).isEqualTo(TOOL_EXECUTION);
        assertThat(suspended.toolExecutions()).isEmpty();
        assertThat(suspended.intermediateResponses())
                .singleElement()
                .satisfies(response ->
                        assertThat(response.aiMessage().toolExecutionRequests()).hasSize(2));
        ToolApprovalRequest request = suspended.toolApprovalRequest();
        assertThat(request.suspendedMethodKey())
                .isEqualTo(Assistant.class.getName() + "#chat(java.lang.String)");
        assertThat(request.toolCalls())
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.ALLOWED, ToolCallWithStatus.Status.APPROVAL_REQUIRED);
        assertThat(request.pendingToolCalls())
                .extracting(call -> call.toolExecutionRequest().name())
                .containsExactly("transfer");
        assertThat(bank.calls).isEmpty();
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).contains(request);

        Result<String> resumed = assistant.resume(request.approveAll());

        assertThat(resumed.content()).isEqualTo("Done: 5 EUR sent to Bob.");
        assertThat(resumed.toolApprovalRequest()).isNull();
        // the suspended invocation reported the suspended response: the resume reports only what it received
        assertThat(resumed.intermediateResponses()).isEmpty();
        assertThat(resumed.finalResponse().aiMessage().text()).isEqualTo("Done: 5 EUR sent to Bob.");
        assertThat(bank.calls).containsExactly("balance", "transfer Bob 5");
        assertThat(resumed.toolExecutions())
                .extracting(execution -> execution.request().name())
                .containsExactly("balance", "transfer");
        List<ChatMessage> sent = model.requests().get(1).messages();
        assertThat(sent.subList(sent.size() - 2, sent.size()))
                .extracting(message -> ((ToolExecutionResultMessage) message).text())
                .containsExactly("100 EUR", "transferred");
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).isEmpty();
        assertThat(decidedEvents)
                .extracting(ToolCallDecidedEvent::outcome)
                .containsExactly(ToolCallDecidedEvent.Outcome.ALLOWED, ToolCallDecidedEvent.Outcome.APPROVED);
    }

    @Test
    void a_rejected_call_does_not_run_and_the_llm_gets_the_rejection_text() {
        MockChatModel model = balanceAndTransferThen("I did not send the money.");
        Assistant assistant = assistant(model, null);

        Result<String> suspended = assistant.chat("Pay Bob 5 EUR");
        Result<String> resumed = assistant.resume(suspended.toolApprovalRequest().rejectAll("The user said no."));

        assertThat(resumed.content()).isEqualTo("I did not send the money.");
        assertThat(bank.calls).containsExactly("balance");
        assertThat(resumed.toolExecutions())
                .extracting(ToolExecution::request)
                .extracting(request -> request.name())
                .containsExactly("balance");
        assertThat(executedEvents).extracting(event -> event.request().name()).containsExactly("balance");
        List<ChatMessage> sent = model.requests().get(1).messages();
        ToolExecutionResultMessage rejection = (ToolExecutionResultMessage) sent.get(sent.size() - 1);
        assertThat(rejection.text()).isEqualTo("The user said no.");
        assertThat(rejection.isError()).isNotEqualTo(Boolean.TRUE);
        assertThat(decidedEvents)
                .extracting(ToolCallDecidedEvent::outcome)
                .containsExactly(ToolCallDecidedEvent.Outcome.ALLOWED, ToolCallDecidedEvent.Outcome.REJECTED);
    }

    @Test
    void a_policy_that_denies_a_call_lets_the_others_run_without_a_suspension() {
        MockChatModel model = MockChatModel.thatResponds(
                        AiMessage.from(toolCall("balance", Map.of()), toolCall("deleteAccount", Map.of())))
                .thenResponds("I can't delete your account.");
        ToolCallPolicy denyDeletes = request -> ToolCallPolicyResult.from(request.toolCalls().stream()
                .map(call -> call.toolName().equals("deleteAccount")
                        ? ToolCallPolicyDecision.deny("Deleting accounts is not allowed.")
                        : ToolCallPolicyDecision.allow())
                .toList());
        Assistant assistant = assistant(model, denyDeletes);

        Result<String> result = assistant.chat("Delete my account");

        assertThat(result.toolApprovalRequest()).isNull();
        assertThat(result.content()).isEqualTo("I can't delete your account.");
        assertThat(bank.calls).containsExactly("balance");
        List<ChatMessage> sent = model.requests().get(1).messages();
        assertThat(((ToolExecutionResultMessage) sent.get(sent.size() - 1)).text())
                .isEqualTo("Deleting accounts is not allowed.");
        assertThat(decidedEvents)
                .extracting(ToolCallDecidedEvent::outcome)
                .containsExactly(ToolCallDecidedEvent.Outcome.ALLOWED, ToolCallDecidedEvent.Outcome.DENIED);
    }

    @Test
    void a_new_message_while_calls_wait_for_approval_fails_before_anything_is_stored_or_sent() {
        MockChatModel model = balanceAndTransferThen("unused");
        Assistant assistant = assistant(model, null);
        assistant.chat("Pay Bob 5 EUR");
        List<ChatMessage> before = List.copyOf(memory.messages());

        assertThatThrownBy(() -> assistant.chat("Hello?"))
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("wait for approval")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.CALLS_WAIT_FOR_APPROVAL);

        assertThat(memory.messages()).isEqualTo(before);
        assertThat(model.requests()).hasSize(1);
    }

    @Test
    void a_second_resume_fails_fast() {
        MockChatModel model = balanceAndTransferThen("Done.");
        Assistant assistant = assistant(model, null);
        ToolApprovalResponse response = assistant.chat("Pay Bob 5 EUR").toolApprovalRequest().approveAll();
        assistant.resume(response);

        assertThatThrownBy(() -> assistant.resume(response))
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("Nothing to resume")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.NOTHING_TO_RESUME);
        assertThat(bank.calls).containsExactly("balance", "transfer Bob 5");
    }

    @Test
    void a_changed_suspension_record_fails_fast() {
        MockChatModel model = balanceAndTransferThen("unused");
        Assistant assistant = assistant(model, null);
        ToolApprovalRequest suspended = assistant.chat("Pay Bob 5 EUR").toolApprovalRequest();
        String forged = suspended.toJson().replace("\\\"amount\\\":5", "\\\"amount\\\":5000");
        assertThat(forged).isNotEqualTo(suspended.toJson());

        assertThatThrownBy(() -> assistant.resume(ToolApprovalRequest.fromJson(forged).approveAll()))
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("does not answer")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.RESPONSE_DOES_NOT_MATCH);
        assertThat(bank.calls).isEmpty();
    }

    static class Notifier {

        final List<String> sent = new ArrayList<>();

        @Tool(requiresApproval = true, returnBehavior = ReturnBehavior.IMMEDIATE)
        String notifyTeam() {
            sent.add("notified");
            return "notified";
        }
    }

    @Test
    void an_immediate_tool_approved_on_resume_ends_the_invocation_without_another_llm_call() {
        Notifier notifier = new Notifier();
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(toolCall("notifyTeam", Map.of())));
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(notifier)
                .build();

        Result<String> suspended = assistant.chat("Notify the team");
        Result<String> resumed = assistant.resume(suspended.toolApprovalRequest().approveAll());

        assertThat(notifier.sent).containsExactly("notified");
        assertThat(model.requests()).hasSize(1);
        assertThat(resumed.content()).isNull();
        assertThat(resumed.toolApprovalRequest()).isNull();
        assertThat(resumed.intermediateResponses()).isEmpty();
        assertThat(resumed.finalResponse().aiMessage().toolExecutionRequests())
                .extracting(call -> call.name())
                .containsExactly("notifyTeam");
        assertThat(resumed.toolExecutions()).extracting(e -> e.result()).containsExactly("notified");
    }

    @Test
    void a_resume_can_suspend_again() {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(toolCall("transfer", Map.of("to", "Bob", "amount", 5))))
                .thenResponds(AiMessage.from(toolCall("transfer", Map.of("to", "Ann", "amount", 7))))
                .thenResponds("Both sent.");
        Assistant assistant = assistant(model, null);

        Result<String> first = assistant.chat("Pay Bob 5 and Ann 7, one after the other");
        Result<String> second = assistant.resume(first.toolApprovalRequest().approveAll());

        assertThat(second.content()).isNull();
        assertThat(second.toolApprovalRequest().suspendedMethodKey())
                .isEqualTo(first.toolApprovalRequest().suspendedMethodKey());
        assertThat(bank.calls).containsExactly("transfer Bob 5");

        Result<String> third = assistant.resume(second.toolApprovalRequest().approveAll());

        assertThat(third.content()).isEqualTo("Both sent.");
        assertThat(bank.calls).containsExactly("transfer Bob 5", "transfer Ann 7");
    }
}
