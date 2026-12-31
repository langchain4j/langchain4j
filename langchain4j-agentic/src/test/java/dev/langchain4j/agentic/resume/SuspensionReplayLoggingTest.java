package dev.langchain4j.agentic.resume;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * That a warning names the agents that a resumed planner does not call again although it was never told that they
 * completed, and only those.
 * <p>
 * These tests capture {@link System#err} (the default tinylog destination for WARN), so this class runs
 * {@link Isolated} and single-threaded. What the planner is told of when it does call them again is covered by
 * {@link SuspensionReplayTest}.
 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class SuspensionReplayLoggingTest {

    private static final String MEMORY_ID = "replay-logging";
    private static final String FORGOTTEN = "does not call again the agents with ids";

    public interface Workflow extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    public static class Asker {

        @Agent(name = "asker", outputKey = "answer")
        public Object ask(@V("input") String input) {
            return new SuspendedResponse<>("question");
        }
    }

    private final JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();

    /**
     * Calls its first agent and reads the answer when it is told of it, letting the suspension out. When it is
     * resumed it calls that agent again, as it has to, or the second one in its place.
     */
    private static class ResumedPlanner implements Planner {

        private final boolean callsTheSameAgentAgain;
        private List<AgentInstance> agents;
        private boolean resumed;

        ResumedPlanner(boolean callsTheSameAgentAgain) {
            this.callsTheSameAgentAgain = callsTheSameAgentAgain;
        }

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            agents = initPlanningContext.subagents();
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(agents.get(resumed && !callsTheSameAgentAgain ? 1 : 0));
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            return done("answer: " + planningContext.agenticScope().readState("answer"));
        }

        @Override
        public Map<String, Object> executionState() {
            return Map.of("started", true);
        }

        @Override
        public void restoreExecutionState(Map<String, Object> state) {
            resumed = true;
        }
    }

    private Workflow planned(boolean callsTheSameAgentAgain) {
        return AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(new Asker(), AgenticServices.agentAction(() -> {}))
                .planner(() -> new ResumedPlanner(callsTheSameAgentAgain))
                .agenticScopeStore(store)
                .build();
    }

    private static void suspendAndAnswer(Workflow workflow, String answer) {
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        assertThat(workflow.getAgenticScope(MEMORY_ID).completePendingResponse("question", answer))
                .isTrue();
    }

    @Test
    void should_warn_when_the_resumed_planner_does_not_call_again_an_agent_it_was_not_told_of() {
        Workflow workflow = planned(false);
        suspendAndAnswer(workflow, "yes");

        String logOutput = captureStdErr(() -> assertThat(workflow.run(MEMORY_ID, "in"))
                .isEqualTo("answer: yes"));

        assertThat(logOutput)
                .contains("WARN")
                .contains(FORGOTTEN)
                .contains("asker")
                .contains(ResumedPlanner.class.getName())
                .contains(MEMORY_ID);
    }

    @Test
    void should_warn_when_the_resumed_planner_completes_without_calling_again_an_agent_it_was_not_told_of() {
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(new Asker())
                .planner(() -> new ResumedPlanner(true) {
                    @Override
                    public Action firstAction(PlanningContext planningContext) {
                        return planningContext.agenticScope().hasState("answer")
                                ? done("over")
                                : super.firstAction(planningContext);
                    }
                })
                .agenticScopeStore(store)
                .build();
        suspendAndAnswer(workflow, "yes");

        String logOutput = captureStdErr(
                () -> assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("over"));

        assertThat(logOutput).contains("WARN").contains(FORGOTTEN).contains("asker");
    }

    @Test
    void should_not_warn_when_the_resumed_planner_calls_the_agent_again() {
        Workflow workflow = planned(true);
        suspendAndAnswer(workflow, "yes");

        String logOutput = captureStdErr(() -> assertThat(workflow.run(MEMORY_ID, "in"))
                .isEqualTo("answer: yes"));

        assertThat(logOutput).doesNotContain(FORGOTTEN);
    }

    @Test
    void should_not_warn_when_the_answer_selects_another_branch_of_a_conditional_workflow() {
        // the conditional planner was told of the agent that asked, and completed with it: when it is resumed with
        // the answer it can select the other branch, and the agent that asked is forgotten on purpose
        Workflow workflow = AgenticServices.conditionalBuilder(Workflow.class)
                .subAgents(scope -> !"no".equals(scope.readState("answer", "")), new Asker())
                .subAgents(
                        scope -> "no".equals(scope.readState("answer", "")),
                        AgenticServices.agentAction(scope -> scope.writeState("result", "declined")))
                .outputKey("result")
                .agenticScopeStore(store)
                .build();
        suspendAndAnswer(workflow, "no");

        String logOutput = captureStdErr(() -> assertThat(workflow.run(MEMORY_ID, "in"))
                .isEqualTo("declined"));

        assertThat(logOutput).doesNotContain(FORGOTTEN);
    }

    private static String captureStdErr(Supplier<?> action) {
        PrintStream originalErr = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            action.get();
        } finally {
            System.setErr(originalErr);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }
}
