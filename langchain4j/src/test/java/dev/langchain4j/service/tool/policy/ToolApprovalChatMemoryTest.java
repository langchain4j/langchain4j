package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.lastToolResultTexts;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The chat memory of an invocation that suspends for approval: a store that keeps the conversation as JSON, as a
 * persistent store does, lets another AI Service instance (for example after a restart) resume the suspension, and a suspension
 * in one conversation does not block another. Every scenario runs in the 4 modes of an AI Service.
 */
class ToolApprovalChatMemoryTest {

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
    }

    /**
     * Keeps each conversation as a JSON string, as a persistent chat memory store does.
     */
    static class JsonChatMemoryStore implements ChatMemoryStore {

        final Map<Object, String> json = new ConcurrentHashMap<>();

        @Override
        public List<ChatMessage> getMessages(Object memoryId) {
            String messages = json.get(memoryId);
            return (messages == null) ? List.of() : ChatMessageDeserializer.messagesFromJson(messages);
        }

        @Override
        public void updateMessages(Object memoryId, List<ChatMessage> messages) {
            json.put(memoryId, ChatMessageSerializer.messagesToJson(messages));
        }

        @Override
        public void deleteMessages(Object memoryId) {
            json.remove(memoryId);
        }

        @Override
        public CompletableFuture<List<ChatMessage>> getMessagesAsync(Object memoryId) {
            return CompletableFuture.completedFuture(getMessages(memoryId));
        }

        @Override
        public CompletableFuture<Void> updateMessagesAsync(Object memoryId, List<ChatMessage> messages) {
            updateMessages(memoryId, messages);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> deleteMessagesAsync(Object memoryId) {
            deleteMessages(memoryId);
            return CompletableFuture.completedFuture(null);
        }
    }

    final Bank bank = new Bank();

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_suspension_kept_in_a_persistent_store_resumes_in_a_new_ai_service_instance(Mode mode) {
        JsonChatMemoryStore store = new JsonChatMemoryStore();
        Model firstModel = model(
                mode,
                AiMessage.from(toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob", "amount", 5))));
        Service first = ToolApprovalHarness.service(mode, firstModel, store, services -> services.tools(bank));
        // the application keeps the request as a string until a person answers, for example after a restart
        String storedRequest = first.chat("Pay Bob 5 EUR").suspension().toJson();

        Model secondModel = model(mode, AiMessage.from("Done."));
        Service second = ToolApprovalHarness.service(mode, secondModel, store, services -> services.tools(bank));

        // the suspension is still in the conversation: a new message fails
        assertThat(second.chat("Hello?").failure()).isExactlyInstanceOf(ToolApprovalStateException.class);
        assertThat(secondModel.requests()).isEmpty();

        End resumed = second.resume(ToolApprovalRequest.fromJson(storedRequest).approveAll());

        assertThat(resumed.answer()).isEqualTo("Done.");
        assertThat(bank.calls).containsExactlyInAnyOrder("balance", "transfer Bob 5");
        List<ChatMessage> sent = secondModel.request(0).messages();
        assertThat(sent.get(0)).isEqualTo(UserMessage.from("Pay Bob 5 EUR"));
        assertThat(lastToolResultTexts(secondModel.request(0))).containsExactly("100 EUR", "transferred");
        assertThat(ToolApprovalMarker.suspendedRound(store.getMessages(ToolApprovalHarness.DEFAULT_MEMORY_ID)))
                .isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_suspension_in_one_conversation_does_not_block_another_conversation(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob", "amount", 5))),
                AiMessage.from("Hello Carl."),
                AiMessage.from("Alice paid Bob."));
        Service service = ToolApprovalHarness.service(mode, model, services -> services.tools(bank));
        ToolApprovalRequest alice = service.chat("alice", "Pay Bob 5 EUR").suspension();

        assertThat(service.chat("carl", "Hello").answer()).isEqualTo("Hello Carl.");
        assertThat(service.memory("carl")).hasSize(2);

        assertThat(service.resume("alice", alice.approveAll()).answer()).isEqualTo("Alice paid Bob.");
        assertThat(bank.calls).containsExactly("transfer Bob 5");
    }
}
