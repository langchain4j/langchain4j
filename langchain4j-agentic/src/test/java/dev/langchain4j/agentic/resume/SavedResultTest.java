package dev.langchain4j.agentic.resume;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.model.decision.response.YesNoAnswer;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * The result of a planner is saved with its completion only when it can be read back from a saved scope: otherwise
 * the scope is saved as it was before the completion was recorded, and a call resumed from it asks the planner again.
 */
class SavedResultTest {

    private static final String MEMORY_ID = "saved-result";

    public interface Workflow {

        @Agent
        Object run(@MemoryId String memoryId, @V("input") String input);
    }

    /** A type that is not registered with the {@link AgenticScopeSerializer}. */
    public static class NotRegistered {

        public String value = "not registered";
    }

    /** Invokes its agent, then completes with a result of its own, which is under no key of the scope. */
    public static class ResultPlanner implements Planner {

        private final Supplier<Object> result;
        private List<AgentInstance> agents;

        ResultPlanner(Supplier<Object> result) {
            this.result = result;
        }

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            this.agents = initPlanningContext.subagents();
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(agents.get(0));
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            return done(result.get());
        }
    }

    /** A store keeping every copy of the scope that it is given. */
    private static class RecordingStore extends JsonInMemoryAgenticScopeStore {

        private final List<String> savedScopes = new CopyOnWriteArrayList<>();

        @Override
        public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
            savedScopes.add(AgenticScopeSerializer.toJson(agenticScope));
            return super.save(key, agenticScope);
        }

        /** A store holding only the copy saved once the agent completed, as after a crash that followed its save. */
        JsonInMemoryAgenticScopeStore afterTheAgent() {
            String copy = savedScopes.stream()
                    .filter(scope -> scope.contains("agent-done"))
                    .findFirst()
                    .orElseThrow();
            JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
            store.save(getAllKeys().iterator().next(), AgenticScopeSerializer.fromJson(copy));
            return store;
        }

        void assertEveryCopyLoads() {
            assertThat(savedScopes).hasSizeGreaterThan(1).allSatisfy(scope -> assertThatCode(
                            () -> AgenticScopeSerializer.fromJson(scope))
                    .doesNotThrowAnyException());
        }
    }

    private final AtomicInteger invocations = new AtomicInteger();

    private Workflow system(Supplier<Object> result, JsonInMemoryAgenticScopeStore store) {
        return AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(AgenticServices.agentAction(scope -> {
                    invocations.incrementAndGet();
                    scope.writeState("agent", "agent-done");
                }))
                .planner(() -> new ResultPlanner(result))
                .agenticScopeStore(store)
                .build();
    }

    @Test
    void result_that_can_be_read_back_is_saved_with_the_completion_of_the_planner() {
        RecordingStore store = new RecordingStore();
        assertThat(system(() -> "plain", store).run(MEMORY_ID, "in")).isEqualTo("plain");

        store.assertEveryCopyLoads();
        assertThat(store.savedScopes).anyMatch(scope -> scope.contains("__result"));

        // the planner is not asked again, and its agent is not invoked again
        assertThat(system(() -> "other", store.afterTheAgent()).run(MEMORY_ID, "in")).isEqualTo("plain");
        assertThat(invocations).hasValue(1);
    }

    @Test
    void answer_of_a_decision_agent_is_saved_with_the_completion_of_the_planner() {
        RecordingStore store = new RecordingStore();
        assertThat(system(() -> YesNoAnswer.from(0.9), store).run(MEMORY_ID, "in"))
                .isEqualTo(YesNoAnswer.from(0.9));

        // nested in the execution state, where the answers are not converted as the values of the state are
        store.assertEveryCopyLoads();
        assertThat(store.savedScopes).anyMatch(scope -> scope.contains("__result"));

        assertThat(system(() -> YesNoAnswer.from(0.1), store.afterTheAgent()).run(MEMORY_ID, "in"))
                .isEqualTo(YesNoAnswer.from(0.9));
        assertThat(invocations).hasValue(1);
    }

    @Test
    void result_of_a_type_that_is_not_registered_is_not_saved_and_the_planner_is_asked_again() {
        RecordingStore store = new RecordingStore();
        assertThat(system(NotRegistered::new, store).run(MEMORY_ID, "in")).isInstanceOf(NotRegistered.class);

        // saved with the completion of the planner, it would make that copy of the scope impossible to load
        store.assertEveryCopyLoads();
        assertThat(store.savedScopes).noneMatch(scope -> scope.contains("__done") || scope.contains("__result"));

        // the completion was not recorded, so the planner goes again through its last step
        assertThat(system(NotRegistered::new, store.afterTheAgent()).run(MEMORY_ID, "in"))
                .isInstanceOf(NotRegistered.class);
        assertThat(invocations).hasValue(2);
    }

    @Test
    void result_that_cannot_be_written_does_not_fail_the_call() {
        RecordingStore store = new RecordingStore();
        Map<String, Object> containingItself = new HashMap<>();
        containingItself.put("itself", containingItself);

        // saved with the completion of the planner, it would fail the save of the scope, and the call with it
        assertThat(system(() -> containingItself, store).run(MEMORY_ID, "in")).isSameAs(containingItself);

        store.assertEveryCopyLoads();
        assertThat(store.savedScopes).noneMatch(scope -> scope.contains("__done") || scope.contains("__result"));
    }
}
