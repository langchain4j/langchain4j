package dev.langchain4j.agentic.patterns;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.patterns.bdi.BDIPlanner;
import dev.langchain4j.agentic.patterns.bdi.Desire;
import dev.langchain4j.agentic.patterns.blackboard.BlackboardPlanner;
import dev.langchain4j.agentic.patterns.debate.DebatePlanner;
import dev.langchain4j.agentic.patterns.decisionrouter.DecisionRouterPlanner;
import dev.langchain4j.agentic.patterns.goap.GoalOrientedPlanner;
import dev.langchain4j.agentic.patterns.p2p.P2PPlanner;
import dev.langchain4j.agentic.patterns.voting.VotingPlanner;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.model.decision.response.YesNoAnswer;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockDecisionModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * A call that fails is over: the next call with the same memory id is a new call, which each pattern starts from
 * scratch with the arguments of that call, and not a resume of the failed one.
 */
class PatternsCallAfterFailureTest {

    private static final String MEMORY_ID = "failure";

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
                .description("Computes " + outputKey + " from " + inputKey)
                .inputs(new AgentArgument(String.class, inputKey))
                .outputKey(outputKey)
                .build();
    }

    /** Three agents, each needing the output of the previous one, the second one failing once: input, x, y, goal. */
    private Object[] chainFailingAtItsSecondAgent() {
        return new Object[] {agent("a", "input", "x"), failingOnce("b", "x", "y"), agent("c", "y", "goal")};
    }

    private int invocationsOf(String agentName) {
        return (int) invoked.stream().filter(agentName::equals).count();
    }

    @Test
    void goal_oriented_called_after_a_failed_call_computes_everything_again() {
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(chainFailingAtItsSecondAgent())
                .outputKey("goal")
                .planner(GoalOrientedPlanner::new)
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "one")).hasRootCauseMessage("b failed");
        assertThat(invoked).containsExactly("a");

        // x, computed for the failed call, belongs to that call: this one does not plan from it
        assertThat(workflow.run(MEMORY_ID, "two")).isEqualTo("goal(y(x(two)))");
        assertThat(invoked).containsExactly("a", "a", "b", "c");
    }

    @Test
    void peer_to_peer_called_after_a_failed_call_invokes_the_agents_reading_its_arguments() {
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(chainFailingAtItsSecondAgent())
                .outputKey("goal")
                .planner(() -> new P2PPlanner(10))
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "one")).hasRootCauseMessage("b failed");
        assertThat(invoked).containsExactly("a");

        // the agents after the first one can run more than once, as in every call on a scope that already holds
        // their inputs: what matters is that the first one runs on the new argument
        assertThat(workflow.run(MEMORY_ID, "two")).isEqualTo("goal(y(x(two)))");
        assertThat(invocationsOf("a")).isEqualTo(2);
    }

    @Test
    void blackboard_called_after_a_failed_call_invokes_the_agents_reading_its_arguments() {
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(chainFailingAtItsSecondAgent())
                .outputKey("goal")
                .planner(BlackboardPlanner::new)
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "one")).hasRootCauseMessage("b failed");
        assertThat(invoked).containsExactly("a");

        assertThat(workflow.run(MEMORY_ID, "two")).isEqualTo("goal(y(x(two)))");
        assertThat(invocationsOf("a")).isEqualTo(2);
    }

    /** A voter voting for the input it reads. */
    private Object voter(String name, AtomicBoolean fails) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    if (fails.compareAndSet(true, false)) {
                        throw new IllegalStateException(name + " failed");
                    }
                    invoked.add(name);
                    return scope.readState("input");
                })
                .name(name)
                .inputs(new AgentArgument(String.class, "input"))
                .outputKey(name + "Vote")
                .build();
    }

    @Test
    void voting_called_after_a_failed_call_collects_all_the_votes_again() {
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        voter("voter1", new AtomicBoolean(false)),
                        voter("voter2", new AtomicBoolean(true)),
                        voter("voter3", new AtomicBoolean(false)))
                .planner(VotingPlanner::new)
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "one")).hasRootCauseMessage("voter2 failed");
        assertThat(invoked).containsExactlyInAnyOrder("voter1", "voter3");

        // the two votes on the argument of the failed call would otherwise outvote the one on the argument of this call
        assertThat(workflow.run(MEMORY_ID, "two")).isEqualTo("two");
        assertThat(invoked)
                .containsExactlyInAnyOrder("voter1", "voter3", "voter1", "voter2", "voter3");
    }

    /** A debater stating its position on the input it reads. */
    private Object debater(String name, String position, AtomicBoolean fails) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    if (fails.compareAndSet(true, false)) {
                        throw new IllegalStateException(name + " failed");
                    }
                    invoked.add(name);
                    return position + " " + scope.readState("input");
                })
                .name(name)
                .inputs(new AgentArgument(String.class, "input"))
                .outputKey(name + "Position")
                .build();
    }

    @Test
    void debate_called_after_a_failed_call_starts_from_its_first_round() {
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        debater("optimist", "for", new AtomicBoolean(false)),
                        debater("pessimist", "against", new AtomicBoolean(true)),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    invoked.add("judge");
                                    // the positions are listed in the order the debaters first spoke, which is not
                                    // fixed when they run at once
                                    return "verdict on "
                                            + scope.readState(DebatePlanner.DEBATE_CONTEXT_KEY, "")
                                                    .lines()
                                                    .sorted()
                                                    .collect(Collectors.joining("; "));
                                })
                                .name("judge")
                                .inputs(new AgentArgument(String.class, DebatePlanner.DEBATE_CONTEXT_KEY))
                                .outputKey("verdict")
                                .build())
                .outputKey("verdict")
                .planner(() -> new DebatePlanner(1))
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "one")).hasRootCauseMessage("pessimist failed");
        assertThat(invoked).containsExactly("optimist");

        // both debaters speak on the argument of this call, also the one that had spoken in the failed call
        assertThat(workflow.run(MEMORY_ID, "two"))
                .isEqualTo("verdict on optimist: \"for two\"; pessimist: \"against two\"");
        assertThat(invocationsOf("optimist")).isEqualTo(2);
    }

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
        private final AtomicBoolean fails = new AtomicBoolean(true);

        Analyst(List<String> invoked) {
            this.invoked = invoked;
        }

        @Agent(outputKey = "analysis")
        public String analyze(@V("collected") String collected) {
            if (fails.compareAndSet(true, false)) {
                throw new IllegalStateException("analyst failed");
            }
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

    @Test
    void bdi_called_after_a_failed_call_starts_its_intention_from_its_first_agent() {
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(new Collector(invoked), new Analyst(invoked), new Reporter(invoked))
                .outputKey("report")
                .planner(() -> new BDIPlanner(List.of(
                        Desire.of("understand", 1, "input", "analysis", Collector.class, Analyst.class),
                        Desire.of("report", 1, "analysis", "report", Reporter.class))))
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "one")).hasRootCauseMessage("analyst failed");
        assertThat(invoked).containsExactly("collector");

        assertThat(workflow.run(MEMORY_ID, "two")).isEqualTo("report(analysis(collected(two)))");
        assertThat(invoked).containsExactly("collector", "collector", "analyst", "reporter");
    }

    public interface RouterWorkflow {

        @Agent
        Map<String, Object> ask(@MemoryId String memoryId, @V("input") String input);
    }

    @Test
    void decision_router_called_after_a_failed_call_asks_its_decision_model_again() {
        MockDecisionModel decisionModel = MockDecisionModel.thatAnswers(
                        Map.of("medical", YesNoAnswer.from(0.9), "legal", YesNoAnswer.from(0.8)))
                .thenRepeats();
        RouterWorkflow workflow = AgenticServices.plannerBuilder(RouterWorkflow.class)
                .subAgents(agent("medical", "input", "medicalAnswer"), failingOnce("legal", "input", "legalAnswer"))
                .outputKey("answers")
                .planner(() -> new DecisionRouterPlanner(decisionModel, 0.5))
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.ask(MEMORY_ID, "one")).hasRootCauseMessage("legal failed");
        assertThat(decisionModel.requests()).hasSize(1);

        // the decision made for the failed call is not the one of this call
        assertThat(workflow.ask(MEMORY_ID, "two"))
                .containsEntry("medical", "medicalAnswer(two)")
                .containsEntry("legal", "legalAnswer(two)");
        assertThat(decisionModel.requests()).hasSize(2);
    }
}
