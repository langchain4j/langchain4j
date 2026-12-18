package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.model.output.FinishReason.TOOL_EXECUTION;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.test.mock.MockChatModel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

class ToolApprovalAsyncTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    interface Assistant {

        CompletableFuture<Result<String>> chat(String message);

        CompletableFuture<Result<String>> resume(ToolApprovalResponse response);
    }

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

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

    Assistant assistant(MockChatModel model, ToolCallPolicy policy) {
        return AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .toolCallPolicy(policy)
                .build();
    }

    static MockChatModel balanceAndTransferThen(String answer) {
        return MockChatModel.thatResponds(AiMessage.from(
                        toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob", "amount", 5))))
                .thenResponds(answer);
    }

    @Test
    void suspends_then_resumes_without_blocking() {
        MockChatModel model = balanceAndTransferThen("Done: 5 EUR sent to Bob.");
        Assistant assistant = assistant(model, null);

        Result<String> suspended = assistant.chat("Pay Bob 5 EUR").join();

        assertThat(suspended.content()).isNull();
        assertThat(suspended.finalResponse()).isNull();
        assertThat(suspended.intermediateResponses()).hasSize(1);
        assertThat(suspended.finishReason()).isEqualTo(TOOL_EXECUTION);
        assertThat(suspended.toolApprovalRequest().pendingToolCalls())
                .extracting(call -> call.toolExecutionRequest().name())
                .containsExactly("transfer");
        assertThat(bank.calls).isEmpty();

        Result<String> resumed =
                assistant.resume(suspended.toolApprovalRequest().approveAll()).join();

        assertThat(resumed.content()).isEqualTo("Done: 5 EUR sent to Bob.");
        assertThat(resumed.intermediateResponses()).isEmpty();
        assertThat(bank.calls).containsExactlyInAnyOrder("balance", "transfer Bob 5");
        List<ChatMessage> sent = model.requests().get(1).messages();
        assertThat(sent.subList(sent.size() - 2, sent.size()))
                .extracting(message -> ((ToolExecutionResultMessage) message).text())
                .containsExactly("100 EUR", "transferred");
    }

    static class Notifier {

        final List<String> sent = new CopyOnWriteArrayList<>();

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

        Result<String> suspended = assistant.chat("Notify the team").join();
        Result<String> resumed =
                assistant.resume(suspended.toolApprovalRequest().approveAll()).join();

        assertThat(notifier.sent).containsExactly("notified");
        assertThat(model.requests()).hasSize(1);
        assertThat(resumed.content()).isNull();
        assertThat(resumed.intermediateResponses()).isEmpty();
        assertThat(resumed.finalResponse().aiMessage().toolExecutionRequests())
                .extracting(call -> call.name())
                .containsExactly("notifyTeam");
    }

    @Test
    void a_rejected_call_does_not_run() {
        MockChatModel model = balanceAndTransferThen("I did not send the money.");
        Assistant assistant = assistant(model, null);

        Result<String> suspended = assistant.chat("Pay Bob 5 EUR").join();
        Result<String> resumed = assistant.resume(suspended.toolApprovalRequest().rejectAll("No."))
                .join();

        assertThat(resumed.content()).isEqualTo("I did not send the money.");
        assertThat(bank.calls).containsExactly("balance");
        assertThat(resumed.toolExecutions()).extracting(e -> e.request().name()).containsExactly("balance");
    }

    @Test
    void a_policy_with_decideAsync_can_deny_a_call() {
        MockChatModel model = MockChatModel.thatResponds(
                        AiMessage.from(toolCall("balance", Map.of()), toolCall("deleteAccount", Map.of())))
                .thenResponds("I can't delete your account.");
        ToolCallPolicy denyDeletes = new ToolCallPolicy() {
            @Override
            public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                return ToolCallPolicyResult.from(request.toolCalls().stream()
                        .map(call -> call.toolName().equals("deleteAccount")
                                ? ToolCallPolicyDecision.deny("Not allowed.")
                                : ToolCallPolicyDecision.allow())
                        .toList());
            }

            @Override
            public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
                return CompletableFuture.completedFuture(decide(request));
            }
        };
        Assistant assistant = assistant(model, denyDeletes);

        Result<String> result = assistant.chat("Delete my account").join();

        assertThat(result.content()).isEqualTo("I can't delete your account.");
        assertThat(bank.calls).containsExactly("balance");
    }

    @Test
    void a_policy_without_decideAsync_fails_the_future_before_any_call_runs() {
        MockChatModel model = balanceAndTransferThen("unused");
        ToolCallPolicy blockingOnly = request -> ToolCallPolicyResult.from(request.toolCalls().stream()
                .map(call -> ToolCallPolicyDecision.allow())
                .toList());
        Assistant assistant = assistant(model, blockingOnly);

        CompletableFuture<Result<String>> future = assistant.chat("Pay Bob 5 EUR");

        assertThat(future)
                .failsWithin(TIMEOUT)
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(AsyncNotSupportedException.class);
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void a_new_message_while_calls_wait_for_approval_fails_the_future_before_anything_is_stored() {
        MockChatModel model = balanceAndTransferThen("unused");
        Assistant assistant = assistant(model, null);
        assistant.chat("Pay Bob 5 EUR").join();
        List<ChatMessage> before = List.copyOf(memory.messages());

        CompletableFuture<Result<String>> future = assistant.chat("Hello?");

        assertThat(future)
                .failsWithin(TIMEOUT)
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(ToolApprovalStateException.class);
        assertThat(memory.messages()).isEqualTo(before);
        assertThat(model.requests()).hasSize(1);
    }

    interface MultiUserAssistant {

        CompletableFuture<Result<String>> chat(@MemoryId String user, @UserMessage String message);

        CompletableFuture<Result<String>> resume(@MemoryId String user, ToolApprovalResponse response);
    }

    @Test
    void a_new_message_while_calls_wait_for_approval_names_the_memory_id_of_the_invocation() {
        MockChatModel model = balanceAndTransferThen("unused");
        Map<Object, ChatMemory> memories = new ConcurrentHashMap<>();
        MultiUserAssistant assistant = AiServices.builder(MultiUserAssistant.class)
                .chatModel(model)
                .chatMemoryProvider(user -> memories.computeIfAbsent(
                        user, ignored -> MessageWindowChatMemory.withMaxMessages(50))) // memories without own id
                .tools(bank)
                .build();
        assistant.chat("alice", "Pay Bob 5 EUR").join();

        CompletableFuture<Result<String>> future = assistant.chat("alice", "Hello?");

        assertThat(future)
                .failsWithin(TIMEOUT)
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(ToolApprovalStateException.class)
                .withMessageContaining("of the conversation 'alice' wait for approval");
    }

    @Test
    void a_second_resume_fails_the_future() {
        MockChatModel model = balanceAndTransferThen("Done.");
        Assistant assistant = assistant(model, null);
        ToolApprovalResponse response =
                assistant.chat("Pay Bob 5 EUR").join().toolApprovalRequest().approveAll();
        assistant.resume(response).join();

        CompletableFuture<Result<String>> second = assistant.resume(response);

        assertThat(second)
                .failsWithin(TIMEOUT)
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(ToolApprovalStateException.class);
    }

    @Test
    void a_null_response_fails_the_future() {
        Assistant assistant = assistant(balanceAndTransferThen("unused"), null);

        assertThat(assistant.resume(null))
                .failsWithin(TIMEOUT)
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(IllegalArgumentException.class);
    }
}
