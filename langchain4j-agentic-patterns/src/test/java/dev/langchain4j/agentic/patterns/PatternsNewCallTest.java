package dev.langchain4j.agentic.patterns;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.patterns.bdi.BDIPlanner;
import dev.langchain4j.agentic.patterns.bdi.Desire;
import dev.langchain4j.agentic.patterns.blackboard.BlackboardPlanner;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * A new call of a blackboard or of a BDI system, on a memory id it already ran on, computes its result again: the
 * values of the previous calls, which its goal or its desires are tested on, are not taken for its own.
 */
class PatternsNewCallTest {

    private static final String MEMORY_ID = "new-call";

    public interface Workflow {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    /** The names of the agents that ran, in the order they did, over all the calls of a test. */
    private final List<String> invoked = new CopyOnWriteArrayList<>();

    private Object agent(String name, String inputKey, String outputKey) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    invoked.add(name);
                    return outputKey + "(" + scope.readState(inputKey) + ")";
                })
                .name(name)
                .description("Computes " + outputKey + " from " + inputKey)
                .inputs(new AgentArgument(String.class, inputKey))
                .outputKey(outputKey)
                .build();
    }

    // ── Blackboard ──

    @Test
    void blackboard_called_again_on_the_same_memory_id_computes_its_goal_again() {
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(agent("a", "input", "x"), agent("b", "x", "y"), agent("c", "y", "goal"))
                .outputKey("goal")
                .planner(BlackboardPlanner::new)
                .build();

        assertThat(workflow.run(MEMORY_ID, "first")).isEqualTo("goal(y(x(first)))");
        assertThat(invoked).containsExactly("a", "b", "c");

        // the goal of the first call is in the scope: it is not the goal of this one
        invoked.clear();
        assertThat(workflow.run(MEMORY_ID, "second")).isEqualTo("goal(y(x(second)))");
        assertThat(invoked).containsExactly("a", "b", "c");
    }

    public interface WorkflowGivenAnIntermediateValue {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input, @V("y") String y);
    }

    @Test
    void blackboard_called_again_keeps_a_value_of_the_previous_call_that_is_passed_as_an_argument() {
        // the agent reading y is declared before the one computing it, so it fires first when both are ready
        WorkflowGivenAnIntermediateValue workflow = AgenticServices.plannerBuilder(
                        WorkflowGivenAnIntermediateValue.class)
                .subAgents(agent("a", "input", "x"), agent("c", "y", "goal"), agent("b", "x", "y"))
                .outputKey("goal")
                .planner(BlackboardPlanner::new)
                .build();

        assertThat(workflow.run(MEMORY_ID, "first", null)).isEqualTo("goal(y(x(first)))");
        assertThat(invoked).containsExactly("a", "b", "c");

        // y was computed by the first call, and this call passes its own: it is not removed with the others
        invoked.clear();
        assertThat(workflow.run(MEMORY_ID, "second", "given")).isEqualTo("goal(given)");
        assertThat(invoked).containsExactly("a", "c");
    }

    // ── BDI ──

    /** The agents of a BDI system are referenced by type, so each one has its own class. */
    public static class Collector {

        private final List<String> invoked;

        Collector(List<String> invoked) {
            this.invoked = invoked;
        }

        @Agent(outputKey = "collected")
        public String collect(@V("input") String input) {
            invoked.add("collector");
            return "collected(" + input + ")";
        }
    }

    public static class Analyst {

        private final List<String> invoked;

        Analyst(List<String> invoked) {
            this.invoked = invoked;
        }

        @Agent(outputKey = "analysis")
        public String analyze(@V("collected") String collected) {
            invoked.add("analyst");
            return "analysis(" + collected + ")";
        }
    }

    public static class Reporter {

        private final List<String> invoked;

        Reporter(List<String> invoked) {
            this.invoked = invoked;
        }

        @Agent(outputKey = "report")
        public String report(@V("analysis") String analysis) {
            invoked.add("reporter");
            return "report(" + analysis + ")";
        }
    }

    private BDIPlanner understandThenReport() {
        return new BDIPlanner(List.of(
                Desire.of("understand", 1, "input", "analysis", Collector.class, Analyst.class),
                Desire.of("report", 1, "analysis", "report", Reporter.class)));
    }

    @Test
    void bdi_called_again_on_the_same_memory_id_pursues_its_desires_again() {
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(new Collector(invoked), new Analyst(invoked), new Reporter(invoked))
                .outputKey("report")
                .planner(this::understandThenReport)
                .build();

        assertThat(workflow.run(MEMORY_ID, "first")).isEqualTo("report(analysis(collected(first)))");
        assertThat(invoked).containsExactly("collector", "analyst", "reporter");

        // the desires were satisfied by the first call: they are not satisfied for this one
        invoked.clear();
        assertThat(workflow.run(MEMORY_ID, "second")).isEqualTo("report(analysis(collected(second)))");
        assertThat(invoked).containsExactly("collector", "analyst", "reporter");
    }

    public interface WorkflowGivenAnAnalysis {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input, @V("analysis") String analysis);
    }

    @Test
    void bdi_called_again_keeps_a_value_of_the_previous_call_that_is_passed_as_an_argument() {
        WorkflowGivenAnAnalysis workflow = AgenticServices.plannerBuilder(WorkflowGivenAnAnalysis.class)
                .subAgents(new Collector(invoked), new Analyst(invoked), new Reporter(invoked))
                .outputKey("report")
                .planner(this::understandThenReport)
                .build();

        assertThat(workflow.run(MEMORY_ID, "first", null)).isEqualTo("report(analysis(collected(first)))");
        assertThat(invoked).containsExactly("collector", "analyst", "reporter");

        // the analysis was computed by the first call, and this call passes its own: that desire is satisfied
        invoked.clear();
        assertThat(workflow.run(MEMORY_ID, "second", "given")).isEqualTo("report(given)");
        assertThat(invoked).containsExactly("reporter");
    }
}
