package dev.langchain4j.agentic.patterns;

import static dev.langchain4j.agentic.patterns.cascade.ConfidenceCascadePlanner.QUESTION_NAME;
import static dev.langchain4j.agentic.patterns.decisionscheduler.DecisionSchedulerPlanner.DEFAULT_USEFULNESS_LEVELS;
import static dev.langchain4j.agentic.patterns.decisionscheduler.DecisionSchedulerPlanner.GOAL_QUESTION_NAME;
import static dev.langchain4j.agentic.resume.ResumeConformance.assertSoundResume;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.patterns.bdi.BDIPlanner;
import dev.langchain4j.agentic.patterns.bdi.Desire;
import dev.langchain4j.agentic.patterns.blackboard.BlackboardPlanner;
import dev.langchain4j.agentic.patterns.cascade.ConfidenceCascadePlanner;
import dev.langchain4j.agentic.patterns.debate.DebatePlanner;
import dev.langchain4j.agentic.patterns.decisionrouter.DecisionRouterPlanner;
import dev.langchain4j.agentic.patterns.decisionscheduler.DecisionSchedulerPlanner;
import dev.langchain4j.agentic.patterns.goap.GoalOrientedPlanner;
import dev.langchain4j.agentic.patterns.p2p.P2PPlanner;
import dev.langchain4j.agentic.patterns.voting.VotingPlanner;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.resume.ResumeConformance.AgentRuns;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopePersister;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.model.decision.request.FieldsInput;
import dev.langchain4j.model.decision.response.DecisionAnswer;
import dev.langchain4j.model.decision.response.ScaleAnswer;
import dev.langchain4j.model.decision.response.YesNoAnswer;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockDecisionModel;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Resuming each agentic pattern from every copy of its scope that it saves, as after a crash.
 */
class PatternsResumeTest {

    private static final String MEMORY_ID = "resume";

    public interface Workflow {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    /**
     * An agent computing its output from one input, completing later than the agents with a shorter delay in the
     * first run, so that the order of the agents invoked at once is fixed.
     */
    private static Object agent(AgentRuns runs, String name, String inputKey, String outputKey, long firstRunDelay) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    if (firstRunDelay > 0 && runs.firstRun()) {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(firstRunDelay));
                    }
                    String value = outputKey + "(" + scope.readState(inputKey) + ")";
                    runs.completed(name);
                    return value;
                })
                .name(name)
                .description("Computes " + outputKey + " from " + inputKey)
                .inputs(new AgentArgument(String.class, inputKey))
                .outputKey(outputKey)
                .build();
    }

    private static Object agent(AgentRuns runs, String name, String inputKey, String outputKey) {
        return agent(runs, name, inputKey, outputKey, 0);
    }

    /** Three agents, each needing the output of the previous one: input, x, y, goal. */
    private static Object[] chain(AgentRuns runs) {
        return new Object[] {agent(runs, "a", "input", "x"), agent(runs, "b", "x", "y"), agent(runs, "c", "y", "goal")};
    }

    // ── Goal oriented ──

    @Test
    void goal_oriented() {
        assertSoundResume(runs -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(chain(runs))
                .outputKey("goal")
                .planner(GoalOrientedPlanner::new)
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void goal_oriented_called_again_on_the_same_memory_id_computes_its_goal_again() {
        AgenticScopePersister.setStore(new JsonInMemoryStore());
        try {
            AtomicInteger invocations = new AtomicInteger();
            Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                    .subAgents(
                            countingAgent(invocations, "a", "input", "x"),
                            countingAgent(invocations, "b", "x", "y"),
                            countingAgent(invocations, "c", "y", "goal"))
                    .outputKey("goal")
                    .planner(GoalOrientedPlanner::new)
                    .build();

            assertThat(workflow.run(MEMORY_ID, "first")).isEqualTo("goal(y(x(first)))");
            assertThat(invocations).hasValue(3);

            // the goal and the outputs it was computed from are in the scope: they belong to the previous call
            assertThat(workflow.run(MEMORY_ID, "second")).isEqualTo("goal(y(x(second)))");
            assertThat(invocations).hasValue(6);
        } finally {
            AgenticScopePersister.setStore(null);
        }
    }

    private static Workflow goalOriented(List<String> invoked, AgenticScopeStore store, String secondAgentName) {
        return AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        recordingAgent(invoked, "a", "input", "x"),
                        recordingAgent(invoked, secondAgentName, "x", "y"),
                        recordingAgent(invoked, "c", "y", "goal"))
                .outputKey("goal")
                .planner(GoalOrientedPlanner::new)
                .agenticScopeStore(store)
                .build();
    }

    @Test
    void goal_oriented_interrupted_in_a_later_call_on_the_same_memory_id_goes_on_with_its_path() {
        List<String> invoked = new CopyOnWriteArrayList<>();
        RecordingStore store = new RecordingStore();
        Workflow workflow = goalOriented(invoked, store, "b");
        assertThat(workflow.run(MEMORY_ID, "first")).isEqualTo("goal(y(x(first)))");
        assertThat(workflow.run(MEMORY_ID, "second")).isEqualTo("goal(y(x(second)))");

        // the copy saved once the first agent of the second call completed still holds the goal of the first call,
        // and the value it was computed from: the scope alone does not tell that they are still to compute
        int afterItsFirstAgent = store.firstCopyHolding("x(second)");
        assertThat(store.saves.get(afterItsFirstAgent)).contains("y(x(first))").contains("goal(y(x(first)))");
        invoked.clear();
        assertThat(goalOriented(invoked, store.holdingOnly(afterItsFirstAgent), "b")
                        .run(MEMORY_ID, "second"))
                .isEqualTo("goal(y(x(second)))");
        assertThat(invoked).containsExactly("b", "c");

        // and the one saved once its second agent completed still holds that goal
        int afterItsSecondAgent = store.firstCopyHolding("y(x(second))");
        assertThat(store.saves.get(afterItsSecondAgent)).contains("goal(y(x(first)))");
        invoked.clear();
        assertThat(goalOriented(invoked, store.holdingOnly(afterItsSecondAgent), "b")
                        .run(MEMORY_ID, "second"))
                .isEqualTo("goal(y(x(second)))");
        assertThat(invoked).containsExactly("c");
    }

    @Test
    void goal_oriented_whose_saved_path_names_an_agent_it_no_longer_has_plans_its_path_again() {
        List<String> invoked = new CopyOnWriteArrayList<>();
        RecordingStore store = new RecordingStore();
        assertThat(goalOriented(invoked, store, "b").run(MEMORY_ID, "in")).isEqualTo("goal(y(x(in)))");

        // the copy saved once the first agent completed is resumed by a system whose second agent is another one
        invoked.clear();
        assertThat(goalOriented(invoked, store.holdingOnly(store.firstCopyHolding("x(in)")), "replacement")
                        .run(MEMORY_ID, "in"))
                .isEqualTo("goal(y(x(in)))");

        // the saved path cannot be followed: the goal is planned as for a new call, which computes everything again
        assertThat(invoked).containsExactly("a", "replacement", "c");
    }

    private static Object recordingAgent(List<String> invoked, String name, String inputKey, String outputKey) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    invoked.add(name);
                    return outputKey + "(" + scope.readState(inputKey) + ")";
                })
                .name(name)
                .inputs(new AgentArgument(String.class, inputKey))
                .outputKey(outputKey)
                .build();
    }

    private static Object countingAgent(AtomicInteger invocations, String name, String inputKey, String outputKey) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    invocations.incrementAndGet();
                    return outputKey + "(" + scope.readState(inputKey) + ")";
                })
                .name(name)
                .inputs(new AgentArgument(String.class, inputKey))
                .outputKey(outputKey)
                .build();
    }

    static class JsonInMemoryStore implements AgenticScopeStore {

        private final Map<AgenticScopeKey, String> scopes = new ConcurrentHashMap<>();

        @Override
        public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
            scopes.put(key, AgenticScopeSerializer.toJson(agenticScope));
            return true;
        }

        @Override
        public Optional<DefaultAgenticScope> load(AgenticScopeKey key) {
            return Optional.ofNullable(scopes.get(key)).map(AgenticScopeSerializer::fromJson);
        }

        @Override
        public boolean delete(AgenticScopeKey key) {
            return scopes.remove(key) != null;
        }

        @Override
        public Set<AgenticScopeKey> getAllKeys() {
            return scopes.keySet();
        }
    }

    /** A store keeping every copy of the scope that it is given. */
    static class RecordingStore extends JsonInMemoryStore {

        final List<String> saves = new CopyOnWriteArrayList<>();
        private AgenticScopeKey key;

        @Override
        public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
            this.key = key;
            saves.add(AgenticScopeSerializer.toJson(agenticScope));
            return super.save(key, agenticScope);
        }

        /** The position of the first copy holding the given value. */
        int firstCopyHolding(String value) {
            for (int i = 0; i < saves.size(); i++) {
                if (saves.get(i).contains(value)) {
                    return i;
                }
            }
            throw new AssertionError("No saved copy of the scope holds '" + value + "'");
        }

        /** A store holding only the copy at the given position, as after a crash that followed its save. */
        JsonInMemoryStore holdingOnly(int copy) {
            JsonInMemoryStore store = new JsonInMemoryStore();
            store.save(key, AgenticScopeSerializer.fromJson(saves.get(copy)));
            return store;
        }
    }

    // ── Peer-to-peer ──

    private static void awaitCompletion(CountDownLatch completed) {
        try {
            assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @ParameterizedTest
    @CsvSource({"false, 2", "true, 2", "false, 10", "true, 10"})
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void parallel_peers_finish_before_checking_the_limit_or_the_answer(boolean humanFirst, int limit) {
        CountDownLatch firstNotified = new CountDownLatch(1);
        List<String> invoked = new CopyOnWriteArrayList<>();
        JsonInMemoryStore store = new JsonInMemoryStore();
        Supplier<Workflow> system = () -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.<String>nonAiAgentBuilder(scope -> {
                                    if (humanFirst) {
                                        awaitCompletion(firstNotified);
                                    }
                                    invoked.add("work");
                                    return "done";
                                })
                                .name("work")
                                .inputs(new AgentArgument(String.class, "input"))
                                .outputKey("workResult")
                                .build(),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Approve")
                                .inputKey(String.class, "input")
                                .outputKey("answer")
                                .responseProvider(() -> {
                                    if (!humanFirst) {
                                        awaitCompletion(firstNotified);
                                    }
                                    invoked.add("ask");
                                    return new SuspendedResponse<>("approval");
                                })
                                .build())
                .outputKey("answer")
                .planner(() ->
                        new P2PPlanner(limit, scope -> {
                            // With the higher limit only the answer can terminate the planner.
                            assertThat(scope.hasState("answer")).isTrue();
                            return "yes".equals(scope.readState("answer"));
                        }) {
                            @Override
                            public Action nextAction(PlanningContext context) {
                                Action action = super.nextAction(context);
                                firstNotified.countDown();
                                return action;
                            }
                        })
                .agenticScopeStore(store)
                .build();

        var suspended = catchThrowableOfType(
                AgenticSystemSuspendedException.class, () -> system.get().run(MEMORY_ID, "in"));
        assertThat(suspended.scope().pendingResponseIds()).containsExactly("approval");
        Workflow restarted = system.get();
        // The second call loads the checkpoint and must still wait for the same answer.
        var waiting = catchThrowableOfType(AgenticSystemSuspendedException.class, () -> restarted.run(MEMORY_ID, "in"));
        assertThat(waiting.scope().completePendingResponse("approval", "yes")).isTrue();
        assertThat(restarted.run(MEMORY_ID, "in")).isEqualTo("yes");
        assertThat(invoked).containsExactlyElementsOf(humanFirst ? List.of("ask", "work") : List.of("work", "ask"));
    }

    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void peer_publishing_a_question_during_the_exit_condition_suspends() {
        CountDownLatch deciding = new CountDownLatch(1);
        AtomicInteger questions = new AtomicInteger();
        JsonInMemoryStore store = new JsonInMemoryStore();
        Supplier<Workflow> system = () -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(AgenticServices.humanInTheLoopBuilder()
                        .description("Approve")
                        .inputKey(String.class, "input")
                        .outputKey("answer")
                        .async(true)
                        .responseProvider(() -> {
                            awaitCompletion(deciding);
                            questions.incrementAndGet();
                            return new SuspendedResponse<>("approval");
                        })
                        .build())
                .outputKey("answer")
                .planner(() -> new P2PPlanner(10, scope -> {
                    deciding.countDown();
                    return "yes".equals(scope.readState("answer"));
                }))
                .agenticScopeStore(store)
                .build();

        var suspended = catchThrowableOfType(
                AgenticSystemSuspendedException.class, () -> system.get().run(MEMORY_ID, "in"));
        assertThat(suspended.scope().pendingResponseIds()).containsExactly("approval");
        Workflow restarted = system.get();
        var waiting = catchThrowableOfType(AgenticSystemSuspendedException.class, () -> restarted.run(MEMORY_ID, "in"));
        assertThat(waiting.scope().completePendingResponse("approval", "yes")).isTrue();
        assertThat(restarted.run(MEMORY_ID, "in")).isEqualTo("yes");
        assertThat(questions.get()).isOne();
    }

    @Test
    void peer_to_peer() {
        assertSoundResume(runs -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(chain(runs))
                .outputKey("goal")
                .planner(() -> new P2PPlanner(10))
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void peer_to_peer_with_agents_running_at_once() {
        // x and y are both computed from the input, at once, and the goal from y. In every run y comes well after
        // x: a peer-to-peer agent whose input is written while another agent notifies the planner can run twice
        assertSoundResume(runs -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        agent(runs, "a", "input", "x"),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
                                    String value = "y(" + scope.readState("input") + ")";
                                    runs.completed("b");
                                    return value;
                                })
                                .name("b")
                                .inputs(new AgentArgument(String.class, "input"))
                                .outputKey("y")
                                .build(),
                        agent(runs, "c", "y", "goal"))
                .outputKey("goal")
                .planner(() -> new P2PPlanner(10))
                .build()
                .run(MEMORY_ID, "in"));
    }

    // ── Blackboard ──

    @Test
    void blackboard() {
        assertSoundResume(runs -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(chain(runs))
                .outputKey("goal")
                .planner(BlackboardPlanner::new)
                .build()
                .run(MEMORY_ID, "in"));
    }

    // ── Voting ──

    private static Object voter(AgentRuns runs, String name, Object vote, long firstRunDelay) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    if (firstRunDelay > 0 && runs.firstRun()) {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(firstRunDelay));
                    }
                    runs.completed(name);
                    return vote;
                })
                .name(name)
                .inputs(new AgentArgument(String.class, "input"))
                .outputKey(name + "Vote")
                .build();
    }

    @Test
    void voting_waits_for_the_human_vote() {
        var voter = AgenticServices.humanInTheLoopBuilder()
                .description("Vote")
                .outputKey("vote")
                .responseProvider(() -> new SuspendedResponse<>("ballot"))
                .build();
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(voter)
                .planner(() -> new VotingPlanner(votes -> {
                    assertThat(votes).containsExactly("yes");
                    return votes.iterator().next();
                }))
                .agenticScopeStore(new JsonInMemoryStore())
                .build();

        var suspended =
                catchThrowableOfType(AgenticSystemSuspendedException.class, () -> workflow.run(MEMORY_ID, "in"));
        assertThat(suspended.scope().completePendingResponse("ballot", "yes")).isTrue();
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("yes");
    }

    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void asynchronous_and_synchronous_votes_survive_a_partial_answer_and_restart() {
        CountDownLatch submitted = new CountDownLatch(1);
        List<String> invoked = new CopyOnWriteArrayList<>();
        JsonInMemoryStore store = new JsonInMemoryStore();
        Supplier<Workflow> system = () -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.humanInTheLoopBuilder()
                                .description("First vote")
                                .outputKey("first")
                                .async(true)
                                .responseProvider(() -> {
                                    awaitCompletion(submitted);
                                    invoked.add("first");
                                    return new SuspendedResponse<>("first");
                                })
                                .build(),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Second vote")
                                .outputKey("second")
                                .responseProvider(() -> {
                                    awaitCompletion(submitted);
                                    invoked.add("second");
                                    return new SuspendedResponse<>("second");
                                })
                                .build())
                .planner(() ->
                        new VotingPlanner(votes -> {
                            assertThat(votes).containsExactly("yes", "no");
                            return "counted";
                        }) {
                            @Override
                            public Action nextAction(PlanningContext context) {
                                Action action = super.nextAction(context);
                                // The first submission has been recorded while its provider is still running.
                                submitted.countDown();
                                return action;
                            }
                        })
                .agenticScopeStore(store)
                .build();

        Workflow workflow = system.get();
        var suspended =
                catchThrowableOfType(AgenticSystemSuspendedException.class, () -> workflow.run(MEMORY_ID, "in"));
        assertThat(suspended.scope().pendingResponseIds()).containsExactlyInAnyOrder("first", "second");
        assertThat(suspended.scope().completePendingResponse("second", "no")).isTrue();
        var partial = catchThrowableOfType(AgenticSystemSuspendedException.class, () -> workflow.run(MEMORY_ID, "in"));
        assertThat(partial.scope().pendingResponseIds()).containsExactly("first");

        Workflow restarted = system.get();
        var waiting = catchThrowableOfType(AgenticSystemSuspendedException.class, () -> restarted.run(MEMORY_ID, "in"));
        assertThat(waiting.scope().pendingResponseIds()).containsExactly("first");
        assertThat(waiting.scope().completePendingResponse("first", "yes")).isTrue();
        assertThat(restarted.run(MEMORY_ID, "in")).isEqualTo("counted");
        assertThat(invoked).containsExactlyInAnyOrder("first", "second");
    }

    @Test
    void voting() {
        assertSoundResume(runs -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        voter(runs, "voter1", "A", 0), voter(runs, "voter2", "B", 300), voter(runs, "voter3", "B", 600))
                .outputKey("vote")
                .planner(VotingPlanner::new)
                .build()
                .run(MEMORY_ID, "in"));
    }

    public enum Verdict {
        APPROVE,
        REJECT
    }

    public interface VerdictWorkflow {

        @Agent
        Verdict run(@MemoryId String memoryId, @V("input") String input);
    }

    @Test
    void voting_on_values_that_are_not_strings() {
        assertSoundResume(runs -> AgenticServices.plannerBuilder(VerdictWorkflow.class)
                .subAgents(
                        voter(runs, "voter1", Verdict.REJECT, 0),
                        voter(runs, "voter2", Verdict.APPROVE, 300),
                        voter(runs, "voter3", Verdict.APPROVE, 600))
                .outputKey("vote")
                .planner(VotingPlanner::new)
                .build()
                .run(MEMORY_ID, "in"));
    }

    public interface AnswerWorkflow {

        @Agent
        YesNoAnswer run(@MemoryId String memoryId, @V("input") String input);
    }

    @Test
    void voting_on_answers_of_decision_agents() {
        // neither the votes nor the result, both saved in the execution state, are of a type the scope can read back
        // as it is: they are saved in the persistable form of the answers
        assertSoundResume(runs -> AgenticServices.plannerBuilder(AnswerWorkflow.class)
                .subAgents(
                        voter(runs, "voter1", YesNoAnswer.from(0.1), 0),
                        voter(runs, "voter2", YesNoAnswer.from(0.9), 300),
                        voter(runs, "voter3", YesNoAnswer.from(0.9), 600))
                .planner(VotingPlanner::new)
                .build()
                .run(MEMORY_ID, "in"));
    }

    /** A result of a type that is not registered with the serializer of the scope, which cannot read it back. */
    public record Tally(int votes) {}

    public interface TallyWorkflow {

        @Agent
        Tally run(@MemoryId String memoryId, @V("input") String input);
    }

    @Test
    void voting_whose_result_cannot_be_saved_with_its_completion() {
        // the copy saved once the last voter voted holds the votes, without the result: the voting resumed from it
        // has no voter left to invoke, and returns the result from its votes
        assertSoundResume(runs -> AgenticServices.plannerBuilder(TallyWorkflow.class)
                .subAgents(
                        voter(runs, "voter1", "A", 0), voter(runs, "voter2", "B", 300), voter(runs, "voter3", "B", 600))
                .planner(() -> new VotingPlanner(votes -> new Tally(votes.size())))
                .build()
                .run(MEMORY_ID, "in"));
    }

    // ── Debate ──

    private static Object debater(AgentRuns runs, String name, String position, long firstRunDelay) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    if (firstRunDelay > 0 && runs.firstRun()) {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(firstRunDelay));
                    }
                    // the round is told by what the debaters said before
                    String round = scope.readState(DebatePlanner.DEBATE_CONTEXT_KEY, "")
                                    .isEmpty()
                            ? "1"
                            : "2";
                    runs.completed(name);
                    return position + round;
                })
                .name(name)
                .inputs(new AgentArgument(String.class, "input"))
                .outputKey(name + "Position")
                .build();
    }

    @Test
    void debate() {
        assertSoundResume(runs -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        debater(runs, "optimist", "pro", 0),
                        debater(runs, "pessimist", "con", 300),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    // the positions are listed in the order the debaters first spoke, which
                                    // is not fixed when they run at once
                                    String verdict = "verdict on "
                                            + scope.readState(DebatePlanner.DEBATE_CONTEXT_KEY, "")
                                                    .lines()
                                                    .sorted()
                                                    .collect(Collectors.joining("; "));
                                    runs.completed("judge");
                                    return verdict;
                                })
                                .name("judge")
                                .inputs(new AgentArgument(String.class, DebatePlanner.DEBATE_CONTEXT_KEY))
                                .outputKey("verdict")
                                .build())
                .outputKey("verdict")
                .planner(() -> new DebatePlanner(2))
                .build()
                .run(MEMORY_ID, "in"));
    }

    // ── BDI ──

    /** The agents of a BDI system are referenced by type, so each one has its own class. */
    public static class Collector {

        private final AgentRuns runs;

        Collector(AgentRuns runs) {
            this.runs = runs;
        }

        @Agent(outputKey = "collected")
        public String collect(@V("input") String input) {
            runs.completed("collector");
            return "collected(" + input + ")";
        }
    }

    public static class Analyst {

        private final AgentRuns runs;

        Analyst(AgentRuns runs) {
            this.runs = runs;
        }

        @Agent(outputKey = "analysis")
        public String analyze(@V("collected") String collected) {
            runs.completed("analyst");
            return "analysis(" + collected + ")";
        }
    }

    public static class Reporter {

        private final AgentRuns runs;

        Reporter(AgentRuns runs) {
            this.runs = runs;
        }

        @Agent(outputKey = "report")
        public String report(@V("analysis") String analysis) {
            runs.completed("reporter");
            return "report(" + analysis + ")";
        }
    }

    @Test
    void bdi() {
        assertSoundResume(runs -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(new Collector(runs), new Analyst(runs), new Reporter(runs))
                .outputKey("report")
                .planner(() -> new BDIPlanner(List.of(
                        Desire.of("understand", 1, "input", "analysis", Collector.class, Analyst.class),
                        Desire.of("report", 1, "analysis", "report", Reporter.class))))
                .build()
                .run(MEMORY_ID, "in"));
    }

    // ── Decision router ──

    public interface RouterWorkflow {

        @Agent
        Map<String, Object> ask(@MemoryId String memoryId, @V("input") String input);
    }

    @Test
    void decision_router_activating_two_agents() {
        assertSoundResume(runs -> AgenticServices.plannerBuilder(RouterWorkflow.class)
                .subAgents(
                        agent(runs, "medical", "input", "medicalAnswer"),
                        agent(runs, "legal", "input", "legalAnswer", 300),
                        agent(runs, "technical", "input", "technicalAnswer"))
                .outputKey("answers")
                .planner(() -> new DecisionRouterPlanner(
                        MockDecisionModel.thatAnswers(Map.of(
                                        "medical", YesNoAnswer.from(0.9),
                                        "legal", YesNoAnswer.from(0.8),
                                        "technical", YesNoAnswer.from(0.1)))
                                .thenRepeats(),
                        0.5))
                .build()
                .ask(MEMORY_ID, "in"));
    }

    // ── Patterns nested in a workflow, which save the scope at each of their own steps ──

    @Test
    void voting_nested_in_a_sequence() {
        assertSoundResume(runs -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        agent(runs, "a", "input", "x"),
                        AgenticServices.plannerBuilder()
                                .subAgents(
                                        voter(runs, "voter1", "A", 0),
                                        voter(runs, "voter2", "B", 300),
                                        voter(runs, "voter3", "B", 600))
                                .outputKey("vote")
                                .planner(VotingPlanner::new)
                                .build(),
                        agent(runs, "r", "vote", "goal"))
                .outputKey("goal")
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void goal_oriented_nested_in_a_sequence() {
        assertSoundResume(runs -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.plannerBuilder()
                                .subAgents(chain(runs))
                                .outputKey("goal")
                                .planner(GoalOrientedPlanner::new)
                                .build(),
                        agent(runs, "r", "goal", "out"))
                .outputKey("out")
                .build()
                .run(MEMORY_ID, "in"));
    }

    /** A decision router needs a typed interface, whose arguments are the input of its decision. */
    public interface NestedRouter {

        @Agent
        Map<String, Object> route(@V("input") String input);
    }

    @Test
    void decision_router_nested_in_a_sequence() {
        assertSoundResume(runs -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.plannerBuilder(NestedRouter.class)
                                .subAgents(
                                        agent(runs, "medical", "input", "medicalAnswer"),
                                        agent(runs, "legal", "input", "legalAnswer", 300),
                                        agent(runs, "technical", "input", "technicalAnswer"))
                                .outputKey("answers")
                                .planner(() -> new DecisionRouterPlanner(
                                        MockDecisionModel.thatAnswers(Map.of(
                                                        "medical", YesNoAnswer.from(0.9),
                                                        "legal", YesNoAnswer.from(0.8),
                                                        "technical", YesNoAnswer.from(0.1)))
                                                .thenRepeats(),
                                        0.5))
                                .build(),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    String value = "summary of "
                                            + new TreeMap<>((Map<String, Object>) scope.readState("answers"));
                                    runs.completed("summary");
                                    return value;
                                })
                                .name("summary")
                                .inputs(new AgentArgument(Map.class, "answers"))
                                .outputKey("out")
                                .build())
                .outputKey("out")
                .build()
                .run(MEMORY_ID, "in"));
    }

    // ── Confidence cascade ──

    @Test
    void confidence_cascade_escalating_to_its_last_tier() {
        assertSoundResume(runs -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        agent(runs, "cheap", "input", "cheapAnswer"),
                        agent(runs, "capable", "input", "capableAnswer"),
                        agent(runs, "expert", "input", "expertAnswer"))
                .outputKey("answer")
                // no answer is good enough, so every tier is tried and the last one is returned
                .planner(() -> new ConfidenceCascadePlanner(
                        MockDecisionModel.thatAnswers(Map.of(QUESTION_NAME, YesNoAnswer.from(0.1)))
                                .thenRepeats(),
                        0.5))
                .build()
                .run(MEMORY_ID, "in"));
    }

    // ── Decision scheduler ──

    /** A model that finds useful the agent whose output is missing, in the order x, y, goal. */
    private static MockDecisionModel schedulingModel() {
        return MockDecisionModel.thatAnswers(request -> {
                    Map<String, Object> state = ((FieldsInput) request.input()).fields();
                    String useful = !state.containsKey("x") ? "a" : !state.containsKey("y") ? "b" : "c";
                    Map<String, DecisionAnswer> answers = new LinkedHashMap<>();
                    request.questions()
                            .forEach((name, question) -> answers.put(
                                    name,
                                    GOAL_QUESTION_NAME.equals(name)
                                            ? YesNoAnswer.from(state.containsKey("goal") ? 0.9 : 0.1)
                                            : ScaleAnswer.builder()
                                                    .mean(
                                                            name.equals(useful)
                                                                    ? DEFAULT_USEFULNESS_LEVELS.size() - 1.0
                                                                    : 0.0)
                                                    .build()));
                    return answers;
                })
                .thenRepeats();
    }

    @Test
    void decision_scheduler() {
        assertSoundResume(runs -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(chain(runs))
                .outputKey("goal")
                .planner(() -> DecisionSchedulerPlanner.builder()
                        .decisionModel(schedulingModel())
                        .goal("The goal is computed")
                        .goalThreshold(0.5)
                        .activationThreshold(0.5)
                        .build())
                .build()
                .run(MEMORY_ID, "in"));
    }
}
