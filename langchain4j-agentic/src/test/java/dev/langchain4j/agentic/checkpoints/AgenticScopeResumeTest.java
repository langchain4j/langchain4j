package dev.langchain4j.agentic.checkpoints;

import static dev.langchain4j.agentic.UntypedAgent.MEMORY_ID_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.agent.MissingArgumentException;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.observability.AgentRequest;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A scope resumes the call of its agentic system that is in progress on it, from what it holds: the system does what
 * the next call of its root agent would do, with the inputs found in the scope in place of the arguments of a call.
 */
class AgenticScopeResumeTest {

    private static final String MEMORY_ID = "resume";

    public interface Workflow extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    /** The agents that ran, in order. */
    private final List<String> runs = new CopyOnWriteArrayList<>();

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
        var builder = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("a", "input"), step("b", "a"), step("c", "b"))
                .outputKey("c");
        if (store != null) {
            builder.agenticScopeStore(store);
        }
        return builder.build();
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

    private Workflow approval(AgenticScopeStore store) {
        var builder = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("a", "input"), humanStep(), step("c", "approval"))
                .outputKey("c");
        if (store != null) {
            builder.agenticScopeStore(store);
        }
        return builder.build();
    }

    /** The id of the last checkpoint taken after the given agent completed. */
    private static long checkpointAfter(AgenticScope scope, String agentName) {
        return scope.history().stream()
                .filter(checkpoint -> checkpoint.event() == Event.AGENT_COMPLETED
                        && agentName.equals(checkpoint.agentName()))
                .reduce((first, second) -> second)
                .orElseThrow()
                .id();
    }

    private static List<String> described(List<AgenticScopeCheckpoint> checkpoints) {
        return checkpoints.stream()
                .map(checkpoint -> checkpoint.id() + " " + checkpoint.event()
                        + (checkpoint.agentName() == null ? "" : " " + checkpoint.agentName()))
                .toList();
    }

    // ---- where the scope is

    @Test
    void scope_rolled_back_to_a_checkpoint_goes_on_from_there_with_what_was_written_to_it() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("c(b(a(in)))");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        runs.clear();

        scope.rollback(checkpointAfter(scope, "a"));
        scope.writeState("a", "edited");

        assertThat(scope.resume(String.class)).isEqualTo("c(b(edited))");
        assertThat(runs).containsExactly("b", "c");
        assertThat(described(scope.history()))
                .endsWith("7 ROLLED_BACK", "8 AGENT_COMPLETED b", "9 AGENT_COMPLETED c", "10 CALL_ENDED");
    }

    /** A call of the root agent writes its arguments over what the scope holds under their names. */
    @Test
    void argument_of_the_root_agent_edited_in_the_scope_is_the_one_that_the_agents_read() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("a", "input"), step("b", "input"))
                .outputKey("b")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("b(in)");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        runs.clear();

        scope.rollback(checkpointAfter(scope, "a"));
        scope.writeState("input", "edited");

        assertThat(scope.resume(String.class)).isEqualTo("b(edited)");
        assertThat(runs).containsExactly("b");
        assertThat(scope.readState("input")).isEqualTo("edited");
    }

    @Test
    void fork_is_resumed_without_going_back_to_the_agentic_system() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        runs.clear();

        AgenticScope whatIf = scope.fork(checkpointAfter(scope, "a"), "what-if");
        whatIf.writeState("a", "what if");

        assertThat(whatIf.resume(String.class)).isEqualTo("c(b(what if))");
        assertThat(runs).containsExactly("b", "c");
        assertThat(scope.readState("c")).as("the origin is not touched").isEqualTo("c(b(a(in)))");
        assertThat(whatIf.readState(MEMORY_ID_KEY)).isEqualTo("what-if");
    }

    static Stream<AgenticScopeStore> stores() {
        return Stream.of(new InMemoryAgenticScopeStore(), new JsonInMemoryAgenticScopeStore(), null);
    }

    /** Whatever its store, also without one: a scope with a memory id stays with its agentic system. */
    @ParameterizedTest
    @MethodSource("stores")
    void suspended_scope_is_resumed_whatever_the_store_of_its_agentic_system(AgenticScopeStore store) {
        Workflow workflow = approval(store);
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        scope.completePendingResponse("approval", "yes");
        assertThat(scope.hasCallInProgress()).isTrue();

        assertThat(scope.resume(String.class)).isEqualTo("c(yes)");

        assertThat(runs).containsExactly("a", "human", "c");
        assertThat(scope.hasCallInProgress()).isFalse();
    }

    // ---- a call that started and has no step saved yet

    /**
     * A call is saved with its inputs when it starts: until its first agent completes that is all there is of it,
     * and a job recovering the interrupted calls would otherwise find a scope that tells nothing of it.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void call_interrupted_while_its_first_agent_runs_is_resumed_with_its_inputs(boolean withHistory) {
        AgenticScopeStore store = withHistory ? new InMemoryAgenticScopeStore() : new JsonInMemoryAgenticScopeStore();
        AgenticScopeKey key = new AgenticScopeKey(Workflow.class.getName(), MEMORY_ID);
        AtomicReference<String> savedWhileTheFirstAgentRuns = new AtomicReference<>();
        Object first = AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    savedWhileTheFirstAgentRuns.compareAndSet(
                            null, AgenticScopeSerializer.toJson(store.load(key).orElseThrow()));
                    runs.add("a");
                    return "a(" + scope.readState("input") + ")";
                })
                .name("a")
                .outputKey("a")
                .build();
        Supplier<Workflow> system = () -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(first, step("b", "a"))
                .outputKey("b")
                .agenticScopeStore(store)
                .build();
        system.get().run(MEMORY_ID, "in");
        runs.clear();

        // the JVM stopped there, and another one finds what the store held
        store.delete(key);
        store.save(key, AgenticScopeSerializer.fromJson(savedWhileTheFirstAgentRuns.get()));
        AgenticScope scope = system.get().getAgenticScope(MEMORY_ID);

        assertThat(scope.hasCallInProgress()).isTrue();
        assertThat(scope.readState("input")).isEqualTo("in");
        assertThat(scope.resume(String.class)).isEqualTo("b(a(in))");
        assertThat(runs).containsExactly("a", "b");
    }

    @Test
    void history_has_a_checkpoint_for_the_start_of_each_call_which_holds_its_inputs() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(described(scope.history()))
                .containsExactly(
                        "1 CREATED",
                        "2 CALL_STARTED",
                        "3 AGENT_COMPLETED a",
                        "4 AGENT_COMPLETED b",
                        "5 AGENT_COMPLETED c",
                        "6 CALL_ENDED");
        runs.clear();

        // back to where the call started: it starts over, with what is written to the scope in place of its inputs
        scope.rollback(2);
        assertThat(scope.hasCallInProgress()).isTrue();
        assertThat(scope.state()).containsEntry("input", "in").doesNotContainKey("a");
        scope.writeState("input", "edited");

        assertThat(scope.resume(String.class)).isEqualTo("c(b(a(edited)))");
        assertThat(runs).containsExactly("a", "b", "c");
        // the call that goes on is the same one
        assertThat(described(scope.history()))
                .endsWith(
                        "7 ROLLED_BACK",
                        "8 AGENT_COMPLETED a",
                        "9 AGENT_COMPLETED b",
                        "10 AGENT_COMPLETED c",
                        "11 CALL_ENDED");
    }

    /** The question is asked, and read, before the planner of the root agent is: its call has started all the same. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void call_suspended_before_its_first_agent_is_resumed_after_the_answer(boolean restarted) {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        Supplier<Workflow> system = () -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("c", "approval"))
                .outputKey("c")
                .beforeCall(scope -> {
                    scope.writeStateIfAbsent("approval", new SuspendedResponse<>("approval"));
                    scope.readState("approval");
                })
                .agenticScopeStore(store)
                .build();
        Workflow workflow = system.get();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        assertThat(runs).isEmpty();

        AgenticScope scope = (restarted ? system.get() : workflow).getAgenticScope(MEMORY_ID);
        assertThat(scope.hasCallInProgress()).isTrue();
        scope.completePendingResponse("approval", "yes");

        assertThat(scope.resume(String.class)).isEqualTo("c(yes)");
        assertThat(runs).containsExactly("c");
    }

    /** It never got to its first agent, and nothing was saved of it. */
    @Test
    void call_that_failed_before_its_first_agent_is_not_in_progress() {
        AtomicBoolean failing = new AtomicBoolean(true);
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("a", "input"))
                .outputKey("a")
                .beforeCall(scope -> {
                    if (failing.get()) {
                        throw new IllegalStateException("not now");
                    }
                })
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasMessage("not now");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        assertThat(scope.hasCallInProgress()).isFalse();
        assertThat(described(scope.history())).containsExactly("1 CREATED");

        failing.set(false);
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("a(in)");
        assertThat(described(scope.history()))
                .containsExactly("1 CREATED", "2 CALL_STARTED", "3 AGENT_COMPLETED a", "4 CALL_ENDED");
    }

    // ---- a scope with nothing to resume

    /**
     * Nothing is left to go on from, and starting another call is what the agentic method is for: whoever resumes
     * the scopes of an agentic system, like a job that recovers the calls interrupted by a crash, must not run again
     * the ones that completed.
     */
    @ParameterizedTest
    @MethodSource("stores")
    void scope_whose_call_ended_is_not_resumed(AgenticScopeStore store) {
        Workflow workflow = threeSteps(store);
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        runs.clear();

        assertThat(scope.hasCallInProgress()).isFalse();
        assertThatThrownBy(() -> scope.resume(String.class))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot resume the AgenticScope '" + MEMORY_ID + "'")
                .hasMessageContaining("no call of its root agent is in progress on it");

        assertThat(runs).isEmpty();
        assertThat(scope.readState("c")).isEqualTo("c(b(a(in)))");
    }

    /** A call that failed is over: the next one is a new call. */
    @Test
    void scope_whose_call_failed_is_not_resumed() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("a", "input"), AgenticServices.agentAction(scope -> {
                    throw new IllegalStateException("the bank is closed");
                }))
                .outputKey("a")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasRootCauseMessage("the bank is closed");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        runs.clear();

        assertThat(scope.hasCallInProgress()).isFalse();
        assertThatThrownBy(() -> scope.resume(String.class))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no call of its root agent is in progress on it");
        assertThat(runs).isEmpty();
    }

    @Test
    void scope_rolled_back_to_where_no_call_was_in_progress_is_not_resumed() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(described(scope.history())).startsWith("1 CREATED").endsWith("6 CALL_ENDED");
        runs.clear();

        for (long betweenTwoCalls : List.of(1L, 6L)) {
            scope.rollback(betweenTwoCalls);

            assertThat(scope.hasCallInProgress()).isFalse();
            assertThatThrownBy(() -> scope.resume(String.class))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("no call of its root agent is in progress on it");
        }
        assertThat(runs).isEmpty();

        scope.rollback(checkpointAfter(scope, "a"));
        assertThat(scope.hasCallInProgress()).isTrue();
    }

    /**
     * What the job that recovers the calls interrupted by a crash does: it has the scopes of the agentic system,
     * and neither the arguments of their calls nor a way of its own to tell which ones did not end.
     */
    @Test
    void only_the_scopes_with_a_call_in_progress_are_resumed_by_who_visits_them_all() {
        AtomicBoolean crashing = new AtomicBoolean();
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore() {
            @Override
            public void saveCheckpoint(
                    AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope) {
                if (crashing.get() && "b".equals(checkpoint.agentName())) {
                    throw new Error("the JVM gave up");
                }
                super.saveCheckpoint(key, checkpoint, agenticScope);
            }
        };
        threeSteps(store).run("completed", "in");
        crashing.set(true);
        assertThatThrownBy(() -> threeSteps(store).run("interrupted", "in")).isInstanceOf(Error.class);
        crashing.set(false);
        runs.clear();

        Workflow restarted = threeSteps(store);
        List<Object> resumed = new ArrayList<>();
        for (AgenticScopeKey key : store.getAllKeys()) {
            AgenticScope scope = restarted.getAgenticScope(key.memoryId());
            if (scope.hasCallInProgress()) {
                resumed.add(key.memoryId());
                assertThat(scope.resume(String.class)).isEqualTo("c(b(a(in)))");
            }
        }

        assertThat(resumed).containsExactly("interrupted");
        assertThat(runs).containsExactly("b", "c");
    }

    public static class Shouter {

        @Agent(name = "shouter", outputKey = "shouted")
        public String shout(@V("input") String input) {
            return input.toUpperCase(Locale.ROOT);
        }
    }

    /** As when the caller passes no value for it: the root agent does not check the inputs of its agents. */
    @Test
    void scope_lacking_an_input_fails_the_agent_that_needs_it() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("a", "input"), new Shouter())
                .outputKey("shouted")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("IN");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        scope.rollback(checkpointAfter(scope, "a"));
        scope.writeState("input", null);

        assertThatThrownBy(() -> scope.resume(String.class))
                .isInstanceOf(MissingArgumentException.class)
                .hasMessageContaining("input");

        // the failed resume is over: the scope can be rolled back and resumed again
        scope.rollback(checkpointAfter(scope, "a"));
        assertThat(scope.resume(String.class)).isEqualTo("IN");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void suspended_scope_goes_on_from_the_answer(boolean restarted) {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        Workflow workflow = approval(store);
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);

        // after a restart nobody has the arguments of the call that was suspended
        AgenticScope scope = (restarted ? approval(store) : workflow).getAgenticScope(MEMORY_ID);
        assertThat(scope.hasCallInProgress()).isTrue();
        scope.completePendingResponse("approval", "yes");

        assertThat(scope.resume(String.class)).isEqualTo("c(yes)");
        assertThat(runs).containsExactly("a", "human", "c");
    }

    /** The job that recovers the calls interrupted by a crash has their scopes, and not their arguments. */
    @Test
    void scope_of_an_interrupted_call_goes_on_from_its_last_saved_step() {
        AtomicBoolean crashing = new AtomicBoolean(true);
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore() {
            @Override
            public void saveCheckpoint(
                    AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope) {
                if (crashing.get() && "b".equals(checkpoint.agentName())) {
                    throw new Error("the JVM gave up");
                }
                super.saveCheckpoint(key, checkpoint, agenticScope);
            }
        };
        assertThatThrownBy(() -> threeSteps(store).run(MEMORY_ID, "in")).isInstanceOf(Error.class);
        crashing.set(false);
        runs.clear();

        AgenticScope scope = threeSteps(store).getAgenticScope(MEMORY_ID);

        assertThat(scope.hasCallInProgress()).isTrue();
        assertThat(scope.resume(String.class)).isEqualTo("c(b(a(in)))");
        assertThat(runs).containsExactly("b", "c");
    }

    @Test
    void scope_still_waiting_for_an_answer_suspends_again() {
        Workflow workflow = approval(new InMemoryAgenticScopeStore());
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        assertThatThrownBy(() -> scope.resume(String.class)).isInstanceOf(AgenticSystemSuspendedException.class);

        assertThat(runs).as("asked once").containsExactly("a", "human");
        assertThat(scope.pendingResponseIds()).containsExactly("approval");
        assertThat(scope.hasCallInProgress()).isTrue();
    }

    // ---- what a call does besides invoking its agents

    @Test
    void listener_of_the_root_agent_is_given_the_inputs_that_the_scope_holds() {
        List<Map<String, Object>> inputs = new CopyOnWriteArrayList<>();
        AtomicInteger callsOfBeforeCall = new AtomicInteger();
        AgentMonitor monitor = new AgentMonitor();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("a", "input"), step("b", "input"))
                .outputKey("b")
                .beforeCall(scope -> callsOfBeforeCall.incrementAndGet())
                .listener(new AgentListener() {
                    @Override
                    public void beforeAgentInvocation(AgentRequest agentRequest) {
                        inputs.add(Map.copyOf(agentRequest.inputs()));
                    }
                })
                .listener(monitor)
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        scope.rollback(checkpointAfter(scope, "a"));
        assertThat(scope.resume(String.class)).isEqualTo("b(in)");
        scope.rollback(checkpointAfter(scope, "a"));
        scope.writeState("input", "edited");
        assertThat(scope.resume(String.class)).isEqualTo("b(edited)");

        assertThat(inputs).hasSize(3);
        assertThat(inputs.get(1)).as("as for the call").isEqualTo(inputs.get(0)).containsEntry("input", "in");
        assertThat(inputs.get(2)).containsEntry("input", "edited").hasSameSizeAs(inputs.get(0));
        assertThat(callsOfBeforeCall).hasValue(3);
        assertThat(monitor.successfulExecutions()).hasSize(3);
        assertThat(monitor.ongoingExecutions()).isEmpty();
    }

    public interface Tenanted extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input, InvocationParameters parameters);
    }

    public static class TenantReader {

        @Agent(name = "tenantReader", outputKey = "tenant")
        public String tenant(InvocationParameters parameters) {
            return parameters.getOrDefault("tenant", "none");
        }
    }

    /**
     * The parameters of a call stay with the instance of the scope that the call was made on, and are not saved
     * with it.
     */
    @Test
    void invocation_parameters_of_the_last_call_are_kept_by_the_scope_it_was_made_on() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        Supplier<Tenanted> system = () -> AgenticServices.sequenceBuilder(Tenanted.class)
                .subAgents(step("a", "input"), new TenantReader())
                .outputKey("tenant")
                .agenticScopeStore(store)
                .build();
        Tenanted workflow = system.get();
        assertThat(workflow.run(MEMORY_ID, "in", InvocationParameters.from("tenant", "acme")))
                .isEqualTo("acme");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        long beforeTheReader = checkpointAfter(scope, "a");

        // also once it was rolled back
        scope.rollback(beforeTheReader);
        assertThat(scope.resume(String.class)).isEqualTo("acme");

        // a fork is another scope, and so is the one that another instance of the system loads from the store
        AgenticScope fork = scope.fork(beforeTheReader, "fork");
        assertThat(fork.resume(String.class)).isEqualTo("none");
        scope.rollback(beforeTheReader);
        AgenticScope loaded = system.get().getAgenticScope(MEMORY_ID);
        assertThat(loaded.resume(String.class)).isEqualTo("none");

        // unless it is given some
        AgenticScope otherFork = scope.fork(beforeTheReader, "other fork");
        otherFork.writeExecutionContext(InvocationParameters.class, InvocationParameters.from("tenant", "globex"));
        assertThat(otherFork.resume(String.class)).isEqualTo("globex");
    }

    // ---- the type of the result

    public interface Job extends AgenticScopeAccess {

        @Agent
        void run(@MemoryId String memoryId, @V("input") String input);
    }

    @Test
    void agentic_method_returning_nothing_is_resumed_for_no_result() {
        Job job = AgenticServices.sequenceBuilder(Job.class)
                .subAgents(step("a", "input"), step("b", "a"))
                .output(scope -> scope.readState("b"))
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        job.run(MEMORY_ID, "in");
        AgenticScope scope = job.getAgenticScope(MEMORY_ID);
        long afterA = checkpointAfter(scope, "a");
        runs.clear();

        for (Class<?> type : List.of(Void.class, void.class, Object.class)) {
            scope.rollback(afterA);
            Object result = scope.resume(type);
            assertThat(result).isNull();
        }
        assertThat(runs).containsExactly("b", "b", "b");

        scope.rollback(afterA);
        assertThatThrownBy(() -> scope.resume(String.class)).isInstanceOf(IllegalArgumentException.class);
        assertThat(runs).hasSize(3);
    }

    @Test
    void result_is_asked_for_with_the_type_that_the_agentic_method_returns_or_a_supertype() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        scope.rollback(checkpointAfter(scope, "a"));
        Object asObject = scope.resume(Object.class);
        scope.rollback(checkpointAfter(scope, "a"));
        CharSequence asCharSequence = scope.resume(CharSequence.class);

        assertThat(asObject).isEqualTo("c(b(a(in)))");
        assertThat(asCharSequence).isEqualTo("c(b(a(in)))");
    }

    @Test
    void type_that_the_agentic_method_does_not_return_is_refused_before_anything_runs() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        scope.rollback(checkpointAfter(scope, "a"));
        List<AgenticScopeCheckpoint> history = scope.history();
        runs.clear();

        assertThatThrownBy(() -> scope.resume(Integer.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot resume the AgenticScope '" + MEMORY_ID + "'")
                .hasMessageContaining("java.lang.Integer")
                .hasMessageContaining("java.lang.String");

        assertThat(runs).isEmpty();
        assertThat(scope.history()).isEqualTo(history);
    }

    public interface Check extends AgenticScopeAccess {

        @Agent
        boolean check(@MemoryId String memoryId, @V("input") String input);
    }

    @Test
    void primitive_result_is_asked_for_with_its_type_or_with_its_wrapper() {
        Check check = AgenticServices.sequenceBuilder(Check.class)
                .subAgents(
                        step("a", "input"),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> "yes".equals(scope.readState("input")))
                                .name("checker")
                                .outputKey("checked")
                                .build())
                .outputKey("checked")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        assertThat(check.check(MEMORY_ID, "yes")).isTrue();
        AgenticScope scope = check.getAgenticScope(MEMORY_ID);

        scope.rollback(checkpointAfter(scope, "a"));
        Boolean wrapped = scope.resume(Boolean.class);
        scope.rollback(checkpointAfter(scope, "a"));
        boolean primitive = scope.resume(boolean.class);

        assertThat(wrapped).isTrue();
        assertThat(primitive).isTrue();
        scope.rollback(checkpointAfter(scope, "a"));
        assertThatThrownBy(() -> scope.resume(String.class)).isInstanceOf(IllegalArgumentException.class);
    }

    public interface WorkflowWithScope extends AgenticScopeAccess {

        @Agent
        ResultWithAgenticScope<String> run(@MemoryId String memoryId, @V("input") String input);
    }

    /** The caller has the scope already. */
    @Test
    void agentic_method_returning_its_result_with_the_scope_is_resumed_for_the_result_alone() {
        WorkflowWithScope workflow = AgenticServices.sequenceBuilder(WorkflowWithScope.class)
                .subAgents(step("a", "input"), humanStep(), step("c", "approval"))
                .outputKey("c")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        ResultWithAgenticScope<String> suspended = workflow.run(MEMORY_ID, "in");
        assertThat(suspended.suspended()).isTrue();
        AgenticScope scope = suspended.agenticScope();

        assertThatThrownBy(() -> scope.resume(ResultWithAgenticScope.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("java.lang.String");
        assertThatThrownBy(() -> scope.resume(String.class)).isInstanceOf(AgenticSystemSuspendedException.class);
        scope.completePendingResponse("approval", "yes");

        String result = scope.resume(String.class);

        assertThat(result).isEqualTo("c(yes)");
    }

    public interface StreamingWriter {

        @UserMessage("Write a story about {{topic}}")
        @Agent(outputKey = "story")
        TokenStream write(@V("topic") String topic);
    }

    public interface StreamingWorkflow extends AgenticScopeAccess {

        @Agent
        TokenStream run(@MemoryId String memoryId, @V("topic") String topic);
    }

    private static String consume(TokenStream tokenStream) throws Exception {
        CompletableFuture<String> answer = new CompletableFuture<>();
        tokenStream
                .onPartialResponse(token -> {})
                .onCompleteResponse(response -> answer.complete(response.aiMessage().text()))
                .onError(answer::completeExceptionally)
                .start();
        return answer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void streaming_agentic_system_returns_its_stream() throws Exception {
        MockStreamingChatModel model =
                MockStreamingChatModel.thatStreams("Once ", "upon ", "a time").thenRepeats();
        StreamingWorkflow workflow = AgenticServices.sequenceBuilder(StreamingWorkflow.class)
                .subAgents(
                        step("a", "topic"),
                        AgenticServices.agentBuilder(StreamingWriter.class)
                                .streamingChatModel(model)
                                .build())
                .outputKey("story")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        assertThat(consume(workflow.run(MEMORY_ID, "dragons"))).isEqualTo("Once upon a time");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        scope.rollback(checkpointAfter(scope, "a"));
        scope.writeState("topic", "wizards");

        TokenStream resumed = scope.resume(TokenStream.class);

        assertThat(consume(resumed)).isEqualTo("Once upon a time");
        assertThat(model.requests()).hasSize(2);
        assertThat(model.requests().get(1).messages().toString()).contains("wizards");
    }

    // ---- untyped agentic systems

    private UntypedAgent untyped(AgentListener listener) {
        var builder = AgenticServices.sequenceBuilder()
                .name("untypedSteps")
                .subAgents(step("a", "input"), step("b", "a"))
                .outputKey("b")
                .agenticScopeStore(new InMemoryAgenticScopeStore());
        if (listener != null) {
            builder.listener(listener);
        }
        return builder.build();
    }

    @Test
    void untyped_agentic_system_is_resumed_from_the_state_of_its_scope() {
        AtomicReference<Map<String, Object>> inputs = new AtomicReference<>();
        UntypedAgent workflow = untyped(new AgentListener() {
            @Override
            public void beforeAgentInvocation(AgentRequest agentRequest) {
                inputs.set(Map.copyOf(agentRequest.inputs()));
            }
        });
        assertThat(workflow.invoke(Map.of(MEMORY_ID_KEY, MEMORY_ID, "input", "in")))
                .isEqualTo("b(a(in))");
        AgenticScope scope = ((AgenticScopeAccess) workflow).getAgenticScope(MEMORY_ID);
        scope.rollback(checkpointAfter(scope, "a"));
        scope.writeState("a", "edited");
        runs.clear();

        assertThat(scope.resume(Object.class)).isEqualTo("b(edited)");

        assertThat(runs).containsExactly("b");
        // it was given no arguments to tell from the rest of its state
        assertThat(inputs.get())
                .containsEntry("input", "in")
                .containsEntry("a", "edited")
                .containsEntry(MEMORY_ID_KEY, MEMORY_ID);
    }

    /** It declares no type for its result, so there is nothing to check before it runs. */
    @Test
    void result_of_an_untyped_agentic_system_is_cast_once_it_ran() {
        UntypedAgent workflow = untyped(null);
        workflow.invoke(Map.of(MEMORY_ID_KEY, MEMORY_ID, "input", "in"));
        AgenticScope scope = ((AgenticScopeAccess) workflow).getAgenticScope(MEMORY_ID);
        runs.clear();

        scope.rollback(checkpointAfter(scope, "a"));
        String result = scope.resume(String.class);
        assertThat(result).isEqualTo("b(a(in))");
        scope.rollback(checkpointAfter(scope, "a"));
        assertThatThrownBy(() -> scope.resume(Integer.class)).isInstanceOf(ClassCastException.class);

        assertThat(runs).containsExactly("b", "b");
    }

    /** As for a call: under its default name it could load the scope of another agentic system. */
    @Test
    void untyped_agentic_system_without_a_name_does_not_resume_a_stored_scope() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        UntypedAgent unnamed = AgenticServices.sequenceBuilder()
                .subAgents(step("a", "input"), step("other", "a"))
                .outputKey("other")
                .agenticScopeStore(store)
                .build();
        UntypedAgent named = AgenticServices.sequenceBuilder()
                .name(((AgentInstance) unnamed).name())
                .subAgents(step("a", "input"), step("b", "a"))
                .outputKey("b")
                .agenticScopeStore(store)
                .build();
        named.invoke(Map.of(MEMORY_ID_KEY, MEMORY_ID, "input", "in"));
        AgenticScope origin = ((AgenticScopeAccess) named).getAgenticScope(MEMORY_ID);
        origin.rollback(checkpointAfter(origin, "a"));
        AgenticScope scope = ((AgenticScopeAccess) unnamed).getAgenticScope(MEMORY_ID);
        runs.clear();

        assertThatThrownBy(() -> scope.resume(Object.class)).isInstanceOf(AgenticSystemConfigurationException.class);
        assertThat(runs).isEmpty();
    }

    // ---- scopes that cannot be resumed

    @Test
    void scope_is_not_resumed_by_an_agent_of_the_call_running_on_it() {
        AtomicReference<Throwable> refusal = new AtomicReference<>();
        AtomicBoolean inProgressWhileRunning = new AtomicBoolean();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        step("a", "input"),
                        AgenticServices.agentAction(scope -> {
                            runs.add("resuming");
                            inProgressWhileRunning.set(scope.hasCallInProgress());
                            try {
                                scope.resume(String.class);
                            } catch (RuntimeException e) {
                                refusal.set(e);
                            }
                        }))
                .outputKey("a")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("a(in)");

        assertThat(refusal.get())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Cannot resume the AgenticScope '" + MEMORY_ID
                        + "' while a call of the root agent is running on it");
        assertThat(inProgressWhileRunning).as("it is the call in progress").isTrue();
        assertThat(runs).containsExactly("a", "resuming");
    }

    /**
     * As on a double click: the first resume takes the scope, and the others are refused instead of running the
     * same agents again.
     */
    @Test
    void only_one_of_the_resumes_started_at_the_same_time_runs_the_agents() throws Exception {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore(1_000));
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        long afterA = checkpointAfter(scope, "a");
        int resumesAtOnce = 8;
        ExecutorService executor = Executors.newFixedThreadPool(resumesAtOnce);
        try {
            for (int round = 0; round < 30; round++) {
                scope.rollback(afterA);
                runs.clear();
                CountDownLatch start = new CountDownLatch(1);
                List<Future<String>> resumes = new ArrayList<>();
                for (int i = 0; i < resumesAtOnce; i++) {
                    resumes.add(executor.submit(() -> {
                        start.await();
                        return scope.resume(String.class);
                    }));
                }
                start.countDown();

                int resumed = 0;
                for (Future<String> resume : resumes) {
                    try {
                        assertThat(resume.get(10, TimeUnit.SECONDS)).isEqualTo("c(b(a(in)))");
                        resumed++;
                    } catch (ExecutionException e) {
                        assertThat(e.getCause()).isInstanceOf(IllegalStateException.class);
                    }
                }
                assertThat(resumed).as("resumes that ran in the round %s", round).isEqualTo(1);
                assertThat(runs).containsExactly("b", "c");
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void scope_of_a_call_without_a_memory_id_is_not_resumed() {
        AtomicReference<Throwable> refusal = new AtomicReference<>();
        UntypedAgent workflow = AgenticServices.sequenceBuilder()
                .subAgents(AgenticServices.agentAction(scope -> {
                    try {
                        scope.resume(Object.class);
                    } catch (RuntimeException e) {
                        refusal.set(e);
                    }
                }))
                .build();

        workflow.invoke(Map.of("input", "in"));

        assertThat(refusal.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("no memory id");
    }

    @ParameterizedTest
    @MethodSource("stores")
    void evicted_scope_is_not_resumed(AgenticScopeStore store) {
        Workflow workflow = approval(store);
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        scope.completePendingResponse("approval", "yes");
        workflow.evictAgenticScope(MEMORY_ID);
        runs.clear();

        assertThat(scope.hasCallInProgress()).isFalse();
        assertThatThrownBy(() -> scope.resume(String.class))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Cannot resume the AgenticScope '" + MEMORY_ID + "': it was evicted");
        assertThat(runs).isEmpty();
    }

    @Test
    void scope_that_belongs_to_no_agentic_system_is_not_resumed() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        DefaultAgenticScope readByHand = AgenticScopeSerializer.fromJson(
                AgenticScopeSerializer.toJson((DefaultAgenticScope) workflow.getAgenticScope(MEMORY_ID)));

        assertThatThrownBy(() -> readByHand.resume(String.class))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot resume the AgenticScope '" + MEMORY_ID + "'")
                .hasMessageContaining("belongs to no agentic system");
    }

    @Test
    void type_of_the_result_is_required() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        Supplier<AgenticScope> scope = () -> workflow.getAgenticScope(MEMORY_ID);

        assertThatThrownBy(() -> scope.get().resume(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
