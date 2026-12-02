package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * A suspension stays answerable after the AI Service changed, for example after a deploy that renamed the method that
 * suspended.
 */
class ToolApprovalRecoveryTest {

    interface AssistantBeforeTheDeploy {

        Result<String> chat(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    interface AssistantAfterTheDeploy {

        Result<String> ask(String message);

        Result<String> answerApprovals(ToolApprovalResponse response);
    }

    interface AsyncAssistantAfterTheDeploy {

        CompletableFuture<Result<String>> ask(String message);

        CompletableFuture<Result<String>> answerApprovals(ToolApprovalResponse response);
    }

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to) {
            calls.add("transfer " + to);
            return "transferred";
        }

        @Tool
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }
    }

    final Bank bank = new Bank();
    final MessageWindowChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
    final MockChatModel model = MockChatModel.thatResponds(AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))))
            .thenResponds("Sent.");

    String suspendedBeforeTheDeploy() {
        AssistantBeforeTheDeploy before = AiServices.builder(AssistantBeforeTheDeploy.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .build();
        return before.chat("Pay Bob").toolApprovalRequest().toJson();
    }

    @Test
    void a_suspension_of_a_method_that_was_renamed_is_resumed_by_the_resume_method() {
        String json = suspendedBeforeTheDeploy();
        AssistantAfterTheDeploy after = AiServices.builder(AssistantAfterTheDeploy.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .build();

        Result<String> result = after.answerApprovals(ToolApprovalRequest.fromJson(json).approveAll());

        assertThat(result.content()).isEqualTo("Sent.");
        assertThat(bank.calls).containsExactly("transfer Bob");
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).isEmpty();
    }

    @Test
    void a_suspension_of_a_method_that_was_renamed_is_resumed_by_an_asynchronous_resume_method() {
        String json = suspendedBeforeTheDeploy();
        AsyncAssistantAfterTheDeploy after = AiServices.builder(AsyncAssistantAfterTheDeploy.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .build();

        Result<String> result = after.answerApprovals(ToolApprovalRequest.fromJson(json).rejectAll("No."))
                .join();

        assertThat(result.content()).isEqualTo("Sent.");
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void a_suspension_is_resumed_when_the_memory_window_no_longer_holds_the_user_message() {
        MessageWindowChatMemory smallMemory = MessageWindowChatMemory.withMaxMessages(3);
        Bank searching = new Bank();
        AssistantBeforeTheDeploy assistant = AiServices.builder(AssistantBeforeTheDeploy.class)
                .chatModel(MockChatModel.thatResponds(AiMessage.from(toolCall("balance", Map.of())))
                        .thenResponds(AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))))
                        .thenResponds("Sent."))
                .chatMemory(smallMemory)
                .tools(searching)
                .build();

        Result<String> suspended = assistant.chat("Check my balance, then pay Bob");
        assertThat(smallMemory.messages()).noneMatch(UserMessage.class::isInstance);

        assertThat(assistant.resume(suspended.toolApprovalRequest().approveAll()).content()).isEqualTo("Sent.");
        assertThat(searching.calls).containsExactly("balance", "transfer Bob");
    }
}
