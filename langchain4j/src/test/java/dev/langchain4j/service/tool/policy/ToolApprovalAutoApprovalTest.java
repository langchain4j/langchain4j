package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent.DecidedBy;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent.Outcome;
import dev.langchain4j.observability.api.listener.ToolCallDecidedEventListener;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.test.mock.MockChatModel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * A {@link ToolCallApprover} approves or rejects, on behalf of a person, the calls that must be approved, before the AI
 * Service suspends for them: the calls a {@link ToolCallPolicy} requires approval for, and the calls of tools that
 * require approval. The order is fixed: policy, then approver, then your application.
 */
class ToolApprovalAutoApprovalTest {

    interface Assistant {

        Result<String> chat(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    interface AsyncAssistant {

        CompletableFuture<Result<String>> chat(String message);

        CompletableFuture<Result<String>> resume(ToolApprovalResponse response);
    }

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to, @P(name = "amount") int amount) {
            calls.add("transfer " + to + " " + amount);
            return "transferred";
        }

        @Tool
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }
    }

    static class Clock {

        @Tool
        String time() {
            return "12:00";
        }
    }

    static class Weather {

        @Tool
        String weather() {
            return "sunny";
        }
    }

    final Bank bank = new Bank();
    final List<ToolCallDecidedEvent> events = new ArrayList<>();
    final List<ToolCallApproverRequest> approverRequests = new CopyOnWriteArrayList<>();

    /**
     * A rule of the application: transfers up to 50 EUR are approved, the others go to a person.
     */
    final ToolCallApprover smallTransfersApproved = ToolCallApprover.forEachToolCall((call, request) -> {
        approverRequests.add(request);
        int amount = ((Number) call.toolArgumentsAsMap().get("amount")).intValue();
        return amount <= 50
                ? ToolCallApproverDecision.approve()
                : ToolCallApproverDecision.escalate("More than 50 EUR");
    });

    Assistant assistant(MockChatModel model, ToolCallPolicy policy, ToolCallApprover approver) {
        return AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(50))
                .tools(bank)
                .toolCallPolicy(policy)
                .toolCallApprover(approver)
                .registerListeners((ToolCallDecidedEventListener) events::add)
                .build();
    }

    static MockChatModel transferThen(String answer) {
        return MockChatModel.thatResponds(AiMessage.from(toolCall("transfer", Map.of("to", "Bob", "amount", 5))))
                .thenResponds(answer);
    }

    @Test
    void an_approval_by_the_approver_runs_a_tool_that_requires_approval_without_a_suspension() {
        MockChatModel model = transferThen("Sent.");
        Assistant assistant = assistant(model, null, smallTransfersApproved);

        Result<String> result = assistant.chat("Pay Bob 5 EUR");

        assertThat(result.toolApprovalRequest()).isNull();
        assertThat(result.content()).isEqualTo("Sent.");
        assertThat(bank.calls).containsExactly("transfer Bob 5");
        assertThat(events)
                .extracting(ToolCallDecidedEvent::outcome, ToolCallDecidedEvent::decidedBy)
                .containsExactly(tuple(Outcome.APPROVED, DecidedBy.APPROVER));
    }

    @Test
    void without_an_approver_a_plain_allow_does_not_run_a_tool_that_requires_approval() {
        MockChatModel model = transferThen("unused");
        Assistant assistant =
                assistant(model, ToolCallPolicy.forEachToolCall((call, request) -> ToolCallPolicyDecision.allow()), null);

        Result<String> result = assistant.chat("Pay Bob 5 EUR");

        assertThat(result.toolApprovalRequest().toolCallsRequiringApproval())
                .extracting(ToolCallWithStatus::toolName)
                .containsExactly("transfer");
        assertThat(bank.calls).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void a_deny_of_the_policy_wins_and_the_approver_is_not_asked() {
        MockChatModel model = transferThen("I could not send it.");
        Assistant assistant = assistant(
                model,
                ToolCallPolicy.forEachToolCall((call, request) -> ToolCallPolicyDecision.deny("Blocked by policy.")),
                smallTransfersApproved);

        Result<String> result = assistant.chat("Pay Bob 5 EUR");

        assertThat(result.toolApprovalRequest()).isNull();
        assertThat(bank.calls).isEmpty();
        assertThat(approverRequests).isEmpty();
        List<ChatMessage> sent = model.requests().get(1).messages();
        assertThat(((ToolExecutionResultMessage) sent.get(sent.size() - 1)).text()).isEqualTo("Blocked by policy.");
        assertThat(events)
                .extracting(ToolCallDecidedEvent::outcome, ToolCallDecidedEvent::decidedBy)
                .containsExactly(tuple(Outcome.DENIED, DecidedBy.POLICY));
    }

    @Test
    void the_approver_approves_small_transfers_and_escalates_the_others_to_a_person() {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(
                        toolCall("transfer", Map.of("to", "Bob", "amount", 5)),
                        toolCall("transfer", Map.of("to", "Eve", "amount", 5000))))
                .thenResponds("Bob paid, Eve rejected.");
        Assistant assistant = assistant(model, null, smallTransfersApproved);

        Result<String> suspended = assistant.chat("Pay Bob 5 and Eve 5000");

        assertThat(bank.calls).isEmpty();
        assertThat(suspended.toolApprovalRequest().toolCalls())
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.APPROVED, ToolCallWithStatus.Status.APPROVAL_REQUIRED);
        assertThat(suspended.toolApprovalRequest().toolCallsRequiringApproval())
                .extracting(ToolCallPolicyTestData::approvalRequiredReasonOf)
                .containsExactly("More than 50 EUR");

        Result<String> resumed = assistant.resume(suspended.toolApprovalRequest().rejectAll("Not approved."));

        assertThat(resumed.content()).isEqualTo("Bob paid, Eve rejected.");
        assertThat(bank.calls).containsExactly("transfer Bob 5");
        assertThat(events)
                .extracting(ToolCallDecidedEvent::outcome, ToolCallDecidedEvent::decidedBy)
                .containsExactly(tuple(Outcome.APPROVED, DecidedBy.APPROVER), tuple(Outcome.REJECTED, DecidedBy.APPLICATION));
    }

    @Test
    void a_rejection_by_the_approver_does_not_run_the_call_and_the_person_sees_it() {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(
                        toolCall("transfer", Map.of("to", "Mallory", "amount", 5)),
                        toolCall("transfer", Map.of("to", "Eve", "amount", 5000))))
                .thenResponds("Done.");
        ToolCallApprover noMallory = ToolCallApprover.forEachToolCall((call, request) ->
                call.toolArgumentsAsMap().get("to").equals("Mallory")
                        ? ToolCallApproverDecision.reject("Transfers to Mallory are not allowed.")
                        : ToolCallApproverDecision.escalate());
        Assistant assistant = assistant(model, null, noMallory);

        Result<String> suspended = assistant.chat("Pay Mallory 5 and Eve 5000");

        assertThat(suspended.toolApprovalRequest().toolCalls())
                .extracting(ToolCallWithStatus::status, ToolCallPolicyTestData::toolResultTextOf)
                .containsExactly(
                        tuple(ToolCallWithStatus.Status.REJECTED, "Transfers to Mallory are not allowed."),
                        tuple(ToolCallWithStatus.Status.APPROVAL_REQUIRED, null));
        assertThat(events)
                .extracting(ToolCallDecidedEvent::outcome, ToolCallDecidedEvent::decidedBy)
                .containsExactly(tuple(Outcome.REJECTED, DecidedBy.APPROVER));

        assistant.resume(suspended.toolApprovalRequest().approveAll());

        assertThat(bank.calls).containsExactly("transfer Eve 5000");
        List<ChatMessage> sent = model.requests().get(1).messages();
        assertThat(sent)
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .extracting(message -> ((ToolExecutionResultMessage) message).text())
                .containsExactly("Transfers to Mallory are not allowed.", "transferred");
    }

    @Test
    void the_approver_gets_only_the_calls_that_must_be_approved_and_sees_the_others() {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(
                        toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob", "amount", 5))))
                .thenResponds("Done.");
        Assistant assistant = assistant(model, null, smallTransfersApproved);

        assistant.chat("Check my balance and pay Bob 5");

        assertThat(approverRequests).hasSize(1);
        ToolCallApproverRequest request = approverRequests.get(0);
        assertThat(request.toolCallsRequiringApproval()).extracting(ToolCallWithStatus::toolName).containsExactly("transfer");
        assertThat(request.toolCalls())
                .extracting(ToolCallWithStatus::toolName, ToolCallWithStatus::status)
                .containsExactly(
                        tuple("balance", ToolCallWithStatus.Status.ALLOWED),
                        tuple("transfer", ToolCallWithStatus.Status.APPROVAL_REQUIRED));
        assertThat(request.invocationContext().userMessage().singleText()).isEqualTo("Check my balance and pay Bob 5");
        assertThat(bank.calls).containsExactly("balance", "transfer Bob 5");
    }

    @Test
    void an_approval_works_in_an_asynchronous_ai_service() {
        MockChatModel model = transferThen("Sent.");
        AsyncAssistant assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(50))
                .tools(bank)
                .toolCallApprover(smallTransfersApproved)
                .build();

        Result<String> result = assistant.chat("Pay Bob 5 EUR").join();

        assertThat(result.toolApprovalRequest()).isNull();
        assertThat(bank.calls).containsExactly("transfer Bob 5");
    }

    @Test
    void an_approver_without_decide_async_fails_an_asynchronous_ai_service_through_the_future() {
        MockChatModel model = transferThen("unused");
        ToolCallApprover blocking =
                request -> ToolCallApproverResult.from(request.toolCallsRequiringApproval().stream()
                        .map(call -> ToolCallApproverDecision.approve())
                        .toList());
        AsyncAssistant assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(50))
                .tools(bank)
                .toolCallApprover(blocking)
                .build();

        CompletableFuture<Result<String>> future = assistant.chat("Pay Bob 5 EUR");

        assertThat(future)
                .failsWithin(Duration.ofSeconds(10))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(AsyncNotSupportedException.class);
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void an_approver_that_no_call_can_reach_fails_the_build() {
        assertThatThrownBy(() -> AiServices.builder(Assistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(50))
                        .tools(new Weather())
                        .toolCallApprover(smallTransfersApproved)
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("has a tool call approver, but no tool call can require approval")
                .hasMessageContaining("ToolCallPolicy.requireApprovalForAll()");
    }

    @Test
    void an_approver_with_a_policy_that_cannot_require_approval_fails_the_build() {
        assertThatThrownBy(() -> AiServices.builder(Assistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(50))
                        .tools(new Weather())
                        .toolCallPolicy(ToolCallPolicy.limitCalls("weather", 3))
                        .toolCallApprover(smallTransfersApproved)
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("no tool call can require approval");
    }

    @Test
    void an_approver_with_a_policy_that_leaves_every_call_to_the_application_fails_the_build() {
        assertThatThrownBy(() -> AiServices.builder(Assistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(50))
                        .tools(new Weather())
                        .toolCallPolicy(ToolCallPolicy.strictest(
                                ToolCallPolicy.requireApplicationApprovalFor("weather"),
                                ToolCallPolicy.limitCalls("weather", 3)))
                        .toolCallApprover(smallTransfersApproved)
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("no tool call can require approval")
                .hasMessageContaining("ToolCallPolicy.requireApplicationApprovalFor");
    }

    @Test
    void an_approver_with_a_policy_that_leaves_some_calls_to_it_builds() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds("Hi."))
                .chatMemory(MessageWindowChatMemory.withMaxMessages(50))
                .tools(new Weather(), new Clock())
                .toolCallPolicy(ToolCallPolicy.strictest(
                        ToolCallPolicy.requireApplicationApprovalFor("weather"),
                        ToolCallPolicy.requireApprovalFor("time")))
                .toolCallApprover(smallTransfersApproved)
                .build();

        assertThat(assistant.chat("Hello").content()).isEqualTo("Hi.");
    }

    @Test
    void an_approver_with_a_tool_provider_builds_since_the_provider_can_bring_tools_that_require_approval() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds("Hi."))
                .chatMemory(MessageWindowChatMemory.withMaxMessages(50))
                .toolProvider(request -> ToolProviderResult.builder().build())
                .toolCallApprover(smallTransfersApproved)
                .build();

        assertThat(assistant.chat("Hello").content()).isEqualTo("Hi.");
    }

    @Test
    void with_require_approval_for_all_the_approver_decides_every_call() {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(toolCall("weather", Map.of())))
                .thenResponds("It is sunny.");
        List<String> decided = new CopyOnWriteArrayList<>();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(50))
                .tools(new Weather())
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .toolCallApprover(ToolCallApprover.forEachToolCall((call, request) -> {
                    decided.add(call.toolName());
                    return ToolCallApproverDecision.approve();
                }))
                .build();

        Result<String> result = assistant.chat("How is the weather?");

        assertThat(result.content()).isEqualTo("It is sunny.");
        assertThat(decided).containsExactly("weather");
    }
}
