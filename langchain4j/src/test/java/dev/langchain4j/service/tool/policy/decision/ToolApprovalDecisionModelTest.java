package dev.langchain4j.service.tool.policy.decision;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent;
import dev.langchain4j.observability.api.listener.ToolCallDecidedEventListener;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.FinalResponseEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.ToolApprovalRequestedEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockDecisionModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

/**
 * The decision-model policies in AI Services: the triage ({@link DecisionModelToolCallPolicy}) sends risky calls to a
 * person, the approver ({@link DecisionModelToolCallApprover}) approves calls on behalf of a person, in all kinds of AI
 * Services.
 */
class ToolApprovalDecisionModelTest {

    interface Assistant {

        Result<String> chat(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    interface AsyncAssistant {

        CompletableFuture<Result<String>> chat(String message);

        CompletableFuture<Result<String>> resume(ToolApprovalResponse response);
    }

    interface StreamingAssistant {

        TokenStream chat(String message);

        TokenStream resume(ToolApprovalResponse response);
    }

    interface ReactiveAssistant {

        Flow.Publisher<AiServiceStreamingEvent> chat(String message);

        Flow.Publisher<AiServiceStreamingEvent> resume(ToolApprovalResponse response);
    }

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool("Returns the balance of the account")
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }

        @Tool(description = "Transfers money to another account", requiresApproval = true)
        String transfer(@P(name = "to") String to, @P(name = "amount") int amount) {
            calls.add("transfer " + to + " " + amount);
            return "transferred";
        }

        @Tool("Closes the account")
        String closeAccount() {
            calls.add("closeAccount");
            return "closed";
        }
    }

    final Bank bank = new Bank();
    final MessageWindowChatMemory memory = MessageWindowChatMemory.withMaxMessages(50);
    final List<ToolCallDecidedEvent> events = new CopyOnWriteArrayList<>();

    static AiMessage balanceAndTransfer() {
        return AiMessage.from(toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob", "amount", 5)));
    }

    /**
     * A decision model that gives the transfer the given probability and every other call 0.1.
     */
    static MockDecisionModel transferAt(double probability) {
        return MockDecisionModel.thatAnswersYesNoQuestions(
                        question -> question.text().contains("'transfer'") ? probability : 0.1)
                .thenRepeats();
    }

    Assistant assistant(MockChatModel model, ToolCallPolicy policy) {
        return AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .toolCallPolicy(policy)
                .registerListeners((ToolCallDecidedEventListener) events::add)
                .build();
    }

    @Test
    void the_triage_runs_harmless_calls_and_sends_risky_calls_to_a_person() {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(
                        toolCall("balance", Map.of()), toolCall("closeAccount", Map.of())))
                .thenResponds("Closed.");
        MockDecisionModel decisionModel = MockDecisionModel.thatAnswersYesNoQuestions(
                        question -> question.text().contains("'closeAccount'") ? 0.8 : 0.1)
                .thenRepeats();
        Assistant assistant = assistant(model, new DecisionModelToolCallPolicy(decisionModel));

        Result<String> suspended = assistant.chat("Close my account");

        assertThat(bank.calls).isEmpty();
        assertThat(suspended.toolApprovalRequest().toolCallsToApprove())
                .extracting(call -> call.toolExecutionRequest().name())
                .containsExactly("closeAccount");

        Result<String> resumed = assistant.resume(suspended.toolApprovalRequest().approveAll());

        assertThat(resumed.content()).isEqualTo("Closed.");
        assertThat(bank.calls).containsExactly("balance", "closeAccount");
        assertThat(decisionModel.requests()).hasSize(1);
    }

    @Test
    void an_allow_of_the_triage_does_not_run_a_tool_that_requires_approval() {
        MockChatModel model = MockChatModel.thatResponds(balanceAndTransfer()).thenResponds("unused");
        Assistant assistant = assistant(model, new DecisionModelToolCallPolicy(transferAt(0.1)));

        Result<String> suspended = assistant.chat("Pay Bob 5 EUR");

        assertThat(suspended.toolApprovalRequest().toolCallsToApprove())
                .extracting(call -> call.toolExecutionRequest().name())
                .containsExactly("transfer");
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void the_approver_runs_a_tool_that_requires_approval_without_a_suspension() {
        MockChatModel model = MockChatModel.thatResponds(balanceAndTransfer()).thenResponds("Sent.");
        MockDecisionModel decisionModel = transferAt(0.9);
        Assistant assistant = assistant(
                model, DecisionModelToolCallApprover.builder().decisionModel(decisionModel).build());

        Result<String> result = assistant.chat("Pay Bob 5 EUR");

        assertThat(result.toolApprovalRequest()).isNull();
        assertThat(result.content()).isEqualTo("Sent.");
        assertThat(bank.calls).containsExactly("balance", "transfer Bob 5");
        assertThat(events)
                .extracting(ToolCallDecidedEvent::outcome)
                .containsExactly(ToolCallDecidedEvent.Outcome.ALLOWED, ToolCallDecidedEvent.Outcome.APPROVED);
        assertThat(decisionModel.request().questions()).containsOnlyKeys("call1");
    }

    @Test
    void when_the_approver_is_not_sure_a_person_decides() {
        MockChatModel model = MockChatModel.thatResponds(balanceAndTransfer()).thenResponds("Sent.");
        Assistant assistant = assistant(
                model, DecisionModelToolCallApprover.builder().decisionModel(transferAt(0.5)).build());

        Result<String> suspended = assistant.chat("Pay Bob 5 EUR");

        assertThat(bank.calls).isEmpty();
        Result<String> resumed = assistant.resume(suspended.toolApprovalRequest().approveAll());
        assertThat(resumed.content()).isEqualTo("Sent.");
        assertThat(bank.calls).containsExactly("balance", "transfer Bob 5");
    }

    @Test
    void the_approver_can_wrap_the_triage_so_a_person_sees_only_what_neither_is_sure_about() {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(
                        toolCall("balance", Map.of()),
                        toolCall("closeAccount", Map.of()),
                        toolCall("transfer", Map.of("to", "Bob", "amount", 5))))
                .thenResponds("Done.");
        // triage: closeAccount and transfer need a confirmation; approver: sure about the transfer only
        MockDecisionModel decisionModel = MockDecisionModel.thatAnswersYesNoQuestions(question -> {
                    String text = question.text();
                    if (text.startsWith("Should")) {
                        return text.contains("'balance'") ? 0.1 : 0.9;
                    }
                    return text.contains("'transfer'") ? 0.95 : 0.3;
                })
                .thenRepeats();
        ToolCallPolicy policy = DecisionModelToolCallApprover.builder()
                .decisionModel(decisionModel)
                .policy(new DecisionModelToolCallPolicy(decisionModel))
                .build();
        Assistant assistant = assistant(model, policy);

        Result<String> suspended = assistant.chat("Pay Bob 5 EUR and close my account");

        assertThat(suspended.toolApprovalRequest().toolCallsToApprove())
                .extracting(call -> call.toolExecutionRequest().name())
                .containsExactly("closeAccount");
        assertThat(bank.calls).isEmpty();

        assistant.resume(suspended.toolApprovalRequest().rejectAll("The user said no."));

        assertThat(bank.calls).containsExactly("balance", "transfer Bob 5");
    }

    @Test
    void the_approver_with_a_call_limit() {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(
                        toolCall("transfer", Map.of("to", "Bob", "amount", 5)),
                        toolCall("transfer", Map.of("to", "Eve", "amount", 5))))
                .thenResponds("One sent.");
        ToolCallPolicy policy = ToolCallPolicy.strictest(
                ToolCallPolicy.limitCalls("transfer", 1),
                DecisionModelToolCallApprover.builder().decisionModel(transferAt(0.9)).build());
        Assistant assistant = assistant(model, policy);

        Result<String> result = assistant.chat("Pay Bob and Eve 5 EUR");

        assertThat(result.content()).isEqualTo("One sent.");
        assertThat(bank.calls).containsExactly("transfer Bob 5");
    }

    @Test
    void works_in_an_asynchronous_ai_service() {
        MockChatModel model = MockChatModel.thatResponds(balanceAndTransfer()).thenResponds("Sent.");
        AsyncAssistant assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .toolCallPolicy(DecisionModelToolCallApprover.builder()
                        .decisionModel(transferAt(0.9))
                        .policy(new DecisionModelToolCallPolicy(transferAt(0.9)))
                        .build())
                .build();

        Result<String> result = assistant.chat("Pay Bob 5 EUR").join();

        assertThat(result.content()).isEqualTo("Sent.");
        assertThat(bank.calls).containsExactlyInAnyOrder("balance", "transfer Bob 5");
    }

    @Test
    void works_in_a_streaming_ai_service() throws Exception {
        MockStreamingChatModel model =
                MockStreamingChatModel.thatResponds(balanceAndTransfer()).thenResponds("Sent.");
        StreamingAssistant assistant = AiServices.builder(StreamingAssistant.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .toolCallPolicy(new DecisionModelToolCallPolicy(transferAt(0.9)))
                .build();

        CompletableFuture<Object> end = new CompletableFuture<>();
        assistant.chat("Pay Bob 5 EUR")
                .onPartialResponse(ignored -> {})
                .onToolApprovalRequested(end::complete)
                .onCompleteResponse(end::complete)
                .onError(end::complete)
                .start();

        Object suspended = end.get(10, SECONDS);
        assertThat(suspended).isInstanceOf(ToolApprovalRequest.class);
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void works_in_a_streaming_ai_service_with_the_approver() throws Exception {
        MockStreamingChatModel model =
                MockStreamingChatModel.thatResponds(balanceAndTransfer()).thenResponds("Sent.");
        StreamingAssistant assistant = AiServices.builder(StreamingAssistant.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .toolCallPolicy(DecisionModelToolCallApprover.builder()
                        .decisionModel(transferAt(0.9))
                        .build())
                .build();

        CompletableFuture<Object> end = new CompletableFuture<>();
        assistant.chat("Pay Bob 5 EUR")
                .onPartialResponse(ignored -> {})
                .onToolApprovalRequested(end::complete)
                .onCompleteResponse(end::complete)
                .onError(end::complete)
                .start();

        assertThat(end.get(10, SECONDS)).isInstanceOf(ChatResponse.class);
        assertThat(bank.calls).containsExactlyInAnyOrder("balance", "transfer Bob 5");
    }

    @Test
    void works_in_a_reactive_ai_service() throws Exception {
        MockStreamingChatModel model =
                MockStreamingChatModel.thatResponds(balanceAndTransfer()).thenResponds("Sent.");
        ReactiveAssistant assistant = AiServices.builder(ReactiveAssistant.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .toolCallPolicy(DecisionModelToolCallApprover.builder()
                        .decisionModel(transferAt(0.5))
                        .build())
                .build();

        List<AiServiceStreamingEvent> events = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> done = new CompletableFuture<>();
        assistant.chat("Pay Bob 5 EUR").subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent item) {
                events.add(item);
            }

            @Override
            public void onError(Throwable throwable) {
                done.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                done.complete(null);
            }
        });
        done.get(10, SECONDS);

        assertThat(events).last().isInstanceOf(ToolApprovalRequestedEvent.class);
        assertThat(events).noneMatch(FinalResponseEvent.class::isInstance);
        assertThat(bank.calls).isEmpty();
    }
}
