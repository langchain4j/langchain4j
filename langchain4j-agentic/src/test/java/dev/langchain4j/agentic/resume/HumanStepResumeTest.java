package dev.langchain4j.agentic.resume;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.internal.AsyncResponse;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.Map;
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
        return human(false);
    }

    private Object human(boolean async) {
        return AgenticServices.humanInTheLoopBuilder()
                .description("Approves the draft")
                .async(async)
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
            assertThatThrownBy(() -> suspended.run(MEMORY_ID, "in"))
                    .isInstanceOf(AgenticSystemSuspendedException.class);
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
    void asynchronous_question(boolean restarted) {
        assertThat(run(() -> sequence(human(true)), restarted, "yes")).isEqualTo("yes");
        assertThat(invoked).containsExactly("ask", "yes");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void provider_finishing_while_the_planner_decides_is_not_asked_again(boolean restarted) {
        CountDownLatch submitted = new CountDownLatch(1);
        Supplier<Workflow> system = () -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(AgenticServices.humanInTheLoopBuilder()
                        .description("Approve")
                        .outputKey("answer")
                        .async(true)
                        .responseProvider(() -> {
                            try {
                                assertThat(submitted.await(5, SECONDS)).isTrue();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(e);
                            }
                            invoked.add("ask");
                            return new SuspendedResponse<>("approval");
                        })
                        .build())
                .planner(() -> new AnswerPlanner() {
                    @Override
                    public Action nextAction(PlanningContext context) {
                        Object value = context.agenticScope().state().get("answer");
                        if (value instanceof AsyncResponse<?> provider) {
                            // Finish after submission, before the scope starts tracking the provider.
                            submitted.countDown();
                            assertThat(provider.blockingGet()).isInstanceOf(SuspendedResponse.class);
                            return done();
                        }
                        return done(context.previousAgentInvocation().output());
                    }
                })
                .agenticScopeStore(store)
                .build();

        assertThat(run(system, restarted, "yes")).isEqualTo("yes");
        assertThat(invoked).containsExactly("ask", "yes");
    }

    private Object question(String key) {
        return AgenticServices.humanInTheLoopBuilder()
                .description(key)
                .outputKey(key)
                .responseProvider(() -> new SuspendedResponse<>(key))
                .build();
    }

    @Test
    void calling_with_one_question_still_pending_saves_the_other_answer() {
        Supplier<Workflow> system = () -> AgenticServices.parallelBuilder(Workflow.class)
                .subAgents(question("first"), question("second"))
                .outputKey("first")
                .agenticScopeStore(store)
                .build();
        Workflow workflow = system.get();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        assertThat(workflow.getAgenticScope(MEMORY_ID).completePendingResponse("first", "yes"))
                .isTrue();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);

        Workflow restarted = system.get();
        AgenticScope scope = restarted.getAgenticScope(MEMORY_ID);
        assertThat(scope.pendingResponseIds()).containsExactly("second");
        scope.completePendingResponse("second", "no");
        assertThat(restarted.run(MEMORY_ID, "in")).isEqualTo("yes");
    }

    public interface Mapper extends AgenticScopeAccess {

        @Agent(outputKey = "answers")
        List<String> map(@MemoryId String memoryId, @V("items") List<String> items);
    }

    public static class Reviewer {

        @dev.langchain4j.agentic.declarative.HumanInTheLoop(description = "Review", outputKey = "answer")
        public SuspendedResponse<String> review(@V("item") String item) {
            return new SuspendedResponse<>(item);
        }
    }

    @Test
    void mapper_collects_answers_in_item_order_after_restart() {
        Supplier<Mapper> system = () -> AgenticServices.parallelMapperBuilder(Mapper.class)
                .subAgents(new Reviewer())
                .agenticScopeStore(store)
                .build();
        List<String> items = List.of("a", "b");
        assertThatThrownBy(() -> system.get().map(MEMORY_ID, items))
                .isInstanceOf(AgenticSystemSuspendedException.class);
        Mapper restarted = system.get();
        AgenticScope scope = restarted.getAgenticScope(MEMORY_ID);
        assertThat(scope.pendingResponseIds()).containsExactlyInAnyOrder("a", "b");
        scope.completePendingResponse("b", "no");
        scope.completePendingResponse("a", "yes");
        assertThat(restarted.map(MEMORY_ID, items)).containsExactly("yes", "no");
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
    public class Approval {

        @dev.langchain4j.agentic.declarative.HumanInTheLoop(description = "Approve", outputKey = "answer")
        public SuspendedResponse<String> approve(@V("input") String input) {
            invoked.add("ask");
            return new SuspendedResponse<>("approval");
        }
    }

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
            var invocation = planningContext.previousAgentInvocation();
            return done("answered " + invocation.input().get("input") + " with " + invocation.output());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void planner_is_given_the_answer(boolean restarted) {
        assertThat(run(
                        () -> AgenticServices.plannerBuilder(Workflow.class)
                                .subAgents(new Approval())
                                .planner(AnswerPlanner::new)
                                .agenticScopeStore(store)
                                .build(),
                        restarted,
                        "yes"))
                .isEqualTo("answered in with yes");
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
    private Object parallelAnsweredWhileRunning() {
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
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            scope.completePendingResponse(scope.pendingResponseIds().iterator().next(), "yes");
            invoked.add("yes");
        });
        return AgenticServices.parallelBuilder()
                .subAgents(payment, answering)
                .outputKey("paid")
                .build();
    }

    /**
     * The branch that asked is suspended until the other one completes, and nothing is left to answer by then: the
     * call goes on from the answer, in place of returning suspended to a caller that would find nothing to answer.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void answered_while_another_parallel_branch_is_running(boolean monitored) {
        AgentMonitor monitor = new AgentMonitor();
        var builder = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(parallelAnsweredWhileRunning(), step("ship"))
                .outputKey("answer")
                .agenticScopeStore(store);
        if (monitored) {
            builder.listener(monitor);
        }
        Workflow workflow = builder.build();

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("yes");

        assertThat(invoked).containsExactly("ask", "yes", "pay", "ship");
        assertThat(workflow.getAgenticScope(MEMORY_ID).pendingResponseIds()).isEmpty();
        if (monitored) {
            assertThat(monitor.successfulExecutions()).hasSize(1);
            assertThat(monitor.ongoingExecutions()).isEmpty();
            assertThat(monitor.failedExecutions()).isEmpty();
        }
    }

    /**
     * Invokes its agent and then suspends by itself, with nothing for anybody to answer, as a planner that hands
     * control back to its caller between two steps: it goes on when it is called again.
     */
    public static class YieldingPlanner implements Planner {

        private AgentInstance agent;
        private boolean yielded;

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            agent = initPlanningContext.subagents().get(0);
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return yielded ? done() : call(agent);
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            yielded = true;
            return suspend();
        }

        @Override
        public Map<String, Object> executionState() {
            return Map.of("yielded", yielded);
        }

        @Override
        public void restoreExecutionState(Map<String, Object> state) {
            yielded = Boolean.TRUE.equals(state.get("yielded"));
        }
    }

    /** Only a question that was answered in the meantime makes a suspended call go on by itself. */
    @Test
    void planner_that_suspends_by_itself_still_returns_to_its_caller() {
        Object yielding = AgenticServices.plannerBuilder()
                .subAgents(step("a"))
                .planner(YieldingPlanner::new)
                .build();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(yielding, step("b"))
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        assertThat(invoked).containsExactly("a");

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("done");
        assertThat(invoked).containsExactly("a", "b");
    }

    public interface Revision extends AgenticScopeAccess {

        @Agent
        String revise(@MemoryId String memoryId, @V("answer") String draft);
    }

    /**
     * An argument of the call with the name of the key that a human has still to answer under would be taken for
     * the answer, and an approval given by calling the agent again.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void call_with_an_argument_named_as_the_awaited_answer_is_refused(boolean restarted) {
        Supplier<Revision> system = () -> AgenticServices.sequenceBuilder(Revision.class)
                .subAgents(step("a"), human())
                .outputKey("answer")
                .agenticScopeStore(store)
                .build();
        Revision workflow = system.get();
        assertThatThrownBy(() -> workflow.revise(MEMORY_ID, "draft"))
                .isInstanceOf(AgenticSystemSuspendedException.class);

        Revision calledAgain = restarted ? system.get() : workflow;
        assertThatThrownBy(() -> calledAgain.revise(MEMORY_ID, "approved by myself"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("the argument 'answer'")
                .hasMessageContaining("pending response 'question 2'")
                .hasMessageContaining("completePendingResponse");

        AgenticScope scope = calledAgain.getAgenticScope(MEMORY_ID);
        assertThat(scope.pendingResponseIds()).as("still to be answered").containsExactly("question 2");
        assertThat(invoked).containsExactly("a", "ask");
        scope.completePendingResponse("question 2", "yes");
        assertThat(scope.readState("answer")).isEqualTo("yes");
    }

    @Test
    void refused_call_keeps_the_previous_compensations_and_failed_async_responses() {
        Revision workflow = AgenticServices.sequenceBuilder(Revision.class)
                .subAgents(
                        AgenticServices.agentAction(scope -> ((DefaultAgenticScope) scope)
                                .registerCompensableExecution(null, execution -> invoked.add("compensated"))),
                        human())
                .outputKey("answer")
                .agenticScopeStore(store)
                .build();
        assertThatThrownBy(() -> workflow.revise(MEMORY_ID, "draft"))
                .isInstanceOf(AgenticSystemSuspendedException.class);
        DefaultAgenticScope scope = (DefaultAgenticScope) workflow.getAgenticScope(MEMORY_ID);
        AsyncResponse<String> failed = new AsyncResponse<>(() -> {
            throw new IllegalStateException("failed");
        });
        scope.writeState("failed", failed);
        assertThatThrownBy(failed::blockingGet).hasMessage("failed");

        assertThatThrownBy(() -> workflow.revise(MEMORY_ID, "approve"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pending response");

        assertThat(scope.state().get("failed")).isSameAs(failed);
        scope.compensateAll();
        assertThat(invoked).containsExactly("ask", "compensated");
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
