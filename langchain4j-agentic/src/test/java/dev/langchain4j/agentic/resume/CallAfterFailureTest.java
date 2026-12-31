package dev.langchain4j.agentic.resume;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * A call that fails is over: the next call with the same memory id is a new call, which starts from the first agent
 * with its own arguments, and not a resume of the failed one.
 */
class CallAfterFailureTest {

    private static final String MEMORY_ID = "failure";
    private static final String EXECUTION_STATE_PREFIX = "__planner_state_";

    public interface Workflow {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    private final JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();

    /** The names of the agents that completed, in the order they did, over all the calls of a test. */
    private final List<String> invoked = new CopyOnWriteArrayList<>();

    /** An agent computing its output from one input. */
    private Object agent(String name, String inputKey, String outputKey) {
        return agent(name, inputKey, outputKey, new AtomicBoolean(false));
    }

    /** The same agent, failing the first time it is invoked. */
    private Object failingOnce(String name, String inputKey, String outputKey) {
        return agent(name, inputKey, outputKey, new AtomicBoolean(true));
    }

    private Object agent(String name, String inputKey, String outputKey, AtomicBoolean fails) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    if (fails.compareAndSet(true, false)) {
                        throw new IllegalStateException(name + " failed");
                    }
                    invoked.add(name);
                    return outputKey + "(" + scope.readState(inputKey) + ")";
                })
                .name(name)
                .inputs(new AgentArgument(String.class, inputKey))
                .outputKey(outputKey)
                .build();
    }

    /** The scope saved when the failed call ended holds the position of no planner. */
    private void assertNoPositionSaved() {
        String savedScope = store.getJson(store.getAllKeys().iterator().next());
        assertThat(savedScope).isNotNull().doesNotContain(EXECUTION_STATE_PREFIX);
    }

    @Test
    void sequence_called_after_a_failed_call_starts_from_its_first_agent() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(agent("a", "input", "x"), failingOnce("b", "x", "y"), agent("c", "y", "out"))
                .outputKey("out")
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "one")).hasRootCauseMessage("b failed");
        assertThat(invoked).containsExactly("a");
        assertNoPositionSaved();

        // not what the agents after the first one compute from the value it left in the scope for the failed call
        assertThat(workflow.run(MEMORY_ID, "two")).isEqualTo("out(y(x(two)))");
        assertThat(invoked).containsExactly("a", "a", "b", "c");
    }

    @Test
    void sequence_called_with_the_same_arguments_after_a_failed_call_starts_from_its_first_agent_too() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(agent("a", "input", "x"), failingOnce("b", "x", "y"), agent("c", "y", "out"))
                .outputKey("out")
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "one")).hasRootCauseMessage("b failed");

        assertThat(workflow.run(MEMORY_ID, "one")).isEqualTo("out(y(x(one)))");
        assertThat(invoked).containsExactly("a", "a", "b", "c");
    }

    @Test
    void loop_called_after_a_failed_call_starts_from_its_first_iteration() {
        Workflow workflow = AgenticServices.loopBuilder(Workflow.class)
                .subAgents(agent("a", "input", "x"), failingOnce("b", "x", "out"))
                .maxIterations(2)
                .exitCondition(scope -> false)
                .outputKey("out")
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "one")).hasRootCauseMessage("b failed");
        assertThat(invoked).containsExactly("a");
        assertNoPositionSaved();

        assertThat(workflow.run(MEMORY_ID, "two")).isEqualTo("out(x(two))");
        assertThat(invoked).containsExactly("a", "a", "b", "a", "b");
    }

    @Test
    void parallel_called_after_a_failed_call_invokes_all_its_agents() {
        Workflow workflow = AgenticServices.parallelBuilder(Workflow.class)
                .subAgents(agent("a", "input", "x"), failingOnce("b", "input", "y"))
                .output(scope -> scope.readState("x") + " " + scope.readState("y"))
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "one")).hasRootCauseMessage("b failed");
        assertThat(invoked).containsExactly("a");
        assertNoPositionSaved();

        // the agent that completed in the failed call is invoked again, on the arguments of this call
        assertThat(workflow.run(MEMORY_ID, "two")).isEqualTo("x(two) y(two)");
        assertThat(invoked).containsExactlyInAnyOrder("a", "a", "b");
    }

    @Test
    void conditional_called_after_a_failed_call_evaluates_its_conditions_again() {
        Workflow workflow = AgenticServices.conditionalBuilder(Workflow.class)
                .subAgents(
                        scope -> scope.readState("input", "").startsWith("A"),
                        agent("a1", "input", "note"),
                        failingOnce("a2", "input", "out"))
                .subAgents(scope -> scope.readState("input", "").startsWith("B"), agent("b", "input", "out"))
                .outputKey("out")
                .agenticScopeStore(store)
                .build();

        // one of the two selected agents completes, which is when the conditional keeps its selection
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "A-one")).hasRootCauseMessage("a2 failed");
        assertThat(invoked).containsExactly("a1");
        assertNoPositionSaved();

        assertThat(workflow.run(MEMORY_ID, "B-two")).isEqualTo("out(B-two)");
        assertThat(invoked).containsExactly("a1", "b");
    }

    public interface MapperWorkflow {

        @Agent
        List<String> mapAll(@MemoryId String memoryId, @V("items") List<String> items);
    }

    /** Maps an item, failing the first time it is given the item "i2". */
    public static class ItemMapper {

        private final AtomicBoolean fails = new AtomicBoolean(true);

        @Agent(outputKey = "mapped")
        public String map(@V("item") String item) {
            if (item.equals("i2") && fails.compareAndSet(true, false)) {
                throw new IllegalStateException("i2 failed");
            }
            return "mapped-" + item;
        }
    }

    @Test
    void parallel_mapper_called_after_a_failed_call_maps_all_its_items() {
        MapperWorkflow workflow = AgenticServices.parallelMapperBuilder(MapperWorkflow.class)
                .subAgents(new ItemMapper())
                .outputKey("results")
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.mapAll(MEMORY_ID, List.of("i1", "i2", "i3")))
                .hasRootCauseMessage("i2 failed");
        assertNoPositionSaved();

        // the items of the failed call that were mapped do not count for the items of this call
        assertThat(workflow.mapAll(MEMORY_ID, List.of("j1", "j2"))).containsExactly("mapped-j1", "mapped-j2");
    }

    @Test
    void nested_workflow_called_after_a_failed_call_starts_from_its_first_agent() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.sequenceBuilder()
                                .subAgents(agent("a", "input", "x"), failingOnce("b", "x", "y"))
                                .build(),
                        agent("c", "y", "out"))
                .outputKey("out")
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "one")).hasRootCauseMessage("b failed");
        assertThat(invoked).containsExactly("a");
        // neither the one of the nested workflow, nor the one of the workflow containing it
        assertNoPositionSaved();

        assertThat(workflow.run(MEMORY_ID, "two")).isEqualTo("out(y(x(two)))");
        assertThat(invoked).containsExactly("a", "a", "b", "c");
    }

    @Test
    void nested_workflow_retried_by_the_error_handler_starts_from_its_first_agent() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.sequenceBuilder()
                                .name("inner")
                                .subAgents(agent("a", "input", "x"), failingOnce("b", "x", "y"))
                                .build(),
                        agent("c", "y", "out"))
                .outputKey("out")
                // the failure of the agent is not recovered, so the workflow containing it fails, and is retried
                .errorHandler(errorContext -> "inner".equals(errorContext.agentName())
                        ? ErrorRecoveryResult.retry()
                        : ErrorRecoveryResult.throwException())
                .agenticScopeStore(store)
                .build();

        assertThat(workflow.run(MEMORY_ID, "one")).isEqualTo("out(y(x(one)))");
        assertThat(invoked).containsExactly("a", "a", "b", "c");
    }
}
