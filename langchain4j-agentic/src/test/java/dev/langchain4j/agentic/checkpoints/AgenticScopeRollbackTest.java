package dev.langchain4j.agentic.checkpoints;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.internal.PendingResponse;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.observability.AgentInvocationError;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.observability.AgentResponse;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgentInvocation;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.agentic.workflow.impl.SequentialPlanner;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
        return scope.history().stream()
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
    void rollback_is_refused_while_the_call_waits_for_a_pending_response_before_it_returns() throws Exception {
        PendingResponse<String> approval = new PendingResponse<>("approval");
        AtomicReference<AgenticScope> scopeOfTheCall = new AtomicReference<>();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(AgenticServices.humanInTheLoopBuilder()
                        .description("Requests an approval")
                        .outputKey("approval")
                        .responseProvider(scope -> {
                            scopeOfTheCall.set(scope);
                            return approval;
                        })
                        .build())
                .output(scope -> "done")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        AtomicReference<String> result = new AtomicReference<>();
        Thread caller = new Thread(() -> result.set(workflow.run(MEMORY_ID, "one")));
        caller.setDaemon(true);
        caller.start();
        try {
            await().atMost(5, SECONDS).until(() -> caller.getState() == Thread.State.WAITING
                    && Arrays.stream(caller.getStackTrace())
                            .anyMatch(frame -> frame.getMethodName().equals("rootCallEnded")));
            AgenticScope scope = scopeOfTheCall.get();
            long afterTheRequest = scope.history().stream()
                    .filter(checkpoint -> checkpoint.event() == Event.AGENT_COMPLETED)
                    .findFirst()
                    .orElseThrow()
                    .id();

            assertThatThrownBy(() -> scope.rollback(afterTheRequest))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("while a call of the root agent is running on it");

            approval.complete("yes");
            caller.join(5_000);
            assertThat(result.get()).isEqualTo("done");
            scope.rollback(afterTheRequest);
        } finally {
            approval.complete("cleanup");
            caller.join(5_000);
        }
    }

    @Test
    void rollback_is_refused_while_one_of_two_overlapping_calls_is_still_running() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                            if ("slow".equals(scope.readState("input"))) {
                                started.countDown();
                                try {
                                    release.await();
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                            return "a";
                        })
                        .name("a")
                        .outputKey("a")
                        .build())
                .outputKey("a")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        CompletableFuture<String> slowCall = CompletableFuture.supplyAsync(() -> workflow.run(MEMORY_ID, "slow"));
        assertThat(started.await(5, SECONDS)).isTrue();
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        // a call made while another one is running ends first, and the scope is still not idle
        workflow.run(MEMORY_ID, "fast");

        assertThatThrownBy(() -> scope.rollback(1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("while a call of the root agent is running on it");

        release.countDown();
        assertThat(slowCall.get(5, SECONDS)).isEqualTo("a");
        scope.rollback(1);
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
        long endOfTheFirstCall = scope.history().stream()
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
        long middle = scope.history().stream()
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
        long firstIteration = scope.history().stream()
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

        scope.rollback(3);

        assertThat(described(scope.history()))
                .containsExactly(
                        "1 CREATED",
                        "2 CALL_STARTED",
                        "3 AGENT_COMPLETED a",
                        "4 AGENT_COMPLETED b",
                        "5 AGENT_COMPLETED c",
                        "6 CALL_ENDED",
                        "7 ROLLED_BACK");
        assertThat(scope.history().get(6).source())
                .isEqualTo(AgenticScopeCheckpoint.Source.from(MEMORY_ID, 3));
        assertThat(scope.hasState("c")).isFalse();

        // the checkpoint taken before the rollback is still there to go back to
        scope.rollback(6);

        assertThat(scope.readState("c")).isEqualTo("c(b(a(in)))");
        assertThat(scope.history()).last().satisfies(checkpoint -> {
            assertThat(checkpoint.id()).isEqualTo(8);
            assertThat(checkpoint.event()).isEqualTo(Event.ROLLED_BACK);
            assertThat(checkpoint.source()).isEqualTo(AgenticScopeCheckpoint.Source.from(MEMORY_ID, 6));
        });
    }

    @Test
    void checkpoints_are_listed_from_the_newest_without_the_steps_that_a_rollback_discarded() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(described(scope.checkpoints()))
                .containsExactly(
                        "6 CALL_ENDED",
                        "5 AGENT_COMPLETED c",
                        "4 AGENT_COMPLETED b",
                        "3 AGENT_COMPLETED a",
                        "2 CALL_STARTED",
                        "1 CREATED");

        scope.rollback(3);
        assertThat(described(scope.checkpoints()))
                .containsExactly("7 ROLLED_BACK", "3 AGENT_COMPLETED a", "2 CALL_STARTED", "1 CREATED");

        workflow.run(MEMORY_ID, "in");
        assertThat(described(scope.checkpoints()))
                .containsExactly(
                        "10 CALL_ENDED",
                        "9 AGENT_COMPLETED c",
                        "8 AGENT_COMPLETED b",
                        "7 ROLLED_BACK",
                        "3 AGENT_COMPLETED a",
                        "2 CALL_STARTED",
                        "1 CREATED");
        assertThat(scope.history())
                .extracting(AgenticScopeCheckpoint::id)
                .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);

        // undoing the rollback gives the discarded steps back, and discards the ones that followed it
        scope.rollback(6);
        assertThat(described(scope.checkpoints()))
                .containsExactly(
                        "11 ROLLED_BACK",
                        "6 CALL_ENDED",
                        "5 AGENT_COMPLETED c",
                        "4 AGENT_COMPLETED b",
                        "3 AGENT_COMPLETED a",
                        "2 CALL_STARTED",
                        "1 CREATED");

        // also through another rollback: what led to it is what led to its source
        scope.rollback(8);
        assertThat(described(scope.checkpoints()))
                .containsExactly(
                        "12 ROLLED_BACK",
                        "8 AGENT_COMPLETED b",
                        "7 ROLLED_BACK",
                        "3 AGENT_COMPLETED a",
                        "2 CALL_STARTED",
                        "1 CREATED");
    }

    @Test
    void end_of_the_previous_call_is_never_the_one_of_a_discarded_call() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "one");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        for (String second : List.of("two", "another two", "yet another two")) {
            assertThat(workflow.run(MEMORY_ID, second)).isEqualTo("c(b(a(" + second + ")))");

            scope.rollback(scope.checkpoints().stream()
                    .filter(checkpoint -> checkpoint.event() == Event.CALL_ENDED)
                    .skip(1)
                    .findFirst()
                    .orElseThrow()
                    .id());

            assertThat(scope.readState("c")).isEqualTo("c(b(a(one)))");
        }
    }

    @Test
    void discarded_steps_are_not_listed_also_when_the_store_discarded_the_checkpoint_rolled_back_to() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore(5));
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        scope.rollback(4);
        assertThat(described(scope.checkpoints()))
                .containsExactly("7 ROLLED_BACK", "4 AGENT_COMPLETED b", "2 CALL_STARTED", "1 CREATED");

        workflow.run(MEMORY_ID, "in");

        assertThat(described(scope.history()))
                .containsExactly("1 CREATED", "2 CALL_STARTED", "6 CALL_ENDED", "7 ROLLED_BACK", "9 CALL_ENDED");
        assertThat(described(scope.checkpoints()))
                .containsExactly("9 CALL_ENDED", "7 ROLLED_BACK", "2 CALL_STARTED", "1 CREATED");
    }

    @Test
    void discarded_named_checkpoint_is_not_listed_again_when_the_store_is_full() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore(3));
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        long kept = scope.checkpoint("n1").id();
        long discarded = scope.checkpoint("n2").id();
        scope.rollback(kept);

        for (String name : List.of("n3", "n4", "n5", "n6")) {
            scope.checkpoint(name);

            assertThat(scope.history()).hasSize(3);
            assertThat(scope.checkpoints())
                    .extracting(AgenticScopeCheckpoint::id)
                    .doesNotContain(discarded);
        }
        assertThat(scope.history())
                .extracting(AgenticScopeCheckpoint::name)
                .containsExactly("n4", "n5", "n6");
    }

    @Test
    void rollback_to_a_checkpoint_that_does_not_exist_is_refused_and_changes_nothing() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        assertThatThrownBy(() -> scope.rollback(42))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("has no checkpoint with id 42")
                .hasMessageContaining("[1, 2, 3, 4, 5, 6]");

        assertThat(scope.readState("c")).isEqualTo("c(b(a(in)))");
        assertThat(scope.history()).hasSize(6);
    }

    @Test
    void rollback_to_a_checkpoint_that_the_store_discarded_is_refused() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore(3));
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(scope.history()).extracting(AgenticScopeCheckpoint::id).doesNotContain(3L);

        assertThatThrownBy(() -> scope.rollback(3))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("has no checkpoint with id 3");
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
        assertThat(workflow.getAgenticScope(MEMORY_ID).history())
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

    /** What the tools of the agents did outside the scope, and was not compensated. */
    private final List<String> effects = new CopyOnWriteArrayList<>();

    private final AtomicBoolean failing = new AtomicBoolean(true);

    /** An agent that calls a tool having a compensating action, as an AI agent of a system that compensates does. */
    private Object stepWithTool(String name) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    runs.add(name);
                    effects.add(name);
                    ((DefaultAgenticScope) scope).registerCompensableExecution(null, execution -> effects.remove(name));
                    return name;
                })
                .name(name)
                .outputKey(name)
                .build();
    }

    /** An agent that fails for as long as the test is {@link #failing}. */
    private Object failingStep(String name) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    if (failing.get()) {
                        throw new IllegalStateException("the bank is closed");
                    }
                    runs.add(name);
                    return name;
                })
                .name(name)
                .outputKey(name)
                .build();
    }

    private static Workflow compensating(AgenticScopeStore store, String outputKey, Object... agents) {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(agents)
                .outputKey(outputKey)
                .compensateOnError(true)
                .agenticScopeStore(store)
                .build();
    }

    private Workflow transfer(AgenticScopeStore store) {
        return compensating(
                store,
                "deposit",
                step("check", "input"),
                stepWithTool("withdraw"),
                step("notify", "withdraw"),
                failingStep("deposit"));
    }

    private static void assertRollbackRefused(AgenticScope scope, long checkpointId) {
        List<AgenticScopeCheckpoint> history = scope.history();
        assertThatThrownBy(() -> scope.rollback(checkpointId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot roll back the AgenticScope '" + MEMORY_ID + "' to its checkpoint "
                        + checkpointId + ":")
                .hasMessageContaining("compensated");
        assertThat(scope.history()).as("nothing changed").isEqualTo(history);
    }

    /**
     * The tools of the agents of the failed call were compensated, and a call resumed from a checkpoint holding the
     * results of those agents would not invoke them again: only the checkpoints from before them are left.
     */
    @Test
    void rollback_to_a_checkpoint_holding_the_result_of_an_agent_whose_tool_was_compensated_is_refused() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        Workflow workflow = transfer(store);

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasRootCauseMessage("the bank is closed");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(effects).as("the withdrawal was compensated").isEmpty();
        assertThat(described(scope.history()))
                .containsExactly(
                        "1 CREATED",
                        "2 CALL_STARTED",
                        "3 AGENT_COMPLETED check",
                        "4 AGENT_COMPLETED withdraw",
                        "5 AGENT_COMPLETED notify",
                        "6 CALL_FAILED");
        assertThat(scope.history())
                .extracting(AgenticScopeCheckpoint::compensatedSince)
                .containsExactly(null, null, null, null, null, 3L);
        assertThat(described(scope.checkpoints()))
                .containsExactly("6 CALL_FAILED", "3 AGENT_COMPLETED check", "2 CALL_STARTED", "1 CREATED");
        assertThat(lastGoodStep(scope)).isEqualTo(3);

        assertRollbackRefused(scope, 4);
        assertRollbackRefused(scope, 5);
        assertThat(scope.readState("withdraw")).isEqualTo("withdraw");
        assertRollbackRefused(transfer(store).getAgenticScope(MEMORY_ID), 4);

        // the last good step: the agent whose tool was compensated runs again, and the one before it does not
        failing.set(false);
        runs.clear();
        scope.rollback(3);
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("deposit");
        assertThat(runs).containsExactly("withdraw", "notify", "deposit");
        assertThat(effects).containsExactly("withdraw");

        // the call that went well can be gone back to, the failed one still cannot
        assertRollbackRefused(scope, 5);
        scope.rollback(checkpointAfter(scope, "notify"));
        runs.clear();
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("deposit");
        assertThat(runs).containsExactly("deposit");
    }

    /** The checkpoint listed right after the one of the failure, as in the tutorial. */
    private static long lastGoodStep(AgenticScope scope) {
        return scope.checkpoints().stream()
                .dropWhile(checkpoint -> checkpoint.event() != Event.CALL_FAILED)
                .skip(1)
                .findFirst()
                .orElseThrow()
                .id();
    }

    /** A call is saved when it starts, before its first agent: this is where a call that kept nothing goes back to. */
    @Test
    void last_good_step_is_the_start_of_the_failed_call_when_its_first_agent_was_compensated() {
        Workflow workflow = compensating(
                new InMemoryAgenticScopeStore(), "deposit", stepWithTool("withdraw"), failingStep("deposit"));
        failing.set(false);
        workflow.run(MEMORY_ID, "first");
        failing.set(true);
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "second")).hasRootCauseMessage("the bank is closed");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(described(scope.checkpoints()))
                .containsExactly(
                        "8 CALL_FAILED",
                        "6 CALL_STARTED",
                        "5 CALL_ENDED",
                        "4 AGENT_COMPLETED deposit",
                        "3 AGENT_COMPLETED withdraw",
                        "2 CALL_STARTED",
                        "1 CREATED");
        failing.set(false);
        runs.clear();

        assertThat(lastGoodStep(scope)).isEqualTo(6);
        scope.rollback(6);

        // the call that failed starts over, with the inputs it had
        assertThat(scope.readState("input")).isEqualTo("second");
        assertThat(scope.resume(String.class)).isEqualTo("deposit");
        assertThat(runs).containsExactly("withdraw", "deposit");
    }

    @Test
    void rollback_to_where_a_compensated_call_failed_starts_a_new_call() {
        Workflow workflow = transfer(new InMemoryAgenticScopeStore());
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasRootCauseMessage("the bank is closed");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        failing.set(false);
        runs.clear();

        scope.rollback(6);

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("deposit");
        assertThat(runs).containsExactly("check", "withdraw", "notify", "deposit");
    }

    /** A store that fails to save for as long as it is down. */
    private static class StoreThatCanBeDown extends InMemoryAgenticScopeStore {

        private final AtomicBoolean down = new AtomicBoolean();

        @Override
        public void saveCheckpoint(
                AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope) {
            if (down.get()) {
                throw new IllegalStateException("the database is down");
            }
            super.saveCheckpoint(key, checkpoint, agenticScope);
        }
    }

    /** The transfer of a bank whose database goes down when the deposit fails, so that the failure is not saved. */
    private Workflow transferWhoseFailureIsNotSaved(StoreThatCanBeDown store) {
        Object deposit = AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    if (failing.get()) {
                        store.down.set(true);
                        throw new IllegalStateException("the bank is closed");
                    }
                    runs.add("deposit");
                    return "deposit";
                })
                .name("deposit")
                .outputKey("deposit")
                .build();
        Workflow workflow = compensating(
                store, "deposit", step("check", "input"), stepWithTool("withdraw"), step("notify", "withdraw"), deposit);
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(IllegalStateException.class);
        assertThat(effects).as("the withdrawal was compensated").isEmpty();
        assertThat(store.checkpoints(new AgenticScopeKey(Workflow.class.getName(), MEMORY_ID)))
                .extracting(AgenticScopeCheckpoint::event)
                .doesNotContain(Event.CALL_FAILED);
        store.down.set(false);
        failing.set(false);
        runs.clear();
        return workflow;
    }

    /**
     * Without the checkpoint of the failure nothing tells that the tools were compensated, so the scope saves it as
     * soon as its store takes it, before its history is read.
     */
    @Test
    void compensated_call_whose_failure_could_not_be_saved_is_refused_once_the_store_is_back() {
        Workflow workflow = transferWhoseFailureIsNotSaved(new StoreThatCanBeDown());
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        // the id 6 went with the save that failed
        assertThat(described(scope.checkpoints()))
                .containsExactly("7 CALL_FAILED", "3 AGENT_COMPLETED check", "2 CALL_STARTED", "1 CREATED");
        assertThat(scope.history()).extracting(AgenticScopeCheckpoint::compensatedSince).last().isEqualTo(3L);
        assertRollbackRefused(scope, 4);
        assertThat(described(scope.history())).as("saved once").filteredOn(c -> c.endsWith("CALL_FAILED")).hasSize(1);
    }

    @Test
    void rollback_into_a_compensated_call_whose_failure_could_not_be_saved_is_refused() {
        Workflow workflow = transferWhoseFailureIsNotSaved(new StoreThatCanBeDown());

        assertRollbackRefused(workflow.getAgenticScope(MEMORY_ID), 4);
    }

    @Test
    void next_call_saves_the_failure_of_a_compensated_call_that_could_not_be_saved() {
        Workflow workflow = transferWhoseFailureIsNotSaved(new StoreThatCanBeDown());

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("deposit");

        assertThat(runs).containsExactly("check", "withdraw", "notify", "deposit");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(described(scope.history())).contains("7 CALL_FAILED", "8 CALL_STARTED", "9 AGENT_COMPLETED check");
        assertRollbackRefused(scope, 4);
    }

    /**
     * The failure is told apart as not saved only once its save failed: while it is being saved, another thread
     * reading the history must not take it for one to save itself.
     */
    @Test
    void history_read_while_the_failure_of_a_compensated_call_is_being_saved_does_not_save_it_again()
            throws Exception {
        CountDownLatch savingTheFailure = new CountDownLatch(1);
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore() {
            @Override
            public void saveCheckpoint(
                    AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope) {
                if (checkpoint.event() == Event.CALL_FAILED) {
                    savingTheFailure.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                super.saveCheckpoint(key, checkpoint, agenticScope);
            }
        };
        Workflow workflow = transfer(store);
        CompletableFuture<Void> call = CompletableFuture.runAsync(() -> workflow.run(MEMORY_ID, "in"));
        assertThat(savingTheFailure.await(5, SECONDS)).isTrue();
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        assertThat(CompletableFuture.supplyAsync(() -> described(scope.history())))
                .succeedsWithin(5, SECONDS)
                .isEqualTo(List.of(
                        "1 CREATED",
                        "2 CALL_STARTED",
                        "3 AGENT_COMPLETED check",
                        "4 AGENT_COMPLETED withdraw",
                        "5 AGENT_COMPLETED notify"));

        release.countDown();
        assertThat(call).failsWithin(5, SECONDS);
        assertThat(described(scope.history())).filteredOn(c -> c.endsWith("CALL_FAILED")).containsExactly("6 CALL_FAILED");
    }

    @Test
    void fork_of_a_checkpoint_holding_the_result_of_an_agent_whose_tool_was_compensated_is_refused() {
        Workflow workflow = transfer(new InMemoryAgenticScopeStore());
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasRootCauseMessage("the bank is closed");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        assertThatThrownBy(() -> scope.fork(4, "fork"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot fork the AgenticScope '" + MEMORY_ID + "' from its checkpoint 4:")
                .hasMessageContaining("compensated");
        assertThat(workflow.getAgenticScope("fork")).isNull();

        failing.set(false);
        runs.clear();
        scope.fork(3, "fork");
        assertThat(workflow.run("fork", "in")).isEqualTo("deposit");
        assertThat(runs).containsExactly("withdraw", "notify", "deposit");
    }

    @Test
    void rollback_into_a_call_that_failed_without_compensating_any_tool_is_not_refused() {
        Workflow workflow = compensating(
                new InMemoryAgenticScopeStore(), "deposit", step("check", "input"), failingStep("deposit"));
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasRootCauseMessage("the bank is closed");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(last(scope, Event.CALL_FAILED, null).compensatedSince()).isNull();
        assertThat(lastGoodStep(scope)).isEqualTo(checkpointAfter(scope, "check"));
        failing.set(false);
        runs.clear();

        scope.rollback(checkpointAfter(scope, "check"));

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("deposit");
        assertThat(runs).containsExactly("deposit");
    }

    /**
     * A failing tool compensates at once, and the call can go on and fail later, or compensate again: what counts
     * is the first tool that was compensated.
     */
    @Test
    void tools_compensated_before_the_failure_of_the_call_count_too() {
        Object failingTool = AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    ((DefaultAgenticScope) scope).compensateAll();
                    return "told of the error of its tool";
                })
                .name("failingTool")
                .outputKey("failingTool")
                .build();
        Workflow workflow = compensating(
                new InMemoryAgenticScopeStore(),
                "deposit",
                stepWithTool("withdraw"),
                failingTool,
                stepWithTool("refund"),
                failingStep("deposit"));
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasRootCauseMessage("the bank is closed");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        assertThat(last(scope, Event.CALL_FAILED, null).compensatedSince()).isEqualTo(2);
        assertRollbackRefused(scope, checkpointAfter(scope, "withdraw"));
        assertRollbackRefused(scope, checkpointAfter(scope, "failingTool"));
        assertRollbackRefused(scope, checkpointAfter(scope, "refund"));

        // each call has its own, which is where it started
        long firstFailure = last(scope, Event.CALL_FAILED, null).id();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasRootCauseMessage("the bank is closed");
        assertThat(last(scope, Event.CALL_FAILED, null).compensatedSince()).isEqualTo(firstFailure + 1);
    }

    /** An agent whose tool fails, which compensates the tools called before it, and that goes on as told of the error. */
    private Object stepWithFailingTool(String name) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    runs.add(name);
                    ((DefaultAgenticScope) scope).compensateAll();
                    return "told of the error of its tool";
                })
                .name(name)
                .outputKey(name)
                .build();
    }

    /**
     * A call that went on after one of its tools failed, and compensated the others, holds the results of agents
     * whose tools were undone as one that failed does, however it ended.
     */
    @Test
    void rollback_into_a_call_that_compensated_its_tools_and_ended_with_a_result_is_refused() {
        Workflow workflow = compensating(
                new InMemoryAgenticScopeStore(),
                "notify",
                stepWithTool("withdraw"),
                stepWithFailingTool("deposit"),
                step("notify", "deposit"));
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(effects).as("the withdrawal was compensated").isEmpty();

        assertThat(last(scope, Event.CALL_ENDED, null).compensatedSince()).isEqualTo(2);
        assertThat(described(scope.checkpoints())).containsExactly("6 CALL_ENDED", "2 CALL_STARTED", "1 CREATED");
        assertRollbackRefused(scope, checkpointAfter(scope, "withdraw"));
        assertRollbackRefused(scope, checkpointAfter(scope, "deposit"));
        assertRollbackRefused(scope, checkpointAfter(scope, "notify"));
        assertThatThrownBy(() -> scope.rollback(checkpointAfter(scope, "withdraw")))
                .hasMessageContaining("the call that it belongs to ended, at the checkpoint 6,")
                .hasMessageContaining(
                        "Use the checkpoint 2, saved before those tools were called, or the checkpoint 6, to start");
        assertThatThrownBy(() -> scope.fork(checkpointAfter(scope, "withdraw"), "fork"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("compensated");
        runs.clear();

        scope.rollback(1);

        workflow.run(MEMORY_ID, "in");
        assertThat(runs).containsExactly("withdraw", "deposit", "notify");
    }

    /** As the failure of a call that compensated is: nothing else tells that its checkpoints cannot be gone back to. */
    @Test
    void compensated_call_whose_end_could_not_be_saved_is_refused_once_the_store_is_back() {
        AtomicBoolean down = new AtomicBoolean(true);
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore() {
            @Override
            public void saveCheckpoint(
                    AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope) {
                if (down.get() && checkpoint.event() == Event.CALL_ENDED) {
                    throw new IllegalStateException("the database is down");
                }
                super.saveCheckpoint(key, checkpoint, agenticScope);
            }
        };
        Workflow workflow = compensating(store, "deposit", stepWithTool("withdraw"), stepWithFailingTool("deposit"));
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasMessage("the database is down");
        down.set(false);
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        // the id 5 went with the save that failed
        assertThat(described(scope.checkpoints())).containsExactly("6 CALL_ENDED", "2 CALL_STARTED", "1 CREATED");
        assertThat(last(scope, Event.CALL_ENDED, null).compensatedSince()).isEqualTo(2);
        assertRollbackRefused(scope, checkpointAfter(scope, "withdraw"));
        assertThat(described(scope.history())).as("saved once").filteredOn(c -> c.endsWith("CALL_ENDED")).hasSize(1);
    }

    /**
     * What the listener of the root agent sees when the call is over: the checkpoints it lists, and what happens
     * when it forks the one saved after the withdrawal.
     */
    private AgentListener forkingTheWithdrawalWhenTheCallIsOver(List<Object> seen) {
        return new AgentListener() {
            @Override
            public void afterAgentInvocation(AgentResponse agentResponse) {
                fork(agentResponse.agenticScope());
            }

            @Override
            public void onAgentInvocationError(AgentInvocationError agentInvocationError) {
                fork(agentInvocationError.agenticScope());
            }

            private void fork(AgenticScope scope) {
                seen.add(described(scope.checkpoints()));
                try {
                    scope.fork(checkpointAfter(scope, "withdraw"), "fork");
                    seen.add("forked");
                } catch (RuntimeException e) {
                    seen.add(e);
                }
            }
        };
    }

    private static void assertForkOfTheWithdrawalRefused(List<Object> seen, Workflow workflow) {
        assertThat(seen).hasSize(2);
        assertThat(seen.get(0)).isEqualTo(List.of("3 AGENT_COMPLETED check", "2 CALL_STARTED", "1 CREATED"));
        assertThat(seen.get(1))
                .asInstanceOf(InstanceOfAssertFactories.THROWABLE)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot fork the AgenticScope '" + MEMORY_ID + "' from its checkpoint 4:")
                .hasMessageContaining("compensated")
                .hasMessageContaining("Use the checkpoint 3, saved before those tools were called");
        assertThat(workflow.getAgenticScope("fork")).isNull();
    }

    /**
     * The listener of the root agent is told of the failure once the tools were compensated and before the failure
     * is saved: the scope itself refuses what the checkpoint of the failure will.
     */
    @Test
    void fork_made_by_the_listener_of_a_call_that_failed_after_compensating_its_tools_is_refused() {
        List<Object> seen = new CopyOnWriteArrayList<>();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("check", "input"), stepWithTool("withdraw"), failingStep("deposit"))
                .outputKey("deposit")
                .compensateOnError(true)
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .listener(forkingTheWithdrawalWhenTheCallIsOver(seen))
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasRootCauseMessage("the bank is closed");

        assertForkOfTheWithdrawalRefused(seen, workflow);
    }

    @Test
    void fork_made_by_the_listener_of_a_call_that_ended_with_a_result_after_compensating_its_tools_is_refused() {
        List<Object> seen = new CopyOnWriteArrayList<>();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("check", "input"), stepWithTool("withdraw"), stepWithFailingTool("deposit"))
                .outputKey("deposit")
                .compensateOnError(true)
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .listener(forkingTheWithdrawalWhenTheCallIsOver(seen))
                .build();

        workflow.run(MEMORY_ID, "in");

        assertForkOfTheWithdrawalRefused(seen, workflow);
    }

    /** A call that compensated nothing refuses nothing while it runs either. */
    @Test
    void fork_made_by_the_listener_of_a_call_that_compensated_nothing_is_not_refused() {
        List<Object> seen = new CopyOnWriteArrayList<>();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("check", "input"), stepWithTool("withdraw"))
                .outputKey("withdraw")
                .compensateOnError(true)
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .listener(forkingTheWithdrawalWhenTheCallIsOver(seen))
                .build();

        workflow.run(MEMORY_ID, "in");

        assertThat(seen)
                .containsExactly(
                        List.of("4 AGENT_COMPLETED withdraw", "3 AGENT_COMPLETED check", "2 CALL_STARTED", "1 CREATED"),
                        "forked");
        assertThat(workflow.getAgenticScope("fork")).isNotNull();
    }

    /** A checkpoint asked for before the call that failed is not one of that call, also when nothing else tells it. */
    @Test
    void named_checkpoint_is_refused_only_when_it_holds_the_result_of_a_compensated_agent() {
        Object naming = AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    scope.checkpoint("after the withdrawal");
                    return "named";
                })
                .name("naming")
                .outputKey("naming")
                .build();
        Workflow workflow = compensating(
                new InMemoryAgenticScopeStore(), "deposit", stepWithTool("withdraw"), naming, failingStep("deposit"));
        failing.set(false);
        workflow.run(MEMORY_ID, "first");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        long betweenTheCalls = scope.checkpoint("between the calls").id();
        failing.set(true);
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "second")).hasRootCauseMessage("the bank is closed");

        assertRollbackRefused(scope, last(scope, Event.NAMED, null).id());

        scope.rollback(betweenTheCalls);
        failing.set(false);
        runs.clear();
        assertThat(workflow.run(MEMORY_ID, "second")).isEqualTo("deposit");
        assertThat(runs).containsExactly("withdraw", "deposit");
    }

    @Test
    void named_checkpoint_of_a_compensated_call_is_refused_also_when_the_store_is_full() {
        Object naming = AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    scope.checkpoint("after the withdrawal");
                    return "named";
                })
                .name("naming")
                .outputKey("naming")
                .build();
        Workflow workflow = compensating(
                new InMemoryAgenticScopeStore(3), "deposit", stepWithTool("withdraw"), naming, failingStep("deposit"));
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasRootCauseMessage("the bank is closed");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        long named = last(scope, Event.NAMED, null).id();

        scope.checkpoint("after the failure");
        assertRollbackRefused(scope, named);

        scope.checkpoint("later");
        assertThat(scope.history()).extracting(AgenticScopeCheckpoint::id).doesNotContain(named);
    }

    /**
     * A scope saved by a store that did not keep checkpoints has none when it is loaded, so the first agent that a
     * call resumed on it invokes can call a tool before there is one. A call that starts has the checkpoint of its
     * start.
     */
    @Test
    void whole_call_is_refused_when_the_scope_had_no_checkpoint_before_the_compensated_tools() {
        // the copies that a store keeping no checkpoints was given: when the scope was created, then when its call
        // started, which is where the call was interrupted
        List<String> savedWithoutCheckpoints = new CopyOnWriteArrayList<>();
        JsonInMemoryAgenticScopeStore withoutCheckpoints = new JsonInMemoryAgenticScopeStore() {
            @Override
            public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
                savedWithoutCheckpoints.add(AgenticScopeSerializer.toJson(agenticScope));
                return super.save(key, agenticScope);
            }
        };
        failing.set(false);
        compensating(withoutCheckpoints, "deposit", stepWithTool("withdraw"), failingStep("deposit"))
                .run(MEMORY_ID, "first");
        effects.clear();
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        store.save(
                new AgenticScopeKey(Workflow.class.getName(), MEMORY_ID),
                AgenticScopeSerializer.fromJson(savedWithoutCheckpoints.get(1)));
        Workflow workflow = compensating(
                store, "deposit", stepWithTool("withdraw"), step("notify", "withdraw"), failingStep("deposit"));
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(scope.history()).isEmpty();
        failing.set(true);

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "second")).hasRootCauseMessage("the bank is closed");

        assertThat(described(scope.history()))
                .containsExactly("1 AGENT_COMPLETED withdraw", "2 AGENT_COMPLETED notify", "3 CALL_FAILED");
        assertThat(last(scope, Event.CALL_FAILED, null).compensatedSince()).isZero();
        assertThat(described(scope.checkpoints())).containsExactly("3 CALL_FAILED");
        assertRollbackRefused(scope, 1);
        assertRollbackRefused(scope, 2);
        assertThatThrownBy(() -> scope.rollback(1))
                .hasMessageContaining("Use the checkpoint 3 to start a new call.")
                .hasMessageNotContaining("checkpoint 0");

        scope.rollback(3);
        failing.set(false);
        runs.clear();
        assertThat(workflow.run(MEMORY_ID, "second")).isEqualTo("deposit");
        assertThat(runs).containsExactly("withdraw", "notify", "deposit");
        // the call that starts has a checkpoint of its own to go back to
        assertThat(described(scope.history())).contains("5 CALL_STARTED");
    }

    @Test
    void refused_rollback_suggests_only_checkpoints_that_the_store_still_holds() {
        Workflow workflow = transfer(new InMemoryAgenticScopeStore());
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasRootCauseMessage("the bank is closed");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThatThrownBy(() -> scope.rollback(5))
                .hasMessageContaining("Use the checkpoint 3, saved before those tools were called, or the checkpoint 6,"
                        + " to start a new call.");

        Workflow limited = transfer(new InMemoryAgenticScopeStore(4));
        assertThatThrownBy(() -> limited.run(MEMORY_ID, "in")).hasRootCauseMessage("the bank is closed");
        AgenticScope limitedScope = limited.getAgenticScope(MEMORY_ID);
        assertThat(limitedScope.history())
                .extracting(AgenticScopeCheckpoint::id)
                .containsExactly(1L, 2L, 5L, 6L);
        assertThatThrownBy(() -> limitedScope.rollback(5))
                .hasMessageContaining("Use the checkpoint 6 to start a new call.")
                .hasMessageNotContaining("checkpoint 3");
    }

    /** The tools called before a suspension are not compensated by a failure after it, so their effects are there. */
    @Test
    void tools_called_before_a_suspension_are_not_compensated_and_its_checkpoints_can_be_rolled_back_to() {
        Workflow workflow = compensating(
                new InMemoryAgenticScopeStore(),
                "deposit",
                stepWithTool("withdraw"),
                humanStep(),
                stepWithTool("convert"),
                failingStep("deposit"));
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        scope.completePendingResponse("approval", "yes");
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasRootCauseMessage("the bank is closed");
        assertThat(effects).as("only what was done after the suspension was undone").containsExactly("withdraw");

        assertRollbackRefused(scope, checkpointAfter(scope, "convert"));
        scope.rollback(checkpointAfter(scope, "withdraw"));
        scope.rollback(last(scope, Event.SUSPENDED, null).id());

        assertThat(scope.pendingResponseIds()).containsExactly("approval");
        scope.completePendingResponse("approval", "yes");
        failing.set(false);
        runs.clear();
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("deposit");
        assertThat(runs).containsExactly("convert", "deposit");
        assertThat(effects).containsExactly("withdraw", "convert");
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
        assertThat(described(restarted.getAgenticScope(MEMORY_ID).history()))
                .endsWith("7 ROLLED_BACK", "8 AGENT_COMPLETED b", "9 AGENT_COMPLETED c", "10 CALL_ENDED");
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

        workflow.getAgenticScope(MEMORY_ID).rollback(3);

        assertThat(notified).containsExactly(MEMORY_ID + " 6 ROLLED_BACK to 3, b is gone");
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
                                    if (scope.history().stream().noneMatch(checkpoint -> checkpoint.event() == Event.NAMED)) {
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
        assertThat(described(scope.history()))
                .containsExactly(
                        "1 CREATED",
                        "2 CALL_STARTED",
                        "3 AGENT_COMPLETED a",
                        "4 NAMED",
                        "5 AGENT_COMPLETED b",
                        "6 AGENT_COMPLETED c",
                        "7 CALL_ENDED");
        assertThat(scope.history().get(3).name()).isEqualTo("inside b");
        runs.clear();

        scope.rollback(4);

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

        assertThat(checkpoint.id()).isEqualTo(7);
        assertThat(checkpoint.event()).isEqualTo(Event.NAMED);
        assertThat(checkpoint.name()).isEqualTo("with a note");
        assertThat(checkpoint.source()).isNull();
        assertThat(scope.history()).last().isEqualTo(checkpoint);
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
        assertThat(scope.history()).filteredOn(checkpoint -> "same".equals(checkpoint.name())).hasSize(2);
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
                .until(() -> scope.history().stream().anyMatch(checkpoint -> checkpoint.event() == Event.ASYNC_COMPLETED));
        // the asynchronous agent runs on its own thread, so it can start after b
        assertThat(runs).containsExactlyInAnyOrder("late", "b");

        scope.rollback(whileRunning);

        assertThat(scope.hasState("late")).isFalse();
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("b(in)");
        await().atMost(10, SECONDS).until(() -> "late-done".equals(scope.readState("late")));
        assertThat(runs).containsExactlyInAnyOrder("late", "b", "late");
    }

    /** An asynchronous agent that does something with the agentic system once the call that submitted it is over. */
    private Workflow withAnAgentOutlivingTheCall(Consumer<AgenticScope> afterTheCall, AtomicReference<Throwable> failure) {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        step("a", "input"),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    try {
                                        release.await();
                                        afterTheCall.accept(scope);
                                    } catch (Exception e) {
                                        failure.set(e);
                                    }
                                    return "late-done";
                                })
                                .name("late")
                                .outputKey("late")
                                .async(true)
                                .build())
                .outputKey("a")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
    }

    @Test
    void asynchronous_agent_outliving_its_call_cannot_roll_its_scope_back() {
        AtomicReference<Throwable> refusal = new AtomicReference<>();
        Workflow workflow = withAnAgentOutlivingTheCall(scope -> scope.rollback(1), refusal);
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        release.countDown();

        await().atMost(10, SECONDS).until(() -> "late-done".equals(scope.state().get("late")));
        assertThat(refusal.get())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot roll back the AgenticScope '" + MEMORY_ID + "'")
                .hasMessageContaining("'late'");
        assertThat(scope.readState("a")).isEqualTo("a(in)");
        assertThat(scope.history()).extracting(AgenticScopeCheckpoint::event).doesNotContain(Event.ROLLED_BACK);

        // anybody else can, once the agent completed
        scope.rollback(1);
        assertThat(scope.hasState("a")).isFalse();
    }

    @Test
    void asynchronous_agent_outliving_its_call_cannot_call_the_system_on_its_own_scope() {
        AtomicReference<Throwable> refusal = new AtomicReference<>();
        AtomicReference<Workflow> workflow = new AtomicReference<>();
        workflow.set(withAnAgentOutlivingTheCall(scope -> workflow.get().run(MEMORY_ID, "again"), refusal));
        workflow.get().run(MEMORY_ID, "in");
        AgenticScope scope = workflow.get().getAgenticScope(MEMORY_ID);

        release.countDown();

        await().atMost(10, SECONDS).until(() -> "late-done".equals(scope.state().get("late")));
        assertThat(refusal.get())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot call the root agent on the AgenticScope '" + MEMORY_ID + "'")
                .hasMessageContaining("'late'");
        assertThat(workflow.get().run(MEMORY_ID, "next")).isEqualTo("a(next)");
    }

    @Test
    void asynchronous_agent_calling_the_system_on_its_own_scope_before_it_is_tracked_is_refused() {
        AtomicReference<Throwable> refusal = new AtomicReference<>();
        AtomicBoolean firstCall = new AtomicBoolean(true);
        CountDownLatch called = new CountDownLatch(1);
        AtomicReference<Workflow> workflow = new AtomicReference<>();
        workflow.set(AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        step("a", "input"),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    if (firstCall.getAndSet(false)) {
                                        try {
                                            workflow.get().run(MEMORY_ID, "again");
                                        } catch (Exception e) {
                                            refusal.set(e);
                                        } finally {
                                            called.countDown();
                                        }
                                    }
                                    return "late-done";
                                })
                                .name("late")
                                .outputKey("late")
                                .async(true)
                                .build())
                // the planner is told of the submission of the asynchronous agent before the scope tracks it as
                // running: the agent calls the system in between
                .planner(() -> new SequentialPlanner() {
                    @Override
                    public Action nextAction(PlanningContext planningContext) {
                        AgentInvocation previous = planningContext.previousAgentInvocation();
                        if (previous != null && "late".equals(previous.agentName())) {
                            try {
                                assertThat(called.await(10, SECONDS))
                                        .as("call of the agent over before the scope tracks it")
                                        .isTrue();
                            } catch (InterruptedException e) {
                                throw new IllegalStateException(e);
                            }
                        }
                        return super.nextAction(planningContext);
                    }
                })
                .outputKey("a")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build());

        assertThat(workflow.get().run(MEMORY_ID, "in")).isEqualTo("a(in)");

        assertThat(refusal.get())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot call the root agent on the AgenticScope '" + MEMORY_ID + "'")
                .hasMessageContaining("'late'");
        assertThat(runs).containsExactly("a");
    }

    /** The branch that the input names: "A", a system of two steps, or "B", a single one that can fail. */
    private Object branches(Predicate<AgenticScope> activationOfA) {
        var branchA = AgenticServices.sequenceBuilder()
                .name("branchA")
                .subAgents(step("a1", "branch"), step("a2", "branch"))
                .outputKey("out");
        if (activationOfA != null) {
            branchA.activationCondition(activationOfA);
        }
        return AgenticServices.conditionalBuilder()
                .subAgents(scope -> "A".equals(scope.readState("branch")), branchA.build())
                .subAgents(scope -> !"A".equals(scope.readState("branch")), AgenticServices.<Object>nonAiAgentBuilder(
                                scope -> {
                                    runs.add("b1");
                                    if ("failing B".equals(scope.readState("branch"))) {
                                        throw new IllegalStateException("the branch failed");
                                    }
                                    return "b1";
                                })
                        .name("b1")
                        .outputKey("out")
                        .build())
                .build();
    }

    public interface BranchingWorkflow extends AgenticScopeAccess {

        @Agent
        Object run(@MemoryId String memoryId, @V("branch") String branch);
    }

    private BranchingWorkflow branching(Object... agents) {
        return AgenticServices.sequenceBuilder(BranchingWorkflow.class)
                .subAgents(agents)
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"B", "failing B"})
    void nested_system_left_in_the_middle_by_a_rollback_starts_from_its_first_agent_in_a_later_call(String other) {
        BranchingWorkflow workflow = branching(branches(null));
        workflow.run(MEMORY_ID, "A");
        assertThat(runs).containsExactly("a1", "a2");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        // resumed inside the branch A with an input that takes the branch B
        scope.rollback(checkpointAfter(scope, "a1"));
        runs.clear();
        try {
            workflow.run(MEMORY_ID, other);
        } catch (AgentInvocationException e) {
            assertThat(other).isEqualTo("failing B");
        }
        assertThat(runs).containsExactly("b1");

        runs.clear();
        workflow.run(MEMORY_ID, "A");
        assertThat(runs).containsExactly("a1", "a2");
    }

    @Test
    void nested_system_left_in_the_middle_by_a_rollback_starts_from_its_first_agent_in_the_same_call() {
        Object backToA = AgenticServices.agentAction(scope -> scope.writeState("branch", "A"));
        BranchingWorkflow workflow = AgenticServices.loopBuilder(BranchingWorkflow.class)
                .subAgents(branches(null), backToA)
                .maxIterations(2)
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        workflow.run(MEMORY_ID, "A");
        assertThat(runs).containsExactly("a1", "a2", "a1", "a2");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        long insideTheFirstIteration = scope.history().stream()
                .filter(checkpoint -> "a1".equals(checkpoint.agentName()))
                .findFirst()
                .orElseThrow()
                .id();

        scope.rollback(insideTheFirstIteration);
        runs.clear();
        workflow.run(MEMORY_ID, "B");

        assertThat(runs).containsExactly("b1", "a1", "a2");
    }

    @Test
    void activation_condition_of_a_nested_system_left_by_a_rollback_is_tested_again_in_a_later_call() {
        AtomicBoolean active = new AtomicBoolean(true);
        BranchingWorkflow workflow = branching(branches(scope -> active.get()));
        workflow.run(MEMORY_ID, "A");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        scope.rollback(checkpointAfter(scope, "a1"));
        workflow.run(MEMORY_ID, "B");
        runs.clear();
        active.set(false);

        workflow.run(MEMORY_ID, "A");

        assertThat(runs).isEmpty();
    }
}
