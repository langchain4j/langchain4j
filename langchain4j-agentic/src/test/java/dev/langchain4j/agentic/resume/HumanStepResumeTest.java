package dev.langchain4j.agentic.resume;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * An agentic system suspended by a human step goes on from the answer, wherever that step is: the question is asked
 * once, and the planner of the system decides what comes next when the answer is there.
 */
// on a thread of their own, since the one waiting for a human cannot be interrupted
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class HumanStepResumeTest {

    private static final String MEMORY_ID = "human-step";

    public interface Workflow extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    private final JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();

    /** What the agents did, in the order they did it, over all the calls of a test. */
    private final List<String> invoked = new CopyOnWriteArrayList<>();

    private Object step(String name) {
        return AgenticServices.agentAction(scope -> invoked.add(name));
    }

    private Object human() {
        return AgenticServices.humanInTheLoopBuilder()
                .description("Approves the draft")
                .outputKey("answer")
                .responseProvider(scope -> {
                    invoked.add("ask");
                    return new SuspendedResponse<>("question " + invoked.size());
                })
                .build();
    }

    private Workflow sequence(Object... subagents) {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(subagents)
                .outputKey("answer")
                .agenticScopeStore(store)
                .build();
    }

    /**
     * Runs the system until it completes, giving the next answer each time it is suspended, and either on the same
     * instance of the system or on a new one, as after a restart.
     */
    private String run(Supplier<Workflow> system, boolean restarted, String... answers) {
        Workflow workflow = system.get();
        for (String answer : answers) {
            Workflow suspended = workflow;
            assertThatThrownBy(() -> suspended.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
            workflow = restarted ? system.get() : suspended;
            AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
            assertThat(scope.pendingResponseIds()).hasSize(1);
            scope.completePendingResponse(scope.pendingResponseIds().iterator().next(), answer);
            invoked.add(answer);
        }
        return workflow.run(MEMORY_ID, "in");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void followed_by_another_agent(boolean restarted) {
        assertThat(run(() -> sequence(step("a"), human(), step("b")), restarted, "yes"))
                .isEqualTo("yes");
        assertThat(invoked).containsExactly("a", "ask", "yes", "b");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void last_of_a_sequence(boolean restarted) {
        assertThat(run(() -> sequence(step("a"), human()), restarted, "yes")).isEqualTo("yes");
        assertThat(invoked).containsExactly("a", "ask", "yes");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void alone(boolean restarted) {
        assertThat(run(() -> sequence(human()), restarted, "yes")).isEqualTo("yes");
        assertThat(invoked).containsExactly("ask", "yes");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void last_of_a_nested_sequence(boolean restarted) {
        assertThat(run(
                        () -> sequence(
                                step("a"),
                                AgenticServices.sequenceBuilder()
                                        .subAgents(step("nested"), human())
                                        .outputKey("answer")
                                        .build(),
                                step("b")),
                        restarted,
                        "yes"))
                .isEqualTo("yes");
        assertThat(invoked).containsExactly("a", "nested", "ask", "yes", "b");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void in_a_conditional(boolean restarted) {
        assertThat(run(
                        () -> sequence(
                                step("a"),
                                AgenticServices.conditionalBuilder()
                                        .subAgents(scope -> true, human())
                                        .build()),
                        restarted,
                        "yes"))
                .isEqualTo("yes");
        assertThat(invoked).containsExactly("a", "ask", "yes");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void last_of_a_loop_whose_exit_condition_reads_the_answer(boolean restarted) {
        assertThat(run(
                        () -> sequence(
                                AgenticServices.loopBuilder()
                                        .subAgents(step("draft"), human())
                                        .maxIterations(5)
                                        .exitCondition(scope -> "ok".equals(scope.readState("answer")))
                                        .build(),
                                step("publish")),
                        restarted,
                        "shorter",
                        "ok"))
                .isEqualTo("ok");
        assertThat(invoked).containsExactly("draft", "ask", "shorter", "draft", "ask", "ok", "publish");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void first_of_a_loop_whose_exit_condition_reads_the_answer(boolean restarted) {
        assertThat(run(
                        () -> sequence(AgenticServices.loopBuilder()
                                .subAgents(human(), step("revise"))
                                .maxIterations(5)
                                .exitCondition(scope -> "ok".equals(scope.readState("answer")))
                                .build()),
                        restarted,
                        "shorter",
                        "ok"))
                .isEqualTo("ok");
        assertThat(invoked).containsExactly("ask", "shorter", "revise", "ask", "ok");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void last_of_a_loop_that_reaches_its_last_iteration(boolean restarted) {
        assertThat(run(
                        () -> sequence(AgenticServices.loopBuilder()
                                .subAgents(step("draft"), human())
                                .maxIterations(2)
                                .build()),
                        restarted,
                        "one",
                        "two"))
                .isEqualTo("two");
        assertThat(invoked).containsExactly("draft", "ask", "one", "draft", "ask", "two");
    }

    /** Invokes its agent, and returns what it answered as its result, without reading the scope. */
    private static class AnswerPlanner implements Planner {

        private AgentInstance agent;

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            agent = initPlanningContext.subagents().get(0);
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(agent);
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            return done("answered " + planningContext.previousAgentInvocation().output());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void planner_is_given_the_answer(boolean restarted) {
        assertThat(run(
                        () -> AgenticServices.plannerBuilder(Workflow.class)
                                .subAgents(human())
                                .planner(AnswerPlanner::new)
                                .agenticScopeStore(store)
                                .build(),
                        restarted,
                        "yes"))
                .isEqualTo("answered yes");
        assertThat(invoked).containsExactly("ask", "yes");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void call_made_before_the_answer_does_not_ask_again(boolean restarted) {
        Workflow workflow = sequence(step("a"), human());
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);

        Workflow calledAgain = restarted ? sequence(step("a"), human()) : workflow;
        assertThatThrownBy(() -> calledAgain.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        assertThat(invoked).containsExactly("a", "ask");

        AgenticScope scope = calledAgain.getAgenticScope(MEMORY_ID);
        assertThat(scope.pendingResponseIds()).containsExactly("question 2");
        scope.completePendingResponse("question 2", "yes");
        assertThat(calledAgain.run(MEMORY_ID, "in")).isEqualTo("yes");
    }

    /**
     * A parallel workflow with a branch that asks a human and then pays, and another one that answers the question
     * once the first is suspended, as a human who answers while the rest of the workflow is still running.
     */
    private Workflow parallelAnsweredWhileRunning() {
        CountDownLatch branchSuspended = new CountDownLatch(1);
        Object payment = AgenticServices.sequenceBuilder()
                .subAgents(human(), step("pay"))
                .listener(new AgentListener() {
                    @Override
                    public void onAgenticSystemSuspended(AgenticScope scope) {
                        branchSuspended.countDown();
                    }
                })
                .build();
        Object answering = AgenticServices.agentAction(scope -> {
            try {
                assertThat(branchSuspended.await(10, SECONDS)).isTrue();
                Thread.sleep(200); // until the parallel workflow is told about the suspension of its branch
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            scope.completePendingResponse(scope.pendingResponseIds().iterator().next(), "yes");
            invoked.add("yes");
        });
        return AgenticServices.parallelBuilder(Workflow.class)
                .subAgents(payment, answering)
                .outputKey("answer")
                .agenticScopeStore(store)
                .build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void answered_while_another_parallel_branch_is_running(boolean restarted) {
        Workflow workflow = parallelAnsweredWhileRunning();
        // the branch that asked is suspended, and so is the call, even if the answer arrived before it returned
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        assertThat(invoked).containsExactly("ask", "yes");

        Workflow calledAgain = restarted ? parallelAnsweredWhileRunning() : workflow;
        assertThat(calledAgain.run(MEMORY_ID, "in")).isEqualTo("yes");
        assertThat(invoked).containsExactly("ask", "yes", "pay");
    }

    public interface WorkflowWithScope {

        @Agent
        ResultWithAgenticScope<String> run(@MemoryId String memoryId, @V("input") String input);
    }

    @Test
    void answer_given_to_the_suspended_result() {
        WorkflowWithScope workflow = AgenticServices.sequenceBuilder(WorkflowWithScope.class)
                .subAgents(step("a"), human())
                .outputKey("answer")
                .agenticScopeStore(store)
                .build();

        ResultWithAgenticScope<String> suspended = workflow.run(MEMORY_ID, "in");
        assertThat(suspended.suspended()).isTrue();
        ResultWithAgenticScope<String> completed = suspended.completePendingResponse("yes");

        assertThat(completed.suspended()).isFalse();
        assertThat(completed.result()).isEqualTo("yes");

        // the next call is a new one, and asks its own question
        assertThat(workflow.run(MEMORY_ID, "in").suspended()).isTrue();
        assertThat(invoked).containsExactly("a", "ask", "a", "ask");
    }
}
