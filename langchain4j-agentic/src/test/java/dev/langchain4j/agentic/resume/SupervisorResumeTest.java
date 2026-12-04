package dev.langchain4j.agentic.resume;

import static dev.langchain4j.agentic.resume.ResumeConformance.assertSoundResume;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.resume.ResumeConformance.AgentRuns;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopePersister;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.supervisor.SupervisorContextStrategy;
import dev.langchain4j.agentic.supervisor.SupervisorResponseStrategy;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import dev.langchain4j.service.memory.ChatMemoryAccess;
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
        storeAfterCrash.save(
                store.getAllKeys().iterator().next(), AgenticScopeSerializer.fromJson(savedScopes.get(1)));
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
}
