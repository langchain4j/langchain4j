package dev.langchain4j.agentic.checkpoints;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.agent.UntypedAgentBuilder;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentResponse;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeRegistry;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.agentic.supervisor.SupervisorContextStrategy;
import dev.langchain4j.agentic.supervisor.SupervisorResponseStrategy;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.service.AiServiceContext;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.V;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The chat memory that an agent keeps for a scope follows the rollback of that scope: it is recorded in the scope
 * when an invocation of the agent completes, saved with each checkpoint, and written back by a rollback.
 */
class AgenticScopeRollbackChatMemoryTest {

    private static final String MEMORY_ID = "conversation";

    public interface Assistant {

        @dev.langchain4j.service.UserMessage("{{question}}")
        @Agent(name = "assistant", description = "Answers a question", outputKey = "answer")
        String answer(@MemoryId String memoryId, @V("question") String question);
    }

    /** An assistant without a memory id, whose chat memory is the same for all the scopes. */
    public interface AssistantOfEveryone {

        @dev.langchain4j.service.UserMessage("{{question}}")
        @Agent(name = "assistant", description = "Answers a question", outputKey = "answer")
        String answer(@V("question") String question);
    }

    public interface StreamingAssistant {

        @dev.langchain4j.service.UserMessage("{{question}}")
        @Agent(name = "assistant", description = "Answers a question", outputKey = "answer")
        TokenStream answer(@MemoryId String memoryId, @V("question") String question);
    }

    public interface Conversation extends AgenticScopeAccess {

        @Agent
        String ask(@MemoryId String memoryId, @V("question") String question);
    }

    /** An assistant and a conversation whose memory id is any object, not a string. */
    public interface AssistantOfAnyId {

        @dev.langchain4j.service.UserMessage("{{question}}")
        @Agent(name = "assistant", description = "Answers a question", outputKey = "answer")
        String answer(@MemoryId Object memoryId, @V("question") String question);
    }

    public interface ConversationOfAnyId extends AgenticScopeAccess {

        @Agent
        String ask(@MemoryId Object memoryId, @V("question") String question);
    }

    public interface Supervisor extends AgenticScopeAccess {

        @Agent
        String invoke(@MemoryId String memoryId, @V("request") String request);
    }

    /** A model that answers the last question it is asked, and fails when that question is "fail". */
    private static MockChatModel model() {
        return MockChatModel.thatResponds(request -> {
                    String question = lastUserMessage(request);
                    if (question.equals("fail")) {
                        throw new IllegalStateException("the model failed");
                    }
                    return AiMessage.from("answer to " + question);
                })
                .thenRepeats();
    }

    private static String lastUserMessage(ChatRequest request) {
        List<ChatMessage> messages = request.messages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage userMessage) {
                return userMessage.singleText();
            }
        }
        return "";
    }

    /** The messages of a request without the system message, as their texts. */
    private static List<String> conversation(ChatRequest request) {
        return texts(request.messages());
    }

    private static List<String> texts(List<ChatMessage> messages) {
        return messages.stream()
                .filter(message -> !(message instanceof SystemMessage))
                .map(message -> message instanceof UserMessage userMessage
                        ? userMessage.singleText()
                        : ((AiMessage) message).text())
                .toList();
    }

    private static ChatMemoryProvider inTheJvm() {
        return memoryId -> MessageWindowChatMemory.withMaxMessages(20);
    }

    private static ChatMemoryProvider backedBy(InMemoryChatMemoryStore chatMemoryStore) {
        return memoryId -> MessageWindowChatMemory.builder()
                .id(memoryId)
                .maxMessages(20)
                .chatMemoryStore(chatMemoryStore)
                .build();
    }

    private static Assistant assistant(MockChatModel model, ChatMemoryProvider chatMemoryProvider) {
        return AgenticServices.agentBuilder(Assistant.class)
                .chatModel(model)
                .chatMemoryProvider(chatMemoryProvider)
                .build();
    }

    private static Conversation conversationWith(Object assistant, AgenticScopeStore store) {
        return AgenticServices.sequenceBuilder(Conversation.class)
                .subAgents(assistant)
                .outputKey("answer")
                .agenticScopeStore(store)
                .build();
    }

    /** The id of the checkpoint that ended the first call on the scope. */
    private static long endOfTheFirstCall(AgenticScope scope) {
        return scope.history().stream()
                .filter(checkpoint -> checkpoint.event() == Event.CALL_ENDED)
                .findFirst()
                .orElseThrow()
                .id();
    }

    @Test
    void request_after_a_rollback_has_no_message_of_the_discarded_steps() {
        MockChatModel model = model();
        Assistant assistant = assistant(model, inTheJvm());
        Conversation conversation = conversationWith(assistant, new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");
        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "two");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);

        scope.rollback(endOfTheFirstCall(scope));

        assertThat(texts(((ChatMemoryAccess) assistant).getChatMemory(MEMORY_ID).messages()))
                .containsExactly("one", "answer to one");
        assertThat(conversation.ask(MEMORY_ID, "three")).isEqualTo("answer to three");
        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "three");
        assertThat(scope.contextAsConversation()).contains("three").doesNotContain("two");
    }

    @Test
    void rollback_does_not_write_a_recorded_conversation_into_a_chat_memory_shared_by_all_the_scopes() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        MockChatModel model = model();
        Conversation conversation = conversationWith(assistant(model, inTheJvm()), store);
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");
        // the same agentic system, after its assistant was configured with a single chat memory
        MessageWindowChatMemory shared = MessageWindowChatMemory.withMaxMessages(20);
        shared.add(UserMessage.from("a message of another user"));
        AssistantOfEveryone rebuilt = AgenticServices.agentBuilder(AssistantOfEveryone.class)
                .chatModel(model)
                .chatMemory(shared)
                .build();
        AgenticScope scope = conversationWith(rebuilt, store).getAgenticScope(MEMORY_ID);

        scope.rollback(endOfTheFirstCall(scope));

        assertThat(texts(shared.messages())).containsExactly("a message of another user");
    }

    @Test
    void rollback_does_not_write_a_recorded_conversation_into_the_chat_memory_of_the_invocations_without_memory_id() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        MockChatModel model = model();
        Conversation conversation = conversationWith(assistant(model, backedBy(chatMemoryStore)), store);
        conversation.ask("default", "one");
        conversation.ask("default", "two");
        // the same agentic system, after the @MemoryId parameter was removed from the method of its assistant: the
        // chat memory under the word "default" is now the one of all its invocations
        chatMemoryStore.updateMessages("default", List.of(UserMessage.from("a message of another user")));
        AssistantOfEveryone rebuilt = AgenticServices.agentBuilder(AssistantOfEveryone.class)
                .chatModel(model)
                .chatMemoryProvider(backedBy(chatMemoryStore))
                .build();
        AgenticScope scope = conversationWith(rebuilt, store).getAgenticScope("default");

        scope.rollback(endOfTheFirstCall(scope));

        assertThat(texts(chatMemoryStore.getMessages("default"))).containsExactly("a message of another user");
    }

    static List<Object> memoryIdsThatAreNotStrings() {
        return List.of(42L, 42, UUID.fromString("3f0e6f0a-58a2-4e2b-9a55-2f6f7f0f4a11"));
    }

    /**
     * The id recorded with a chat memory goes through JSON with the checkpoint, where a long comes back as an
     * integer and a UUID as a string: the chat memory to write back is the one of the scope, under its memory id.
     */
    @ParameterizedTest
    @MethodSource("memoryIdsThatAreNotStrings")
    void rollback_writes_back_the_chat_memory_of_a_scope_whose_memory_id_is_not_a_string(Object memoryId) {
        MockChatModel model = model();
        AssistantOfAnyId assistant = AgenticServices.agentBuilder(AssistantOfAnyId.class)
                .chatModel(model)
                .chatMemoryProvider(inTheJvm())
                .build();
        ConversationOfAnyId conversation = AgenticServices.sequenceBuilder(ConversationOfAnyId.class)
                .subAgents(assistant)
                .outputKey("answer")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        conversation.ask(memoryId, "one");
        conversation.ask(memoryId, "two");
        AgenticScope scope = conversation.getAgenticScope(memoryId);

        scope.rollback(endOfTheFirstCall(scope));

        assertThat(texts(((ChatMemoryAccess) assistant).getChatMemory(memoryId).messages()))
                .containsExactly("one", "answer to one");
        assertThat(conversation.ask(memoryId, "three")).isEqualTo("answer to three");
        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "three");
    }

    /** A store whose own serialization does not keep the Java type of a memory id: a long comes back an integer. */
    private static class StoreLosingTheTypeOfIds extends InMemoryAgenticScopeStore {

        @Override
        public Optional<DefaultAgenticScope> loadCheckpoint(AgenticScopeKey key, long checkpointId) {
            return super.loadCheckpoint(key, checkpointId)
                    .map(scope -> AgenticScopeSerializer.fromJson(
                            AgenticScopeSerializer.toJson(scope).replace("[\"java.lang.Long\",42]", "42")));
        }
    }

    @Test
    void rollback_writes_back_the_chat_memory_of_the_scope_whatever_the_type_of_the_ids_in_the_checkpoint() {
        MockChatModel model = model();
        AssistantOfAnyId assistant = AgenticServices.agentBuilder(AssistantOfAnyId.class)
                .chatModel(model)
                .chatMemoryProvider(inTheJvm())
                .build();
        ConversationOfAnyId conversation = AgenticServices.sequenceBuilder(ConversationOfAnyId.class)
                .subAgents(assistant)
                .outputKey("answer")
                .agenticScopeStore(new StoreLosingTheTypeOfIds())
                .build();
        conversation.ask(42L, "one");
        conversation.ask(42L, "two");
        AgenticScope scope = conversation.getAgenticScope(42L);

        scope.rollback(endOfTheFirstCall(scope));

        assertThat(texts(((ChatMemoryAccess) assistant).getChatMemory(42L).messages()))
                .containsExactly("one", "answer to one");
        assertThat(((ChatMemoryAccess) assistant).getChatMemory(42))
                .as("chat memory under the id as the store gave it back")
                .isNull();
        assertThat(conversation.ask(42L, "three")).isEqualTo("answer to three");
        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "three");
    }

    /** A store that fails to save the checkpoints of the event it is told, as when its database is not reachable. */
    private static class StoreFailingOn extends InMemoryAgenticScopeStore {

        private final AtomicReference<Event> failingOn = new AtomicReference<>();

        @Override
        public void saveCheckpoint(
                AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope) {
            if (checkpoint.event() == failingOn.get()) {
                throw new IllegalStateException("the store is down");
            }
            super.saveCheckpoint(key, checkpoint, agenticScope);
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The assistant answers while another agent of the parallel workflow runs, and the step of that agent is saved
     * before the one of the assistant, which a slow listener delays. That checkpoint is from before the assistant
     * completed, so the assistant runs again from there, and it must not find its discarded answer in its chat memory.
     */
    @Test
    void agent_that_runs_again_after_a_rollback_does_not_remember_the_run_that_was_discarded() {
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        CountDownLatch answered = new CountDownLatch(1);
        CountDownLatch stepOfTheOtherSaved = new CountDownLatch(1);
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore() {
            @Override
            public void saveCheckpoint(
                    AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope) {
                super.saveCheckpoint(key, checkpoint, agenticScope);
                if ("other".equals(checkpoint.agentName())) {
                    stepOfTheOtherSaved.countDown();
                }
            }
        };
        Assistant assistant = AgenticServices.agentBuilder(Assistant.class)
                .chatModel(model())
                .chatMemoryProvider(backedBy(chatMemoryStore))
                .listener(new AgentListener() {
                    @Override
                    public void afterAgentInvocation(AgentResponse agentResponse) {
                        answered.countDown();
                        awaitLatch(stepOfTheOtherSaved);
                    }
                })
                .build();
        Conversation conversation = AgenticServices.parallelBuilder(Conversation.class)
                .subAgents(
                        assistant,
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    awaitLatch(answered);
                                    return "other";
                                })
                                .name("other")
                                .outputKey("other")
                                .build())
                .output(scope -> scope.readState("answer"))
                .agenticScopeStore(store)
                .build();
        assertThat(conversation.ask(MEMORY_ID, "one")).isEqualTo("answer to one");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);
        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID))).containsExactly("one", "answer to one");

        scope.rollback(checkpointAfter(scope, "other"));

        assertThat(chatMemoryStore.getMessages(MEMORY_ID)).isEmpty();
        assertThat(conversation.ask(MEMORY_ID, "one")).isEqualTo("answer to one");
        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID))).containsExactly("one", "answer to one");
    }

    /** A chat memory store that fails to write while it is told to, as when its database is not reachable. */
    private static class ChatMemoryStoreThatCanFail extends InMemoryChatMemoryStore {

        private final AtomicBoolean failing = new AtomicBoolean();

        @Override
        public void updateMessages(Object memoryId, List<ChatMessage> messages) {
            if (failing.get()) {
                throw new IllegalStateException("the chat memory store is down");
            }
            super.updateMessages(memoryId, messages);
        }

        @Override
        public void deleteMessages(Object memoryId) {
            if (failing.get()) {
                throw new IllegalStateException("the chat memory store is down");
            }
            super.deleteMessages(memoryId);
        }
    }

    @Test
    void rollback_that_the_store_cannot_save_changes_nothing_not_even_the_chat_memories() {
        MockChatModel model = model();
        StoreFailingOn store = new StoreFailingOn();
        Assistant assistant = assistant(model, inTheJvm());
        Conversation conversation = conversationWith(assistant, store);
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);
        List<Event> history =
                scope.history().stream().map(AgenticScopeCheckpoint::event).toList();
        List<String> invocations = scope.agentInvocations().stream()
                .map(invocation -> String.valueOf(invocation.output()))
                .toList();
        assertThat(invocations).containsExactly("answer to one", "answer to two");

        store.failingOn.set(Event.ROLLED_BACK);
        assertThatThrownBy(() -> scope.rollback(endOfTheFirstCall(scope))).hasMessage("the store is down");

        // the scope, in memory and in the store, and the chat memory of its agent are the ones of before
        assertThat(scope.readState("answer")).isEqualTo("answer to two");
        assertThat(scope.readState("question")).isEqualTo("two");
        assertThat(scope.contextAsConversation()).contains("two");
        assertThat(scope.agentInvocations().stream().map(invocation -> String.valueOf(invocation.output())))
                .containsExactlyElementsOf(invocations);
        assertThat(scope.history()).extracting(AgenticScopeCheckpoint::event).containsExactlyElementsOf(history);
        assertThat(store.load(new AgenticScopeKey(Conversation.class.getName(), MEMORY_ID))
                        .orElseThrow()
                        .readState("answer"))
                .isEqualTo("answer to two");
        assertThat(texts(((ChatMemoryAccess) assistant).getChatMemory(MEMORY_ID).messages()))
                .containsExactly("one", "answer to one", "two", "answer to two");
        conversation.ask(MEMORY_ID, "three");
        assertThat(conversation(model.lastRequest()))
                .containsExactly("one", "answer to one", "two", "answer to two", "three");

        // and the same rollback goes through once the store is back
        store.failingOn.set(null);
        scope.rollback(endOfTheFirstCall(scope));
        assertThat(texts(((ChatMemoryAccess) assistant).getChatMemory(MEMORY_ID).messages()))
                .containsExactly("one", "answer to one");
        assertThat(scope.readState("answer")).isEqualTo("answer to one");
    }

    @Test
    void rollback_whose_chat_memories_cannot_be_written_back_is_saved_and_completed_by_rolling_back_again() {
        MockChatModel model = model();
        ChatMemoryStoreThatCanFail chatMemoryStore = new ChatMemoryStoreThatCanFail();
        Conversation conversation =
                conversationWith(assistant(model, backedBy(chatMemoryStore)), new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);
        long endOfTheFirstCall = endOfTheFirstCall(scope);

        chatMemoryStore.failing.set(true);
        assertThatThrownBy(() -> scope.rollback(endOfTheFirstCall)).hasMessage("the chat memory store is down");

        // the scope is rolled back, in memory and in the store, and says so in its history: only the chat memory of
        // its agent is not the one of the checkpoint yet
        AgenticScopeCheckpoint last = scope.checkpoints().get(0);
        assertThat(last.event()).isEqualTo(Event.ROLLED_BACK);
        assertThat(last.source().checkpointId()).isEqualTo(endOfTheFirstCall);
        assertThat(scope.readState("answer")).isEqualTo("answer to one");
        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID)))
                .containsExactly("one", "answer to one", "two", "answer to two");

        chatMemoryStore.failing.set(false);
        scope.rollback(endOfTheFirstCall);

        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID))).containsExactly("one", "answer to one");
        conversation.ask(MEMORY_ID, "three");
        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "three");
    }

    @Test
    void fork_that_the_store_cannot_save_leaves_no_scope_and_no_chat_memory_behind() {
        MockChatModel model = model();
        StoreFailingOn store = new StoreFailingOn();
        Assistant assistant = assistant(model, inTheJvm());
        Conversation conversation = conversationWith(assistant, store);
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);

        store.failingOn.set(Event.FORKED);
        assertThatThrownBy(() -> scope.fork(endOfTheFirstCall(scope), "fork")).hasMessage("the store is down");

        assertThat(conversation.getAgenticScope("fork")).isNull();
        assertThat(store.getAllKeys()).containsExactly(new AgenticScopeKey(Conversation.class.getName(), MEMORY_ID));
        assertThat(((ChatMemoryAccess) assistant).getChatMemory("fork")).isNull();

        // a scope created under that memory id afterwards starts its own conversation
        store.failingOn.set(null);
        conversation.ask("fork", "hello");
        assertThat(conversation(model.lastRequest())).containsExactly("hello");
    }

    @Test
    void fork_whose_chat_memories_cannot_all_be_written_does_not_exist() {
        MockChatModel model = model();
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        InMemoryChatMemoryStore chatMemoryStoreOfTheFirst = new InMemoryChatMemoryStore();
        ChatMemoryStoreThatCanFail chatMemoryStoreOfTheSecond = new ChatMemoryStoreThatCanFail();
        Assistant first = AgenticServices.agentBuilder(Assistant.class)
                .name("first")
                .outputKey("firstAnswer")
                .chatModel(model)
                .chatMemoryProvider(backedBy(chatMemoryStoreOfTheFirst))
                .build();
        Assistant second = AgenticServices.agentBuilder(Assistant.class)
                .name("second")
                .chatModel(model)
                .chatMemoryProvider(backedBy(chatMemoryStoreOfTheSecond))
                .build();
        Conversation conversation = AgenticServices.sequenceBuilder(Conversation.class)
                .subAgents(first, second)
                .outputKey("answer")
                .agenticScopeStore(store)
                .build();
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);

        // the chat memory of the first agent is written for the fork, the one of the second agent cannot be
        chatMemoryStoreOfTheSecond.failing.set(true);
        assertThatThrownBy(() -> scope.fork(endOfTheFirstCall(scope), "fork"))
                .hasMessage("the chat memory store is down");
        chatMemoryStoreOfTheSecond.failing.set(false);

        // the fork is neither in memory nor in the store, with no checkpoint, and the chat memory that was written
        // for it is not left behind
        assertThat(conversation.getAgenticScope("fork")).isNull();
        assertThat(store.getAllKeys()).containsExactly(new AgenticScopeKey(Conversation.class.getName(), MEMORY_ID));
        assertThat(store.checkpoints(new AgenticScopeKey(Conversation.class.getName(), "fork")))
                .isEmpty();
        assertThat(chatMemoryStoreOfTheFirst.getMessages("fork")).isEmpty();
        assertThat(chatMemoryStoreOfTheSecond.getMessages("fork")).isEmpty();
        assertThat(texts(chatMemoryStoreOfTheFirst.getMessages(MEMORY_ID)))
                .containsExactly("one", "answer to one", "two", "answer to two");

        // and the same fork goes through once the chat memory store is back
        AgenticScope fork = scope.fork(endOfTheFirstCall(scope), "fork");
        assertThat(fork.history()).extracting(AgenticScopeCheckpoint::event).containsExactly(Event.FORKED);
        assertThat(texts(chatMemoryStoreOfTheFirst.getMessages("fork"))).containsExactly("one", "answer to one");
        assertThat(texts(chatMemoryStoreOfTheSecond.getMessages("fork"))).containsExactly("one", "answer to one");
    }

    /**
     * The chat memories of a fork are written in the order they were recorded and taken back in the order of the
     * agents, so the one that cannot be cleared can come before one that was written.
     */
    @Test
    void fork_that_failed_leaves_no_chat_memory_behind_also_when_one_of_them_cannot_be_cleared() {
        MockChatModel model = model();
        ChatMemoryStoreThatCanFail chatMemoryStoreOfTheMedical = new ChatMemoryStoreThatCanFail();
        InMemoryChatMemoryStore chatMemoryStoreOfTheLegal = new InMemoryChatMemoryStore();
        Assistant medical = AgenticServices.agentBuilder(Assistant.class)
                .name("medical")
                .chatModel(model)
                .chatMemoryProvider(backedBy(chatMemoryStoreOfTheMedical))
                .build();
        Assistant legal = AgenticServices.agentBuilder(Assistant.class)
                .name("legal")
                .chatModel(model)
                .chatMemoryProvider(backedBy(chatMemoryStoreOfTheLegal))
                .build();
        Object experts = AgenticServices.conditionalBuilder()
                .subAgents(scope -> scope.readState("question", "").startsWith("medical"), medical)
                .subAgents(scope -> scope.readState("question", "").startsWith("legal"), legal)
                .build();
        Conversation conversation = conversationWith(experts, new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "legal question");
        conversation.ask(MEMORY_ID, "medical question");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);

        // the chat memory of the legal expert is written for the fork, the one of the medical expert cannot be
        chatMemoryStoreOfTheMedical.failing.set(true);
        assertThatThrownBy(() -> scope.fork(scope.checkpoints().get(0).id(), "fork"))
                .hasMessage("the chat memory store is down");

        assertThat(conversation.getAgenticScope("fork")).isNull();
        assertThat(chatMemoryStoreOfTheLegal.getMessages("fork")).isEmpty();
        assertThat(texts(chatMemoryStoreOfTheLegal.getMessages(MEMORY_ID)))
                .containsExactly("legal question", "answer to legal question");
    }

    @Test
    void chat_memory_is_recorded_with_its_id_only_when_that_is_not_the_memory_id_of_the_scope() {
        DefaultAgenticScope scope = new AgenticScopeRegistry("agent", new InMemoryAgenticScopeStore()).create(42L);
        List<ChatMessage> messages = List.of(UserMessage.from("one"));
        scope.recordChatMemory("givenTheMemoryId", "a", 42L, messages);
        // as an integration does when it gives an agent without a memory id parameter an id of its own
        scope.recordChatMemory("withAnIdOfItsOwn", "b", "request-7#Assistant.answer", messages);

        String json = AgenticScopeSerializer.toJson(scope);
        DefaultAgenticScope saved = AgenticScopeSerializer.fromJson(json);

        assertThat(json).containsOnlyOnce("chatMemoryId");
        assertThat(saved.recordedChatMemory("givenTheMemoryId").chatMemoryId()).isNull();
        assertThat(saved.recordedChatMemory("givenTheMemoryId").chatMemoryIdIn(scope))
                .isEqualTo(42L);
        assertThat(saved.recordedChatMemory("withAnIdOfItsOwn").chatMemoryIdIn(scope))
                .isEqualTo("request-7#Assistant.answer");
        assertThat(texts(saved.recordedChatMemory("withAnIdOfItsOwn").messages()))
                .containsExactly("one");
    }

    @ParameterizedTest
    @MethodSource("memoryIdsThatAreNotStrings")
    void fork_of_a_scope_whose_memory_id_is_not_a_string_has_the_conversation_of_the_checkpoint(Object memoryId) {
        MockChatModel model = model();
        AssistantOfAnyId assistant = AgenticServices.agentBuilder(AssistantOfAnyId.class)
                .chatModel(model)
                .chatMemoryProvider(inTheJvm())
                .build();
        ConversationOfAnyId conversation = AgenticServices.sequenceBuilder(ConversationOfAnyId.class)
                .subAgents(assistant)
                .outputKey("answer")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        conversation.ask(memoryId, "one");
        conversation.ask(memoryId, "two");
        AgenticScope scope = conversation.getAgenticScope(memoryId);
        Object forkId = memoryId instanceof UUID ? UUID.fromString("9b2d3c1e-0f4a-4c6d-8e7f-1a2b3c4d5e6f") : 4242L;

        scope.fork(endOfTheFirstCall(scope), forkId);

        assertThat(texts(((ChatMemoryAccess) assistant).getChatMemory(forkId).messages()))
                .containsExactly("one", "answer to one");
        assertThat(conversation.ask(forkId, "three")).isEqualTo("answer to three");
        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "three");
        // the scope that was forked keeps its own conversation
        assertThat(texts(((ChatMemoryAccess) assistant).getChatMemory(memoryId).messages()))
                .containsExactly("one", "answer to one", "two", "answer to two");
    }

    @Test
    void rollback_to_the_checkpoint_before_the_rollback_gives_the_discarded_messages_back() {
        MockChatModel model = model();
        Conversation conversation = conversationWith(assistant(model, inTheJvm()), new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);
        long endOfTheSecondCall = scope.checkpoints().get(0).id();
        scope.rollback(endOfTheFirstCall(scope));

        scope.rollback(endOfTheSecondCall);

        conversation.ask(MEMORY_ID, "three");
        assertThat(conversation(model.lastRequest()))
                .containsExactly("one", "answer to one", "two", "answer to two", "three");
    }

    @Test
    void agent_that_had_no_chat_memory_at_the_checkpoint_has_none_after_the_rollback() {
        MockChatModel model = model();
        Assistant assistant = assistant(model, inTheJvm());
        Conversation conversation = conversationWith(assistant, new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        assertThat(((ChatMemoryAccess) assistant).getChatMemory(MEMORY_ID)).isNotNull();

        conversation.getAgenticScope(MEMORY_ID).rollback(1);

        assertThat(((ChatMemoryAccess) assistant).getChatMemory(MEMORY_ID)).isNull();
        conversation.ask(MEMORY_ID, "two");
        assertThat(conversation(model.lastRequest())).containsExactly("two");
    }

    @Test
    void chat_memory_emptied_by_a_rollback_is_emptied_in_its_store_too() {
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        Conversation conversation =
                conversationWith(assistant(model(), backedBy(chatMemoryStore)), new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        assertThat(chatMemoryStore.getMessages(MEMORY_ID)).hasSize(2);

        conversation.getAgenticScope(MEMORY_ID).rollback(1);

        assertThat(chatMemoryStore.getMessages(MEMORY_ID)).isEmpty();
    }

    @Test
    void agent_with_a_chat_memory_shared_by_all_the_scopes_keeps_all_its_messages() {
        MockChatModel model = model();
        ChatMemory shared = MessageWindowChatMemory.withMaxMessages(20);
        AssistantOfEveryone assistant = AgenticServices.agentBuilder(AssistantOfEveryone.class)
                .chatModel(model)
                .chatMemory(shared)
                .build();
        Conversation conversation = conversationWith(assistant, new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        conversation.ask("another scope", "elsewhere");
        conversation.ask(MEMORY_ID, "two");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);

        scope.rollback(endOfTheFirstCall(scope));
        scope.rollback(endOfTheFirstCall(scope));

        assertThat(scope.hasState("answer")).isTrue();
        assertThat(scope.readState("answer")).isEqualTo("answer to one");
        assertThat(texts(shared.messages()))
                .containsExactly("one", "answer to one", "elsewhere", "answer to elsewhere", "two", "answer to two");
        conversation.ask("another scope", "again");
        assertThat(conversation(model.lastRequest()))
                .containsExactly(
                        "one", "answer to one", "elsewhere", "answer to elsewhere", "two", "answer to two", "again");
    }

    /** An assistant without an interface, which is given the memory id of the scope with its input. */
    private static UntypedAgent untypedAssistant(MockChatModel model, ChatMemoryProvider chatMemoryProvider) {
        return AgenticServices.agentBuilder()
                .chatModel(model)
                .name("assistant")
                .description("Answers a question")
                .userMessage("{{question}}")
                .inputKey(String.class, "question")
                .outputKey("answer")
                .chatMemoryProvider(chatMemoryProvider)
                .build();
    }

    @ParameterizedTest
    // the second one is also the id of the chat memory of the invocations without a memory id
    @ValueSource(strings = {MEMORY_ID, "default"})
    void rollback_writes_back_the_chat_memory_of_an_untyped_agent(String memoryId) {
        MockChatModel model = model();
        UntypedAgent assistant = untypedAssistant(model, inTheJvm());
        Conversation conversation = conversationWith(assistant, new InMemoryAgenticScopeStore());
        conversation.ask(memoryId, "one");
        conversation.ask(memoryId, "two");
        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "two");
        AgenticScope scope = conversation.getAgenticScope(memoryId);

        scope.rollback(endOfTheFirstCall(scope));

        assertThat(texts(((ChatMemoryAccess) assistant).getChatMemory(memoryId).messages()))
                .containsExactly("one", "answer to one");
        assertThat(conversation.ask(memoryId, "three")).isEqualTo("answer to three");
        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "three");
    }

    @Test
    void untyped_agent_that_had_no_chat_memory_at_the_checkpoint_has_none_after_the_rollback() {
        MockChatModel model = model();
        UntypedAgent assistant = untypedAssistant(model, inTheJvm());
        Conversation conversation = conversationWith(assistant, new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        assertThat(((ChatMemoryAccess) assistant).getChatMemory(MEMORY_ID)).isNotNull();

        conversation.getAgenticScope(MEMORY_ID).rollback(1);

        assertThat(((ChatMemoryAccess) assistant).getChatMemory(MEMORY_ID)).isNull();
        conversation.ask(MEMORY_ID, "two");
        assertThat(conversation(model.lastRequest())).containsExactly("two");
    }

    /**
     * An untyped agent that uses the default chat memory id whatever its input, as where an integration computes the
     * chat memory ids itself, without asking the resolver that the builder of an untyped agent sets.
     */
    private static UntypedAgent untypedAssistantIgnoringTheMemoryIdOfItsInput(
            MockChatModel model, ChatMemoryProvider chatMemoryProvider) {
        return new UntypedAgentBuilder() {
                    @Override
                    protected void build(
                            DefaultAgenticScope agenticScope,
                            AiServiceContext context,
                            AiServices<UntypedAgent> aiServices) {
                        super.build(agenticScope, context, aiServices);
                        context.memoryIdResolver = args -> null;
                    }
                }
                .chatModel(model)
                .name("assistant")
                .description("Answers a question")
                .userMessage("{{question}}")
                .inputKey(String.class, "question")
                .outputKey("answer")
                .chatMemoryProvider(chatMemoryProvider)
                .build();
    }

    @Test
    void untyped_agent_that_used_the_chat_memory_shared_by_all_the_scopes_keeps_all_its_messages() {
        MockChatModel model = model();
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        UntypedAgent assistant = untypedAssistantIgnoringTheMemoryIdOfItsInput(model, backedBy(chatMemoryStore));
        Conversation conversation = conversationWith(assistant, new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        conversation.ask("another scope", "elsewhere");
        conversation.ask(MEMORY_ID, "two");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);

        scope.rollback(endOfTheFirstCall(scope));

        assertThat(texts(chatMemoryStore.getMessages("default")))
                .containsExactly("one", "answer to one", "elsewhere", "answer to elsewhere", "two", "answer to two");
        assertThat(chatMemoryStore.getMessages(MEMORY_ID)).isEmpty();
    }

    @Test
    void rollback_by_another_instance_of_the_system_overwrites_what_the_chat_memory_store_holds() {
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        Conversation conversation = conversationWith(assistant(model(), backedBy(chatMemoryStore)), store);
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");
        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID)))
                .containsExactly("one", "answer to one", "two", "answer to two");

        MockChatModel modelOfTheSecondInstance = model();
        Conversation restarted = conversationWith(assistant(modelOfTheSecondInstance, backedBy(chatMemoryStore)), store);
        AgenticScope scope = restarted.getAgenticScope(MEMORY_ID);
        scope.rollback(endOfTheFirstCall(scope));

        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID))).containsExactly("one", "answer to one");
        restarted.ask(MEMORY_ID, "three");
        assertThat(conversation(modelOfTheSecondInstance.lastRequest()))
                .containsExactly("one", "answer to one", "three");
    }

    @Test
    void chat_memory_in_the_jvm_is_given_back_to_another_instance_of_the_system_by_a_rollback() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        Conversation conversation = conversationWith(assistant(model(), inTheJvm()), store);
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");

        MockChatModel modelOfTheSecondInstance = model();
        Conversation restarted = conversationWith(assistant(modelOfTheSecondInstance, inTheJvm()), store);
        AgenticScope scope = restarted.getAgenticScope(MEMORY_ID);
        scope.rollback(endOfTheFirstCall(scope));

        restarted.ask(MEMORY_ID, "three");
        assertThat(conversation(modelOfTheSecondInstance.lastRequest()))
                .containsExactly("one", "answer to one", "three");
    }

    @Test
    void agent_built_for_each_scope_has_its_chat_memory_rolled_back() {
        MockChatModel model = model();
        Assistant assistant = AgenticServices.agentBuilder(Assistant.class)
                .chatModel(model)
                .chatMemoryProvider(inTheJvm())
                .context(scope -> "")
                .build();
        Conversation conversation = conversationWith(assistant, new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");
        assertThat(model.lastRequest().messages().stream().filter(message -> !(message instanceof SystemMessage)))
                .hasSize(3);
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);

        scope.rollback(endOfTheFirstCall(scope));

        conversation.ask(MEMORY_ID, "three");
        assertThat(model.lastRequest().messages().stream().filter(message -> !(message instanceof SystemMessage)))
                .hasSize(3);
    }

    @Test
    void failed_invocation_leaves_the_chat_memory_as_recorded_after_the_last_completed_one() {
        MockChatModel model = model();
        Assistant assistant = assistant(model, inTheJvm());
        Conversation conversation = conversationWith(assistant, new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        assertThatThrownBy(() -> conversation.ask(MEMORY_ID, "fail")).hasRootCauseMessage("the model failed");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);
        AgenticScopeCheckpoint failure = scope.checkpoints().get(0);
        assertThat(failure.event()).isEqualTo(Event.CALL_FAILED);

        scope.rollback(failure.id());

        assertThat(texts(((ChatMemoryAccess) assistant).getChatMemory(MEMORY_ID).messages()))
                .containsExactly("one", "answer to one");
    }

    @Test
    void streaming_agent_has_its_answer_recorded() {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                        request -> AiMessage.from("answer to " + lastUserMessage(request)))
                .thenRepeats();
        StreamingAssistant assistant = AgenticServices.agentBuilder(StreamingAssistant.class)
                .streamingChatModel(model)
                .chatMemoryProvider(inTheJvm())
                .build();
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        AgenticScopeKey key = new AgenticScopeKey(Conversation.class.getName(), MEMORY_ID);
        Conversation conversation = conversationWith(assistant, store);

        assertThat(conversation.ask(MEMORY_ID, "one")).isEqualTo("answer to one");
        // the answer is recorded when the stream completes, which can be after the call ended
        await().atMost(10, SECONDS).untilAsserted(() -> assertThat(
                        AgenticScopeSerializer.toJson(store.load(key).orElseThrow()))
                .contains("\"chatMemories\"")
                .contains("answer to one"));
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);
        long afterTheFirstAnswer = scope.checkpoints().get(0).id();
        conversation.ask(MEMORY_ID, "two");
        await().atMost(10, SECONDS).untilAsserted(() -> assertThat(
                        AgenticScopeSerializer.toJson(store.load(key).orElseThrow()))
                .contains("answer to two"));

        scope.rollback(afterTheFirstAnswer);

        conversation.ask(MEMORY_ID, "three");
        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "three");
    }

    @Test
    void store_that_keeps_no_checkpoints_saves_no_chat_memory() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        Conversation conversation = conversationWith(assistant(model(), inTheJvm()), store);

        conversation.ask(MEMORY_ID, "one");

        assertThat(store.getJson(new AgenticScopeKey(Conversation.class.getName(), MEMORY_ID)))
                .contains("answer to one")
                .doesNotContain("chatMemories");
    }

    // ---- supervisor

    /**
     * The model of a supervisor that invokes the agent "first", then the agent "second", then completes, deciding
     * from the last response it is told about.
     */
    private static MockChatModel plannerModel() {
        return MockChatModel.thatResponds(request -> {
                    String lastUserMessage = lastUserMessage(request);
                    if (lastUserMessage.contains("second-done")) {
                        return AiMessage.from("{\"agentName\": \"done\", \"arguments\": {\"response\": \"all done\"}}");
                    }
                    if (lastUserMessage.contains("first-done")) {
                        return AiMessage.from("{\"agentName\": \"second\", \"arguments\": {}}");
                    }
                    return AiMessage.from("{\"agentName\": \"first\", \"arguments\": {}}");
                })
                .thenRepeats();
    }

    private final List<String> runs = new CopyOnWriteArrayList<>();

    private Object worker(String name) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    runs.add(name);
                    return name + "-done";
                })
                .name(name)
                .description("Does the " + name + " part of the work")
                .outputKey(name + "Out")
                .build();
    }

    private Supervisor supervisor(MockChatModel model, ChatMemoryProvider chatMemoryProvider, AgenticScopeStore store) {
        var builder = AgenticServices.supervisorBuilder(Supervisor.class)
                .chatModel(model)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                .subAgents(worker("first"), worker("second"))
                .agenticScopeStore(store);
        if (chatMemoryProvider != null) {
            builder.chatMemoryProvider(chatMemoryProvider);
        }
        return builder.build();
    }

    @Test
    void failure_to_record_the_conversation_of_a_supervisor_does_not_fail_its_call() {
        AgenticScopeCheckpointFailureTest.ChatMemoryStoreFailingAfterTheAnswer chatMemoryStore =
                new AgenticScopeCheckpointFailureTest.ChatMemoryStoreFailingAfterTheAnswer();
        Supervisor supervisor = supervisor(
                plannerModel(),
                memoryId -> MessageWindowChatMemory.builder()
                        .id(memoryId)
                        .maxMessages(20)
                        .chatMemoryStore(chatMemoryStore)
                        .build(),
                new InMemoryAgenticScopeStore());

        supervisor.invoke(MEMORY_ID, "do the work");

        assertThat(chatMemoryStore.failed).isTrue();
        assertThat(runs).containsExactly("first", "second");
    }

    private static long checkpointAfter(AgenticScope scope, String agentName) {
        return scope.history().stream()
                .filter(checkpoint -> checkpoint.event() == Event.AGENT_COMPLETED
                        && agentName.equals(checkpoint.agentName()))
                .findFirst()
                .orElseThrow()
                .id();
    }

    /** A supervisor has its own builder, and a planner agent that keeps a conversation. */
    @Test
    void supervisor_resumed_from_its_scope_sends_its_model_the_conversation_up_to_that_point() {
        MockChatModel model = plannerModel();
        Supervisor supervisor = supervisor(model, null, new InMemoryAgenticScopeStore());
        supervisor.invoke(MEMORY_ID, "do the work");
        List<String> conversationOfTheLastDecision = conversation(model.requests().get(2));
        AgenticScope scope = supervisor.getAgenticScope(MEMORY_ID);
        runs.clear();

        // the supervisor had chosen the second agent, which had not run yet
        scope.rollback(checkpointAfter(scope, "first"));

        assertThat(scope.resume(String.class)).isEqualTo(supervisor.getAgenticScope(MEMORY_ID).readState("secondOut"));
        assertThat(runs).containsExactly("second");
        assertThat(model.requests()).hasSize(4);
        assertThat(conversation(model.requests().get(3))).isEqualTo(conversationOfTheLastDecision);
    }

    @Test
    void supervisor_rolled_back_to_the_middle_of_its_plan_sends_its_model_the_conversation_up_to_that_point() {
        MockChatModel model = plannerModel();
        Supervisor supervisor = supervisor(model, null, new InMemoryAgenticScopeStore());
        supervisor.invoke(MEMORY_ID, "do the work");
        assertThat(model.requests()).hasSize(3);
        List<String> conversationOfTheLastDecision = conversation(model.requests().get(2));
        AgenticScope scope = supervisor.getAgenticScope(MEMORY_ID);
        runs.clear();

        // the supervisor had chosen the second agent, which had not run yet
        scope.rollback(checkpointAfter(scope, "first"));

        supervisor.invoke(MEMORY_ID, "do the work");
        assertThat(runs).containsExactly("second");
        assertThat(model.requests()).hasSize(4);
        assertThat(conversation(model.requests().get(3))).isEqualTo(conversationOfTheLastDecision);
    }

    @Test
    void supervisor_rolled_back_by_another_instance_sends_its_model_the_conversation_up_to_that_point() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        MockChatModel model = plannerModel();
        supervisor(model, null, store).invoke(MEMORY_ID, "do the work");
        List<String> conversationOfTheLastDecision = conversation(model.requests().get(2));
        runs.clear();

        MockChatModel modelOfTheSecondInstance = plannerModel();
        Supervisor restarted = supervisor(modelOfTheSecondInstance, null, store);
        AgenticScope scope = restarted.getAgenticScope(MEMORY_ID);
        scope.rollback(checkpointAfter(scope, "first"));

        restarted.invoke(MEMORY_ID, "do the work");
        assertThat(runs).containsExactly("second");
        assertThat(modelOfTheSecondInstance.requests()).hasSize(1);
        assertThat(conversation(modelOfTheSecondInstance.requests().get(0))).isEqualTo(conversationOfTheLastDecision);
    }

    @Test
    void supervisor_whose_chat_memory_is_in_a_store_has_that_store_rolled_back() {
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        MockChatModel model = plannerModel();
        supervisor(model, backedBy(chatMemoryStore), store).invoke(MEMORY_ID, "do the work");
        List<String> conversationOfTheLastDecision = conversation(model.requests().get(2));
        int messagesOfTheWholePlan = chatMemoryStore.getMessages(MEMORY_ID).size();
        runs.clear();

        // by another instance, which did not create the chat memory of its planner agent yet
        MockChatModel modelOfTheSecondInstance = plannerModel();
        Supervisor restarted = supervisor(modelOfTheSecondInstance, backedBy(chatMemoryStore), store);
        AgenticScope scope = restarted.getAgenticScope(MEMORY_ID);
        scope.rollback(checkpointAfter(scope, "first"));

        assertThat(chatMemoryStore.getMessages(MEMORY_ID)).hasSizeLessThan(messagesOfTheWholePlan);
        restarted.invoke(MEMORY_ID, "do the work");
        assertThat(runs).containsExactly("second");
        assertThat(conversation(modelOfTheSecondInstance.requests().get(0))).isEqualTo(conversationOfTheLastDecision);

        // and by the same instance, whose planner agent has its chat memory
        runs.clear();
        scope.rollback(checkpointAfter(scope, "first"));
        restarted.invoke(MEMORY_ID, "do the work");
        assertThat(runs).containsExactly("second");
        assertThat(conversation(modelOfTheSecondInstance.requests().get(1))).isEqualTo(conversationOfTheLastDecision);
    }

    @Test
    void supervisor_nested_in_a_sequence_has_its_conversation_rolled_back_and_forked() {
        MockChatModel model = plannerModel();
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        Supervisor workflow = AgenticServices.sequenceBuilder(Supervisor.class)
                .subAgents(
                        worker("before"),
                        AgenticServices.supervisorBuilder()
                                .chatModel(model)
                                .responseStrategy(SupervisorResponseStrategy.LAST)
                                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                                .chatMemoryProvider(backedBy(chatMemoryStore))
                                .subAgents(worker("first"), worker("second"))
                                .outputKey("supervised")
                                .build())
                .outputKey("supervised")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        workflow.invoke(MEMORY_ID, "do the work");
        assertThat(model.requests()).hasSize(3);
        List<String> conversationOfTheLastDecision = conversation(model.requests().get(2));
        int messagesOfTheWholePlan = chatMemoryStore.getMessages(MEMORY_ID).size();
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        long afterTheFirstAgent = checkpointAfter(scope, "first");
        runs.clear();

        // the fork gets the conversation of the nested supervisor under its own memory id
        scope.fork(afterTheFirstAgent, "fork");

        assertThat(chatMemoryStore.getMessages("fork")).isNotEmpty().hasSizeLessThan(messagesOfTheWholePlan);
        assertThat(chatMemoryStore.getMessages(MEMORY_ID)).hasSize(messagesOfTheWholePlan);
        workflow.invoke("fork", "do the work");
        assertThat(runs).containsExactly("second");
        assertThat(conversation(model.requests().get(3))).isEqualTo(conversationOfTheLastDecision);

        // and the rollback rewinds the one of the scope itself
        runs.clear();
        scope.rollback(afterTheFirstAgent);

        assertThat(chatMemoryStore.getMessages(MEMORY_ID)).hasSizeLessThan(messagesOfTheWholePlan);
        workflow.invoke(MEMORY_ID, "do the work");
        assertThat(runs).containsExactly("second");
        assertThat(conversation(model.requests().get(4))).isEqualTo(conversationOfTheLastDecision);
    }

    /**
     * The model of a supervisor that invokes the first of the given agents, then the second one, then completes.
     */
    private static MockChatModel plannerModel(String first, String second) {
        return MockChatModel.thatResponds(request -> {
                    String lastUserMessage = lastUserMessage(request);
                    if (lastUserMessage.contains(second + "-done")) {
                        return AiMessage.from("{\"agentName\": \"done\", \"arguments\": {\"response\": \"all done\"}}");
                    }
                    if (lastUserMessage.contains(first + "-done")) {
                        return AiMessage.from("{\"agentName\": \"" + second + "\", \"arguments\": {}}");
                    }
                    return AiMessage.from("{\"agentName\": \"" + first + "\", \"arguments\": {}}");
                })
                .thenRepeats();
    }

    private Object nestedSupervisor(MockChatModel model, String outputKey, String first, String second) {
        return AgenticServices.supervisorBuilder()
                .chatModel(model)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                .subAgents(worker(first), worker(second))
                .outputKey(outputKey)
                .build();
    }

    /**
     * Nothing but its agent id tells a supervisor from another one of the same agentic system: they can write to the
     * same output key, or to none.
     */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "supervised")
    void supervisors_of_the_same_system_have_each_their_own_conversation_rolled_back(String outputKey) {
        MockChatModel modelOfTheFirst = plannerModel("first", "second");
        MockChatModel modelOfTheSecond = plannerModel("third", "fourth");
        Supervisor workflow = AgenticServices.sequenceBuilder(Supervisor.class)
                .subAgents(
                        nestedSupervisor(modelOfTheFirst, outputKey, "first", "second"),
                        nestedSupervisor(modelOfTheSecond, outputKey, "third", "fourth"))
                .output(scope -> "done")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();

        workflow.invoke(MEMORY_ID, "do the work");

        assertThat(runs).containsExactly("first", "second", "third", "fourth");
        assertThat(modelOfTheFirst.requests()).as("each one asks its own model").hasSize(3);
        assertThat(modelOfTheSecond.requests()).hasSize(3);
        List<String> lastDecisionOfTheFirst = conversation(modelOfTheFirst.requests().get(2));
        List<String> lastDecisionOfTheSecond = conversation(modelOfTheSecond.requests().get(2));
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        runs.clear();

        // the second supervisor had chosen its second agent, and the first one was done
        scope.rollback(checkpointAfter(scope, "third"));

        workflow.invoke(MEMORY_ID, "do the work");
        assertThat(runs).containsExactly("fourth");
        assertThat(modelOfTheFirst.requests()).hasSize(3);
        assertThat(conversation(modelOfTheSecond.requests().get(3))).isEqualTo(lastDecisionOfTheSecond);
        runs.clear();

        // the first supervisor had chosen its second agent, and the second one had not started
        scope.rollback(checkpointAfter(scope, "first"));

        workflow.invoke(MEMORY_ID, "do the work");
        assertThat(runs).containsExactly("second", "third", "fourth");
        assertThat(conversation(modelOfTheFirst.requests().get(3))).isEqualTo(lastDecisionOfTheFirst);
        assertThat(conversation(modelOfTheSecond.requests().get(4)))
                .as("the second supervisor starts its conversation again")
                .isEqualTo(conversation(modelOfTheSecond.requests().get(0)));
    }

    @Test
    void supervisor_rolled_back_to_the_creation_of_its_scope_starts_its_conversation_again() {
        MockChatModel model = plannerModel();
        Supervisor supervisor = supervisor(model, null, new InMemoryAgenticScopeStore());
        supervisor.invoke(MEMORY_ID, "do the work");
        List<String> conversationOfTheFirstDecision = conversation(model.requests().get(0));
        runs.clear();

        supervisor.getAgenticScope(MEMORY_ID).rollback(1);

        supervisor.invoke(MEMORY_ID, "do the work");
        assertThat(runs).containsExactly("first", "second");
        assertThat(conversation(model.requests().get(3))).isEqualTo(conversationOfTheFirstDecision);
    }

    /** The default chat memory of a supervisor is saved with its position too, for a supervisor that is resumed. */
    @Test
    void conversation_of_a_supervisor_is_not_saved_by_a_store_that_does_not_want_the_chat_memories() {
        List<String> saved = new CopyOnWriteArrayList<>();
        InMemoryAgenticScopeStore store = withoutChatMemories(saved);
        MockChatModel model = plannerModel();
        Supervisor supervisor = supervisor(model, null, store);
        supervisor.invoke(MEMORY_ID, "do the work");
        assertThat(model.requests()).hasSize(3);

        assertThat(saved).isNotEmpty().noneMatch(scope -> scope.contains("\"conversation\":"));

        AgenticScope scope = supervisor.getAgenticScope(MEMORY_ID);
        runs.clear();
        scope.fork(checkpointAfter(scope, "first"), "fork");
        supervisor.invoke("fork", "do the work");
        assertThat(runs).containsExactly("second");
        // a single user message: the planner agent of the fork starts without the conversation of its origin
        assertThat(conversation(model.requests().get(3))).hasSize(1).allMatch(text -> text.contains("second-done"));
    }

    @Test
    void conversation_of_a_supervisor_saved_before_its_store_refused_the_chat_memories_is_not_restored() {
        InMemoryAgenticScopeStore recording = new InMemoryAgenticScopeStore();
        supervisor(plannerModel(), null, recording).invoke(MEMORY_ID, "do the work");
        AgenticScopeKey key = new AgenticScopeKey(Supervisor.class.getName(), MEMORY_ID);
        AgenticScopeCheckpoint afterTheFirstAgent = recording.checkpoints(key).stream()
                .filter(checkpoint -> "first".equals(checkpoint.agentName()))
                .findFirst()
                .orElseThrow();
        InMemoryAgenticScopeStore store = withoutChatMemories(new CopyOnWriteArrayList<>());
        store.saveCheckpoint(
                key,
                afterTheFirstAgent,
                recording.loadCheckpoint(key, afterTheFirstAgent.id()).orElseThrow());
        runs.clear();
        MockChatModel model = plannerModel();

        supervisor(model, null, store).invoke(MEMORY_ID, "do the work");

        assertThat(runs).containsExactly("second");
        assertThat(conversation(model.requests().get(0))).hasSize(1);
    }

    private static InMemoryAgenticScopeStore withoutChatMemories(List<String> saved) {
        return new InMemoryAgenticScopeStore() {
            @Override
            public boolean recordsChatMemories() {
                return false;
            }

            @Override
            public void saveCheckpoint(
                    AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope) {
                saved.add(AgenticScopeSerializer.toJson(agenticScope));
                super.saveCheckpoint(key, checkpoint, agenticScope);
            }
        };
    }
}
