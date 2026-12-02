package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent;
import dev.langchain4j.observability.api.listener.ToolCallDecidedEventListener;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * A policy can approve calls on behalf of a person with {@link ToolCallPolicyDecision#approve()}: such calls run without
 * a suspension, also calls of tools that require approval, while a plain {@link ToolCallPolicyDecision#allow()} never lets
 * those run.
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

    final Bank bank = new Bank();
    final List<ToolCallDecidedEvent> events = new ArrayList<>();

    /**
     * A policy that applies {@code decision} to every call, and implements decideAsync.
     */
    static ToolCallPolicy everyCall(Function<String, ToolCallPolicyDecision> decision) {
        return new ToolCallPolicy() {
            @Override
            public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                return ToolCallPolicyResult.from(request.toolExecutionRequests().stream()
                        .map(call -> decision.apply(call.name()))
                        .toList());
            }

            @Override
            public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
                return CompletableFuture.completedFuture(decide(request));
            }
        };
    }

    Assistant assistant(MockChatModel model, ToolCallPolicy policy) {
        return AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(50))
                .tools(bank)
                .toolCallPolicy(policy)
                .registerListeners((ToolCallDecidedEventListener) events::add)
                .build();
    }

    static MockChatModel transferThen(String answer) {
        return MockChatModel.thatResponds(AiMessage.from(toolCall("transfer", Map.of("to", "Bob", "amount", 5))))
                .thenResponds(answer);
    }

    @Test
    void an_approval_by_the_policy_runs_a_tool_that_requires_approval_without_a_suspension() {
        MockChatModel model = transferThen("Sent.");
        Assistant assistant = assistant(model, everyCall(name -> ToolCallPolicyDecision.approve()));

        Result<String> result = assistant.chat("Pay Bob 5 EUR");

        assertThat(result.toolApprovalRequest()).isNull();
        assertThat(result.content()).isEqualTo("Sent.");
        assertThat(bank.calls).containsExactly("transfer Bob 5");
        assertThat(events).extracting(ToolCallDecidedEvent::outcome).containsExactly(ToolCallDecidedEvent.Outcome.APPROVED);
    }

    @Test
    void a_plain_allow_does_not_run_a_tool_that_requires_approval() {
        MockChatModel model = transferThen("unused");
        Assistant assistant = assistant(model, everyCall(name -> ToolCallPolicyDecision.allow()));

        Result<String> result = assistant.chat("Pay Bob 5 EUR");

        assertThat(result.toolApprovalRequest().toolCallsToApprove())
                .extracting(call -> call.toolExecutionRequest().name())
                .containsExactly("transfer");
        assertThat(bank.calls).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void a_deny_of_a_tool_that_requires_approval_wins() {
        MockChatModel model = transferThen("I could not send it.");
        Assistant assistant = assistant(model, everyCall(name -> ToolCallPolicyDecision.deny("Blocked by policy.")));

        Result<String> result = assistant.chat("Pay Bob 5 EUR");

        assertThat(result.toolApprovalRequest()).isNull();
        assertThat(bank.calls).isEmpty();
        List<ChatMessage> sent = model.requests().get(1).messages();
        assertThat(((ToolExecutionResultMessage) sent.get(sent.size() - 1)).text()).isEqualTo("Blocked by policy.");
        assertThat(events).extracting(ToolCallDecidedEvent::outcome).containsExactly(ToolCallDecidedEvent.Outcome.DENIED);
    }

    @Test
    void approval_of_some_calls_and_a_suspension_for_the_others() {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(
                        toolCall("transfer", Map.of("to", "Bob", "amount", 5)),
                        toolCall("transfer", Map.of("to", "Eve", "amount", 5000))))
                .thenResponds("Bob paid, Eve rejected.");
        // a rule of the application: small transfers are approved, the others go to a person
        ToolCallPolicy smallTransfersApproved = new ToolCallPolicy() {
            @Override
            public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                return ToolCallPolicyResult.from(request.toolExecutionRequests().stream()
                        .map(call -> call.arguments().contains("\"amount\":5,")
                                        || call.arguments().endsWith("\"amount\":5}")
                                ? ToolCallPolicyDecision.approve()
                                : ToolCallPolicyDecision.requireApproval("More than 50 EUR"))
                        .toList());
            }
        };
        Assistant assistant = assistant(model, smallTransfersApproved);

        Result<String> suspended = assistant.chat("Pay Bob 5 and Eve 5000");

        assertThat(bank.calls).isEmpty();
        assertThat(suspended.toolApprovalRequest().toolCalls())
                .extracting(PendingToolCall::outcome)
                .containsExactly(PendingToolCall.Outcome.APPROVED, PendingToolCall.Outcome.APPROVAL_REQUIRED);
        assertThat(suspended.toolApprovalRequest().toolCallsToApprove())
                .extracting(PendingToolCall::approvalReason)
                .containsExactly("More than 50 EUR");

        Result<String> resumed = assistant.resume(suspended.toolApprovalRequest().rejectAll("Not approved."));

        assertThat(resumed.content()).isEqualTo("Bob paid, Eve rejected.");
        assertThat(bank.calls).containsExactly("transfer Bob 5");
        assertThat(events)
                .extracting(ToolCallDecidedEvent::outcome)
                .containsExactly(ToolCallDecidedEvent.Outcome.APPROVED, ToolCallDecidedEvent.Outcome.REJECTED);
    }

    @Test
    void an_approval_works_in_an_asynchronous_ai_service() {
        MockChatModel model = transferThen("Sent.");
        AsyncAssistant assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(50))
                .tools(bank)
                .toolCallPolicy(everyCall(name -> ToolCallPolicyDecision.approve()))
                .build();

        Result<String> result = assistant.chat("Pay Bob 5 EUR").join();

        assertThat(result.toolApprovalRequest()).isNull();
        assertThat(bank.calls).containsExactly("transfer Bob 5");
    }

    @Test
    void strictest_combines_an_approval_with_an_allow_as_an_approval_and_with_a_required_approval_as_that() {
        ToolCallPolicy approving = everyCall(name -> ToolCallPolicyDecision.approve());
        ToolCallPolicy allowing = everyCall(name -> ToolCallPolicyDecision.allow());
        ToolCallPolicy requiring = everyCall(name -> ToolCallPolicyDecision.requireApproval());

        assertThat(assistant(transferThen("Sent."), ToolCallPolicy.strictest(allowing, approving))
                        .chat("Pay Bob 5 EUR")
                        .toolApprovalRequest())
                .isNull();
        assertThat(bank.calls).containsExactly("transfer Bob 5");

        assertThat(assistant(transferThen("unused"), ToolCallPolicy.strictest(approving, requiring))
                        .chat("Pay Bob 5 EUR")
                        .toolApprovalRequest())
                .isNotNull();
        assertThat(bank.calls).containsExactly("transfer Bob 5");
    }
}
