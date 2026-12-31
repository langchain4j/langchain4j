package dev.langchain4j.agentic.resume;

import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.internal.PendingResponse;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What a planner is told of when its agentic system is resumed after the planner could not choose what comes next,
 * since it read an answer that was still awaited: each agent that had completed, once, with its own output, and
 * without the agent being invoked again.
 */
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SuspensionReplayTest {

    private static final String MEMORY_ID = "replay";

    public interface Workflow extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    public interface ItemsWorkflow extends AgenticScopeAccess {

        @Agent
        List<String> run(@MemoryId String memoryId, @V("items") List<String> items);
    }

    private final JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
    private final List<String> invoked = new CopyOnWriteArrayList<>();

    private Object human(String outputKey) {
        return AgenticServices.humanInTheLoopBuilder()
                .description("Answers")
                .outputKey(outputKey)
                .responseProvider(scope -> {
                    invoked.add("ask");
                    return new SuspendedResponse<>("question");
                })
                .build();
    }

    private Object agent(String name, String outputKey) {
        return AgenticServices.nonAiAgentBuilder(scope -> {
                    invoked.add(name);
                    return "output of " + name;
                })
                .name(name)
                .outputKey(outputKey)
                .build();
    }

    /** Completes once the question is there, so that the planner cannot be told of it before the system is resumed. */
    private Object agentAfterTheQuestion(String name, String outputKey) {
        return AgenticServices.nonAiAgentBuilder(scope -> {
                    awaitQuestion(scope);
                    invoked.add(name);
                    return "output of " + name;
                })
                .name(name)
                .outputKey(outputKey)
                .build();
    }

    private static void awaitQuestion(AgenticScope scope) {
        while (!scope.state().containsKey("answer")) {
            Thread.onSpinWait();
        }
    }

    /** Calls all its agents, and reads the answer each time it is told of one of them. */
    private static class RecordingPlanner implements Planner {

        private final List<String> told = new ArrayList<>();
        private final Consumer<PlanningContext> whenToldWithTheAnswer;
        private List<AgentInstance> agents;

        RecordingPlanner(Consumer<PlanningContext> whenToldWithTheAnswer) {
            this.whenToldWithTheAnswer = whenToldWithTheAnswer;
        }

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            agents = initPlanningContext.subagents();
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(agents);
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            told.add(String.valueOf(planningContext.previousAgentInvocation().output()));
            planningContext.agenticScope().readState("answer");
            whenToldWithTheAnswer.accept(planningContext);
            return told.size() < agents.size()
                    ? done()
                    : done(told.stream().sorted().collect(toList()).toString());
        }

        @Override
        public Map<String, Object> executionState() {
            // not a copy: what the planner does to it after the state was taken must not reach the saved position
            return Map.of("told", told);
        }

        @Override
        public void restoreExecutionState(Map<String, Object> state) {
            if (state.get("told") instanceof List<?> saved) {
                saved.forEach(output -> told.add(output.toString()));
            }
        }
    }

    private Workflow workflow(Consumer<PlanningContext> whenToldWithTheAnswer, Object... agents) {
        return AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(agents)
                .planner(() -> new RecordingPlanner(whenToldWithTheAnswer))
                .agenticScopeStore(store)
                .build();
    }

    private String suspendAnswerAndResume(Supplier<Workflow> system, boolean restarted) {
        Workflow workflow = system.get();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "original"))
                .isInstanceOf(AgenticSystemSuspendedException.class);
        Workflow resumed = restarted ? system.get() : workflow;
        assertThat(resumed.getAgenticScope(MEMORY_ID).completePendingResponse("question", "yes"))
                .isTrue();
        return resumed.run(MEMORY_ID, "original");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void each_agent_is_reported_once_with_its_own_output(boolean restarted) {
        // the second agent writes the state that the arguments of the call are written to again when it is resumed
        assertThat(suspendAnswerAndResume(
                        () -> workflow(
                                context -> {},
                                human("answer"),
                                agentAfterTheQuestion("a", "input"),
                                agentAfterTheQuestion("b", "input")),
                        restarted))
                .isEqualTo("[output of a, output of b, yes]");
        assertThat(invoked).containsExactlyInAnyOrder("ask", "a", "b");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void equal_agents_are_told_apart(boolean restarted) {
        // registered twice, they are equal but for their ids, and only the first one completes before the suspension
        AtomicBoolean first = new AtomicBoolean(true);
        Object same = AgenticServices.nonAiAgentBuilder(scope -> {
                    if (!first.getAndSet(false)) {
                        awaitQuestion(scope);
                        scope.readState("answer");
                    }
                    invoked.add("same");
                    return "output of same";
                })
                .name("same")
                .outputKey("same")
                .build();
        assertThat(suspendAnswerAndResume(
                        () -> workflow(context -> {}, human("answer"), same, same), restarted))
                .isEqualTo("[output of same, output of same, yes]");
        assertThat(invoked).containsExactlyInAnyOrder("ask", "same", "same");
    }

    @Test
    void checkpoint_taken_while_the_planner_is_told_keeps_the_agents_it_was_not_told_of_yet() {
        InMemoryAgenticScopeStore history = new InMemoryAgenticScopeStore();
        List<AgenticScopeCheckpoint> checkpoints = new ArrayList<>();
        List<String> tellings = new ArrayList<>();
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(human("answer"), agentAfterTheQuestion("a", "a"), agentAfterTheQuestion("b", "b"))
                .planner(() -> new RecordingPlanner(context -> {
                    tellings.add(context.previousAgentInvocation().agentName());
                    if (tellings.size() == 2) {
                        checkpoints.add(context.agenticScope().checkpoint("while told of the second agent"));
                    }
                }))
                .agenticScopeStore(history)
                .build();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        scope.completePendingResponse("question", "yes");
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("[output of a, output of b, yes]");

        workflow.getAgenticScope(MEMORY_ID).rollback(checkpoints.get(0).id());

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("[output of a, output of b, yes]");
        assertThat(invoked).containsExactlyInAnyOrder("ask", "a", "b");
    }

    @Test
    void question_left_while_the_planner_is_told_is_saved() {
        Supplier<Workflow> system = () -> workflow(
                context -> {
                    if (!context.agenticScope().hasState("second answer")) {
                        context.agenticScope().writeState("second answer", new SuspendedResponse<>("second question"));
                    }
                    context.agenticScope().readState("second answer");
                },
                human("answer"),
                agentAfterTheQuestion("a", "a"));
        assertThatThrownBy(() -> suspendAnswerAndResume(system, true))
                .isInstanceOf(AgenticSystemSuspendedException.class);

        Workflow restarted = system.get();
        AgenticScope scope = restarted.getAgenticScope(MEMORY_ID);
        assertThat(scope.pendingResponseIds()).containsExactly("second question");
        scope.completePendingResponse("second question", "no");

        assertThat(restarted.run(MEMORY_ID, "original")).isEqualTo("[output of a, yes]");
        assertThat(invoked).containsExactlyInAnyOrder("ask", "a");
    }

    /** Has nothing to save once it is over, and fails when it is asked for its state then. */
    private static class NoStateOnceDonePlanner implements Planner {

        private AgentInstance current;

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            current = initPlanningContext.subagents().get(0);
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(current);
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            current = null;
            return done("over");
        }

        @Override
        public Map<String, Object> executionState() {
            return Map.of("current", current.agentId());
        }
    }

    @Test
    void planner_that_completed_is_not_asked_for_its_state() {
        Workflow workflow = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(agent("a", "a"))
                .planner(NoStateOnceDonePlanner::new)
                .build();
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("over");
    }

    public static class ItemMapper {

        @Agent(outputKey = "mapped")
        public String map(@V("item") String item) {
            return "mapped-" + item;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"one", "one,two"})
    void mapper_keeps_its_results_while_another_branch_waits_for_an_answer(String items) {
        for (boolean restarted : new boolean[] {false, true}) {
            String memoryId = MEMORY_ID + restarted;
            Supplier<ItemsWorkflow> system = () -> AgenticServices.sequenceBuilder(ItemsWorkflow.class)
                    .subAgents(AgenticServices.parallelBuilder()
                            .executor(Runnable::run) // the question is there when the mapper completes
                            .subAgents(
                                    human("answer"),
                                    AgenticServices.parallelMapperBuilder()
                                            .subAgents(new ItemMapper())
                                            .itemsProvider("items")
                                            .outputKey("results")
                                            .build())
                            .build())
                    .outputKey("results")
                    .agenticScopeStore(store)
                    .build();
            ItemsWorkflow workflow = system.get();
            List<String> input = List.of(items.split(","));
            assertThatThrownBy(() -> workflow.run(memoryId, input)).isInstanceOf(AgenticSystemSuspendedException.class);
            ItemsWorkflow resumed = restarted ? system.get() : workflow;
            resumed.getAgenticScope(memoryId).completePendingResponse("question", "yes");
            assertThat(resumed.run(memoryId, input))
                    .isEqualTo(input.stream().map(item -> "mapped-" + item).toList());
        }
    }

    public interface AnswersMapper extends AgenticScopeAccess {

        @Agent
        List<String> run(@MemoryId String memoryId, @V("items") List<String> items);
    }

    public static class Asker {

        @Agent(outputKey = "asked")
        public Object ask(@V("item") String item) {
            return item.equals("blocking") ? new PendingResponse<>(item) : new SuspendedResponse<>(item);
        }
    }

    @Test
    void mapper_suspends_without_waiting_for_a_blocking_response_of_an_earlier_item() {
        AnswersMapper mapper = AgenticServices.parallelMapperBuilder(AnswersMapper.class)
                .subAgents(new Asker())
                .itemsProvider("items")
                .agenticScopeStore(store)
                .build();
        assertThatThrownBy(() -> mapper.run(MEMORY_ID, List.of("blocking", "suspending")))
                .isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = mapper.getAgenticScope(MEMORY_ID);
        scope.completePendingResponse("blocking", "1");
        scope.completePendingResponse("suspending", "2");
        assertThat(mapper.run(MEMORY_ID, List.of("blocking", "suspending"))).containsExactly("1", "2");
    }
}
