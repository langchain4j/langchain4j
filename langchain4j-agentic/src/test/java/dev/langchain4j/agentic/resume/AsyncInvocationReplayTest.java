package dev.langchain4j.agentic.resume;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.internal.CrossAgentCompensation;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.invocation.LangChain4jManaged;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The invocations of the asynchronous agents still running are recorded in the scope and saved with it, and a root
 * call on a scope that lost their responses invokes them again.
 */
class AsyncInvocationReplayTest {

    private static final String MEMORY_ID = "async-replay";
    private static final String RECORD = "pendingAsyncInvocations";

    public interface Workflow {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    /** A store keeping every copy of the scope that it is given. */
    private static class RecordingStore extends JsonInMemoryAgenticScopeStore {

        private final List<String> savedScopes = new CopyOnWriteArrayList<>();

        @Override
        public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
            savedScopes.add(AgenticScopeSerializer.toJson(agenticScope));
            return super.save(key, agenticScope);
        }

        String lastSavedScope() {
            return savedScopes.get(savedScopes.size() - 1);
        }

        /** A store holding only the given copy, as after a crash that followed its save. */
        JsonInMemoryAgenticScopeStore holdingOnly(String savedScope) {
            JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
            store.save(getAllKeys().iterator().next(), AgenticScopeSerializer.fromJson(savedScope));
            return store;
        }
    }

    /** What the agents did, in the order they did it, over all the calls of a test. */
    private final List<String> invoked = new CopyOnWriteArrayList<>();

    /** Releases the asynchronous agents of the first call of a test, which it left running. */
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void releaseTheAgentsLeftRunning() {
        release.countDown();
    }

    private void awaitRelease() {
        try {
            release.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Object step(String name) {
        return AgenticServices.agentAction(scope -> invoked.add(name));
    }

    /** An asynchronous agent that is given its argument and writes its result, blocked until released if asked to. */
    public static class AsyncAgent {

        private final List<String> invoked;
        private final Runnable beforeCompleting;

        AsyncAgent(List<String> invoked, Runnable beforeCompleting) {
            this.invoked = invoked;
            this.beforeCompleting = beforeCompleting;
        }

        @Agent(name = "a", outputKey = "aOut", async = true)
        public String a(@V("input") String input) {
            beforeCompleting.run();
            invoked.add("a(" + input + ")");
            return "a(" + input + ")";
        }
    }

    private Workflow asyncAgentThenAStep(Runnable beforeTheAgentCompletes, JsonInMemoryAgenticScopeStore store) {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(new AsyncAgent(invoked, beforeTheAgentCompletes), step("b"))
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();
    }

    @Test
    void asynchronous_agent_still_running_when_its_call_ended_is_invoked_again_by_the_next_call() {
        RecordingStore store = new RecordingStore();
        assertThat(asyncAgentThenAStep(this::awaitRelease, store).run(MEMORY_ID, "one"))
                .isEqualTo("done");
        assertThat(invoked).containsExactly("b");

        // the copy saved when the call ended records the agent that is still running, with its argument
        String savedWhenTheCallEnded = store.lastSavedScope();
        assertThat(savedWhenTheCallEnded).contains(RECORD).contains("\"input\":\"one\"");

        // a new call on a scope loaded from that copy, as after a crash: the agent is invoked again on the argument
        // of the call that submitted it, and this call starts only once it completed
        invoked.clear();
        assertThat(asyncAgentThenAStep(() -> {}, store.holdingOnly(savedWhenTheCallEnded))
                        .run(MEMORY_ID, "two"))
                .isEqualTo("done");
        await().atMost(10, SECONDS).until(() -> invoked.size() == 3);
        assertThat(invoked.get(0)).isEqualTo("a(one)");
        assertThat(invoked).containsExactlyInAnyOrder("a(one)", "a(two)", "b");
    }

    /** An asynchronous agent telling whether the tools it would execute take part in the cross-agent compensation. */
    public static class CompensationAwareAgent {

        private final List<String> invoked;
        private final Runnable beforeCompleting;

        CompensationAwareAgent(List<String> invoked, Runnable beforeCompleting) {
            this.invoked = invoked;
            this.beforeCompleting = beforeCompleting;
        }

        @Agent(name = "a", outputKey = "aOut", async = true)
        public String a(@V("input") String input) {
            beforeCompleting.run();
            boolean compensated = LangChain4jManaged.current(CrossAgentCompensation.class) != null;
            invoked.add("a(" + input + ") compensated=" + compensated);
            return "a(" + input + ")";
        }
    }

    /** The asynchronous agent is in a nested workflow, which is the one that may compensate: the root one does not. */
    private Workflow asyncAgentInANestedWorkflow(
            boolean nestedCompensates, Runnable beforeTheAgentCompletes, JsonInMemoryAgenticScopeStore store) {
        Object nested = AgenticServices.sequenceBuilder()
                .subAgents(new CompensationAwareAgent(invoked, beforeTheAgentCompletes))
                .compensateOnError(nestedCompensates)
                .build();
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(nested, step("b"))
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void asynchronous_agent_invoked_again_is_compensated_as_its_lost_invocation_was(boolean nestedCompensates) {
        RecordingStore store = new RecordingStore();
        assertThat(asyncAgentInANestedWorkflow(nestedCompensates, this::awaitRelease, store)
                        .run(MEMORY_ID, "one"))
                .isEqualTo("done");
        String savedWhenTheCallEnded = store.lastSavedScope();
        assertThat(savedWhenTheCallEnded).contains(RECORD);
        assertThat(savedWhenTheCallEnded.contains("\"compensated\":true")).isEqualTo(nestedCompensates);
        assertThat(savedWhenTheCallEnded).doesNotContain("\"compensated\":false");

        // the root workflow invokes the agent again, and it does not compensate: what the nested workflow decided
        // for the invocation that was lost is in its record
        invoked.clear();
        assertThat(asyncAgentInANestedWorkflow(nestedCompensates, () -> {}, store.holdingOnly(savedWhenTheCallEnded))
                        .run(MEMORY_ID, "two"))
                .isEqualTo("done");
        await().atMost(10, SECONDS).until(() -> invoked.size() == 3);
        assertThat(invoked.get(0)).isEqualTo("a(one) compensated=" + nestedCompensates);
        assertThat(invoked)
                .containsExactlyInAnyOrder(
                        "a(one) compensated=" + nestedCompensates, "a(two) compensated=" + nestedCompensates, "b");
    }

    /** An asynchronous agent that writes no result to the scope, and records its invocation with the given label. */
    private Object detached(String label, Runnable beforeCompleting) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    beforeCompleting.run();
                    invoked.add(label);
                    return null;
                })
                .name("detached")
                .async(true)
                .build();
    }

    @Test
    void asynchronous_agent_without_an_output_key_is_invoked_again() {
        RecordingStore store = new RecordingStore();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(detached("detached", this::awaitRelease), step("b"))
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("done");
        assertThat(invoked).containsExactly("b");

        // the copy saved once the agent was submitted, before the step after it
        String savedAfterTheSubmission = store.savedScopes.stream()
                .filter(scope -> scope.contains(RECORD))
                .findFirst()
                .orElseThrow();

        invoked.clear();
        release.countDown();
        Workflow resumed = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(detached("detached again", () -> {}), step("b"))
                .output(scope -> "done")
                .agenticScopeStore(store.holdingOnly(savedAfterTheSubmission))
                .build();
        assertThat(resumed.run(MEMORY_ID, "in")).isEqualTo("done");
        await().atMost(10, SECONDS).until(() -> invoked.contains("detached again") && invoked.contains("b"));
    }

    @Test
    void record_of_an_asynchronous_agent_is_saved_only_while_it_runs() {
        RecordingStore store = new RecordingStore();
        assertThat(asyncAgentThenAStep(this::awaitRelease, store).run(MEMORY_ID, "one"))
                .isEqualTo("done");
        assertThat(store.lastSavedScope()).contains(RECORD);

        release.countDown();

        await().atMost(10, SECONDS).until(() -> store.lastSavedScope().contains("\"aOut\":\"a(one)\""));
        assertThat(store.lastSavedScope()).doesNotContain(RECORD);
    }

    @Test
    void scope_of_a_system_without_asynchronous_agents_is_saved_without_a_record() {
        RecordingStore store = new RecordingStore();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("a"), step("b"))
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("done");

        assertThat(store.savedScopes).hasSizeGreaterThan(2).noneMatch(scope -> scope.contains(RECORD));
    }

    @Test
    void failed_asynchronous_agent_is_not_invoked_again() {
        RecordingStore store = new RecordingStore();
        Runnable failing = () -> {
            invoked.add("a failed");
            throw new IllegalStateException("a failed");
        };
        assertThat(asyncAgentThenAStep(failing, store).run(MEMORY_ID, "one")).isEqualTo("done");
        await().atMost(10, SECONDS).until(() -> invoked.contains("a failed"));

        // the failure ended the invocation: the copy saved afterwards has no record of it
        await().atMost(10, SECONDS).until(() -> !store.lastSavedScope().contains(RECORD));

        invoked.clear();
        assertThat(asyncAgentThenAStep(() -> {}, store.holdingOnly(store.lastSavedScope()))
                        .run(MEMORY_ID, "two"))
                .isEqualTo("done");
        await().atMost(10, SECONDS).until(() -> invoked.size() == 2);
        assertThat(invoked).containsExactlyInAnyOrder("a(two)", "b");
    }

    @Test
    void recorded_agent_that_is_not_in_the_system_anymore_is_not_invoked_again() {
        RecordingStore store = new RecordingStore();
        assertThat(asyncAgentThenAStep(this::awaitRelease, store).run(MEMORY_ID, "one"))
                .isEqualTo("done");
        String savedWhenTheCallEnded = store.lastSavedScope();

        // the system changed since: its first agent is another one, so the recorded one cannot be found
        invoked.clear();
        JsonInMemoryAgenticScopeStore storeAfterCrash = store.holdingOnly(savedWhenTheCallEnded);
        Workflow changed = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("replacement"), step("b"))
                .output(scope -> "done")
                .agenticScopeStore(storeAfterCrash)
                .build();
        assertThat(changed.run(MEMORY_ID, "two")).isEqualTo("done");

        assertThat(invoked).containsExactly("replacement", "b");
        assertThat(storeAfterCrash.getJson(storeAfterCrash.getAllKeys().iterator().next()))
                .doesNotContain(RECORD);
    }

    /**
     * Invokes its asynchronous subagent, then decides what comes next only once the call of the root agent is over
     * and that subagent completed, as a planner asking a model would after the caller gave up, and invokes the other
     * subagent.
     */
    private static class DecidingLatePlanner implements Planner {

        private final CountDownLatch deciding;
        private final CountDownLatch rootCallOver;
        private List<AgentInstance> subagents;

        DecidingLatePlanner(CountDownLatch deciding, CountDownLatch rootCallOver) {
            this.deciding = deciding;
            this.rootCallOver = rootCallOver;
        }

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            this.subagents = initPlanningContext.subagents();
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(subagents.get(0));
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            if (!planningContext.previousAgentInvocation().agentName().equals("a")) {
                return done();
            }
            deciding.countDown();
            try {
                rootCallOver.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            // waits for the asynchronous agent
            planningContext.agenticScope().readState("aOut");
            return call(subagents.get(1));
        }
    }

    @Test
    void nested_system_outliving_its_root_call_goes_on_after_an_asynchronous_agent_that_completed_before_it_moved_on()
            throws Exception {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        CountDownLatch deciding = new CountDownLatch(1);
        CountDownLatch rootCallOver = new CountDownLatch(1);
        CountDownLatch wentOn = new CountDownLatch(1);
        Object nested = AgenticServices.plannerBuilder()
                .subAgents(new AsyncAgent(invoked, () -> {}), AgenticServices.agentAction(scope -> wentOn.countDown()))
                .planner(() -> new DecidingLatePlanner(deciding, rootCallOver))
                .build();
        Workflow workflow = AgenticServices.parallelBuilder(Workflow.class)
                .subAgents(nested, step("sibling"))
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();

        // the caller is interrupted while the nested system is still deciding: its call fails, and the nested
        // system goes on, on the thread that the parallel workflow gave it
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                workflow.run(MEMORY_ID, "one");
            } catch (RuntimeException e) {
                failure.set(e);
            }
        });
        caller.start();
        assertThat(deciding.await(10, SECONDS)).isTrue();
        caller.interrupt();
        caller.join(10_000);
        assertThat(failure.get()).hasRootCauseInstanceOf(InterruptedException.class);

        rootCallOver.countDown();

        // the agent had completed when the nested system recorded it: its result is settled and saved at once
        assertThat(wentOn.await(10, SECONDS))
                .as("the nested system invoked its next agent")
                .isTrue();
        AgenticScopeKey key = new AgenticScopeKey(Workflow.class.getName(), MEMORY_ID);
        await().atMost(10, SECONDS).until(() -> store.getJson(key).contains("\"aOut\":\"a(one)\""));
        await().atMost(10, SECONDS).until(() -> !store.getJson(key).contains(RECORD));
    }
}
