package dev.langchain4j.agentic.patterns;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.internal.AbstractServiceBuilder;
import dev.langchain4j.agentic.patterns.bdi.BDIPlanner;
import dev.langchain4j.agentic.patterns.bdi.Desire;
import dev.langchain4j.agentic.patterns.blackboard.BlackboardPlanner;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.PlannerBasedService;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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

    /** An untyped agent called on the same scope each time, with the memory id that an integration gives it. */
    private static UntypedAgent withAMemoryId(PlannerBasedService<UntypedAgent> builder) {
        ((AbstractServiceBuilder<?, ?>) builder).defaultMemoryIdSupplier(() -> MEMORY_ID);
        return builder.build();
    }

    @Test
    void untyped_blackboard_keeps_a_value_of_the_previous_call_that_is_in_its_input() {
        UntypedAgent blackboard = withAMemoryId(AgenticServices.plannerBuilder()
                .subAgents(agent("a", "input", "x"), agent("c", "y", "goal"), agent("b", "x", "y"))
                .outputKey("goal")
                .planner(BlackboardPlanner::new));
        assertThat(blackboard.invoke(Map.of("input", "first"))).isEqualTo("goal(y(x(first)))");

        invoked.clear();
        assertThat(blackboard.invoke(Map.of("input", "second", "y", "given"))).isEqualTo("goal(given)");
        assertThat(invoked).containsExactly("a", "c");

        // what its agents computed is computed again by the next call, while the value that the caller passed stays in
        // the scope, as every input does until it is written again
        invoked.clear();
        assertThat(blackboard.invoke(Map.of("input", "third"))).isEqualTo("goal(given)");
        assertThat(invoked).containsExactly("a", "c");
    }

    @Test
    void untyped_blackboard_keeps_the_very_value_it_computed_when_it_is_given_back() {
        UntypedAgent blackboard = withAMemoryId(AgenticServices.plannerBuilder()
                .subAgents(agent("a", "input", "x"), agent("c", "y", "goal"), agent("b", "x", "y"))
                .outputKey("goal")
                .planner(BlackboardPlanner::new));
        ResultWithAgenticScope<String> first = blackboard.invokeWithAgenticScope(Map.of("input", "first"));
        Object computed = first.agenticScope().readState("y");

        invoked.clear();
        assertThat(blackboard.invoke(Map.of("input", "second", "y", computed))).isEqualTo("goal(y(x(first)))");
        assertThat(invoked).containsExactly("a", "c");
    }

    @Test
    void blackboard_keeps_a_value_of_the_previous_call_that_is_written_before_this_one() {
        AtomicReference<String> prepared = new AtomicReference<>();
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(agent("a", "input", "x"), agent("c", "y", "goal"), agent("b", "x", "y"))
                .outputKey("goal")
                .beforeCall(scope -> {
                    if (prepared.get() != null) {
                        scope.writeState("y", prepared.get());
                    }
                })
                .planner(BlackboardPlanner::new)
                .build();
        assertThat(workflow.run(MEMORY_ID, "first")).isEqualTo("goal(y(x(first)))");

        prepared.set("prepared");
        assertThat(workflow.run(MEMORY_ID, "second")).isEqualTo("goal(prepared)");
    }

    @Test
    void blackboard_keeps_a_value_of_the_previous_call_that_is_put_in_the_state_map() {
        AtomicBoolean edited = new AtomicBoolean();
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(agent("a", "input", "x"), agent("c", "y", "goal"), agent("b", "x", "y"))
                .outputKey("goal")
                .beforeCall(scope -> {
                    if (edited.get()) {
                        scope.state().put("y", "edited " + scope.state().get("y"));
                    }
                })
                .planner(BlackboardPlanner::new)
                .build();
        assertThat(workflow.run(MEMORY_ID, "first")).isEqualTo("goal(y(x(first)))");

        edited.set(true);
        invoked.clear();
        assertThat(workflow.run(MEMORY_ID, "second")).isEqualTo("goal(edited y(x(first)))");
        assertThat(invoked).containsExactly("a", "c");
    }

    public interface WorkflowWithAHistory extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    @Test
    void blackboard_computes_again_after_a_rollback_and_on_a_fork_what_it_had_computed_at_the_checkpoint() {
        WorkflowWithAHistory workflow = AgenticServices.plannerBuilder(WorkflowWithAHistory.class)
                .subAgents(agent("a", "input", "x"), agent("c", "y", "goal"), agent("b", "x", "y"))
                .outputKey("goal")
                .planner(BlackboardPlanner::new)
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        assertThat(workflow.run(MEMORY_ID, "first")).isEqualTo("goal(y(x(first)))");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        long endOfTheFirstCall = scope.checkpoints().get(0).id();
        scope.writeState("y", "given");
        assertThat(workflow.run(MEMORY_ID, "second")).isEqualTo("goal(given)");

        // the value that was replaced since is again one that the agents computed
        scope.fork(endOfTheFirstCall, "fork");
        scope.rollback(endOfTheFirstCall);

        assertThat(workflow.run("fork", "third")).isEqualTo("goal(y(x(third)))");
        assertThat(workflow.run(MEMORY_ID, "third")).isEqualTo("goal(y(x(third)))");
    }

    @Test
    void blackboard_does_not_take_a_value_of_the_application_for_the_names_of_the_ones_it_computed() {
        String key = "__computed_blackboard";
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .name("blackboard")
                .subAgents(agent("a", "input", "goal"))
                .outputKey("goal")
                .beforeCall(scope -> {
                    scope.writeState("kept", "kept");
                    scope.writeState(key, List.of("kept"));
                })
                .planner(BlackboardPlanner::new)
                .output(scope -> scope.readState("goal") + " " + scope.readState("kept") + " " + scope.readState(key))
                .build();

        assertThat(workflow.run(MEMORY_ID, "first")).isEqualTo("goal(first) kept [kept]");
    }

    @Test
    void untyped_nested_blackboard_keeps_a_value_of_the_previous_call_that_is_passed_to_the_root() {
        WorkflowGivenAnIntermediateValue workflow = AgenticServices.sequenceBuilder(
                        WorkflowGivenAnIntermediateValue.class)
                .subAgents(AgenticServices.plannerBuilder()
                        .subAgents(agent("a", "input", "x"), agent("c", "y", "goal"), agent("b", "x", "y"))
                        .outputKey("goal")
                        .planner(BlackboardPlanner::new)
                        .build())
                .outputKey("goal")
                .build();
        assertThat(workflow.run(MEMORY_ID, "first", null)).isEqualTo("goal(y(x(first)))");

        invoked.clear();
        assertThat(workflow.run(MEMORY_ID, "second", "given")).isEqualTo("goal(given)");
        assertThat(invoked).containsExactly("a", "c");
    }

    /** Revises the draft it finds until it is approved: the draft is both read and computed by its agents. */
    private Object revisingBlackboard() {
        return AgenticServices.plannerBuilder()
                .subAgents(agent("critic", "draft", "critique"), agent("reviser", "critique", "draft"))
                .planner(() -> new BlackboardPlanner(
                        scope -> String.valueOf(scope.readState("draft")).startsWith("draft(")))
                .build();
    }

    /** An agent writing under the key that the blackboard computes has to produce something to revise. */
    private Object writer() {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    invoked.add("writer");
                    return "written(" + scope.readState("input") + ")";
                })
                .name("writer")
                .outputKey("draft")
                .build();
    }

    private Workflow writerThenRevisingBlackboard(AgenticScopeStore store) {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(writer(), revisingBlackboard())
                .output(scope -> scope.readState("draft"))
                .agenticScopeStore(store)
                .build();
    }

    @Test
    void nested_blackboard_keeps_what_an_agent_of_the_same_call_wrote_under_a_key_it_computes() {
        Workflow workflow = writerThenRevisingBlackboard(new InMemoryAgenticScopeStore());
        assertThat(workflow.run(MEMORY_ID, "first")).isEqualTo("draft(critique(written(first)))");
        assertThat(invoked).containsExactly("writer", "critic", "reviser");

        // the draft in the scope is not the one of the previous call anymore: the writer wrote another one
        invoked.clear();
        assertThat(workflow.run(MEMORY_ID, "second")).isEqualTo("draft(critique(written(second)))");
        assertThat(invoked).containsExactly("writer", "critic", "reviser");
    }

    @Test
    void nested_blackboard_keeps_it_also_when_the_call_is_resumed_before_it_starts() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        Workflow workflow = writerThenRevisingBlackboard(store);
        workflow.run(MEMORY_ID, "first");
        workflow.run(MEMORY_ID, "second");
        AgenticScopeKey key = store.getAllKeys().iterator().next();
        AgenticScopeCheckpoint secondDraft = store.checkpoints(key).stream()
                .filter(checkpoint -> "writer".equals(checkpoint.agentName()))
                .reduce((first, second) -> second)
                .orElseThrow();
        InMemoryAgenticScopeStore afterTheCrash = new InMemoryAgenticScopeStore();
        afterTheCrash.saveCheckpoint(
                key, secondDraft, store.loadCheckpoint(key, secondDraft.id()).orElseThrow());

        invoked.clear();
        assertThat(writerThenRevisingBlackboard(afterTheCrash).run(MEMORY_ID, "second"))
                .isEqualTo("draft(critique(written(second)))");
        assertThat(invoked).containsExactly("critic", "reviser");
    }

    @Test
    void nested_blackboard_computes_its_goal_again_at_each_iteration_of_a_loop() {
        Object blackboard = AgenticServices.plannerBuilder()
                .subAgents(agent("a", "input", "x"), agent("c", "x", "goal"))
                .outputKey("goal")
                .output(scope -> "formatted " + scope.readState("goal"))
                .planner(BlackboardPlanner::new)
                .build();
        Workflow workflow = AgenticServices.loopBuilder(Workflow.class)
                .subAgents(blackboard)
                .maxIterations(2)
                .outputKey("goal")
                .build();

        assertThat(workflow.run(MEMORY_ID, "first")).isEqualTo("formatted goal(x(first))");
        assertThat(invoked).containsExactly("a", "c", "a", "c");
    }

    @Test
    void nested_blackboard_computes_its_goal_again_when_the_outer_system_writes_its_result_under_the_same_key() {
        Object blackboard = AgenticServices.plannerBuilder()
                .subAgents(agent("a", "input", "x"), agent("c", "x", "goal"))
                .outputKey("goal")
                .planner(BlackboardPlanner::new)
                .build();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(blackboard)
                .outputKey("goal")
                .output(scope -> "formatted " + scope.readState("goal"))
                .build();

        assertThat(workflow.run(MEMORY_ID, "first")).isEqualTo("formatted goal(x(first))");
        invoked.clear();
        assertThat(workflow.run(MEMORY_ID, "second")).isEqualTo("formatted goal(x(second))");
        assertThat(invoked).containsExactly("a", "c");
    }

    @Test
    void blackboard_with_an_asynchronous_agent_computes_its_result_again() {
        Object async = AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    invoked.add("async");
                    return "y(" + scope.readState("x") + ")";
                })
                .name("async")
                .inputs(new AgentArgument(String.class, "x"))
                .outputKey("y")
                .async(true)
                .build();
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(agent("a", "input", "x"), async, agent("c", "y", "goal"))
                .outputKey("goal")
                .planner(BlackboardPlanner::new)
                .build();

        assertThat(workflow.run(MEMORY_ID, "first")).isEqualTo("goal(y(x(first)))");
        // the result of the asynchronous agent took the place of its response when it was read: it is still its own
        invoked.clear();
        assertThat(workflow.run(MEMORY_ID, "second")).isEqualTo("goal(y(x(second)))");
        assertThat(invoked).containsExactly("a", "async", "c");
    }

    /** A workflow that is one of the agents of a pattern, and writes its result through the agent it is made of. */
    public interface NestedWorkflow {

        @Agent(name = "nested")
        Object run(@V("x") String x);
    }

    @Test
    void blackboard_called_again_computes_again_what_an_agent_of_a_nested_workflow_computed() {
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        agent("a", "input", "x"),
                        AgenticServices.sequenceBuilder(NestedWorkflow.class)
                                .subAgents(agent("b", "x", "goal"))
                                .build())
                .outputKey("goal")
                .planner(BlackboardPlanner::new)
                .build();

        assertThat(workflow.run(MEMORY_ID, "first")).isEqualTo("goal(x(first))");
        invoked.clear();

        assertThat(workflow.run(MEMORY_ID, "second")).isEqualTo("goal(x(second))");
        assertThat(invoked).containsExactly("a", "b");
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

    public interface Analysing {

        @Agent(name = "analysing")
        Object analyse(@V("collected") String collected);
    }

    @Test
    void bdi_called_again_computes_again_what_an_agent_of_a_nested_workflow_computed() {
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        new Collector(invoked),
                        AgenticServices.sequenceBuilder(Analysing.class)
                                .subAgents(new Analyst(invoked))
                                .build(),
                        new Reporter(invoked))
                .outputKey("report")
                .planner(() -> new BDIPlanner(List.of(
                        Desire.of("understand", 1, "input", "analysis", Collector.class, Analysing.class),
                        Desire.of("report", 1, "analysis", "report", Reporter.class))))
                .build();

        assertThat(workflow.run(MEMORY_ID, "first")).isEqualTo("report(analysis(collected(first)))");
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

    @Test
    void untyped_bdi_keeps_a_value_of_the_previous_call_that_is_in_its_input() {
        UntypedAgent bdi = withAMemoryId(AgenticServices.plannerBuilder()
                .subAgents(new Collector(invoked), new Analyst(invoked), new Reporter(invoked))
                .outputKey("report")
                .planner(this::understandThenReport));
        assertThat(bdi.invoke(Map.of("input", "first"))).isEqualTo("report(analysis(collected(first)))");

        invoked.clear();
        assertThat(bdi.invoke(Map.of("input", "second", "analysis", "given"))).isEqualTo("report(given)");
        assertThat(invoked).containsExactly("reporter");
    }
}
