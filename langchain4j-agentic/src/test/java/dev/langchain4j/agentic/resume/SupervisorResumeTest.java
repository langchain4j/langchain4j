package dev.langchain4j.agentic.resume;

import static dev.langchain4j.agentic.resume.ResumeConformance.assertSoundResume;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.resume.ResumeConformance.AgentRuns;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopePersister;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.agentic.supervisor.SupervisorContextStrategy;
import dev.langchain4j.agentic.supervisor.SupervisorResponseStrategy;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * Resuming a supervisor from each copy of its scope that it saves.
 */
class SupervisorResumeTest {

    private static final String MEMORY_ID = "supervisor";

    /** How the system message of the planner of a supervisor starts. */
    private static final String PLANNER_PROMPT = "You are a planner expert";

    public interface Supervisor {

        String invoke(@MemoryId String memoryId, @V("request") String request);
    }

    /**
     * The model of a supervisor that invokes the agent "first", then the agent "second", then completes, deciding
     * from the last response it is told about, as a real model does from its conversation.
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

    private static String lastUserMessage(ChatRequest request) {
        List<ChatMessage> messages = request.messages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage userMessage) {
                return userMessage.singleText();
            }
        }
        return "";
    }

    public interface SupervisorWithChatMemory extends ChatMemoryAccess {

        String invoke(@MemoryId String memoryId, @V("request") String request);
    }

    private static Object worker(AgentRuns runs, String name) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    if (runs != null) {
                        runs.completed(name);
                    }
                    return name + "-done";
                })
                .name(name)
                .description("Does the " + name + " part of the work")
                .outputKey(name + "Out")
                .build();
    }

    private static Supervisor supervisor(MockChatModel model, AgentRuns runs) {
        return AgenticServices.supervisorBuilder(Supervisor.class)
                .chatModel(model)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                .subAgents(worker(runs, "first"), worker(runs, "second"))
                .build();
    }

    private static SupervisorWithChatMemory supervisorWithChatMemory(MockChatModel model) {
        return AgenticServices.supervisorBuilder(SupervisorWithChatMemory.class)
                .chatModel(model)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                .subAgents(worker(null, "first"), worker(null, "second"))
                .build();
    }

    /**
     * Runs a supervisor to its end, then puts in a new store the copy of its scope saved once the agent "first"
     * completed and the model chose "second", as if the JVM had stopped there.
     */
    private static void crashAfterTheFirstAgent() {
        List<String> savedScopes = new CopyOnWriteArrayList<>();
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore() {
            @Override
            public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
                savedScopes.add(AgenticScopeSerializer.toJson(agenticScope));
                return super.save(key, agenticScope);
            }
        };
        AgenticScopePersister.setStore(store);
        assertThat(supervisorWithChatMemory(plannerModel()).invoke(MEMORY_ID, "do the work"))
                .isEqualTo("second-done");

        JsonInMemoryAgenticScopeStore storeAfterCrash = new JsonInMemoryAgenticScopeStore();
        storeAfterCrash.save(store.getAllKeys().iterator().next(), AgenticScopeSerializer.fromJson(savedScopes.get(1)));
        AgenticScopePersister.setStore(storeAfterCrash);
    }

    private static List<String> userMessages(ChatRequest request) {
        return request.messages().stream()
                .filter(UserMessage.class::isInstance)
                .map(message -> ((UserMessage) message).singleText())
                .toList();
    }

    @Test
    void supervisor() {
        assertSoundResume(runs -> supervisor(plannerModel(), runs).invoke(MEMORY_ID, "do the work"));
    }

    @Test
    void supervisor_resumed_by_a_new_instance_invokes_the_agent_it_had_chosen_and_keeps_its_conversation() {
        List<String> savedScopes = new CopyOnWriteArrayList<>();
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore() {
            @Override
            public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
                savedScopes.add(AgenticScopeSerializer.toJson(agenticScope));
                return super.save(key, agenticScope);
            }
        };
        AgenticScopePersister.setStore(store);
        try {
            assertThat(supervisor(plannerModel(), null).invoke(MEMORY_ID, "do the work"))
                    .isEqualTo("second-done");

            // the copy saved once "first" completed and the model chose "second"
            String afterFirst = savedScopes.get(1);
            JsonInMemoryAgenticScopeStore storeAfterCrash = new JsonInMemoryAgenticScopeStore();
            storeAfterCrash.save(store.getAllKeys().iterator().next(), AgenticScopeSerializer.fromJson(afterFirst));
            AgenticScopePersister.setStore(storeAfterCrash);

            MockChatModel modelAfterCrash = plannerModel();
            assertThat(supervisor(modelAfterCrash, null).invoke(MEMORY_ID, "do the work"))
                    .isEqualTo("second-done");

            // "second" was invoked without asking the model again, which is then only asked what to do after it,
            // with the conversation of the interrupted call: the chat memory of the new instance started empty
            assertThat(modelAfterCrash.requests()).hasSize(1);
            List<ChatMessage> conversation = modelAfterCrash.requests().get(0).messages();
            assertThat(conversation)
                    .filteredOn(UserMessage.class::isInstance)
                    .extracting(message -> ((UserMessage) message).singleText())
                    .anySatisfy(text -> assertThat(text).contains("The last received response is: ''"))
                    .anySatisfy(text -> assertThat(text).contains("first-done"))
                    .last()
                    .asString()
                    .contains("second-done");
            assertThat(conversation)
                    .filteredOn(AiMessage.class::isInstance)
                    .extracting(message -> ((AiMessage) message).text())
                    .anySatisfy(text -> assertThat(text).contains("\"first\""))
                    .anySatisfy(text -> assertThat(text).contains("\"second\""));
        } finally {
            AgenticScopePersister.setStore(null);
        }
    }

    @Test
    void should_create_the_supervisors_chat_memory_before_invoking_it() {
        MockChatModel model = plannerModel();
        SupervisorWithChatMemory supervisor = supervisorWithChatMemory(model);

        ChatMemory memory = supervisor.getOrCreateChatMemory(MEMORY_ID);

        assertThat(memory).isNotNull();
        assertThat(supervisor.getChatMemory(MEMORY_ID)).isSameAs(memory);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void supervisor_whose_chat_memory_is_read_before_it_is_resumed_keeps_its_conversation() {
        try {
            crashAfterTheFirstAgent();

            MockChatModel modelAfterCrash = plannerModel();
            SupervisorWithChatMemory supervisor = supervisorWithChatMemory(modelAfterCrash);
            supervisor.getChatMemory(MEMORY_ID);
            assertThat(supervisor.invoke(MEMORY_ID, "do the work")).isEqualTo("second-done");

            assertThat(modelAfterCrash.requests()).hasSize(1);
            assertThat(userMessages(modelAfterCrash.requests().get(0)))
                    .anySatisfy(text -> assertThat(text).contains("The last received response is: ''"))
                    .anySatisfy(text -> assertThat(text).contains("first-done"));
        } finally {
            AgenticScopePersister.setStore(null);
        }
    }

    @Test
    void chat_memory_of_a_resumed_supervisor_starts_empty_once_evicted() {
        try {
            crashAfterTheFirstAgent();

            MockChatModel modelAfterCrash = plannerModel();
            SupervisorWithChatMemory supervisor = supervisorWithChatMemory(modelAfterCrash);
            assertThat(supervisor.invoke(MEMORY_ID, "do the work")).isEqualTo("second-done");
            assertThat(modelAfterCrash.requests()).hasSize(1);

            supervisor.getChatMemory(MEMORY_ID).clear();
            supervisor.evictChatMemory(MEMORY_ID);
            supervisor.invoke(MEMORY_ID, "do other work");

            assertThat(modelAfterCrash.requests().get(1).messages())
                    .filteredOn(UserMessage.class::isInstance)
                    .extracting(message -> ((UserMessage) message).singleText())
                    .noneSatisfy(text -> assertThat(text).contains("do the work"));
        } finally {
            AgenticScopePersister.setStore(null);
        }
    }

    @Test
    void supervisor_called_after_a_failed_call_asks_its_model_again() {
        List<String> invoked = new CopyOnWriteArrayList<>();
        AtomicBoolean secondFails = new AtomicBoolean(true);
        Supervisor supervisor = AgenticServices.supervisorBuilder(Supervisor.class)
                .chatModel(plannerModel())
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                .subAgents(
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    invoked.add("first");
                                    return "first-done";
                                })
                                .name("first")
                                .description("Does the first part of the work")
                                .outputKey("firstOut")
                                .build(),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    if (secondFails.compareAndSet(true, false)) {
                                        throw new IllegalStateException("second failed");
                                    }
                                    invoked.add("second");
                                    return "second-done";
                                })
                                .name("second")
                                .description("Does the second part of the work")
                                .outputKey("secondOut")
                                .build())
                .agenticScopeStore(new JsonInMemoryAgenticScopeStore())
                .build();

        // the model chose the agent "second", which is what a resumed supervisor would invoke without asking it
        assertThatThrownBy(() -> supervisor.invoke(MEMORY_ID, "do the work")).hasRootCauseMessage("second failed");
        assertThat(invoked).containsExactly("first");

        // a failed call is not resumed: the model is asked what to do for this request, from its first step
        assertThat(supervisor.invoke(MEMORY_ID, "do the work again")).isEqualTo("second-done");
        assertThat(invoked).containsExactly("first", "first", "second");
    }

    // ── The conversation in the scope ──

    /** A store of scopes recording every copy it is given, with the messages a chat memory store held by then. */
    private static class RecordingStore extends JsonInMemoryAgenticScopeStore {

        private final List<String> savedScopes = new CopyOnWriteArrayList<>();
        private final List<List<ChatMessage>> savedMessages = new CopyOnWriteArrayList<>();
        private final InMemoryChatMemoryStore chatMemoryStore;

        RecordingStore(InMemoryChatMemoryStore chatMemoryStore) {
            this.chatMemoryStore = chatMemoryStore;
        }

        @Override
        public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
            savedScopes.add(AgenticScopeSerializer.toJson(agenticScope));
            savedMessages.add(
                    chatMemoryStore == null ? List.of() : List.copyOf(chatMemoryStore.getMessages(MEMORY_ID)));
            return super.save(key, agenticScope);
        }

        /** A store holding only the copy saved once "first" completed and the model chose "second". */
        JsonInMemoryAgenticScopeStore afterTheFirstAgent() {
            JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
            store.save(getAllKeys().iterator().next(), AgenticScopeSerializer.fromJson(savedScopes.get(1)));
            return store;
        }
    }

    private static Supervisor supervisorWithChatMemoryProvider(
            MockChatModel model, ChatMemoryProvider chatMemoryProvider, JsonInMemoryAgenticScopeStore store) {
        return AgenticServices.supervisorBuilder(Supervisor.class)
                .chatModel(model)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                .chatMemoryProvider(chatMemoryProvider)
                .subAgents(worker(null, "first"), worker(null, "second"))
                .agenticScopeStore(store)
                .build();
    }

    private static ChatMemoryProvider backedBy(InMemoryChatMemoryStore chatMemoryStore) {
        return memoryId -> MessageWindowChatMemory.builder()
                .id(memoryId)
                .maxMessages(20)
                .chatMemoryStore(chatMemoryStore)
                .build();
    }

    @Test
    void supervisor_with_a_chat_memory_provider_does_not_save_its_conversation_and_resumes_from_its_chat_memory() {
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        RecordingStore store = new RecordingStore(chatMemoryStore);
        assertThat(supervisorWithChatMemoryProvider(plannerModel(), backedBy(chatMemoryStore), store)
                        .invoke(MEMORY_ID, "do the work"))
                .isEqualTo("second-done");

        // the conversation is kept by the chat memory of the provider: no copy of the scope repeats it
        assertThat(store.savedScopes)
                .hasSizeGreaterThan(2)
                .noneMatch(scope -> scope.contains("conversation") || scope.contains(PLANNER_PROMPT));

        // after a crash, the chat memory store holds what it held when that copy of the scope was saved
        InMemoryChatMemoryStore chatMemoryStoreAfterCrash = new InMemoryChatMemoryStore();
        chatMemoryStoreAfterCrash.updateMessages(MEMORY_ID, store.savedMessages.get(1));
        MockChatModel modelAfterCrash = plannerModel();
        assertThat(supervisorWithChatMemoryProvider(
                                modelAfterCrash, backedBy(chatMemoryStoreAfterCrash), store.afterTheFirstAgent())
                        .invoke(MEMORY_ID, "do the work"))
                .isEqualTo("second-done");

        // "second" was invoked without asking the model again, which is then asked with the conversation of the
        // interrupted call, as its chat memory kept it
        assertThat(modelAfterCrash.requests()).hasSize(1);
        assertThat(userMessages(modelAfterCrash.requests().get(0)))
                .hasSize(3)
                .anySatisfy(text -> assertThat(text).contains("first-done"))
                .last()
                .asString()
                .contains("second-done");
    }

    @Test
    void supervisor_whose_chat_memory_provider_lost_its_messages_resumes_at_the_agent_it_had_chosen() {
        RecordingStore store = new RecordingStore(null);
        ChatMemoryProvider inMemory = memoryId -> MessageWindowChatMemory.withMaxMessages(20);
        assertThat(supervisorWithChatMemoryProvider(plannerModel(), inMemory, store)
                        .invoke(MEMORY_ID, "do the work"))
                .isEqualTo("second-done");

        MockChatModel modelAfterCrash = plannerModel();
        assertThat(supervisorWithChatMemoryProvider(modelAfterCrash, inMemory, store.afterTheFirstAgent())
                        .invoke(MEMORY_ID, "do the work"))
                .isEqualTo("second-done");

        // the agent that the model had chosen is still invoked without asking it again, but the provider did not
        // keep the conversation, and the supervisor does not save it for a provider: the model is asked with the
        // last step only
        assertThat(modelAfterCrash.requests()).hasSize(1);
        assertThat(userMessages(modelAfterCrash.requests().get(0)))
                .singleElement()
                .asString()
                .contains("second-done");
    }

    @Test
    void conversation_of_a_supervisor_is_in_its_scope_only_while_its_call_is_in_progress() {
        RecordingStore store = new RecordingStore(null);
        Supervisor supervisor = AgenticServices.supervisorBuilder(Supervisor.class)
                .chatModel(plannerModel())
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                .subAgents(
                        worker(null, "first"),
                        // an untyped workflow, whose input is the state of the scope, recorded with its invocation
                        AgenticServices.sequenceBuilder()
                                .name("second")
                                .description("Does the second part of the work")
                                .subAgents(AgenticServices.agentAction(
                                        scope -> scope.writeState("secondOut", "second-done")))
                                .outputKey("secondOut")
                                .build())
                .agenticScopeStore(store)
                .build();

        assertThat(supervisor.invoke(MEMORY_ID, "do the work")).isEqualTo("second-done");

        // with the default chat memory, the copy saved while the call was in progress holds the conversation
        assertThat(store.savedScopes.get(1)).contains(PLANNER_PROMPT);
        // the one saved when the call ended does not, also in the recorded input of the untyped workflow
        assertThat(store.savedScopes.get(store.savedScopes.size() - 1))
                .contains("\"agentName\":\"second\"")
                .doesNotContain("conversation")
                .doesNotContain(PLANNER_PROMPT);
    }

    // ── A supervisor and nested systems ──

    public interface Workflow {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    /** A sequence of two steps that the model of {@link #plannerModel()} sees as the agent "first". */
    private static Object nestedFirst(AgentRuns runs) {
        return AgenticServices.sequenceBuilder()
                .name("first")
                .description("Does the first part of the work")
                .subAgents(
                        AgenticServices.agentAction(scope -> {
                            scope.writeState("firstStep", "firstStep-done");
                            if (runs != null) {
                                runs.completed("firstStep");
                            }
                        }),
                        AgenticServices.agentAction(scope -> {
                            scope.writeState("firstOut", "first-done");
                            if (runs != null) {
                                runs.completed("secondStep");
                            }
                        }))
                .outputKey("firstOut")
                .build();
    }

    private static Supervisor supervisorWithANestedSequence(
            MockChatModel model, AgentRuns runs, AgenticScopeStore store) {
        return AgenticServices.supervisorBuilder(Supervisor.class)
                .chatModel(model)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                .subAgents(nestedFirst(runs), worker(runs, "second"))
                .agenticScopeStore(store)
                .build();
    }

    @Test
    void supervisor_with_a_nested_sequence() {
        assertSoundResume(runs ->
                supervisorWithANestedSequence(plannerModel(), runs, null).invoke(MEMORY_ID, "do the work"));
    }

    @Test
    void supervisor_nested_in_a_sequence() {
        assertSoundResume(runs -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.agentAction(scope -> {
                            scope.writeState("request", "do the work");
                            runs.completed("request");
                        }),
                        AgenticServices.supervisorBuilder()
                                .chatModel(plannerModel())
                                .responseStrategy(SupervisorResponseStrategy.LAST)
                                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                                .subAgents(worker(runs, "first"), worker(runs, "second"))
                                .outputKey("supervised")
                                .build(),
                        AgenticServices.agentAction(scope -> {
                            scope.writeState("out", "out(" + scope.readState("supervised") + ")");
                            runs.completed("after");
                        }))
                .outputKey("out")
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void supervisor_resumed_inside_its_first_nested_agent_does_not_ask_its_model_again() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        MockChatModel model = plannerModel();
        assertThat(supervisorWithANestedSequence(model, null, store).invoke(MEMORY_ID, "do the work"))
                .isEqualTo("second-done");
        assertThat(model.requests()).hasSize(3);

        // the copy saved by the nested sequence after its first step, when no agent of the supervisor completed yet:
        // it holds what the supervisor chose, and not only the position of the nested sequence
        AgenticScopeKey key = store.getAllKeys().iterator().next();
        AgenticScopeCheckpoint insideTheNestedAgent = store.checkpoints(key).get(1);
        DefaultAgenticScope savedInside =
                store.loadCheckpoint(key, insideTheNestedAgent.id()).orElseThrow();
        assertThat(savedInside.state()).containsValue("firstStep-done").doesNotContainValue("first-done");
        assertThat(savedInside.state().keySet())
                .filteredOn(stateKey -> stateKey.startsWith("__planner_state_"))
                .hasSize(2);

        InMemoryAgenticScopeStore storeAfterCrash = new InMemoryAgenticScopeStore();
        storeAfterCrash.saveCheckpoint(key, insideTheNestedAgent, savedInside);
        MockChatModel modelAfterCrash = plannerModel();
        assertThat(supervisorWithANestedSequence(modelAfterCrash, null, storeAfterCrash)
                        .invoke(MEMORY_ID, "do the work"))
                .isEqualTo("second-done");

        // the model is not asked again for the choice it had made: only for the two that were left
        assertThat(modelAfterCrash.requests()).hasSize(2);
    }
}
