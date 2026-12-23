package dev.langchain4j.agentic.patterns;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.internal.AsyncResponse;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.patterns.bdi.BDIPlanner;
import dev.langchain4j.agentic.patterns.bdi.Desire;
import dev.langchain4j.agentic.patterns.blackboard.BlackboardPlanner;
import dev.langchain4j.agentic.patterns.goap.GoalOrientedPlanner;
import dev.langchain4j.agentic.patterns.p2p.P2PPlanner;
import dev.langchain4j.agentic.patterns.voting.VotingPlanner;
import dev.langchain4j.agentic.patterns.voting.VotingStrategy;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.workflow.HumanInTheLoop;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A pattern suspended by a human step that is its last one asks the question once, and tests its conditions, which can
 * read the answer, only when the answer is there.
 */
// on a thread of their own, since the one waiting for a human cannot be interrupted
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PatternsHumanStepTest {

    private static final String MEMORY_ID = "human-step";

    public interface Workflow extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    public static class Drafter {

        private final List<String> invoked;

        Drafter(List<String> invoked) {
            this.invoked = invoked;
        }

        @Agent(name = "drafter", outputKey = "draft")
        public String draft(@V("input") String input) {
            invoked.add("draft");
            return "draft of " + input;
        }
    }

    public static class Reviewer {

        private final List<String> invoked;
        private final Supplier<AgenticScope> scope;

        Reviewer(List<String> invoked, Supplier<AgenticScope> scope) {
            this.invoked = invoked;
            this.scope = scope;
        }

        /** Answers the question of the human step running beside it, as a human who is faster than this agent. */
        @Agent(name = "reviewer", outputKey = "review")
        public String review(@V("draft") String draft) {
            await().atMost(10, SECONDS).until(() -> !scope.get().pendingResponseIds().isEmpty());
            scope.get().completePendingResponse("question", "yes");
            invoked.add("yes");
            return "reviewed";
        }
    }

    public static class Publisher {

        private final List<String> invoked;

        Publisher(List<String> invoked) {
            this.invoked = invoked;
        }

        @Agent(name = "publisher", outputKey = "published")
        public String publish(@V("answer") String answer, @V("review") String review) {
            invoked.add("publish");
            return answer + ", " + review;
        }
    }

    private final List<String> invoked = new CopyOnWriteArrayList<>();

    static Stream<Arguments> patterns() {
        return Stream.of(
                        Map.entry("goal oriented", (Supplier<Planner>) GoalOrientedPlanner::new),
                        Map.entry("blackboard", (Supplier<Planner>)
                                () -> new BlackboardPlanner(PatternsHumanStepTest::approved)),
                        Map.entry("peer to peer", (Supplier<Planner>)
                                () -> new P2PPlanner(10, PatternsHumanStepTest::approved)),
                        Map.entry("bdi", (Supplier<Planner>) () -> new BDIPlanner(List.of(Desire.of(
                                "approval",
                                1,
                                scope -> true,
                                PatternsHumanStepTest::approved,
                                Drafter.class,
                                HumanInTheLoop.class)))))
                .flatMap(pattern -> Stream.of(false, true)
                        .map(restarted -> Arguments.of(pattern.getKey(), pattern.getValue(), restarted)));
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static boolean approved(AgenticScope scope) {
        return "yes".equals(scope.readState("answer"));
    }

    private Workflow workflow(Supplier<Planner> planner, AgenticScopeStore store) {
        return AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        new Drafter(invoked),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Approves the draft")
                                .inputKey(String.class, "draft")
                                .outputKey("answer")
                                .responseProvider(scope -> {
                                    invoked.add("ask");
                                    return new SuspendedResponse<>("question");
                                })
                                .build())
                .outputKey("answer")
                .planner(planner)
                .agenticScopeStore(store)
                .build();
    }

    @ParameterizedTest(name = "{0}, restarted: {2}")
    @MethodSource("patterns")
    void human_step_that_is_the_last_one(String name, Supplier<Planner> planner, boolean restarted) {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        Workflow workflow = workflow(planner, store);
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);

        Workflow resumed = restarted ? workflow(planner, store) : workflow;
        assertThat(resumed.getAgenticScope(MEMORY_ID).completePendingResponse("question", "yes"))
                .isTrue();

        assertThat(resumed.run(MEMORY_ID, "in")).isEqualTo("yes");
        assertThat(invoked).containsExactly("draft", "ask");
    }

    @ParameterizedTest(name = "restarted: {0}")
    @ValueSource(booleans = {false, true})
    void blackboard_keeps_its_invocation_limit_when_resumed(boolean restarted) {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        Supplier<Workflow> system = () -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        new Drafter(invoked),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Approves the draft")
                                .inputKey(String.class, "draft")
                                .outputKey("answer")
                                .responseProvider(scope -> {
                                    invoked.add("ask");
                                    return new SuspendedResponse<>("question");
                                })
                                .build(),
                        AgenticServices.nonAiAgentBuilder(scope -> {
                                    invoked.add("publish");
                                    return "published";
                                })
                                .name("publisher")
                                .inputKey(String.class, "answer")
                                .outputKey("published")
                                .build())
                .outputKey("published")
                .planner(() -> new BlackboardPlanner(scope -> false, 2))
                .agenticScopeStore(store)
                .build();
        Workflow workflow = system.get();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);

        Workflow resumed = restarted ? system.get() : workflow;
        resumed.getAgenticScope(MEMORY_ID).completePendingResponse("question", "yes");

        assertThatThrownBy(() -> resumed.run(MEMORY_ID, "in"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Maximum invocations (2)");
        assertThat(invoked).containsExactly("draft", "ask");
    }

    public static class Invalidator {

        private final List<String> invoked;

        Invalidator(List<String> invoked) {
            this.invoked = invoked;
        }

        @Agent(name = "invalidator", outputKey = "answer")
        public String invalidate(@V("input") String input) {
            invoked.add("invalidate");
            return "stale";
        }
    }

    /**
     * A desire satisfied by the answer of a human, and then no longer satisfied, asks the human again instead of
     * going on from the step after the question.
     */
    @ParameterizedTest(name = "restarted: {0}")
    @ValueSource(booleans = {false, true})
    void bdi_asks_again_when_the_answer_no_longer_satisfies_the_desire(boolean restarted) {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        Supplier<Workflow> system = () -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Approves the draft")
                                .outputKey("answer")
                                .responseProvider(scope -> {
                                    invoked.add("ask");
                                    return new SuspendedResponse<>("question " + invoked.size());
                                })
                                .build(),
                        new Invalidator(invoked))
                .outputKey("answer")
                .planner(() -> new BDIPlanner(List.of(
                        Desire.of("approval", 2, scope -> true, PatternsHumanStepTest::approved, HumanInTheLoop.class),
                        Desire.of(
                                "invalidation",
                                1,
                                scope -> true,
                                scope -> invoked.contains("invalidate"),
                                Invalidator.class))))
                .agenticScopeStore(store)
                .build();
        Workflow workflow = system.get();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);

        Workflow resumed = restarted ? system.get() : workflow;
        assertThat(resumed.getAgenticScope(MEMORY_ID).completePendingResponse("question 1", "yes"))
                .isTrue();

        assertThatThrownBy(() -> resumed.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        assertThat(invoked).containsExactly("ask", "invalidate", "ask");
        assertThat(resumed.getAgenticScope(MEMORY_ID).pendingResponseIds()).containsExactly("question 3");
    }

    public static class Checker {

        private final List<String> invoked;
        private final Supplier<AgenticScope> scope;
        private final CountDownLatch started;

        Checker(List<String> invoked, Supplier<AgenticScope> scope, CountDownLatch started) {
            this.invoked = invoked;
            this.scope = scope;
            this.started = started;
        }

        /** Checks the draft, and the first one only once the human was asked to revise it. */
        @Agent(name = "checker", outputKey = "checked")
        public String check(@V("draft") String draft) {
            if (draft.equals("original")) {
                started.countDown();
                await().atMost(10, SECONDS).until(() -> !scope.get().pendingResponseIds().isEmpty());
            }
            invoked.add("check " + draft);
            return "checked " + draft;
        }
    }

    public static class Notifier {

        private final List<String> invoked;

        Notifier(List<String> invoked) {
            this.invoked = invoked;
        }

        @Agent(name = "notifier", outputKey = "notified")
        public String notify(@V("checked") String checked) {
            invoked.add("notify " + checked);
            return "notified";
        }
    }

    /**
     * The peers that completed before the planner suspended are invoked again on resume when the answer activates
     * them, also beside another peer.
     */
    @ParameterizedTest(name = "restarted: {0}")
    @ValueSource(booleans = {false, true})
    void peers_that_completed_before_the_suspension_run_again_when_the_answer_activates_them(boolean restarted) {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        AtomicReference<Workflow> workflow = new AtomicReference<>();
        // the checker reads the original draft before the human replaces it with a pending revision
        CountDownLatch checkerStarted = new CountDownLatch(1);
        Supplier<Workflow> system = () -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        new Checker(invoked, () -> workflow.get().getAgenticScope(MEMORY_ID), checkerStarted),
                        new Notifier(invoked),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Revises the draft")
                                .inputKey(String.class, "input")
                                .outputKey("draft")
                                .responseProvider(scope -> {
                                    awaitUninterruptibly(checkerStarted);
                                    invoked.add("ask");
                                    return new SuspendedResponse<>("question");
                                })
                                .build())
                .beforeCall(scope -> scope.writeStateIfAbsent("draft", "original"))
                .outputKey("checked")
                .planner(() -> new P2PPlanner(10))
                .agenticScopeStore(store)
                .build();
        workflow.set(system.get());
        assertThatThrownBy(() -> workflow.get().run(MEMORY_ID, "in"))
                .isInstanceOf(AgenticSystemSuspendedException.class);

        if (restarted) {
            workflow.set(system.get());
        }
        workflow.get().getAgenticScope(MEMORY_ID).completePendingResponse("question", "revised");

        assertThat(workflow.get().run(MEMORY_ID, "in")).isEqualTo("checked revised");
        assertThat(invoked).contains("check revised");
    }

    /**
     * The peers suspend by themselves while a question is unanswered, without any of their agents being suspended, so
     * they go on as soon as an agent completes and finds the answer.
     */
    @Test
    void peers_go_on_when_the_answer_arrives_while_one_of_them_is_running() {
        AtomicReference<Workflow> workflow = new AtomicReference<>();
        workflow.set(AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        new Drafter(invoked),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Approves the draft")
                                .inputKey(String.class, "draft")
                                .outputKey("answer")
                                .responseProvider(scope -> {
                                    invoked.add("ask");
                                    return new SuspendedResponse<>("question");
                                })
                                .build(),
                        new Reviewer(invoked, () -> workflow.get().getAgenticScope(MEMORY_ID)),
                        new Publisher(invoked))
                .outputKey("published")
                .planner(() -> new P2PPlanner(10, scope -> scope.hasState("published")))
                .agenticScopeStore(new JsonInMemoryAgenticScopeStore())
                .build());

        assertThat(workflow.get().run(MEMORY_ID, "in")).isEqualTo("yes, reviewed");
        assertThat(invoked).containsExactly("draft", "ask", "yes", "publish");
    }

    /**
     * A peer leaves its question while the planner, which had found no question in the scope, is testing its exit
     * condition for another peer. The condition reads the answer: the system suspends, instead of waiting for it
     * with the planner locked, and the peer that had completed is not invoked again when the system is resumed.
     */
    @Test
    void peer_that_leaves_its_question_while_the_exit_condition_is_tested_suspends_the_system() {
        CountDownLatch conditionTested = new CountDownLatch(1);
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(
                        new Drafter(invoked),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Approves the publication")
                                .inputKey(String.class, "input")
                                .outputKey("answer")
                                .responseProvider(scope -> {
                                    awaitUninterruptibly(conditionTested);
                                    invoked.add("ask");
                                    return new SuspendedResponse<>("question");
                                })
                                .build(),
                        AgenticServices.nonAiAgentBuilder(scope -> {
                                    invoked.add("publish");
                                    return "published, " + scope.readState("answer");
                                })
                                .name("publisher")
                                .inputKey(String.class, "answer")
                                .outputKey("published")
                                .build())
                .outputKey("published")
                .planner(() -> new P2PPlanner(10, scope -> {
                    conditionTested.countDown();
                    // the question arrives now, after the planner checked that the scope was waiting for none
                    await().atMost(10, SECONDS).until(() -> scope.state().containsKey("answer"));
                    scope.readState("answer");
                    return scope.hasState("published");
                }))
                .agenticScopeStore(new JsonInMemoryAgenticScopeStore())
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        assertThat(invoked).containsExactly("draft", "ask");

        workflow.getAgenticScope(MEMORY_ID).completePendingResponse("question", "yes");
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("published, yes");
        assertThat(invoked).containsExactly("draft", "ask", "publish");
    }

    public interface Voting extends AgenticScopeAccess {

        @Agent
        Object vote(@MemoryId String memoryId, @V("input") String input);
    }

    /** A voting among two agents, which vote what they are given, and a human. */
    private static Voting voting(VotingStrategy strategy, Object firstVote, Object secondVote, AgenticScopeStore store) {
        return AgenticServices.plannerBuilder(Voting.class)
                .subAgents(
                        AgenticServices.nonAiAgentBuilder(scope -> firstVote)
                                .name("first")
                                .outputKey("firstVote")
                                .build(),
                        AgenticServices.nonAiAgentBuilder(scope -> secondVote)
                                .name("second")
                                .outputKey("secondVote")
                                .build(),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Votes")
                                .outputKey("humanVote")
                                .responseProvider(scope -> new SuspendedResponse<>("vote"))
                                .build())
                .planner(() -> new VotingPlanner(strategy))
                .agenticScopeStore(store)
                .build();
    }

    private static Object voteOfTheHuman(Supplier<Voting> system, boolean restarted, Object vote) {
        Voting voting = system.get();
        assertThatThrownBy(() -> voting.vote(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        Voting resumed = restarted ? system.get() : voting;
        resumed.getAgenticScope(MEMORY_ID).completePendingResponse("vote", vote);
        return resumed.vote(MEMORY_ID, "in");
    }

    /** The vote of a human is counted once it is given: here it decides the majority. */
    @ParameterizedTest(name = "restarted: {0}")
    @ValueSource(booleans = {false, true})
    void voting_counts_the_vote_of_a_human(boolean restarted) {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        assertThat(voteOfTheHuman(
                        () -> voting(VotingStrategy.majority(), "approve", "reject", store), restarted, "approve"))
                .isEqualTo("approve");
    }

    /** The votes are aggregated only when they are all there, so a strategy never gets a vote that is still awaited. */
    @ParameterizedTest(name = "restarted: {0}")
    @ValueSource(booleans = {false, true})
    void voting_aggregates_the_votes_once_the_human_voted(boolean restarted) {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        assertThat(voteOfTheHuman(() -> voting(VotingStrategy.average(), 4, 6, store), restarted, 8))
                .isEqualTo(6.0);
    }

    /** A human who answers with no value does not vote: the votes of the other voters are aggregated. */
    @ParameterizedTest(name = "restarted: {0}")
    @ValueSource(booleans = {false, true})
    void voting_does_not_count_a_vote_of_a_human_given_with_no_value(boolean restarted) {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        assertThat(voteOfTheHuman(() -> voting(VotingStrategy.average(), 4, 6, store), restarted, null))
                .isEqualTo(5.0);
    }

    /** So does a voter that returns no value, as one that is skipped. */
    @Test
    void voting_does_not_count_a_vote_with_no_value() {
        Voting voting = AgenticServices.plannerBuilder(Voting.class)
                .subAgents(voter("first", 4), voter("second", null), voter("third", 6))
                .planner(() -> new VotingPlanner(VotingStrategy.average()))
                .build();

        assertThat(voting.vote(MEMORY_ID, "in")).isEqualTo(5.0);
    }

    private static Object voter(String name, Object vote) {
        return AgenticServices.nonAiAgentBuilder(scope -> vote)
                .name(name)
                .outputKey(name + "Vote")
                .build();
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The voting does not wait for a voter that is still running asynchronously, on the thread that told it of the
     * last voter: it suspends with nothing to answer, and counts the votes when it is called again.
     */
    @Test
    void voting_suspends_while_an_asynchronous_voter_is_still_running() {
        CountDownLatch pollsOpen = new CountDownLatch(1);
        Voting voting = AgenticServices.plannerBuilder(Voting.class)
                .subAgents(
                        voter("first", "approve"),
                        voter("second", "reject"),
                        AgenticServices.nonAiAgentBuilder(scope -> {
                                    waitFor(pollsOpen);
                                    return "approve";
                                })
                                .name("late")
                                .outputKey("lateVote")
                                .async(true)
                                .build())
                .planner(() -> new VotingPlanner(VotingStrategy.majority()))
                .agenticScopeStore(new JsonInMemoryAgenticScopeStore())
                .build();

        assertThatThrownBy(() -> voting.vote(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        assertThat(voting.getAgenticScope(MEMORY_ID).pendingResponseIds()).isEmpty();

        pollsOpen.countDown();
        // the call waits for the voter of the suspended one, which is still running, before it starts
        assertThat(voting.vote(MEMORY_ID, "in")).isEqualTo("approve");
    }

    /**
     * A human asked on another thread can leave the question between the moment the planner is told of that voter
     * and the one it looks at the vote: the vote is the answer, never the response that is still to be completed.
     */
    @ParameterizedTest(name = "restarted: {0}")
    @ValueSource(booleans = {false, true})
    void voting_counts_the_vote_of_a_human_asked_while_the_planner_is_told_of_it(boolean restarted) {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        CountDownLatch plannerTold = new CountDownLatch(1);
        Supplier<Voting> system = () -> AgenticServices.plannerBuilder(Voting.class)
                .subAgents(
                        voter("first", 4),
                        voter("second", 6),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Votes")
                                .outputKey("humanVote")
                                .async(true)
                                .responseProvider(scope -> {
                                    waitFor(plannerTold);
                                    return new SuspendedResponse<>("vote");
                                })
                                .build())
                .planner(() -> new VotingPlanner(VotingStrategy.average()) {
                    @Override
                    public Action nextAction(PlanningContext planningContext) {
                        if ("askUser".equals(planningContext.previousAgentInvocation().agentName())
                                && planningContext.agenticScope().state().get("humanVote")
                                        instanceof AsyncResponse<?> response) {
                            plannerTold.countDown();
                            await().atMost(10, SECONDS).until(response::isDone);
                        }
                        return super.nextAction(planningContext);
                    }
                })
                .agenticScopeStore(store)
                .build();

        assertThat(voteOfTheHuman(system, restarted, 8)).isEqualTo(6.0);
    }

    /** The vote of a voter that is asked or runs on another thread is read from its output key, so it needs one. */
    @Test
    void voting_refuses_voters_whose_vote_can_be_delayed_sharing_an_output_key() {
        Voting voting = AgenticServices.plannerBuilder(Voting.class)
                .subAgents(
                        voter("first", "approve"),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Votes")
                                .responseProvider(scope -> new SuspendedResponse<>("first vote"))
                                .build(),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Votes too")
                                .responseProvider(scope -> new SuspendedResponse<>("second vote"))
                                .build())
                .planner(VotingPlanner::new)
                .build();

        assertThatThrownBy(() -> voting.vote(MEMORY_ID, "in"))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("'askUser'")
                .hasMessageContaining("output key 'response'");
    }

    @Test
    void voting_refuses_an_asynchronous_voter_without_output_key() {
        Voting voting = AgenticServices.plannerBuilder(Voting.class)
                .subAgents(
                        voter("first", "approve"),
                        AgenticServices.nonAiAgentBuilder(scope -> "approve")
                                .name("late")
                                .async(true)
                                .build())
                .planner(VotingPlanner::new)
                .build();

        assertThatThrownBy(() -> voting.vote(MEMORY_ID, "in"))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("'late'")
                .hasMessageContaining("output key");
    }

    public static class KeylessAsker {

        @Agent(name = "asker")
        public Object ask() {
            return new SuspendedResponse<>("vote");
        }
    }

    /** A voter that cannot be told from the others before it votes fails the voting when its vote is delayed. */
    @Test
    void voting_refuses_a_delayed_vote_without_output_key() {
        Voting voting = AgenticServices.plannerBuilder(Voting.class)
                .subAgents(voter("first", "approve"), new KeylessAsker())
                .planner(VotingPlanner::new)
                .build();

        assertThatThrownBy(() -> voting.vote(MEMORY_ID, "in"))
                .hasMessageContaining("'asker'")
                .hasMessageContaining("output key");
    }
}
