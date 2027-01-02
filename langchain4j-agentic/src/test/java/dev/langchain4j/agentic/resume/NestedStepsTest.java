package dev.langchain4j.agentic.resume;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * An agentic system nested in another one saves the scope at each of its own steps, in the store of the root, when
 * that store keeps checkpoints. A store that keeps only the latest copy is given one after each agent of the root.
 */
class NestedStepsTest {

    private static final String MEMORY_ID = "nested-steps";
    private static final String EXECUTION_STATE_PREFIX = "__planner_state_";

    public interface Workflow {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    public interface WorkflowWithoutMemory {

        @Agent
        String run(@V("input") String input);
    }

    /** A store keeping checkpoints, and every copy of the scope that it is given. */
    private static class RecordingStore extends InMemoryAgenticScopeStore {

        private final List<String> savedScopes = new CopyOnWriteArrayList<>();

        @Override
        public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
            savedScopes.add(AgenticScopeSerializer.toJson(agenticScope));
            return super.save(key, agenticScope);
        }

        @Override
        public void saveCheckpoint(
                AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope) {
            savedScopes.add(AgenticScopeSerializer.toJson(agenticScope));
            super.saveCheckpoint(key, checkpoint, agenticScope);
        }

        /** A store holding only the given copy, as after a crash that followed its save. */
        InMemoryAgenticScopeStore holdingOnly(String savedScope) {
            InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
            store.save(getAllKeys().iterator().next(), AgenticScopeSerializer.fromJson(savedScope));
            return store;
        }
    }

    /** A store keeping the latest copy only, and recording for the test every one that it is given. */
    private static class RecordingLatestOnlyStore extends JsonInMemoryAgenticScopeStore {

        private final List<String> savedScopes = new CopyOnWriteArrayList<>();

        @Override
        public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
            savedScopes.add(AgenticScopeSerializer.toJson(agenticScope));
            return super.save(key, agenticScope);
        }
    }

    /** The names of the agents that ran, in the order they did, over all the calls of a test. */
    private final List<String> invoked = new CopyOnWriteArrayList<>();

    /** An agent counting, in the scope, how many times it ran. */
    private Object step(String name) {
        return AgenticServices.agentAction(scope -> {
            scope.writeState(name, scope.readState(name, 0) + 1);
            invoked.add(name);
        });
    }

    private Workflow sequenceWithANestedLoop(AgenticScopeStore store) {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        step("a"),
                        AgenticServices.loopBuilder()
                                .subAgents(step("b"), step("c"))
                                .maxIterations(2)
                                .exitCondition(scope -> false)
                                .build())
                .output(scope -> "a=" + scope.readState("a") + " b=" + scope.readState("b") + " c="
                        + scope.readState("c"))
                .agenticScopeStore(store)
                .build();
    }

    private static long plannerStates(String savedScope) {
        return AgenticScopeSerializer.fromJson(savedScope).state().keySet().stream()
                .filter(key -> key.startsWith(EXECUTION_STATE_PREFIX))
                .count();
    }

    @Test
    void nested_loop_saves_each_of_its_steps_and_is_resumed_inside() {
        RecordingStore store = new RecordingStore();
        assertThat(sequenceWithANestedLoop(store).run(MEMORY_ID, "in")).isEqualTo("a=1 b=2 c=2");

        // a copy for each of the four steps of the loop, each holding the position of the loop and of the sequence
        List<String> savedInsideTheLoop = store.savedScopes.stream()
                .filter(scope -> plannerStates(scope) == 2)
                .toList();
        assertThat(savedInsideTheLoop).hasSize(4);

        // resumed from the copy saved after the first agent of the second iteration, it runs the last one only
        String afterTheThirdStepOfTheLoop = savedInsideTheLoop.get(2);
        invoked.clear();
        assertThat(sequenceWithANestedLoop(store.holdingOnly(afterTheThirdStepOfTheLoop))
                        .run(MEMORY_ID, "in"))
                .isEqualTo("a=1 b=2 c=2");
        assertThat(invoked).containsExactly("c");
    }

    @Test
    void store_keeping_only_the_latest_copy_is_given_one_after_each_agent_of_the_root_system() {
        RecordingLatestOnlyStore store = new RecordingLatestOnlyStore();
        assertThat(sequenceWithANestedLoop(store).run(MEMORY_ID, "in")).isEqualTo("a=1 b=2 c=2");

        // when the scope was created, when the call started, after the first agent, after the whole loop, and when
        // the call ended
        assertThat(store.savedScopes).hasSize(5);
        assertThat(store.savedScopes).noneMatch(scope -> plannerStates(scope) == 2);

        // resumed from the copy saved after the first agent, it runs the loop from its start
        JsonInMemoryAgenticScopeStore afterTheFirstAgent = new JsonInMemoryAgenticScopeStore();
        afterTheFirstAgent.save(
                store.getAllKeys().iterator().next(), AgenticScopeSerializer.fromJson(store.savedScopes.get(2)));
        invoked.clear();
        assertThat(sequenceWithANestedLoop(afterTheFirstAgent).run(MEMORY_ID, "in"))
                .isEqualTo("a=1 b=2 c=2");
        assertThat(invoked).containsExactly("b", "c", "b", "c");
    }

    @Test
    void steps_of_a_nested_system_are_saved_in_the_store_of_the_root() {
        RecordingStore rootStore = new RecordingStore();
        RecordingStore nestedStore = new RecordingStore();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        step("a"),
                        AgenticServices.sequenceBuilder()
                                .subAgents(step("b"), step("c"))
                                .agenticScopeStore(nestedStore)
                                .build())
                .output(scope -> "done")
                .agenticScopeStore(rootStore)
                .build();

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("done");

        assertThat(rootStore.savedScopes).filteredOn(scope -> plannerStates(scope) == 2).hasSize(2);
        assertThat(nestedStore.savedScopes).isEmpty();
    }

    @Test
    void scope_without_a_memory_id_is_not_saved_at_the_steps_of_a_nested_system() {
        RecordingStore store = new RecordingStore();
        WorkflowWithoutMemory workflow = AgenticServices.sequenceBuilder(WorkflowWithoutMemory.class)
                .subAgents(
                        step("a"),
                        AgenticServices.sequenceBuilder()
                                .subAgents(step("b"), step("c"))
                                .build())
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();

        assertThat(workflow.run("in")).isEqualTo("done");

        assertThat(store.savedScopes).noneMatch(scope -> plannerStates(scope) > 0);
    }
}
