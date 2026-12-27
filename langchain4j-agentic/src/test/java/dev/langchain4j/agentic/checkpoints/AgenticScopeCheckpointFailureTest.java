package dev.langchain4j.agentic.checkpoints;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.observability.AgentAiServiceEvent;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.observability.api.event.AiServiceCompletedEvent;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
class AgenticScopeCheckpointFailureTest {

    public interface Workflow {

        @Agent
        String run(@MemoryId String memoryId);
    }

    static class CountingStore extends InMemoryAgenticScopeStore {

        final AtomicInteger asyncCompleted = new AtomicInteger();

        @Override
        public void saveCheckpoint(
                AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope) {
            super.saveCheckpoint(key, checkpoint, agenticScope);
            if (checkpoint.event() == AgenticScopeCheckpoint.Event.ASYNC_COMPLETED) {
                asyncCompleted.incrementAndGet();
            }
        }
    }

    static class PlannerFailingToSaveItsState implements Planner {

        AgentInstance worker;
        DefaultAgenticScope agenticScope;
        boolean submitted;

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            worker = initPlanningContext.subagents().get(0);
            agenticScope = (DefaultAgenticScope) initPlanningContext.agenticScope();
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(worker);
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            submitted = true;
            // a next action, so that the state of the planner is asked for
            return call(worker);
        }

        @Override
        public Map<String, Object> executionState() {
            if (submitted) {
                throw new IllegalStateException("cannot save the state");
            }
            return Map.of();
        }
    }

    @Test
    void asynchronous_invocation_is_tracked_once_when_the_state_of_the_planner_cannot_be_saved() throws Exception {
        CountingStore store = new CountingStore();
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger invocations = new AtomicInteger();
        Object worker = AgenticServices.nonAiAgentBuilder(scope -> {
                    invocations.incrementAndGet();
                    await(release);
                    return "done";
                })
                .name("worker")
                .async(true)
                .build();
        PlannerFailingToSaveItsState planner = new PlannerFailingToSaveItsState();
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(worker)
                .planner(() -> planner)
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.run("tracked-once"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("cannot save the state");
        release.countDown();
        planner.agenticScope.awaitAsyncAgentsInvokedAgain();

        assertThat(invocations).hasValue(1);
        assertThat(store.asyncCompleted).hasValue(1);
    }

    public interface Assistant {

        @Agent(outputKey = "answer")
        @UserMessage("{{question}}")
        String answer(@MemoryId String memoryId, @V("question") String question);
    }

    public interface Conversation {

        @Agent
        String ask(@MemoryId String memoryId, @V("question") String question);
    }

    // fails the first read after the answer was added, which is the one that records the chat memory in the scope
    static class ChatMemoryStoreFailingAfterTheAnswer extends InMemoryChatMemoryStore {

        volatile boolean answerWritten;
        volatile boolean failed;

        @Override
        public void updateMessages(Object memoryId, List<ChatMessage> messages) {
            super.updateMessages(memoryId, messages);
            answerWritten |= messages.stream().anyMatch(AiMessage.class::isInstance);
        }

        @Override
        public List<ChatMessage> getMessages(Object memoryId) {
            if (answerWritten && !failed) {
                failed = true;
                throw new IllegalStateException("store not reachable");
            }
            return super.getMessages(memoryId);
        }
    }

    @Test
    void failure_to_record_the_chat_memory_does_not_fail_the_invocation_nor_hide_it_from_the_listener() {
        ChatMemoryStoreFailingAfterTheAnswer chatMemoryStore = new ChatMemoryStoreFailingAfterTheAnswer();
        AtomicInteger completedEvents = new AtomicInteger();
        Assistant assistant = AgenticServices.agentBuilder(Assistant.class)
                .chatModel(MockChatModel.thatResponds("answer"))
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.builder()
                        .id(memoryId)
                        .maxMessages(20)
                        .chatMemoryStore(chatMemoryStore)
                        .build())
                .listener(new AgentListener() {
                    @Override
                    public void onAgentAiServiceEvent(AgentAiServiceEvent event) {
                        if (event.aiServiceEvent() instanceof AiServiceCompletedEvent) {
                            completedEvents.incrementAndGet();
                        }
                    }
                })
                .build();
        Conversation conversation = AgenticServices.sequenceBuilder(Conversation.class)
                .subAgents(assistant)
                .outputKey("answer")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();

        assertThat(conversation.ask("recording-fails", "question")).isEqualTo("answer");
        assertThat(chatMemoryStore.failed).isTrue();
        assertThat(completedEvents).hasValue(1);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
