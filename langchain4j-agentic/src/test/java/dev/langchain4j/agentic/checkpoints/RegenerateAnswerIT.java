package dev.langchain4j.agentic.checkpoints;

import static dev.langchain4j.agentic.Models.baseModel;
import static dev.langchain4j.agentic.Models.plannerModel;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.agentsOf;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.conversationOf;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.described;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.endOfThePreviousCall;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.last;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.Agents.CategoryRouter;
import dev.langchain4j.agentic.Agents.ExpertRouterAgentWithMemory;
import dev.langchain4j.agentic.Agents.LegalExpert;
import dev.langchain4j.agentic.Agents.LegalExpertWithMemory;
import dev.langchain4j.agentic.Agents.MedicalExpert;
import dev.langchain4j.agentic.Agents.MedicalExpertWithMemory;
import dev.langchain4j.agentic.Agents.RequestCategory;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.checkpoints.CheckpointITSupport.RecordedRequests;
import dev.langchain4j.agentic.observability.AgentAiServiceEvent;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Regenerate the last answer of a conversation: the scope is rolled back to the checkpoint that ended the turn
 * before the one to discard, and another question is asked. The agents answer it from the conversation as it was
 * at that checkpoint, since their chat memories are rolled back with the scope.
 */
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
class RegenerateAnswerIT {

    private static final String FIRST_QUESTION = "I broke my leg, what should I do?";
    private static final String DISCARDED_QUESTION = "Should I sue my neighbor who caused this damage?";
    private static final String NEW_QUESTION = "How long does it usually take for the bone to heal?";

    /** The requests sent to the model by each agent, with the name of the agent. */
    private static final class RequestsOfTheAgents implements AgentListener {

        private final List<String> agents = new CopyOnWriteArrayList<>();
        private final List<ChatRequest> requests = new CopyOnWriteArrayList<>();

        @Override
        public void onAgentAiServiceEvent(AgentAiServiceEvent agentAiServiceEvent) {
            if (agentAiServiceEvent.aiServiceEvent() instanceof AiServiceRequestIssuedEvent requestIssued) {
                agents.add(agentAiServiceEvent.agentName());
                requests.add(requestIssued.request());
            }
        }

        @Override
        public boolean inheritedBySubagents() {
            return true;
        }

        ChatRequest lastRequestOf(String agentName) {
            return requests.get(agents.lastIndexOf(agentName));
        }
    }

    @Test
    void regenerate_the_last_answer_of_the_experts() {
        AgentMonitor monitor = new AgentMonitor();
        RequestsOfTheAgents requests = new RequestsOfTheAgents();

        CategoryRouter router = AgenticServices.agentBuilder(CategoryRouter.class)
                .chatModel(baseModel())
                .name("router")
                .outputKey("category")
                .build();
        MedicalExpertWithMemory medicalExpert = AgenticServices.agentBuilder(MedicalExpertWithMemory.class)
                .chatModel(baseModel())
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(10))
                .name("medical")
                .outputKey("response")
                .build();
        LegalExpertWithMemory legalExpert = AgenticServices.agentBuilder(LegalExpertWithMemory.class)
                .chatModel(baseModel())
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(10))
                .name("legal")
                .outputKey("response")
                .build();
        UntypedAgent experts = AgenticServices.conditionalBuilder()
                .subAgents(
                        scope -> scope.readState("category", RequestCategory.UNKNOWN) == RequestCategory.MEDICAL,
                        medicalExpert)
                .subAgents(
                        scope -> scope.readState("category", RequestCategory.UNKNOWN) == RequestCategory.LEGAL,
                        legalExpert)
                .build();

        ExpertRouterAgentWithMemory assistant = AgenticServices.sequenceBuilder(ExpertRouterAgentWithMemory.class)
                .subAgents(router, experts)
                .outputKey("response")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .listener(monitor)
                .listener(requests)
                .build();

        String firstAnswer = assistant.ask("Mario", FIRST_QUESTION);
        String discardedAnswer = assistant.ask("Mario", DISCARDED_QUESTION);
        System.out.println("Discarded answer: " + discardedAnswer);
        AgenticScope scope = assistant.getAgenticScope("Mario");
        assertThat(agentsOf(monitor.successfulExecutionsFor("Mario").get(1))).contains("legal");
        assertThat(((ChatMemoryAccess) legalExpert).getChatMemory("Mario").messages()).hasSize(2);

        // back to the end of the first turn: the second one never happened
        scope.rollback(endOfThePreviousCall(scope).id());

        assertThat(scope.readState("response")).isEqualTo(firstAnswer);
        assertThat(((ChatMemoryAccess) legalExpert).getChatMemory("Mario")).isNull();
        assertThat(((ChatMemoryAccess) medicalExpert).getChatMemory("Mario").messages()).hasSize(2);

        String newAnswer = assistant.ask("Mario", NEW_QUESTION);
        System.out.println("New answer: " + newAnswer);

        // the medical expert answered from the first exchange, and nothing of the discarded turn was sent
        assertThat(agentsOf(monitor.successfulExecutionsFor("Mario").get(2))).contains("medical").doesNotContain("legal");
        String conversation = conversationOf(requests.lastRequestOf("medical"));
        assertThat(conversation).contains("broke my leg").contains(firstAnswer).contains("heal");
        assertThat(conversation).doesNotContain("sue my neighbor").doesNotContain(discardedAnswer);
        assertThat(scope.contextAsConversation()).doesNotContain("sue my neighbor");
        assertThat(newAnswer).isNotBlank();

        // the discarded turn is still in the history, before the rollback
        List<AgenticScopeCheckpoint> history = scope.history();
        System.out.println("History: " + described(history));
        int rollback = history.indexOf(last(scope, Event.ROLLED_BACK));
        assertThat(history.subList(0, rollback)).extracting(AgenticScopeCheckpoint::agentName).contains("legal");
        assertThat(history.subList(rollback, history.size()))
                .extracting(AgenticScopeCheckpoint::agentName)
                .contains("medical")
                .doesNotContain("legal");
    }

    public interface ExpertsSupervisor extends AgenticScopeAccess {

        @Agent
        String ask(@MemoryId String memoryId, @V("request") String request);
    }

    @Test
    void regenerate_the_last_answer_of_a_supervisor() {
        RecordedRequests recordedPlannerRequests = new RecordedRequests();
        ChatModel plannerModel = plannerModel(recordedPlannerRequests);

        MedicalExpert medicalExpert = AgenticServices.agentBuilder(MedicalExpert.class)
                .chatModel(baseModel())
                .name("medical")
                .outputKey("response")
                .build();
        LegalExpert legalExpert = AgenticServices.agentBuilder(LegalExpert.class)
                .chatModel(baseModel())
                .name("legal")
                .outputKey("response")
                .build();

        // the default context strategy: what the supervisor knows of the previous turns is in its chat memory
        ExpertsSupervisor supervisor = AgenticServices.supervisorBuilder(ExpertsSupervisor.class)
                .chatModel(plannerModel)
                .subAgents(medicalExpert, legalExpert)
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();

        supervisor.ask("Mario", FIRST_QUESTION);
        supervisor.ask("Mario", DISCARDED_QUESTION);
        assertThat(conversationOf(plannerRequests(recordedPlannerRequests).get(plannerRequests(recordedPlannerRequests).size() - 1)))
                .contains("broke my leg")
                .contains("sue my neighbor");
        AgenticScope scope = supervisor.getAgenticScope("Mario");

        scope.rollback(endOfThePreviousCall(scope).id());
        int plannerRequestsBeforeTheNewTurn = plannerRequests(recordedPlannerRequests).size();
        String newAnswer = supervisor.ask("Mario", NEW_QUESTION);
        System.out.println("New answer of the supervisor: " + newAnswer);

        // every request of the planner agent in the new turn has the first turn, and nothing of the discarded one
        List<ChatRequest> requestsOfTheNewTurn = plannerRequests(recordedPlannerRequests)
                .subList(plannerRequestsBeforeTheNewTurn, plannerRequests(recordedPlannerRequests).size());
        assertThat(requestsOfTheNewTurn).isNotEmpty().allSatisfy(request -> assertThat(conversationOf(request))
                .contains("broke my leg")
                .contains("heal")
                .doesNotContain("sue my neighbor"));
        assertThat(newAnswer).isNotBlank();
    }

    /** The requests of the planner agent of the supervisor, which are the ones with its system message. */
    private static List<ChatRequest> plannerRequests(RecordedRequests recorded) {
        return recorded.requests().stream()
                .filter(request -> request.messages().stream()
                        .anyMatch(message -> message instanceof SystemMessage systemMessage
                                && systemMessage.text().contains("planner expert")))
                .toList();
    }
}
