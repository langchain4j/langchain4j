package dev.langchain4j.agentic.supervisor;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.observability.AgentInvocation;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopePersister;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.agentic.workflow.HumanInTheLoop;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Supervisor + HumanInTheLoop via {@link SuspendedResponse}: the planner must not make another
 * LLM call while a suspended response is still pending (that turn would see
 * {@code <pending:…>} as {@code lastResponse} and pollute chat memory / burn a planning step).
 */
class SupervisorHitlSuspensionTest {

    public interface SuspendableSupervisor extends AgenticScopeAccess {
        ResultWithAgenticScope<String> invoke(@MemoryId String sessionId, @V("request") String request);
    }

    static class InMemoryAgenticScopeStore implements AgenticScopeStore {
        private final ConcurrentHashMap<AgenticScopeKey, DefaultAgenticScope> store = new ConcurrentHashMap<>();

        @Override
        public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
            store.put(key, agenticScope);
            return true;
        }

        @Override
        public Optional<DefaultAgenticScope> load(AgenticScopeKey key) {
            return Optional.ofNullable(store.get(key));
        }

        @Override
        public boolean delete(AgenticScopeKey key) {
            return store.remove(key) != null;
        }

        @Override
        public Set<AgenticScopeKey> getAllKeys() {
            return store.keySet();
        }
    }

    /** Counts planner {@code doChat} calls and returns scripted JSON replies in order. */
    static class CountingScriptedChatModel implements ChatModel {
        private final Iterator<String> responses;
        private final AtomicInteger calls = new AtomicInteger();

        CountingScriptedChatModel(String... responses) {
            this.responses = List.of(responses).iterator();
        }

        @Override
        public ChatResponse doChat(ChatRequest chatRequest) {
            calls.incrementAndGet();
            if (!responses.hasNext()) {
                throw new AssertionError("Unexpected extra planner call #" + calls.get());
            }
            return ChatResponse.builder()
                    .aiMessage(AiMessage.from(responses.next()))
                    .build();
        }

        int calls() {
            return calls.get();
        }
    }

    @AfterEach
    void cleanup() {
        AgenticScopePersister.setStore(null);
    }

    @Test
    void supervisor_does_not_plan_again_while_hitl_is_suspended() {
        AgenticScopePersister.setStore(new InMemoryAgenticScopeStore());

        CountingScriptedChatModel plannerModel = new CountingScriptedChatModel("""
                {"agentName": "askUser", "arguments": {"question": "What is your name?"}}
                """, """
                {"agentName": "query", "arguments": {}}
                """, """
                {"agentName": "done", "arguments": {"response": "Hello Alice"}}
                """);

        HumanInTheLoop askUser = AgenticServices.humanInTheLoopBuilder()
                .description("Ask the user for missing information")
                .outputKey("userAnswer")
                .responseProvider(scope -> new SuspendedResponse<>("user-name"))
                .build();

        var queryAgent = AgenticServices.nonAiAgentBuilder(scope -> {
                    String answer = scope.readState("userAnswer", "");
                    return "queried:" + answer;
                })
                .name("query")
                .description("Query agent that uses the user answer")
                .outputKey("queryResult")
                .build();

        SuspendableSupervisor supervisor = AgenticServices.supervisorBuilder(SuspendableSupervisor.class)
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                .subAgents(askUser, queryAgent)
                .build();

        // ResultWithAgenticScope returns with suspended=true instead of throwing.
        ResultWithAgenticScope<String> suspended = supervisor.invoke("s1", "Greet the user");
        assertThat(suspended.suspended()).isTrue();
        assertThat(suspended.agenticScope().pendingResponseIds()).containsExactly("user-name");

        // The critical assertion: only the turn that chose askUser may have hit the planner.
        // A second call here would mean we planned against a still-pending SuspendedResponse.
        assertThat(plannerModel.calls()).isEqualTo(1);

        ResultWithAgenticScope<String> result = suspended.completePendingResponse("user-name", "Alice");

        assertThat(result.suspended()).isFalse();
        assertThat(result.agenticScope().readState("userAnswer", "")).isEqualTo("Alice");
        assertThat(result.agenticScope().readState("queryResult", "")).isEqualTo("queried:Alice");
        assertThat(plannerModel.calls()).isEqualTo(3);
    }

    @Test
    void resumed_supervisor_counts_the_planning_calls_made_before_the_suspension() {
        AgenticScopePersister.setStore(new InMemoryAgenticScopeStore());

        MockChatModel plannerModel = MockChatModel.thatResponds(ChatResponse.builder()
                        .aiMessage(AiMessage.from("""
                                {"agentName": "askUser", "arguments": {"question": "What is your name?"}}
                                """))
                        .tokenUsage(new TokenUsage(100, 20))
                        .build())
                .thenResponds(ChatResponse.builder()
                        .aiMessage(AiMessage.from("""
                                {"agentName": "query", "arguments": {}}
                                """))
                        .tokenUsage(new TokenUsage(30, 5))
                        .build())
                .thenResponds(ChatResponse.builder()
                        .aiMessage(AiMessage.from("""
                                {"agentName": "done", "arguments": {"response": "Hello Alice"}}
                                """))
                        .tokenUsage(new TokenUsage(10, 2))
                        .build());

        HumanInTheLoop askUser = AgenticServices.humanInTheLoopBuilder()
                .description("Ask the user for missing information")
                .outputKey("userAnswer")
                .responseProvider(scope -> new SuspendedResponse<>("user-name"))
                .build();

        var queryAgent = AgenticServices.nonAiAgentBuilder(scope -> "queried:" + scope.readState("userAnswer", ""))
                .name("query")
                .description("Query agent that uses the user answer")
                .outputKey("queryResult")
                .build();

        AgentMonitor monitor = new AgentMonitor();
        SuspendableSupervisor supervisor = AgenticServices.supervisorBuilder(SuspendableSupervisor.class)
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                .subAgents(askUser, queryAgent)
                .listener(monitor)
                .build();

        ResultWithAgenticScope<String> suspended = supervisor.invoke("s1", "Greet the user");
        assertThat(suspended.suspended()).isTrue();
        assertThat(plannerModel.requests()).hasSize(1);
        // the tokens spent so far are already reported by the suspended invocation, which is not done yet
        assertThat(monitor.ongoingExecutionFor("s1").topLevelInvocations().tokenUsage())
                .contains(new TokenUsage(100, 20));

        ResultWithAgenticScope<String> result = suspended.completePendingResponse("user-name", "Alice");
        assertThat(result.suspended()).isFalse();
        assertThat(plannerModel.requests()).hasSize(3);

        // the resumed call continues the invocation recorded before the suspension, with the tokens it had spent
        AgentInvocation invocation = monitor.successfulExecutionsFor("s1").get(0).topLevelInvocations();
        assertThat(invocation.tokenUsage()).contains(new TokenUsage(140, 27));
    }

    /**
     * The answer of the human is the response of the agent that asked: the model is told it when it chooses what
     * comes next, and it is what a supervisor returning the last response returns.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resumed_supervisor_takes_the_answer_as_the_last_response(boolean restarted) {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        MockChatModel plannerModel = MockChatModel.thatResponds(ChatResponse.builder()
                        .aiMessage(AiMessage.from("""
                                {"agentName": "askUser", "arguments": {"question": "What is your name?"}}
                                """))
                        .build())
                .thenResponds(ChatResponse.builder()
                        .aiMessage(AiMessage.from("""
                                {"agentName": "done", "arguments": {}}
                                """))
                        .build());

        Supplier<SuspendableSupervisor> system = () -> AgenticServices.supervisorBuilder(SuspendableSupervisor.class)
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                .subAgents(AgenticServices.humanInTheLoopBuilder()
                        .description("Ask the user for missing information")
                        .outputKey("userAnswer")
                        .responseProvider(scope -> new SuspendedResponse<>("user-name"))
                        .build())
                .agenticScopeStore(store)
                .build();

        SuspendableSupervisor supervisor = system.get();
        assertThat(supervisor.invoke("s1", "Ask the name of the user").suspended())
                .isTrue();

        SuspendableSupervisor resumed = restarted ? system.get() : supervisor;
        resumed.getAgenticScope("s1").completePendingResponse("user-name", "Alice");
        ResultWithAgenticScope<String> result = resumed.invoke("s1", "Ask the name of the user");

        assertThat(result.suspended()).isFalse();
        assertThat(result.result()).isEqualTo("Alice");
        assertThat(plannerModel.requests()).hasSize(2);
        List<UserMessage> userMessages = plannerModel.requests().get(1).messages().stream()
                .filter(UserMessage.class::isInstance)
                .map(UserMessage.class::cast)
                .toList();
        assertThat(userMessages.get(userMessages.size() - 1).singleText())
                .contains("The last received response is: 'Alice'");
    }

    /**
     * A human-in-the-loop step that asks on another thread can leave its question after the supervisor was told
     * that it was invoked: the supervisor waits for it, as for any response that is not there yet, instead of
     * telling its model that the response is pending.
     */
    @ParameterizedTest(name = "restarted: {0}, slow: {1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void supervisor_does_not_plan_with_the_question_of_an_asynchronous_human_step(boolean restarted, boolean slow) {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        MockChatModel plannerModel = MockChatModel.thatResponds(ChatResponse.builder()
                        .aiMessage(AiMessage.from("""
                                {"agentName": "askUser", "arguments": {"question": "What is your name?"}}
                                """))
                        .build())
                .thenResponds(ChatResponse.builder()
                        .aiMessage(AiMessage.from("""
                                {"agentName": "done", "arguments": {}}
                                """))
                        .build());

        Supplier<SuspendableSupervisor> system = () -> AgenticServices.supervisorBuilder(SuspendableSupervisor.class)
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                .subAgents(AgenticServices.humanInTheLoopBuilder()
                        .description("Ask the user for missing information")
                        .outputKey("userAnswer")
                        .async(true)
                        .responseProvider(scope -> {
                            if (slow) {
                                try {
                                    Thread.sleep(100);
                                } catch (InterruptedException e) {
                                    throw new IllegalStateException(e);
                                }
                            }
                            return new SuspendedResponse<>("user-name");
                        })
                        .build())
                .agenticScopeStore(store)
                .build();

        SuspendableSupervisor supervisor = system.get();
        assertThat(supervisor.invoke("s1", "Ask the name of the user").suspended())
                .isTrue();
        assertThat(plannerModel.requests()).hasSize(1);

        SuspendableSupervisor resumed = restarted ? system.get() : supervisor;
        resumed.getAgenticScope("s1").completePendingResponse("user-name", "Alice");
        ResultWithAgenticScope<String> result = resumed.invoke("s1", "Ask the name of the user");

        assertThat(result.suspended()).isFalse();
        assertThat(result.result()).isEqualTo("Alice");
        assertThat(plannerModel.requests()).hasSize(2);
        List<UserMessage> userMessages = plannerModel.requests().get(1).messages().stream()
                .filter(UserMessage.class::isInstance)
                .map(UserMessage.class::cast)
                .toList();
        assertThat(userMessages.get(userMessages.size() - 1).singleText())
                .contains("The last received response is: 'Alice'");
    }
}
