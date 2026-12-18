package dev.langchain4j.agentic.patterns;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.patterns.bdi.BDIPlanner;
import dev.langchain4j.agentic.patterns.bdi.Desire;
import dev.langchain4j.agentic.patterns.blackboard.BlackboardPlanner;
import dev.langchain4j.agentic.patterns.goap.GoalOrientedPlanner;
import dev.langchain4j.agentic.patterns.p2p.P2PPlanner;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.workflow.HumanInTheLoop;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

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

    private static class Store implements AgenticScopeStore {

        private final Map<AgenticScopeKey, String> saved = new ConcurrentHashMap<>();

        @Override
        public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
            saved.put(key, AgenticScopeSerializer.toJson(agenticScope));
            return true;
        }

        @Override
        public Optional<DefaultAgenticScope> load(AgenticScopeKey key) {
            return Optional.ofNullable(saved.get(key)).map(AgenticScopeSerializer::fromJson);
        }

        @Override
        public boolean delete(AgenticScopeKey key) {
            return saved.remove(key) != null;
        }

        @Override
        public Set<AgenticScopeKey> getAllKeys() {
            return saved.keySet();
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
        Store store = new Store();
        Workflow workflow = workflow(planner, store);
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);

        Workflow resumed = restarted ? workflow(planner, store) : workflow;
        assertThat(resumed.getAgenticScope(MEMORY_ID).completePendingResponse("question", "yes"))
                .isTrue();

        assertThat(resumed.run(MEMORY_ID, "in")).isEqualTo("yes");
        assertThat(invoked).containsExactly("draft", "ask");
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
                .agenticScopeStore(new Store())
                .build());

        assertThat(workflow.get().run(MEMORY_ID, "in")).isEqualTo("yes, reviewed");
        assertThat(invoked).containsExactly("draft", "ask", "yes", "publish");
    }
}
