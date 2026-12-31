package dev.langchain4j.agentic.resume;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.agent.ErrorContext;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.internal.CrossAgentCompensation;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.observability.MonitoredExecution;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.invocation.LangChain4jManaged;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.awaitility.core.ConditionTimeoutException;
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

    private Workflow producerThenConsumer(boolean producerIsBlocked, AgenticScopeStore store) {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    if (producerIsBlocked) {
                                        awaitRelease();
                                    }
                                    return "produced";
                                })
                                .name("producer")
                                .outputKey("b")
                                .async(true)
                                .build(),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    String consumed = "consumed " + scope.readState("b");
                                    invoked.add(consumed);
                                    return consumed;
                                })
                                .name("consumer")
                                .outputKey("a")
                                .async(true)
                                .build())
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();
    }

    /** The second agent reads what the first one writes, and the key of the second comes first in a hash map. */
    @Test
    void asynchronous_agents_are_invoked_again_in_the_order_they_were_submitted() {
        RecordingStore store = new RecordingStore();
        producerThenConsumer(true, store).run(MEMORY_ID, "one");
        String savedWhenTheCallEnded = store.lastSavedScope();
        assertThat(savedWhenTheCallEnded).contains(RECORD).contains("producer").contains("consumer");

        producerThenConsumer(false, store.holdingOnly(savedWhenTheCallEnded)).run(MEMORY_ID, "two");

        // the next call waited for the two agents of the previous one, invoked again one after the other, and then
        // submitted its own
        await().atMost(10, SECONDS).until(() -> invoked.size() == 2);
        assertThat(invoked).containsOnly("consumed produced");
    }

    /** An asynchronous agent of the first call only, and a step that writes its output key before it completes. */
    private Workflow asyncAgentOvertakenByAStep(Runnable beforeTheAgentCompletes, AgenticScopeStore store) {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.conditionalBuilder()
                                .subAgents(
                                        scope -> "one".equals(scope.readState("input")),
                                        new AsyncAgent(invoked, beforeTheAgentCompletes))
                                .build(),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> "b(" + scope.readState("input") + ")")
                                .name("b")
                                .outputKey("aOut")
                                .build())
                .output(scope -> scope.readState("aOut"))
                .agenticScopeStore(store)
                .build();
    }

    /**
     * The result of an agent that completes after its output key was written again is dropped. So an agent that was
     * lost while the key holds what somebody else wrote is not invoked again: its record must not stay in the scope,
     * where the agent would be invoked again by whatever call comes after the key is removed.
     */
    @Test
    void lost_asynchronous_agent_whose_output_key_was_written_by_another_agent_is_forgotten() {
        RecordingStore store = new RecordingStore();
        assertThat(asyncAgentOvertakenByAStep(this::awaitRelease, store).run(MEMORY_ID, "one"))
                .isEqualTo("b(one)");
        String savedWhenTheCallEnded = store.lastSavedScope();
        assertThat(savedWhenTheCallEnded).contains(RECORD);

        RecordingStore storeAfterTheCrash = new RecordingStore();
        storeAfterTheCrash.save(
                store.getAllKeys().iterator().next(), AgenticScopeSerializer.fromJson(savedWhenTheCallEnded));
        Workflow restarted = asyncAgentOvertakenByAStep(() -> {}, storeAfterTheCrash);
        assertThat(restarted.run(MEMORY_ID, "two")).isEqualTo("b(two)");

        assertThat(storeAfterTheCrash.lastSavedScope()).doesNotContain(RECORD);
        assertThat(invoked).isEmpty();
    }

    public interface TextWorkflow {

        @Agent
        String run(@MemoryId String memoryId, @V("text") String text);
    }

    /** An asynchronous agent that writes its result in the place of the argument of the root agent that it reads. */
    public static class AsyncEditor {

        private final Runnable beforeCompleting;

        AsyncEditor(Runnable beforeCompleting) {
            this.beforeCompleting = beforeCompleting;
        }

        @Agent(name = "editor", outputKey = "text", async = true)
        public String edit(@V("text") String text) {
            beforeCompleting.run();
            return text + "+edited";
        }
    }

    private TextWorkflow asyncEditor(Runnable beforeTheEditorCompletes, AgenticScopeStore store) {
        return AgenticServices.sequenceBuilder(TextWorkflow.class)
                .subAgents(new AsyncEditor(beforeTheEditorCompletes), step("b"))
                .output(scope -> scope.readState("text"))
                .agenticScopeStore(store)
                .build();
    }

    /** The resumed call writes its arguments again, and one of them is under the output key of the lost agent. */
    @Test
    void lost_asynchronous_agent_writing_an_argument_of_the_root_agent_is_invoked_again_by_the_resumed_call() {
        RecordingStore store = new RecordingStore();
        CompletableFuture<String> interrupted =
                CompletableFuture.supplyAsync(() -> asyncEditor(this::awaitRelease, store).run(MEMORY_ID, "draft"));
        await().atMost(10, SECONDS).until(() -> invoked.contains("b") && store.lastSavedScope().contains(RECORD));
        String savedBeforeTheCrash = store.lastSavedScope();

        assertThat(asyncEditor(() -> {}, store.holdingOnly(savedBeforeTheCrash)).run(MEMORY_ID, "draft"))
                .isEqualTo("draft+edited");

        release.countDown();
        assertThat(interrupted).succeedsWithin(10, SECONDS).isEqualTo("draft+edited");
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

    private static final AgenticScopeKey KEY = new AgenticScopeKey(Workflow.class.getName(), MEMORY_ID);

    private Workflow parallelWithANestedAsyncAgent(
            Runnable beforeTheAgentCompletes, Runnable beforeTheStep, AgenticScopeStore store) {
        return AgenticServices.parallelBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.sequenceBuilder()
                                .subAgents(new AsyncAgent(invoked, beforeTheAgentCompletes))
                                .build(),
                        AgenticServices.agentAction(scope -> {
                            beforeTheStep.run();
                            invoked.add("b");
                        }))
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();
    }

    /**
     * The planner of a parallel system has no state, so nothing of the root call is in a copy saved before one of
     * its own agents completed, like the one of an asynchronous agent submitted by a system nested in it.
     */
    @Test
    void call_resumed_before_its_first_step_completed_does_not_wait_for_the_asynchronous_agent_it_invokes_again() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        Predicate<AgenticScopeCheckpoint> submission = checkpoint -> "a".equals(checkpoint.agentName());
        parallelWithANestedAsyncAgent(
                        this::awaitRelease,
                        () -> await().atMost(10, SECONDS)
                                .until(() -> store.checkpoints(KEY).stream().anyMatch(submission)),
                        store)
                .run(MEMORY_ID, "one");
        AgenticScopeCheckpoint submitted =
                store.checkpoints(KEY).stream().filter(submission).findFirst().orElseThrow();
        InMemoryAgenticScopeStore afterTheCrash = new InMemoryAgenticScopeStore();
        afterTheCrash.saveCheckpoint(
                KEY, submitted, store.loadCheckpoint(KEY, submitted.id()).orElseThrow());

        // the agent that is invoked again completes only after the other one ran, as it could in the first run
        invoked.clear();
        Runnable untilTheOtherAgentRan = () -> {
            try {
                await().atMost(5, SECONDS).until(() -> invoked.contains("b"));
            } catch (ConditionTimeoutException e) {
                invoked.add("b did not run while a was running");
            }
        };
        assertThat(parallelWithANestedAsyncAgent(untilTheOtherAgentRan, () -> {}, afterTheCrash)
                        .run(MEMORY_ID, "one"))
                .isEqualTo("done");
        await().atMost(10, SECONDS).until(() -> invoked.contains("a(one)"));
        assertThat(invoked).containsExactly("b", "a(one)");
    }

    @Test
    void asynchronous_agent_of_a_nested_system_is_invoked_again_with_an_agent_monitor() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        Predicate<AgenticScopeCheckpoint> submission = checkpoint -> "a".equals(checkpoint.agentName());
        parallelWithANestedAsyncAgent(
                        this::awaitRelease,
                        () -> await().atMost(10, SECONDS)
                                .until(() -> store.checkpoints(KEY).stream().anyMatch(submission)),
                        store)
                .run(MEMORY_ID, "one");
        AgenticScopeCheckpoint submitted =
                store.checkpoints(KEY).stream().filter(submission).findFirst().orElseThrow();
        InMemoryAgenticScopeStore afterTheCrash = new InMemoryAgenticScopeStore();
        afterTheCrash.saveCheckpoint(
                KEY, submitted, store.loadCheckpoint(KEY, submitted.id()).orElseThrow());

        // the agent of the first run is still blocked: the restarted system records its invocations apart
        List<String> invokedAfterTheCrash = new CopyOnWriteArrayList<>();
        AgentMonitor monitor = new AgentMonitor();
        Workflow restarted = AgenticServices.parallelBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.sequenceBuilder()
                                .subAgents(new AsyncAgent(invokedAfterTheCrash, () -> {}))
                                .build(),
                        AgenticServices.agentAction(scope -> invokedAfterTheCrash.add("b")))
                .output(scope -> "done")
                .agenticScopeStore(afterTheCrash)
                .listener(monitor)
                .build();

        assertThat(restarted.run(MEMORY_ID, "one")).isEqualTo("done");
        await().atMost(10, SECONDS).until(() -> invokedAfterTheCrash.contains("a(one)"));
        assertThat(invokedAfterTheCrash).containsExactlyInAnyOrder("a(one)", "b");
        await().atMost(10, SECONDS).until(() -> monitor.successfulExecutions().size() == 1);
    }

    /** An asynchronous agent that reads the scope itself, so that its record has no arguments. */
    private Object readingTheScope(String name, Runnable beforeCompleting) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    beforeCompleting.run();
                    invoked.add(name + "(" + scope.readState("input") + ")");
                    return name;
                })
                .name(name)
                .outputKey(name + "Out")
                .async(true)
                .build();
    }

    private Workflow readingTheScopeThenAStep(Runnable beforeCompleting, JsonInMemoryAgenticScopeStore store) {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(readingTheScope("r", beforeCompleting), step("b"))
                .beforeCall(scope -> scope.writeState("prepared", "for " + scope.readState("input")))
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();
    }

    @Test
    void asynchronous_agent_reading_the_scope_is_invoked_again_before_a_new_call_writes_its_inputs() {
        RecordingStore store = new RecordingStore();
        assertThat(readingTheScopeThenAStep(this::awaitRelease, store).run(MEMORY_ID, "one"))
                .isEqualTo("done");
        String savedWhenTheCallEnded = store.lastSavedScope();
        assertThat(savedWhenTheCallEnded).contains(RECORD);

        invoked.clear();
        assertThat(readingTheScopeThenAStep(() -> {}, store.holdingOnly(savedWhenTheCallEnded))
                        .run(MEMORY_ID, "two"))
                .isEqualTo("done");

        // the first one is the agent of the previous call, on the input of that call
        await().atMost(10, SECONDS).until(() -> invoked.size() == 3);
        assertThat(invoked.get(0)).isEqualTo("r(one)");
        assertThat(invoked).containsExactlyInAnyOrder("r(one)", "r(two)", "b");
    }

    @Test
    void asynchronous_agents_of_the_previous_call_are_executions_of_their_own_for_a_monitor() {
        RecordingStore store = new RecordingStore();
        AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(readingTheScope("r", this::awaitRelease), readingTheScope("s", this::awaitRelease))
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build()
                .run(MEMORY_ID, "one");

        AgentMonitor monitor = new AgentMonitor();
        List<String> compensated = new CopyOnWriteArrayList<>();
        AtomicBoolean failing = new AtomicBoolean(true);
        Workflow restarted = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        readingTheScope("r", () -> {}),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    String input = String.valueOf(scope.readState("input"));
                                    ((DefaultAgenticScope) scope)
                                            .registerCompensableExecution(
                                                    null, execution -> compensated.add("s(" + input + ")"));
                                    return "s";
                                })
                                .name("s")
                                .outputKey("sOut")
                                .async(true)
                                .build(),
                        AgenticServices.agentAction(scope -> {
                            scope.readState("sOut");
                            if (failing.get()) {
                                throw new IllegalStateException("the new call fails");
                            }
                        }))
                .output(scope -> "done")
                .compensateOnError(true)
                .agenticScopeStore(store.holdingOnly(store.lastSavedScope()))
                .listener(monitor)
                .build();

        assertThatThrownBy(() -> restarted.run(MEMORY_ID, "two")).hasRootCauseMessage("the new call fails");

        // one for each of the two agents, and the new call, which failed and compensates what its own agents did only
        assertThat(monitor.successfulExecutionsFor(MEMORY_ID))
                .extracting(execution -> execution.topLevelInvocations().agent().name())
                .containsExactlyInAnyOrder("r", "s");
        assertThat(compensated).containsExactly("s(two)");
        failing.set(false);
        assertThat(restarted.run(MEMORY_ID, "three")).isEqualTo("done");
    }

    @Test
    void asynchronous_agent_of_the_previous_call_recovered_by_the_error_handler_is_not_a_failed_execution() {
        RecordingStore store = new RecordingStore();
        asyncAgentThenAStep(this::awaitRelease, store).run(MEMORY_ID, "one");

        AgentMonitor monitor = new AgentMonitor();
        AtomicInteger attempts = new AtomicInteger();
        Workflow restarted = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        new AsyncAgent(invoked, () -> {
                            if (attempts.getAndIncrement() == 0) {
                                throw new IllegalStateException("fails once");
                            }
                        }),
                        step("b"))
                .output(scope -> "done")
                .errorHandler(context -> ErrorRecoveryResult.retry())
                .agenticScopeStore(store.holdingOnly(store.lastSavedScope()))
                .listener(monitor)
                .build();

        assertThat(restarted.run(MEMORY_ID, "two")).isEqualTo("done");

        await().atMost(10, SECONDS).until(() -> monitor.ongoingExecutions().isEmpty());
        assertThat(monitor.failedExecutions()).isEmpty();
        assertThat(monitor.successfulExecutionsFor(MEMORY_ID)).hasSize(2);
    }

    /** An asynchronous agent that needs an answer the first time it is asked, as an A2A agent whose task does. */
    public static class Remote {

        private final Runnable beforeCompleting;
        private final AtomicBoolean asking;

        Remote(Runnable beforeCompleting, AtomicBoolean asking) {
            this.beforeCompleting = beforeCompleting;
            this.asking = asking;
        }

        @Agent(name = "remote", outputKey = "fix", async = true)
        public String fix(AgenticScope scope) {
            beforeCompleting.run();
            if (asking.getAndSet(false)) {
                scope.writeState("answer", new SuspendedResponse<>("question"));
                throw new AgenticSystemSuspendedException(scope);
            }
            return "fixed with " + scope.readState("answer");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void asynchronous_agent_of_the_previous_call_that_suspends_when_invoked_again_does_not_break_the_next_calls(
            boolean monitored) {
        RecordingStore store = new RecordingStore();
        // the first agent only takes the place that an asynchronous one has in the system that is restarted: one
        // that is asynchronous here too could still be running when the call ends, and be invoked again as well
        AgenticServices.sequenceBuilder(WorkflowWithScope.class)
                .subAgents(step("audit"), new Remote(this::awaitRelease, new AtomicBoolean()), step("b"))
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build()
                .run(MEMORY_ID, "one");
        String savedWhenTheCallEnded = store.lastSavedScope();
        assertThat(savedWhenTheCallEnded).contains(RECORD).contains("remote");

        AgentMonitor monitor = new AgentMonitor();
        var builder = AgenticServices.sequenceBuilder(WorkflowWithScope.class)
                .subAgents(detached("audit", () -> {}), new Remote(() -> {}, new AtomicBoolean(true)), step("b"))
                .output(scope -> scope.readState("fix"))
                .agenticScopeStore(store.holdingOnly(savedWhenTheCallEnded));
        if (monitored) {
            builder.listener(monitor);
        }
        WorkflowWithScope restarted = builder.build();

        // the agent of the previous call asks its question before the new call starts, which then waits for the answer
        assertThatThrownBy(() -> restarted.run(MEMORY_ID, "two")).isInstanceOf(AgenticSystemSuspendedException.class);
        restarted.getAgenticScope(MEMORY_ID).completePendingResponse("question", "yes");

        assertThat(restarted.run(MEMORY_ID, "two")).isEqualTo("fixed with yes");
        assertThat(restarted.run(MEMORY_ID, "three")).isEqualTo("fixed with yes");
        if (monitored) {
            // the agent of the previous call left no execution behind, and the two calls are one execution each
            await().atMost(10, SECONDS).until(() -> monitor.ongoingExecutions().isEmpty());
            assertThat(monitor.failedExecutions()).isEmpty();
            assertThat(monitor.successfulExecutionsFor(MEMORY_ID))
                    .extracting(execution -> execution.topLevelInvocations().agent().name())
                    .containsExactly("run", "run");
        }
    }

    public interface WorkflowWithScope extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    private Workflow conditionedAsyncAgentThenAStep(
            Predicate<AgenticScope> condition, Runnable beforeCompleting, JsonInMemoryAgenticScopeStore store) {
        Object conditioned = AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    beforeCompleting.run();
                    invoked.add("r");
                    return "r";
                })
                .name("r")
                .outputKey("rOut")
                .async(true)
                .activationCondition("active", condition)
                .build();
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(conditioned, step("b"))
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();
    }

    @Test
    void asynchronous_agent_skipped_when_it_is_invoked_again_is_not_pending_anymore() {
        RecordingStore store = new RecordingStore();
        conditionedAsyncAgentThenAStep(scope -> true, this::awaitRelease, store).run(MEMORY_ID, "one");
        JsonInMemoryAgenticScopeStore afterTheCrash = store.holdingOnly(store.lastSavedScope());
        assertThat(afterTheCrash.getJson(KEY)).contains(RECORD);

        invoked.clear();
        Workflow restarted = conditionedAsyncAgentThenAStep(scope -> false, () -> {}, afterTheCrash);
        assertThat(restarted.run(MEMORY_ID, "two")).isEqualTo("done");

        assertThat(invoked).containsExactly("b");
        assertThat(afterTheCrash.getJson(KEY)).doesNotContain(RECORD);
    }

    @Test
    void asynchronous_agent_that_cannot_be_submitted_again_is_dropped_and_does_not_fail_the_call() {
        RecordingStore store = new RecordingStore();
        conditionedAsyncAgentThenAStep(scope -> true, this::awaitRelease, store).run(MEMORY_ID, "one");
        JsonInMemoryAgenticScopeStore afterTheCrash = store.holdingOnly(store.lastSavedScope());

        // the condition fails for the agent of the previous call only, which is the first one to be invoked
        AtomicInteger evaluations = new AtomicInteger();
        Workflow restarted = conditionedAsyncAgentThenAStep(
                scope -> {
                    if (evaluations.getAndIncrement() == 0) {
                        throw new IllegalStateException("the condition cannot be tested");
                    }
                    return true;
                },
                () -> {},
                afterTheCrash);
        invoked.clear();
        assertThat(restarted.run(MEMORY_ID, "two")).isEqualTo("done");

        await().atMost(10, SECONDS).until(() -> invoked.size() == 2);
        assertThat(invoked).containsExactlyInAnyOrder("r", "b");
        assertThat(evaluations).hasValue(2);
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

    public interface Searcher {

        @UserMessage("Search {{topic}}")
        @Agent(name = "searcher", outputKey = "result", async = true)
        String search(@V("topic") String topic);
    }

    public static class SearchTools {

        @Tool("Searches for a topic")
        public String lookup(@P(name = "topic") String topic) {
            return "results for " + topic;
        }
    }

    public interface TopicsWorkflow {

        @Agent
        String run(@MemoryId String memoryId, @V("topics") List<String> topics);
    }

    /** A mapper with an asynchronous copy of the searcher for each topic, each executing a tool before it answers. */
    private static TopicsWorkflow mapper(
            Runnable beforeTheModelAnswers, AgentMonitor monitor, JsonInMemoryAgenticScopeStore store) {
        MockChatModel model = MockChatModel.thatResponds(request -> {
                    beforeTheModelAnswers.run();
                    return request.messages().stream().anyMatch(ToolExecutionResultMessage.class::isInstance)
                            ? AiMessage.from("done")
                            : AiMessage.from(ToolExecutionRequest.builder()
                                    .id("1")
                                    .name("lookup")
                                    .arguments("{\"topic\": \"any\"}")
                                    .build());
                })
                .thenRepeats();
        return AgenticServices.parallelMapperBuilder(TopicsWorkflow.class)
                .subAgents(AgenticServices.agentBuilder(Searcher.class)
                        .chatModel(model)
                        .tools(new SearchTools())
                        .build())
                .itemsProvider("topics")
                .output(scope -> "done")
                .listener(monitor)
                .agenticScopeStore(store)
                .build();
    }

    @Test
    void tool_executions_of_a_mapper_copy_invoked_again_are_recorded_by_the_monitor() {
        List<String> topics = List.of("one", "two");
        RecordingStore store = new RecordingStore();
        // a mapper waits for its copies, so one can only be lost while the mapper is running
        CompletableFuture<String> crashed = CompletableFuture.supplyAsync(
                () -> mapper(this::awaitRelease, new AgentMonitor(), store).run(MEMORY_ID, topics));
        await().atMost(10, SECONDS)
                .until(() -> store.savedScopes.stream().anyMatch(scope -> scope.contains(RECORD)));
        String savedWhileACopyWasRunning = store.savedScopes.stream()
                .filter(scope -> scope.contains(RECORD))
                .findFirst()
                .orElseThrow();

        AgentMonitor monitor = new AgentMonitor();
        assertThat(mapper(() -> {}, monitor, store.holdingOnly(savedWhileACopyWasRunning))
                        .run(MEMORY_ID, topics))
                .isEqualTo("done");

        await().atMost(10, SECONDS).untilAsserted(() -> {
            List<MonitoredExecution> executions = monitor.successfulExecutions();
            assertThat(executions).hasSize(1);
            assertThat(executions.get(0).topLevelInvocations().nestedInvocations())
                    .extracting(invocation -> invocation.agent().agentId() + " executed "
                            + invocation.toolExecutions().size() + " tool")
                    .containsExactlyInAnyOrder("searcher$0_0 executed 1 tool", "searcher$0_1 executed 1 tool");
        });
        release.countDown();
        assertThat(crashed.orTimeout(10, SECONDS).join()).isEqualTo("done");
    }

    /** An asynchronous agent that writes no result, so nothing in the scope tells its invocations apart. */
    public static class Notifier {

        private final List<String> invoked;
        private final Runnable beforeCompleting;

        Notifier(List<String> invoked, Runnable beforeCompleting) {
            this.invoked = invoked;
            this.beforeCompleting = beforeCompleting;
        }

        @Agent(name = "notifier", async = true)
        public void send(@V("round") Integer round) {
            beforeCompleting.run();
            invoked.add("notified of round " + round);
        }
    }

    private Workflow notifierInALoop(Runnable beforeTheAgentCompletes, JsonInMemoryAgenticScopeStore store) {
        return AgenticServices.loopBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.agentAction(
                                scope -> scope.writeState("round", scope.readState("round", 0) + 1)),
                        new Notifier(invoked, beforeTheAgentCompletes))
                .maxIterations(3)
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();
    }

    @Test
    void overlapping_invocations_of_an_asynchronous_agent_without_an_output_key_are_all_invoked_again() {
        RecordingStore store = new RecordingStore();
        assertThat(notifierInALoop(this::awaitRelease, store).run(MEMORY_ID, "in")).isEqualTo("done");
        assertThat(invoked).isEmpty();
        JsonInMemoryAgenticScopeStore afterTheCrash = store.holdingOnly(store.lastSavedScope());

        assertThat(notifierInALoop(() -> {}, afterTheCrash).run(MEMORY_ID, "in")).isEqualTo("done");

        // the next call waits for the agents of the previous one before it starts its own rounds
        await().atMost(10, SECONDS).until(() -> invoked.size() == 6);
        assertThat(invoked.subList(0, 3))
                .containsExactlyInAnyOrder("notified of round 1", "notified of round 2", "notified of round 3");
        AgenticScopeKey key = new AgenticScopeKey(Workflow.class.getName(), MEMORY_ID);
        await().atMost(10, SECONDS).until(() -> !afterTheCrash.getJson(key).contains(RECORD));
    }

    /** Fails for a style that its error handler has to fix. */
    public static class Writer {

        private final List<String> invoked;
        private final Runnable beforeCompleting;

        Writer(List<String> invoked, Runnable beforeCompleting) {
            this.invoked = invoked;
            this.beforeCompleting = beforeCompleting;
        }

        @Agent(name = "writer", outputKey = "text", async = true)
        public String write(@V("subject") String subject, @V("style") String style) {
            beforeCompleting.run();
            invoked.add(subject + " in " + style);
            if (style.equals("a wrong style")) {
                throw new IllegalStateException("cannot write in " + style);
            }
            return subject + " in " + style;
        }
    }

    public interface WritersWorkflow {

        @Agent
        Object run(
                @MemoryId String memoryId,
                @V("subject") String subject,
                @V("subjects") List<String> subjects,
                @V("style") String style);
    }

    private static ErrorRecoveryResult fixTheStyle(ErrorContext errorContext) {
        errorContext.agenticScope().writeState("style", "a good style");
        return ErrorRecoveryResult.retry();
    }

    private WritersWorkflow writer(Runnable beforeTheAgentCompletes, JsonInMemoryAgenticScopeStore store) {
        return AgenticServices.sequenceBuilder(WritersWorkflow.class)
                .subAgents(new Writer(invoked, beforeTheAgentCompletes), step("b"))
                .output(scope -> "done")
                .errorHandler(AsyncInvocationReplayTest::fixTheStyle)
                .agenticScopeStore(store)
                .build();
    }

    @Test
    void retry_of_an_asynchronous_agent_invoked_again_reads_what_the_error_handler_fixed() {
        RecordingStore store = new RecordingStore();
        writer(this::awaitRelease, store).run(MEMORY_ID, "dragons", List.of(), "a wrong style");
        JsonInMemoryAgenticScopeStore afterTheCrash = store.holdingOnly(store.lastSavedScope());
        invoked.clear();

        writer(() -> {}, afterTheCrash).run(MEMORY_ID, "wizards", List.of(), "a good style");

        await().atMost(10, SECONDS).until(() -> invoked.size() == 4);
        // the recorded arguments, then the ones that are in the scope once the error handler fixed them
        assertThat(invoked.subList(0, 2)).containsExactly("dragons in a wrong style", "dragons in a good style");
        assertThat(invoked).contains("b", "wizards in a good style");
    }

    /** A mapper with an asynchronous copy of the writer for each subject. */
    private WritersWorkflow writerMapper(Runnable beforeTheAgentCompletes, JsonInMemoryAgenticScopeStore store) {
        return AgenticServices.parallelMapperBuilder(WritersWorkflow.class)
                .subAgents(new Writer(invoked, beforeTheAgentCompletes))
                .itemsProvider("subjects")
                .output(scope -> "done")
                .errorHandler(AsyncInvocationReplayTest::fixTheStyle)
                .agenticScopeStore(store)
                .build();
    }

    @Test
    void retry_of_a_mapper_copy_invoked_again_keeps_its_item() {
        RecordingStore store = new RecordingStore();
        CompletableFuture<Object> crashed = CompletableFuture.supplyAsync(() -> writerMapper(this::awaitRelease, store)
                .run(MEMORY_ID, "none", List.of("dragons", "wizards"), "a wrong style"));
        await().atMost(10, SECONDS)
                .until(() -> store.savedScopes.stream().anyMatch(scope -> scope.contains(RECORD)));
        String savedWhileACopyWasRunning = store.savedScopes.stream()
                .filter(scope -> scope.contains(RECORD))
                .findFirst()
                .orElseThrow();

        JsonInMemoryAgenticScopeStore afterTheCrash = store.holdingOnly(savedWhileACopyWasRunning);
        writerMapper(() -> {}, afterTheCrash)
                .run(MEMORY_ID, "none", List.of("dragons", "wizards"), "a wrong style");

        await().atMost(10, SECONDS)
                .untilAsserted(() -> assertThat(invoked)
                        .contains("dragons in a good style", "wizards in a good style")
                        .noneMatch(written -> written.startsWith("none")));
        release.countDown();
        crashed.orTimeout(10, SECONDS).join();
    }

    private Workflow asyncAgentThenAFailure(
            boolean callsATool, Runnable beforeTheAgentCompletes, JsonInMemoryAgenticScopeStore store) {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        new AsyncAgent(invoked, beforeTheAgentCompletes),
                        AgenticServices.agentAction(scope -> {
                            if (callsATool) {
                                ((DefaultAgenticScope) scope)
                                        .registerCompensableExecution(null, execution -> invoked.add("compensated"));
                            }
                            throw new IllegalStateException("the call failed");
                        }))
                .compensateOnError(true)
                .output(scope -> "done")
                .agenticScopeStore(store)
                .build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void asynchronous_agent_of_a_failed_call_is_not_invoked_again_when_that_call_was_compensated(boolean compensated) {
        RecordingStore store = new RecordingStore();
        assertThatThrownBy(() -> asyncAgentThenAFailure(compensated, this::awaitRelease, store)
                        .run(MEMORY_ID, "one"))
                .hasRootCauseMessage("the call failed");
        assertThat(invoked).isEqualTo(compensated ? List.of("compensated") : List.of());
        JsonInMemoryAgenticScopeStore afterTheCrash = store.holdingOnly(store.lastSavedScope());
        invoked.clear();

        asyncAgentThenAStep(() -> {}, afterTheCrash).run(MEMORY_ID, "two");

        await().atMost(10, SECONDS).until(() -> invoked.contains("a(two)") && invoked.contains("b"));
        if (compensated) {
            assertThat(invoked).doesNotContain("a(one)");
        } else {
            assertThat(invoked.get(0)).isEqualTo("a(one)");
        }
    }
}
