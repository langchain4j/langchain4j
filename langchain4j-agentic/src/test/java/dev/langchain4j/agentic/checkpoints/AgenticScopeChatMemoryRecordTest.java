package dev.langchain4j.agentic.checkpoints;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.agent.AgentBuilder;
import dev.langchain4j.agentic.internal.AgenticScopeOwner;
import dev.langchain4j.agentic.internal.InternalAgent;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.observability.AgentResponse;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.observability.api.listener.AiServiceResponseReceivedListener;
import dev.langchain4j.service.AiServiceContext;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;
import dev.langchain4j.test.mock.MockChatModel;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Which chat memories a scope records, what it keeps of their messages, and which ones a rollback touches when they
 * outlive the JVM, are shared by several agents, or belong to agents created by an integration.
 */
class AgenticScopeChatMemoryRecordTest {

    private static final String MEMORY_ID = "conversation";

    public interface Assistant {

        @dev.langchain4j.service.UserMessage("{{question}}")
        @Agent(name = "assistant", description = "Answers a question", outputKey = "answer")
        String answer(@MemoryId String memoryId, @V("question") String question);
    }

    public interface Conversation extends AgenticScopeAccess {

        @Agent
        String ask(@MemoryId String memoryId, @V("question") String question);
    }

    private static MockChatModel model() {
        return MockChatModel.thatResponds(request -> {
                    List<ChatMessage> messages = request.messages();
                    return AiMessage.from("answer to " + ((UserMessage) messages.get(messages.size() - 1)).singleText());
                })
                .thenRepeats();
    }

    private static List<String> texts(List<ChatMessage> messages) {
        return messages.stream()
                .filter(message -> !(message instanceof SystemMessage))
                .map(message -> message instanceof UserMessage userMessage
                        ? userMessage.singleText()
                        : ((AiMessage) message).text())
                .toList();
    }

    private static ChatMemoryProvider backedBy(InMemoryChatMemoryStore chatMemoryStore) {
        return memoryId -> MessageWindowChatMemory.builder()
                .id(memoryId)
                .maxMessages(20)
                .chatMemoryStore(chatMemoryStore)
                .build();
    }

    private static Assistant assistant(String name, MockChatModel model, ChatMemoryProvider chatMemoryProvider) {
        return AgenticServices.agentBuilder(Assistant.class)
                .name(name)
                .chatModel(model)
                .chatMemoryProvider(chatMemoryProvider)
                .build();
    }

    private static Conversation conversationWith(Object assistant, AgenticScopeStore store, AgentListener... listeners) {
        var builder = AgenticServices.sequenceBuilder(Conversation.class)
                .subAgents(assistant)
                .outputKey("answer")
                .agenticScopeStore(store);
        for (AgentListener listener : listeners) {
            builder.listener(listener);
        }
        return builder.build();
    }

    private static AgenticScopeKey key(Object memoryId) {
        return new AgenticScopeKey(Conversation.class.getName(), memoryId);
    }

    /** The id of the checkpoint that ended the call with the given number, starting from one. */
    private static long endOfCall(int number, AgenticScope scope) {
        return scope.history().stream()
                .filter(checkpoint -> checkpoint.event() == Event.CALL_ENDED)
                .skip(number - 1L)
                .findFirst()
                .orElseThrow()
                .id();
    }

    public static class ClockTool {

        private final Assistant clock;

        ClockTool(Assistant clock) {
            this.clock = clock;
        }

        @Tool
        public String time() {
            return clock.answer("clock", "private question of the clock");
        }
    }

    @Test
    void conversation_of_an_agent_called_by_a_tool_is_not_recorded_in_the_scope_of_the_caller() {
        Assistant clock = assistant(
                "clock", MockChatModel.thatResponds("It is noon"), memoryId -> MessageWindowChatMemory.withMaxMessages(10));
        Assistant assistant = AgenticServices.agentBuilder(Assistant.class)
                .name("assistant")
                .chatModel(MockChatModel.thatResponds(
                        AiMessage.from(ToolExecutionRequest.builder()
                                .id("1")
                                .name("time")
                                .arguments("{}")
                                .build()),
                        AiMessage.from("it is noon")))
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(10))
                .tools(new ClockTool(clock))
                .build();
        Conversation conversation = conversationWith(assistant, new InMemoryAgenticScopeStore());

        assertThat(conversation.ask(MEMORY_ID, "what time is it?")).isEqualTo("it is noon");

        DefaultAgenticScope scope = (DefaultAgenticScope) conversation.getAgenticScope(MEMORY_ID);
        assertThat(scope.recordedChatMemory("assistant$0")).isNotNull();
        assertThat(AgenticScopeSerializer.toJson(scope)).doesNotContain("private question of the clock");
    }

    // ── Chat memories that outlive the JVM ──

    @Test
    void chat_memory_without_a_record_is_cleared_in_its_store_also_after_a_restart() {
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        conversationWith(assistant("assistant", model(), backedBy(chatMemoryStore)), store)
                .ask(MEMORY_ID, "one");
        assertThat(chatMemoryStore.getMessages(MEMORY_ID)).hasSize(2);

        // no agent of the new instance was invoked, so it holds no chat memory object for the scope yet
        MockChatModel modelAfterTheRestart = model();
        Conversation restarted = conversationWith(
                assistant("assistant", modelAfterTheRestart, backedBy(chatMemoryStore)), store);
        restarted.getAgenticScope(MEMORY_ID).rollback(1);

        assertThat(chatMemoryStore.getMessages(MEMORY_ID)).isEmpty();
        restarted.ask(MEMORY_ID, "two");
        assertThat(texts(modelAfterTheRestart.lastRequest().messages())).containsExactly("two");
    }

    @Test
    void chat_memory_of_a_scope_that_did_not_record_it_from_the_start_is_left_alone() {
        // the scope was created with a store that keeps only its latest copy, and records nothing
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        JsonInMemoryAgenticScopeStore latestOnly = new JsonInMemoryAgenticScopeStore();
        conversationWith(assistant("assistant", model(), backedBy(chatMemoryStore)), latestOnly)
                .ask(MEMORY_ID, "one");

        // the system is then given a store that keeps checkpoints, holding the same scope
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        store.save(key(MEMORY_ID), latestOnly.load(key(MEMORY_ID)).orElseThrow());
        Conversation upgraded = conversationWith(assistant("assistant", model(), backedBy(chatMemoryStore)), store);
        AgenticScope scope = upgraded.getAgenticScope(MEMORY_ID);
        AgenticScopeCheckpoint beforeAnyCall = scope.checkpoint("before any call");

        scope.rollback(beforeAnyCall.id());

        // that nothing was recorded does not mean that the agent had no conversation at that checkpoint
        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID))).containsExactly("one", "answer to one");
    }

    // ── A chat memory store shared by several agents ──

    /** Two experts that keep their conversation in the same store, so under the same id: each sees the other's. */
    private static Conversation twoExperts(
            MockChatModel model, InMemoryChatMemoryStore chatMemoryStore, AgenticScopeStore store, boolean legalFirst) {
        Assistant medical = assistant("medical", model, backedBy(chatMemoryStore));
        Assistant legal = assistant("legal", model, backedBy(chatMemoryStore));
        var experts = AgenticServices.conditionalBuilder();
        if (legalFirst) {
            experts.subAgents(scope -> isLegal(scope), legal).subAgents(scope -> !isLegal(scope), medical);
        } else {
            experts.subAgents(scope -> !isLegal(scope), medical).subAgents(scope -> isLegal(scope), legal);
        }
        UntypedAgent expert = experts.build();
        return conversationWith(expert, store);
    }

    private static boolean isLegal(AgenticScope scope) {
        return String.valueOf(scope.readState("question")).startsWith("legal");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void agent_without_a_record_does_not_clear_the_conversation_it_shares_with_another_one(boolean legalFirst) {
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        Conversation conversation = twoExperts(model(), chatMemoryStore, new InMemoryAgenticScopeStore(), legalFirst);
        conversation.ask(MEMORY_ID, "medical one");
        conversation.ask(MEMORY_ID, "legal two");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);

        scope.rollback(endOfCall(1, scope));

        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID)))
                .containsExactly("medical one", "answer to medical one");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void conversation_shared_by_two_agents_is_the_one_recorded_last(boolean legalFirst) {
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        Conversation conversation = twoExperts(model(), chatMemoryStore, new InMemoryAgenticScopeStore(), legalFirst);
        conversation.ask(MEMORY_ID, "medical one");
        conversation.ask(MEMORY_ID, "legal two");
        conversation.ask(MEMORY_ID, "medical three");
        conversation.ask(MEMORY_ID, "legal four");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);

        scope.rollback(endOfCall(2, scope));
        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID)))
                .containsExactly("medical one", "answer to medical one", "legal two", "answer to legal two");

        scope.rollback(endOfCall(3, scope));
        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID))).hasSize(6).endsWith("answer to medical three");
    }

    // ── Agents created by an integration ──

    /**
     * Creates agents as an integration generating their classes does: their methods delegate to the agent they are
     * created for, except the ones that were added to its interfaces after the integration was released, for which
     * they have the default implementation.
     */
    private static final Function<InternalAgent, Object> GENERATED_BY_AN_INTEGRATION = agent -> Proxy.newProxyInstance(
            agent.type().getClassLoader(),
            agent.type() == Assistant.class
                    ? new Class<?>[] {
                        Assistant.class,
                        InternalAgent.class,
                        AgenticScopeOwner.class,
                        ChatMemoryAccess.class,
                        AiServiceResponseReceivedListener.class
                    }
                    : new Class<?>[] {agent.type(), InternalAgent.class, AgenticScopeOwner.class},
            (proxy, method, args) -> method.getDeclaringClass() == InternalAgent.class
                            && method.getName().equals("chatMemoryRestorers")
                    ? InvocationHandler.invokeDefault(proxy, method, args)
                    : ((InvocationHandler) agent).invoke(proxy, method, args));

    @Test
    void chat_memories_of_agents_generated_by_an_integration_follow_a_rollback_and_a_fork() {
        MockChatModel model = model();
        Assistant generated = AgenticServices.agentBuilder(Assistant.class)
                .chatModel(model)
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(20))
                .agentInstanceFactory(GENERATED_BY_AN_INTEGRATION)
                .build();
        Conversation conversation = conversationWith(
                AgenticServices.sequenceBuilder()
                        .subAgents(generated)
                        .outputKey("answer")
                        .build(),
                new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);

        scope.fork(endOfCall(1, scope), "fork");
        conversation.ask("fork", "forked");
        assertThat(texts(model.lastRequest().messages())).containsExactly("one", "answer to one", "forked");

        scope.rollback(endOfCall(1, scope));
        conversation.ask(MEMORY_ID, "three");
        assertThat(texts(model.lastRequest().messages())).containsExactly("one", "answer to one", "three");
    }

    /**
     * Builds an agent as an integration that configures the chat memories by itself: on the AI service of the agent,
     * so that the builder is never given a provider.
     */
    private static class IntegrationAgentBuilder extends AgentBuilder<Assistant, IntegrationAgentBuilder> {

        private final ChatMemoryProvider providerOfTheIntegration;

        private IntegrationAgentBuilder(ChatMemoryProvider providerOfTheIntegration) {
            super(Assistant.class);
            this.providerOfTheIntegration = providerOfTheIntegration;
        }

        @Override
        protected void build(
                DefaultAgenticScope agenticScope, AiServiceContext context, AiServices<Assistant> aiServices) {
            aiServices.chatMemoryProvider(providerOfTheIntegration);
        }
    }

    @Test
    void chat_memory_without_a_record_is_cleared_also_when_an_integration_provides_it() {
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        MockChatModel model = model();
        Assistant assistant =
                new IntegrationAgentBuilder(backedBy(chatMemoryStore)).chatModel(model).build();
        Conversation conversation = conversationWith(assistant, new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID))).containsExactly("one", "answer to one");

        conversation.getAgenticScope(MEMORY_ID).rollback(1);

        assertThat(chatMemoryStore.getMessages(MEMORY_ID)).isEmpty();
        conversation.ask(MEMORY_ID, "two");
        assertThat(texts(model.lastRequest().messages())).containsExactly("two");
    }

    public interface Advisor {

        @dev.langchain4j.service.UserMessage("advice on {{answer}}")
        @Agent(name = "advisor", description = "Gives an advice", outputKey = "advice")
        String advise(@V("answer") String answer);
    }

    @Test
    void chat_memory_under_an_id_of_its_own_stays_out_of_a_fork() {
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        MockChatModel model = model();
        Advisor advisor = AgenticServices.agentBuilder(Advisor.class)
                .chatModel(model)
                .chatMemoryProvider(backedBy(chatMemoryStore))
                .build();
        Conversation conversation = AgenticServices.sequenceBuilder(Conversation.class)
                .subAgents(assistant("assistant", model, backedBy(chatMemoryStore)), advisor)
                .outputKey("answer")
                .agenticScopeStore(store)
                .listener(new AgentListener() {
                    @Override
                    public void afterAgentInvocation(AgentResponse agentResponse) {
                        // as an integration does, when it gives an id to an agent without a memory id parameter
                        if (agentResponse.agentName().equals("advisor")) {
                            ((DefaultAgenticScope) agentResponse.agenticScope())
                                    .recordChatMemory(
                                            agentResponse.agentId(),
                                            "advisor",
                                            "request-7#Advisor.advise",
                                            List.of(UserMessage.from("advice"), AiMessage.from("an advice")));
                        }
                    }

                    @Override
                    public boolean inheritedBySubagents() {
                        return true;
                    }
                })
                .build();
        conversation.ask(MEMORY_ID, "one");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);

        DefaultAgenticScope fork = (DefaultAgenticScope) scope.fork(endOfCall(1, scope), "fork");

        // the two agents share a chat memory store: the conversation of the fork is the one of the assistant
        assertThat(texts(chatMemoryStore.getMessages("fork"))).containsExactly("one", "answer to one");
        assertThat(fork.recordedChatMemory("assistant$0")).isNotNull();
        assertThat(fork.recordedChatMemory("advisor$1")).isNull();

        // while a rollback still writes it back under its own id
        scope.rollback(endOfCall(1, scope));
        assertThat(texts(chatMemoryStore.getMessages("request-7#Advisor.advise")))
                .containsExactly("advice", "an advice");
        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID))).containsExactly("one", "answer to one");
    }

    // ── What is kept of the messages ──

    /** What a provider attaches to its answers: a type that the serializer of the scopes does not know. */
    public record ProviderResult(String id) {}

    private static MockChatModel modelOfAProviderWithAttributes() {
        return MockChatModel.thatResponds(request -> AiMessage.builder()
                        .text("answer")
                        .attributes(Map.of(
                                "signature", "abc",
                                "tokens", 12,
                                // a number, of a type that is not read back
                                "counter", new LongAdder(),
                                "server_tool_results", List.of(new ProviderResult("1"))))
                        .build())
                .thenRepeats();
    }

    @Test
    void attribute_of_a_message_that_cannot_be_read_back_is_not_kept_in_the_scope() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        Assistant assistant = assistant(
                "assistant",
                modelOfAProviderWithAttributes(),
                memoryId -> MessageWindowChatMemory.withMaxMessages(20));
        Conversation conversation = conversationWith(assistant, store);
        conversation.ask(MEMORY_ID, "one");

        // the chat memory of the agent still has them, for the provider
        AiMessage answer = (AiMessage)
                ((ChatMemoryAccess) assistant).getChatMemory(MEMORY_ID).messages().get(1);
        assertThat(answer.attributes()).containsOnlyKeys("signature", "tokens", "counter", "server_tool_results");

        // the scope can be loaded, with the attributes that can be read back
        DefaultAgenticScope loaded = store.load(key(MEMORY_ID)).orElseThrow();
        AiMessage recorded =
                (AiMessage) loaded.recordedChatMemory("assistant$0").messages().get(1);
        assertThat(recorded.text()).isEqualTo("answer");
        assertThat(recorded.attributes())
                .containsExactlyInAnyOrderEntriesOf(Map.of("signature", "abc", "tokens", 12));
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);
        scope.rollback(endOfCall(1, scope));
        assertThat(scope.readState("answer")).isEqualTo("answer");
    }

    @Test
    void scope_of_a_store_keeping_only_the_latest_copy_can_be_loaded_too() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        conversationWith(
                        assistant(
                                "assistant",
                                modelOfAProviderWithAttributes(),
                                memoryId -> MessageWindowChatMemory.withMaxMessages(20)),
                        store)
                .ask(MEMORY_ID, "one");

        assertThat(store.load(key(MEMORY_ID)).orElseThrow().contextAsConversation())
                .contains("one")
                .contains("answer");
    }

    @Test
    void chat_memory_of_a_scope_whose_memory_id_is_the_word_default_is_recorded() {
        MockChatModel model = model();
        Conversation conversation = conversationWith(
                assistant("assistant", model, memoryId -> MessageWindowChatMemory.withMaxMessages(20)),
                new InMemoryAgenticScopeStore());
        conversation.ask("default", "one");
        conversation.ask("default", "two");
        AgenticScope scope = conversation.getAgenticScope("default");

        scope.rollback(endOfCall(1, scope));

        conversation.ask("default", "three");
        assertThat(texts(model.lastRequest().messages())).containsExactly("one", "answer to one", "three");
    }

    @Test
    void store_that_does_not_want_the_chat_memories_has_none_and_a_rollback_leaves_them_as_they_are() {
        InMemoryAgenticScopeStore store = InMemoryAgenticScopeStore.builder()
                .recordsChatMemories(false)
                .build();
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        MockChatModel model = model();
        Conversation conversation = conversationWith(assistant("assistant", model, backedBy(chatMemoryStore)), store);
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);
        for (AgenticScopeCheckpoint checkpoint : scope.history()) {
            assertThat(store.loadCheckpoint(key(MEMORY_ID), checkpoint.id())
                            .orElseThrow()
                            .recordedChatMemory("assistant$0"))
                    .isNull();
        }

        scope.rollback(1);
        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID)))
                .containsExactly("one", "answer to one", "two", "answer to two");

        long endOfTheFirstCall = endOfCall(1, scope);
        scope.rollback(endOfTheFirstCall);
        assertThat(scope.readState("answer")).isEqualTo("answer to one");
        scope.fork(endOfTheFirstCall, "fork");
        conversation.ask("fork", "forked");
        assertThat(texts(model.lastRequest().messages())).containsExactly("forked");
    }

    @Test
    void conversations_recorded_before_the_store_stopped_wanting_them_are_dropped_from_the_scope() {
        InMemoryAgenticScopeStore recording = new InMemoryAgenticScopeStore();
        MessageWindowChatMemory chatMemory = MessageWindowChatMemory.withMaxMessages(20);
        conversationWith(assistant("assistant", model(), memoryId -> chatMemory), recording)
                .ask(MEMORY_ID, "one");
        DefaultAgenticScope saved = recording.load(key(MEMORY_ID)).orElseThrow();
        assertThat(saved.recordedChatMemory("assistant$0")).isNotNull();

        InMemoryAgenticScopeStore notRecording = InMemoryAgenticScopeStore.builder()
                .recordsChatMemories(false)
                .build();
        notRecording.save(key(MEMORY_ID), saved);
        Conversation conversation =
                conversationWith(assistant("assistant", model(), memoryId -> chatMemory), notRecording);
        AgenticScopeCheckpoint checkpoint =
                conversation.getAgenticScope(MEMORY_ID).checkpoint("now");

        assertThat(notRecording
                        .loadCheckpoint(key(MEMORY_ID), checkpoint.id())
                        .orElseThrow()
                        .recordedChatMemory("assistant$0"))
                .isNull();
    }

    // ── Listeners ──

    /** A chat memory store that fails to write while it is told to. */
    private static class ChatMemoryStoreThatCanFail extends InMemoryChatMemoryStore {

        private final AtomicBoolean failing = new AtomicBoolean();

        @Override
        public void updateMessages(Object memoryId, List<ChatMessage> messages) {
            if (failing.get()) {
                throw new IllegalStateException("the chat memory store is down");
            }
            super.updateMessages(memoryId, messages);
        }
    }

    @Test
    void listener_is_told_of_a_rollback_once_it_is_saved_also_when_a_chat_memory_cannot_be_written() {
        ChatMemoryStoreThatCanFail chatMemoryStore = new ChatMemoryStoreThatCanFail();
        List<String> notified = new CopyOnWriteArrayList<>();
        AgentMonitor monitor = new AgentMonitor();
        Conversation conversation = conversationWith(
                assistant("assistant", model(), backedBy(chatMemoryStore)),
                new InMemoryAgenticScopeStore(),
                new AgentListener() {
                    @Override
                    public void afterAgenticScopeRolledBack(AgenticScope agenticScope, AgenticScopeCheckpoint checkpoint) {
                        notified.add(checkpoint.event() + " with "
                                + chatMemoryStore.getMessages(MEMORY_ID).size() + " messages");
                    }
                },
                monitor);
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");
        AgenticScope scope = conversation.getAgenticScope(MEMORY_ID);

        chatMemoryStore.failing.set(true);
        assertThatThrownBy(() -> scope.rollback(endOfCall(1, scope))).hasMessage("the chat memory store is down");
        assertThat(notified).containsExactly("ROLLED_BACK with 4 messages");

        chatMemoryStore.failing.set(false);
        scope.rollback(endOfCall(1, scope));
        assertThat(notified).hasSize(2);
        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID))).containsExactly("one", "answer to one");
    }
}
