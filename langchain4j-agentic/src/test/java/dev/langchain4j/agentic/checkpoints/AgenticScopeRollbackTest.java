package dev.langchain4j.agentic.checkpoints;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.scope.AgentInvocation;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A scope rolled back to one of its checkpoints has the content of that checkpoint, and the next call on its memory
 * id goes on from there.
 */
class AgenticScopeRollbackTest {

    private static final String MEMORY_ID = "rollback";

    public interface Workflow extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    /** The agents that ran, in order. */
    private final List<String> runs = new CopyOnWriteArrayList<>();

    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void releaseTheAgentsLeftRunning() {
        release.countDown();
    }

    /** An agent that writes, under its name, its name applied to the value it reads. */
    private Object step(String name, String reads) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    runs.add(name);
                    return name + "(" + scope.readState(reads) + ")";
                })
                .name(name)
                .outputKey(name)
                .build();
    }

    private Workflow threeSteps(AgenticScopeStore store) {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("a", "input"), step("b", "a"), step("c", "b"))
                .outputKey("c")
                .agenticScopeStore(store)
                .build();
    }

    private Object humanStep() {
        return AgenticServices.humanInTheLoopBuilder()
                .description("Asks for an approval")
                .outputKey("approval")
                .responseProvider(scope -> {
                    runs.add("human");
                    return new SuspendedResponse<>("approval");
                })
                .build();
    }

    private Workflow approval(AgenticScopeStore store, AgentListener listener) {
        var builder = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("a", "input"), humanStep(), step("c", "approval"))
                .outputKey("c")
                .agenticScopeStore(store);
        if (listener != null) {
            builder.listener(listener);
        }
        return builder.build();
    }

    /** The id of the last checkpoint taken after the given agent completed. */
    private static long checkpointAfter(AgenticScope scope, String agentName) {
        return last(scope, Event.AGENT_COMPLETED, agentName).id();
    }

    private static AgenticScopeCheckpoint last(AgenticScope scope, Event event, String agentName) {
        return scope.checkpoints().stream()
                .filter(checkpoint -> checkpoint.event() == event
                        && (agentName == null || agentName.equals(checkpoint.agentName())))
                .reduce((first, second) -> second)
                .orElseThrow();
    }

    private static List<String> described(List<AgenticScopeCheckpoint> checkpoints) {
        return checkpoints.stream()
                .map(checkpoint -> checkpoint.id() + " " + checkpoint.event()
                        + (checkpoint.agentName() == null ? "" : " " + checkpoint.agentName()))
                .toList();
    }

    @Test
    void rollback_to_the_checkpoint_after_the_first_step_runs_the_next_steps_again() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        runs.clear();

        scope.rollback(checkpointAfter(scope, "a"));

        assertThat(scope.readState("a")).isEqualTo("a(in)");
        assertThat(scope.hasState("b")).isFalse();
        assertThat(scope.hasState("c")).isFalse();
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("c(b(a(in)))");
        assertThat(runs).containsExactly("b", "c");
        assertThat(workflow.getAgenticScope(MEMORY_ID)).isSameAs(scope);
    }

    @Test
    void rollback_to_the_checkpoint_after_the_last_step_runs_nothing_and_returns_the_same_result() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        runs.clear();

        scope.rollback(checkpointAfter(scope, "c"));

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("c(b(a(in)))");
        assertThat(runs).isEmpty();
    }

    @Test
    void value_edited_after_the_rollback_is_the_one_the_next_steps_read() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        scope.rollback(checkpointAfter(scope, "a"));
        scope.writeState("a", "edited");

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("c(b(edited))");
    }

    @Test
    void argument_is_edited_by_passing_another_value_since_the_call_writes_its_arguments() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("a", "input"), step("b", "input"))
                .outputKey("b")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        scope.rollback(checkpointAfter(scope, "a"));
        scope.writeState("input", "edited in the scope");

        assertThat(workflow.run(MEMORY_ID, "passed")).isEqualTo("b(passed)");
    }

    @Test
    void edit_of_a_key_that_before_call_writes_is_overwritten() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .beforeCall(scope -> scope.writeState("mode", "initial"))
                .subAgents(step("a", "input"), step("b", "mode"))
                .outputKey("b")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        scope.rollback(checkpointAfter(scope, "a"));
        scope.writeState("mode", "edited");

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("b(initial)");
    }

    @Test
    void rollback_to_the_end_of_the_previous_call_runs_the_whole_call_again() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "one");
        workflow.run(MEMORY_ID, "two");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        long endOfTheFirstCall = scope.checkpoints().stream()
                .filter(checkpoint -> checkpoint.event() == Event.CALL_ENDED)
                .findFirst()
                .orElseThrow()
                .id();
        runs.clear();

        scope.rollback(endOfTheFirstCall);

        assertThat(scope.readState("c")).isEqualTo("c(b(a(one)))");
        assertThat(workflow.run(MEMORY_ID, "three")).isEqualTo("c(b(a(three)))");
        assertThat(runs).containsExactly("a", "b", "c");
    }

    @Test
    void rollback_to_the_creation_of_the_scope_runs_the_whole_call_again() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "one");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        runs.clear();

        scope.rollback(1);

        assertThat(scope.hasState("a")).isFalse();
        assertThat(workflow.run(MEMORY_ID, "two")).isEqualTo("c(b(a(two)))");
        assertThat(runs).containsExactly("a", "b", "c");
    }

    @Test
    void loop_rolled_back_to_the_middle_goes_on_with_the_iterations_left() {
        Workflow workflow = AgenticServices.loopBuilder(Workflow.class)
                .subAgents(step("a", "input"), step("b", "a"))
                .maxIterations(3)
                .exitCondition(scope -> false)
                .outputKey("b")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(runs).containsExactly("a", "b", "a", "b", "a", "b");
        // the checkpoint after the agent a of the second iteration
        long middle = scope.checkpoints().stream()
                .filter(checkpoint -> "a".equals(checkpoint.agentName()))
                .skip(1)
                .findFirst()
                .orElseThrow()
                .id();
        runs.clear();

        scope.rollback(middle);

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("b(a(in))");
        assertThat(runs).containsExactly("b", "a", "b");
    }

    @Test
    void parallel_rolled_back_to_its_first_completed_agent_runs_the_other_ones() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        AgenticScopeKey key = new AgenticScopeKey(Workflow.class.getName(), MEMORY_ID);
        Workflow workflow = AgenticServices.parallelBuilder(Workflow.class)
                .subAgents(step("a", "input"), afterTheCheckpointOf("a", "b", store, key), afterTheCheckpointOf("a", "c", store, key))
                .outputKey("c")
                .agenticScopeStore(store)
                .build();
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        runs.clear();

        scope.rollback(checkpointAfter(scope, "a"));

        assertThat(scope.hasState("b")).isFalse();
        assertThat(scope.hasState("c")).isFalse();
        workflow.run(MEMORY_ID, "in");
        assertThat(runs).containsExactlyInAnyOrder("b", "c");
        assertThat(scope.readState("b")).isEqualTo("b(in)");
        assertThat(scope.readState("c")).isEqualTo("c(in)");
    }

    /** An agent that completes only once the store has the checkpoint of another one. */
    private Object afterTheCheckpointOf(String other, String name, InMemoryAgenticScopeStore store, AgenticScopeKey key) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    await().atMost(10, SECONDS).until(() -> store.checkpoints(key).stream()
                            .anyMatch(checkpoint -> other.equals(checkpoint.agentName())));
                    runs.add(name);
                    return name + "(" + scope.readState("input") + ")";
                })
                .name(name)
                .outputKey(name)
                .build();
    }

    @Test
    void nested_loop_rolled_back_to_its_first_iteration_resumes_inside_it() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        step("a", "input"),
                        AgenticServices.loopBuilder()
                                .subAgents(step("b", "a"), step("c", "b"))
                                .maxIterations(2)
                                .exitCondition(scope -> false)
                                .build())
                .outputKey("c")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(runs).containsExactly("a", "b", "c", "b", "c");
        long firstIteration = scope.checkpoints().stream()
                .filter(checkpoint -> "b".equals(checkpoint.agentName()))
                .findFirst()
                .orElseThrow()
                .id();
        runs.clear();

        scope.rollback(firstIteration);

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("c(b(a(in)))");
        assertThat(runs).containsExactly("c", "b", "c");
    }

    @Test
    void suspended_scope_rolled_back_to_before_its_human_step_suspends_again() {
        Workflow workflow = approval(new InMemoryAgenticScopeStore(), null);
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        scope.completePendingResponse("yes");
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("c(yes)");
        runs.clear();

        scope.rollback(checkpointAfter(scope, "a"));

        assertThat(scope.pendingResponseIds()).isEmpty();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        assertThat(runs).containsExactly("human");
        assertThat(scope.pendingResponseIds()).containsExactly("approval");
        scope.completePendingResponse("no");
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("c(no)");
        assertThat(runs).containsExactly("human", "c");
    }

    @Test
    void scope_rolled_back_to_its_suspension_waits_for_the_answer_again() {
        Workflow workflow = approval(new InMemoryAgenticScopeStore(), null);
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        scope.completePendingResponse("yes");
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("c(yes)");
        runs.clear();

        scope.rollback(last(scope, Event.SUSPENDED, null).id());

        assertThat(scope.pendingResponseIds()).containsExactly("approval");
        scope.completePendingResponse("no");
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("c(no)");
        assertThat(runs).containsExactly("c");
    }

    @Test
    void rollback_is_a_checkpoint_with_its_source_and_the_later_checkpoints_stay() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        scope.rollback(2);

        assertThat(described(scope.checkpoints()))
                .containsExactly(
                        "1 CREATED",
                        "2 AGENT_COMPLETED a",
                        "3 AGENT_COMPLETED b",
                        "4 AGENT_COMPLETED c",
                        "5 CALL_ENDED",
                        "6 ROLLED_BACK");
        assertThat(scope.checkpoints().get(5).source())
                .isEqualTo(AgenticScopeCheckpoint.Source.from(MEMORY_ID, 2));
        assertThat(scope.hasState("c")).isFalse();

        // the checkpoint taken before the rollback is still there to go back to
        scope.rollback(5);

        assertThat(scope.readState("c")).isEqualTo("c(b(a(in)))");
        assertThat(scope.checkpoints()).last().satisfies(checkpoint -> {
            assertThat(checkpoint.id()).isEqualTo(7);
            assertThat(checkpoint.event()).isEqualTo(Event.ROLLED_BACK);
            assertThat(checkpoint.source()).isEqualTo(AgenticScopeCheckpoint.Source.from(MEMORY_ID, 5));
        });
    }

    @Test
    void rollback_to_a_checkpoint_that_does_not_exist_is_refused_and_changes_nothing() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        assertThatThrownBy(() -> scope.rollback(42))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("has no checkpoint with id 42")
                .hasMessageContaining("[1, 2, 3, 4, 5]");

        assertThat(scope.readState("c")).isEqualTo("c(b(a(in)))");
        assertThat(scope.checkpoints()).hasSize(5);
    }

    @Test
    void rollback_to_a_checkpoint_that_the_store_discarded_is_refused() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore(3));
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(scope.checkpoints()).extracting(AgenticScopeCheckpoint::id).doesNotContain(2L);

        assertThatThrownBy(() -> scope.rollback(2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("has no checkpoint with id 2");
    }

    @Test
    void scope_of_a_store_that_keeps_no_checkpoints_cannot_be_rolled_back() {
        Workflow workflow = threeSteps(new JsonInMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        assertThatThrownBy(() -> scope.rollback(2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("it has no history")
                .hasMessageContaining("AgenticScopeCheckpointStore");
        assertThatThrownBy(() -> scope.checkpoint("named"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("it has no history");
    }

    @Test
    void evicted_scope_cannot_be_rolled_back() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        workflow.evictAgenticScope(MEMORY_ID);

        assertThatThrownBy(() -> scope.rollback(2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("it was evicted");
        assertThatThrownBy(() -> scope.checkpoint("named"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("it was evicted");
    }

    @Test
    void agent_of_the_running_call_cannot_roll_its_scope_back() {
        AtomicReference<Throwable> refusal = new AtomicReference<>();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        step("a", "input"),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    try {
                                        scope.rollback(1);
                                    } catch (RuntimeException e) {
                                        refusal.set(e);
                                    }
                                    return "b-done";
                                })
                                .name("b")
                                .outputKey("b")
                                .build())
                .outputKey("b")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("b-done");

        assertThat(refusal.get())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("while a call of the root agent is running on it");
        assertThat(workflow.getAgenticScope(MEMORY_ID).checkpoints())
                .extracting(AgenticScopeCheckpoint::event)
                .doesNotContain(Event.ROLLED_BACK);
    }

    @Test
    void scope_can_be_rolled_back_after_a_call_that_failed_before_its_first_agent() {
        AtomicBoolean failing = new AtomicBoolean();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("a", "input"), step("b", "a"), step("c", "b"))
                .outputKey("c")
                .beforeCall(scope -> {
                    if (failing.get()) {
                        throw new IllegalStateException("cannot prepare the call");
                    }
                })
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        failing.set(true);
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "again")).hasMessage("cannot prepare the call");
        failing.set(false);
        runs.clear();

        scope.rollback(checkpointAfter(scope, "a"));

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("c(b(a(in)))");
        assertThat(runs).containsExactly("b", "c");
    }

    @Test
    void scope_can_be_rolled_back_after_a_call_ended_by_an_error_that_is_not_an_exception() {
        AtomicBoolean failing = new AtomicBoolean(true);
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore() {
            @Override
            public void saveCheckpoint(
                    AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope) {
                if (failing.get() && "b".equals(checkpoint.agentName())) {
                    throw new Error("the JVM gave up");
                }
                super.saveCheckpoint(key, checkpoint, agenticScope);
            }
        };
        Workflow workflow = threeSteps(store);

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in"))
                .isInstanceOf(Error.class)
                .hasMessage("the JVM gave up");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        failing.set(false);
        runs.clear();

        scope.rollback(checkpointAfter(scope, "a"));

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("c(b(a(in)))");
        assertThat(runs).containsExactly("b", "c");
    }

    /**
     * What the tutorial warns about: the tools of the agents of a failed call were compensated, and a rollback into
     * that call does not invoke those agents again. Rolling back to before them does.
     */
    @Test
    void rollback_into_a_call_that_failed_and_was_compensated_does_not_run_its_completed_agents_again() {
        AtomicBoolean failing = new AtomicBoolean(true);
        List<String> effects = new CopyOnWriteArrayList<>();
        Object withdraw = AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    runs.add("withdraw");
                    effects.add("withdrawn");
                    ((DefaultAgenticScope) scope)
                            .registerCompensableExecution(null, execution -> effects.remove("withdrawn"));
                    return "withdrawn";
                })
                .name("withdraw")
                .outputKey("withdrawal")
                .build();
        Object deposit = AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    if (failing.get()) {
                        throw new IllegalStateException("the bank is closed");
                    }
                    runs.add("deposit");
                    effects.add("deposited");
                    return "deposited";
                })
                .name("deposit")
                .outputKey("deposit")
                .build();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(withdraw, deposit)
                .outputKey("deposit")
                .compensateOnError(true)
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasRootCauseMessage("the bank is closed");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(effects).as("the withdrawal was compensated").isEmpty();
        assertThat(described(scope.checkpoints()))
                .containsExactly("1 CREATED", "2 AGENT_COMPLETED withdraw", "3 CALL_FAILED");
        failing.set(false);
        runs.clear();

        // into the failed call: the withdrawal is taken as done, while it was compensated
        scope.rollback(checkpointAfter(scope, "withdraw"));
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("deposited");
        assertThat(runs).containsExactly("deposit");
        assertThat(effects).containsExactly("deposited");

        // to before the agent whose tool was compensated: it runs again
        effects.clear();
        runs.clear();
        scope.rollback(1);
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("deposited");
        assertThat(runs).containsExactly("withdraw", "deposit");
        assertThat(effects).containsExactly("withdrawn", "deposited");
    }

    @Test
    void new_instance_of_the_system_loads_the_rolled_back_content() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        Workflow workflow = threeSteps(store);
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        scope.rollback(checkpointAfter(scope, "a"));
        runs.clear();

        Workflow restarted = threeSteps(store);

        assertThat(restarted.getAgenticScope(MEMORY_ID).hasState("b")).isFalse();
        assertThat(restarted.run(MEMORY_ID, "in")).isEqualTo("c(b(a(in)))");
        assertThat(runs).containsExactly("b", "c");
        assertThat(described(restarted.getAgenticScope(MEMORY_ID).checkpoints()))
                .endsWith("6 ROLLED_BACK", "7 AGENT_COMPLETED b", "8 AGENT_COMPLETED c", "9 CALL_ENDED");
    }

    @Test
    void agent_invocations_are_the_ones_of_the_checkpoint() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(scope.agentInvocations()).extracting(AgentInvocation::agentName).containsExactly("a", "b", "c");

        scope.rollback(checkpointAfter(scope, "a"));

        assertThat(scope.agentInvocations()).extracting(AgentInvocation::agentName).containsExactly("a");
    }

    @Test
    void listener_is_told_of_the_rollback_with_its_checkpoint() {
        List<String> notified = new CopyOnWriteArrayList<>();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("a", "input"), step("b", "a"))
                .outputKey("b")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .listener(new AgentListener() {
                    @Override
                    public void afterAgenticScopeRolledBack(AgenticScope agenticScope, AgenticScopeCheckpoint checkpoint) {
                        notified.add(agenticScope.memoryId() + " " + checkpoint.id() + " " + checkpoint.event() + " to "
                                + checkpoint.source().checkpointId() + ", b is "
                                + (agenticScope.hasState("b") ? "there" : "gone"));
                    }
                })
                .build();
        workflow.run(MEMORY_ID, "in");

        workflow.getAgenticScope(MEMORY_ID).rollback(2);

        assertThat(notified).containsExactly(MEMORY_ID + " 5 ROLLED_BACK to 2, b is gone");
    }

    @Test
    void every_listener_is_told_of_the_rollback_and_a_failing_one_does_not_fail_it() {
        List<String> notified = new CopyOnWriteArrayList<>();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("a", "input"), step("b", "a"))
                .outputKey("b")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .listener(new AgentListener() {
                    @Override
                    public void afterAgenticScopeRolledBack(AgenticScope agenticScope, AgenticScopeCheckpoint checkpoint) {
                        notified.add("failing");
                        throw new IllegalStateException("listener failed");
                    }
                })
                .listener(new AgentListener() {
                    @Override
                    public void afterAgenticScopeRolledBack(AgenticScope agenticScope, AgenticScopeCheckpoint checkpoint) {
                        notified.add("second " + checkpoint.event());
                    }
                })
                .build();
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        scope.rollback(checkpointAfter(scope, "a"));

        assertThat(notified).containsExactly("failing", "second ROLLED_BACK");
        assertThat(scope.hasState("b")).isFalse();
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("b(a(in))");
    }

    @Test
    void monitor_records_the_call_after_the_rollback_of_a_suspended_scope_as_a_new_execution() {
        AgentMonitor monitor = new AgentMonitor();
        Workflow workflow = approval(new InMemoryAgenticScopeStore(), monitor);
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(monitor.ongoingExecutionFor(MEMORY_ID).suspended()).isTrue();

        scope.rollback(1);

        assertThat(monitor.ongoingExecutionFor(MEMORY_ID)).isNull();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        scope.completePendingResponse("yes");
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("c(yes)");
        assertThat(monitor.successfulExecutionsFor(MEMORY_ID)).hasSize(1);
        assertThat(monitor.failedExecutionsFor(MEMORY_ID)).isEmpty();
        assertThat(runs).containsExactly("a", "human", "a", "human", "c");
    }

    @Test
    void checkpoint_requested_by_an_agent_is_named_and_a_rollback_to_it_runs_that_agent_again() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        step("a", "input"),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    runs.add("b");
                                    if (scope.checkpoints().stream().noneMatch(checkpoint -> checkpoint.event() == Event.NAMED)) {
                                        scope.checkpoint("inside b");
                                    }
                                    return "b(" + scope.readState("a") + ")";
                                })
                                .name("b")
                                .outputKey("b")
                                .build(),
                        step("c", "b"))
                .outputKey("c")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(described(scope.checkpoints()))
                .containsExactly(
                        "1 CREATED",
                        "2 AGENT_COMPLETED a",
                        "3 NAMED",
                        "4 AGENT_COMPLETED b",
                        "5 AGENT_COMPLETED c",
                        "6 CALL_ENDED");
        assertThat(scope.checkpoints().get(2).name()).isEqualTo("inside b");
        runs.clear();

        scope.rollback(3);

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("c(b(a(in)))");
        assertThat(runs).containsExactly("b", "c");
    }

    @Test
    void checkpoint_requested_between_two_calls_saves_an_edit() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        Workflow workflow = threeSteps(store);
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        scope.writeState("note", "edited");
        AgenticScopeCheckpoint checkpoint = scope.checkpoint("with a note");

        assertThat(checkpoint.id()).isEqualTo(6);
        assertThat(checkpoint.event()).isEqualTo(Event.NAMED);
        assertThat(checkpoint.name()).isEqualTo("with a note");
        assertThat(checkpoint.source()).isNull();
        assertThat(scope.checkpoints()).last().isEqualTo(checkpoint);
        assertThat(threeSteps(store).getAgenticScope(MEMORY_ID).readState("note")).isEqualTo("edited");
    }

    @Test
    void two_checkpoints_can_have_the_same_name_and_a_name_is_required() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        AgenticScopeCheckpoint first = scope.checkpoint("same");
        AgenticScopeCheckpoint second = scope.checkpoint("same");

        assertThat(first.id()).isNotEqualTo(second.id());
        assertThat(scope.checkpoints()).filteredOn(checkpoint -> "same".equals(checkpoint.name())).hasSize(2);
        assertThatThrownBy(() -> scope.checkpoint(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot be null or blank");
        assertThatThrownBy(() -> scope.checkpoint(" "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot be null or blank");
    }

    @Test
    void asynchronous_agent_running_at_the_checkpoint_is_invoked_again_by_the_call_after_the_rollback() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    runs.add("late");
                                    try {
                                        release.await();
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                    return "late-done";
                                })
                                .name("late")
                                .outputKey("late")
                                .async(true)
                                .build(),
                        step("b", "input"))
                .outputKey("b")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        // the checkpoint of b was taken while the asynchronous agent was running
        long whileRunning = checkpointAfter(scope, "b");
        release.countDown();
        await().atMost(10, SECONDS)
                .until(() -> scope.checkpoints().stream().anyMatch(checkpoint -> checkpoint.event() == Event.ASYNC_COMPLETED));
        // the asynchronous agent runs on its own thread, so it can start after b
        assertThat(runs).containsExactlyInAnyOrder("late", "b");

        scope.rollback(whileRunning);

        assertThat(scope.hasState("late")).isFalse();
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("b(in)");
        await().atMost(10, SECONDS).until(() -> "late-done".equals(scope.readState("late")));
        assertThat(runs).containsExactlyInAnyOrder("late", "b", "late");
    }
}
