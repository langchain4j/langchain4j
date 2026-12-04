package dev.langchain4j.agentic.resume;

import static dev.langchain4j.agentic.resume.ResumeConformance.assertSoundResume;
import static org.assertj.core.api.Assertions.assertThat;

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
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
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
}
