package dev.langchain4j.agentic.resume;

import static dev.langchain4j.agentic.resume.ResumeConformance.assertSoundResume;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.resume.ResumeConformance.AgentRuns;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopePersister;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.workflow.HumanInTheLoop;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Resuming an agentic system from each copy of its scope that it saves, for the workflows and for custom planners.
 */
class SoundResumeTest {

    private static final String MEMORY_ID = "resume";

    public interface Workflow {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    /** An agent writing a fixed value under its own name. */
    private static Object step(AgentRuns runs, String name) {
        return AgenticServices.agentAction(scope -> {
            scope.writeState(name, name + "-done");
            runs.completed(name);
        });
    }

    /** As {@link #step}, completing later than its siblings in the first run, so that their order is fixed. */
    private static Object slowStep(AgentRuns runs, String name, long firstRunDelayMillis) {
        return AgenticServices.agentAction(scope -> {
            if (runs.firstRun()) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(firstRunDelayMillis));
            }
            scope.writeState(name, name + "-done");
            runs.completed(name);
        });
    }

    /** An agent counting, in the scope, the executions of all the agents of a loop. */
    private static Object countingStep(AgentRuns runs, String name) {
        return AgenticServices.agentAction(scope -> {
            scope.writeState("count", scope.readState("count", 0) + 1);
            runs.completed(name);
        });
    }

    private static String valuesOf(AgenticScope scope, String... keys) {
        StringBuilder values = new StringBuilder();
        for (String key : keys) {
            values.append(key).append('=').append(scope.readState(key, "<none>")).append(' ');
        }
        return values.toString().trim();
    }

    @Test
    void sequence() {
        assertSoundResume(runs -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step(runs, "a"), step(runs, "b"), step(runs, "c"))
                .output(scope -> valuesOf(scope, "a", "b", "c"))
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void loop_ending_at_its_maximum_number_of_iterations() {
        assertSoundResume(runs -> AgenticServices.loopBuilder(Workflow.class)
                .subAgents(countingStep(runs, "b"), countingStep(runs, "c"))
                .maxIterations(3)
                .exitCondition(scope -> false)
                .output(scope -> "count=" + scope.readState("count", 0))
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void loop_ending_on_its_exit_condition() {
        assertSoundResume(runs -> AgenticServices.loopBuilder(Workflow.class)
                .subAgents(countingStep(runs, "b"), countingStep(runs, "c"))
                .maxIterations(5)
                .exitCondition(scope -> scope.readState("count", 0) >= 3)
                .output(scope -> "count=" + scope.readState("count", 0))
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void parallel() {
        assertSoundResume(runs -> AgenticServices.parallelBuilder(Workflow.class)
                .subAgents(step(runs, "x"), slowStep(runs, "y", 300))
                .output(scope -> valuesOf(scope, "x", "y"))
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void conditional_selecting_one_agent() {
        assertSoundResume(runs -> AgenticServices.conditionalBuilder(Workflow.class)
                .subAgents(scope -> true, step(runs, "selected"))
                .subAgents(scope -> false, step(runs, "other"))
                .output(scope -> valuesOf(scope, "selected", "other"))
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void conditional_selecting_two_agents() {
        assertSoundResume(runs -> AgenticServices.conditionalBuilder(Workflow.class)
                .subAgents(scope -> true, step(runs, "x"), slowStep(runs, "y", 300))
                .subAgents(scope -> false, step(runs, "other"))
                .output(scope -> valuesOf(scope, "x", "y", "other"))
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void conditional_whose_selected_agents_change_what_its_conditions_read() {
        assertSoundResume(runs -> AgenticServices.conditionalBuilder(Workflow.class)
                // true when the call starts, false once x completed: the selection must not be evaluated again
                .subAgents(scope -> !scope.hasState("x"), step(runs, "x"), slowStep(runs, "y", 300))
                .output(scope -> valuesOf(scope, "x", "y"))
                .build()
                .run(MEMORY_ID, "in"));
    }

    public interface MapperWorkflow {

        @Agent
        List<String> mapAll(@MemoryId String memoryId, @V("items") List<String> items);
    }

    /** Maps an item, the later items completing later in the first run, so that their order is fixed. */
    public static class ItemMapper {

        private final AgentRuns runs;

        ItemMapper(AgentRuns runs) {
            this.runs = runs;
        }

        @Agent(outputKey = "mapped")
        public String map(@V("item") String item) {
            if (runs.firstRun()) {
                long position = Long.parseLong(item.substring(1));
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300 * (position - 1)));
            }
            runs.completed("map");
            return "mapped-" + item;
        }
    }

    @Test
    void parallel_mapper() {
        assertSoundResume(runs -> AgenticServices.parallelMapperBuilder(MapperWorkflow.class)
                .subAgents(new ItemMapper(runs))
                .outputKey("results")
                .build()
                .mapAll(MEMORY_ID, List.of("i1", "i2", "i3")));
    }

    @Test
    void loop_nested_in_a_sequence() {
        assertSoundResume(runs -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        step(runs, "a"),
                        AgenticServices.loopBuilder()
                                .subAgents(countingStep(runs, "b"), countingStep(runs, "c"))
                                .maxIterations(2)
                                .exitCondition(scope -> false)
                                .build(),
                        step(runs, "d"))
                .output(scope -> valuesOf(scope, "a", "d") + " count=" + scope.readState("count", 0))
                .build()
                .run(MEMORY_ID, "in"));
    }

    // ── Nested systems, which save the scope at each of their own steps ──

    @Test
    void parallel_nested_in_a_loop() {
        assertSoundResume(runs -> AgenticServices.loopBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.parallelBuilder()
                                .subAgents(step(runs, "x"), slowStep(runs, "y", 200))
                                .build(),
                        step(runs, "z"))
                .maxIterations(2)
                .exitCondition(scope -> false)
                .output(scope -> valuesOf(scope, "x", "y", "z"))
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void sequences_nested_in_a_parallel() {
        assertSoundResume(runs -> AgenticServices.parallelBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.sequenceBuilder()
                                .subAgents(step(runs, "a"), slowStep(runs, "b", 300))
                                .build(),
                        AgenticServices.sequenceBuilder()
                                .subAgents(slowStep(runs, "c", 150), slowStep(runs, "d", 300))
                                .build())
                .output(scope -> valuesOf(scope, "a", "b", "c", "d"))
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void conditional_nested_in_a_sequence() {
        assertSoundResume(runs -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        step(runs, "a"),
                        AgenticServices.conditionalBuilder()
                                .subAgents(scope -> true, step(runs, "x"), slowStep(runs, "y", 200))
                                .build(),
                        step(runs, "e"))
                .output(scope -> valuesOf(scope, "a", "x", "y", "e"))
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void parallel_mapper_nested_in_a_sequence() {
        assertSoundResume(runs -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.agentAction(scope -> {
                            scope.writeState("items", List.of("i1", "i2", "i3"));
                            runs.completed("items");
                        }),
                        AgenticServices.parallelMapperBuilder()
                                .subAgents(new ItemMapper(runs))
                                .itemsProvider("items")
                                .outputKey("results")
                                .build(),
                        step(runs, "after"))
                .output(scope -> scope.readState("results") + " " + valuesOf(scope, "after"))
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void asynchronous_agent_in_a_nested_sequence_still_in_progress() {
        assertSoundResume(runs -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.sequenceBuilder()
                                .subAgents(
                                        asyncStep(runs, "a", "aOut"),
                                        step(runs, "b"),
                                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                                    String value = "c(" + scope.readState("aOut") + ")";
                                                    runs.completed("c");
                                                    return value;
                                                })
                                                .name("c")
                                                .inputs(new AgentArgument(String.class, "aOut"))
                                                .outputKey("cOut")
                                                .build())
                                .build(),
                        step(runs, "d"))
                .output(scope -> valuesOf(scope, "cOut", "d"))
                .build()
                .run(MEMORY_ID, "in"));
    }

    /** An asynchronous agent, still running in the first run when the agent after it is invoked. */
    private static Object asyncStep(AgentRuns runs, String name, String outputKey) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    if (runs.firstRun()) {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
                    }
                    runs.completed(name);
                    return name + "-done";
                })
                .name(name)
                .outputKey(outputKey)
                .async(true)
                .build();
    }

    @Test
    void sequence_with_an_asynchronous_agent_whose_output_the_next_agent_reads() {
        assertSoundResume(runs -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        asyncStep(runs, "a", "aOut"),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    String value = "b(" + scope.readState("aOut") + ")";
                                    runs.completed("b");
                                    return value;
                                })
                                .name("b")
                                .inputs(new AgentArgument(String.class, "aOut"))
                                .outputKey("bOut")
                                .build())
                .outputKey("bOut")
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void sequence_of_asynchronous_agents_whose_outputs_only_the_output_function_reads() {
        assertSoundResume(runs -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(asyncStep(runs, "a", "aOut"), asyncStep(runs, "b", "bOut"))
                .output(scope -> valuesOf(scope, "aOut", "bOut"))
                .build()
                .run(MEMORY_ID, "in"));
    }

    // ── Asynchronous agents that are not direct subagents of the root, invoked again from the record of the scope ──

    @Test
    void asynchronous_agent_in_a_nested_sequence_that_completed_before_it() {
        assertSoundResume(runs -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.sequenceBuilder()
                                .subAgents(asyncStep(runs, "a", "aOut"))
                                .build(),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    String value = "b(" + scope.readState("aOut") + ")";
                                    runs.completed("b");
                                    return value;
                                })
                                .name("b")
                                .inputs(new AgentArgument(String.class, "aOut"))
                                .outputKey("bOut")
                                .build())
                .outputKey("bOut")
                .build()
                .run(MEMORY_ID, "in"));
    }

    /** Maps an item asynchronously, still running in the first run when the mapper is told that it was submitted. */
    public static class AsyncItemMapper {

        private final AgentRuns runs;

        AsyncItemMapper(AgentRuns runs) {
            this.runs = runs;
        }

        @Agent(outputKey = "mapped", async = true)
        public String map(@V("item") String item) {
            if (runs.firstRun()) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
            }
            runs.completed("map");
            return "mapped-" + item;
        }
    }

    @Test
    void parallel_mapper_whose_agent_is_asynchronous() {
        assertSoundResume(runs -> AgenticServices.parallelMapperBuilder(MapperWorkflow.class)
                .subAgents(new AsyncItemMapper(runs))
                .outputKey("results")
                .build()
                .mapAll(MEMORY_ID, List.of("i1", "i2")));
    }

    /** An asynchronous agent that is given its argument, still running in the first run when it is written again. */
    public static class AsyncTopicReader {

        private final AgentRuns runs;

        AsyncTopicReader(AgentRuns runs) {
            this.runs = runs;
        }

        @Agent(outputKey = "aOut", async = true)
        public String read(@V("topic") String topic) {
            if (runs.firstRun()) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
            }
            runs.completed("a");
            return "a(" + topic + ")";
        }
    }

    @Test
    void asynchronous_agent_whose_argument_is_written_again_before_it_completes() {
        // invoked again, the agent runs on the argument it was first given, and not on the one the scope holds by then
        assertSoundResume(runs -> AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.agentAction(scope -> scope.writeState("topic", "first")),
                        new AsyncTopicReader(runs),
                        AgenticServices.agentAction(scope -> scope.writeState("topic", "second")),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    String value = "b(" + scope.readState("aOut") + ")";
                                    runs.completed("b");
                                    return value;
                                })
                                .name("b")
                                .inputs(new AgentArgument(String.class, "aOut"))
                                .outputKey("bOut")
                                .build())
                .outputKey("bOut")
                .build()
                .run(MEMORY_ID, "in"));
    }

    /**
     * Calls all its agents at once and saves nothing: when it resumes, the loop removes from its action the agents
     * that completed.
     */
    public static class AllAtOncePlanner implements Planner {

        private List<AgentInstance> agents;

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            this.agents = initPlanningContext.subagents();
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(agents);
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            return done();
        }
    }

    @Test
    void custom_planner_calling_its_agents_at_once_and_saving_nothing() {
        assertSoundResume(runs -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(step(runs, "x"), slowStep(runs, "y", 300), slowStep(runs, "z", 600))
                .planner(AllAtOncePlanner::new)
                .output(scope -> valuesOf(scope, "x", "y", "z"))
                .build()
                .run(MEMORY_ID, "in"));
    }

    /**
     * Calls all its agents at once and returns a result computed from their outputs, which is in no output key.
     */
    public static class JoiningPlanner implements Planner {

        private List<AgentInstance> agents;
        private int completed;

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            this.agents = initPlanningContext.subagents();
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(agents);
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            if (++completed < agents.size()) {
                return noOp();
            }
            return done(valuesOf(planningContext.agenticScope(), "x", "y"));
        }

        @Override
        public Map<String, Object> executionState() {
            return Map.of("completed", completed);
        }

        @Override
        public void restoreExecutionState(Map<String, Object> state) {
            if (state.get("completed") instanceof Number number) {
                this.completed = number.intValue();
            }
        }
    }

    @Test
    void custom_planner_returning_a_result_that_no_output_key_holds() {
        assertSoundResume(runs -> AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(step(runs, "x"), slowStep(runs, "y", 300))
                .planner(JoiningPlanner::new)
                .build()
                .run(MEMORY_ID, "in"));
    }

    /**
     * Calls all its agents at once, twice: the agents that completed in the first round have to run again in the
     * second one.
     */
    public static class TwoRoundsPlanner implements Planner {

        private List<AgentInstance> agents;
        private int round = 1;
        private int completedInRound;

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            this.agents = initPlanningContext.subagents();
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(agents);
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            if (++completedInRound < agents.size()) {
                return noOp();
            }
            if (round == 2) {
                return done();
            }
            round = 2;
            completedInRound = 0;
            return call(agents);
        }

        @Override
        public Map<String, Object> executionState() {
            return Map.of("round", round, "completedInRound", completedInRound);
        }

        @Override
        public void restoreExecutionState(Map<String, Object> state) {
            if (state.get("round") instanceof Number number) {
                this.round = number.intValue();
            }
            if (state.get("completedInRound") instanceof Number number) {
                this.completedInRound = number.intValue();
            }
        }
    }

    @Test
    void custom_planner_calling_the_same_agents_in_two_rounds() {
        assertSoundResume(runs -> AgenticServices.plannerBuilder(Workflow.class)
                // each agent counts its own executions: the two run at the same time in a resumed call
                .subAgents(
                        AgenticServices.agentAction(scope -> {
                            scope.writeState("xCount", scope.readState("xCount", 0) + 1);
                            runs.completed("x");
                        }),
                        AgenticServices.agentAction(scope -> {
                            if (runs.firstRun()) {
                                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
                            }
                            scope.writeState("yCount", scope.readState("yCount", 0) + 1);
                            runs.completed("y");
                        }))
                .planner(TwoRoundsPlanner::new)
                .output(scope -> "x=" + scope.readState("xCount", 0) + " y=" + scope.readState("yCount", 0))
                .build()
                .run(MEMORY_ID, "in"));
    }

    @Test
    void parallel_block_suspended_by_a_human_step_does_not_run_its_agents_again_when_resumed() {
        AgenticScopePersister.setStore(new JsonInMemoryAgenticScopeStore());
        try {
            AtomicInteger reviews = new AtomicInteger();
            AtomicInteger siblings = new AtomicInteger();
            HumanInTheLoop review = AgenticServices.humanInTheLoopBuilder()
                    .description("Review")
                    .outputKey("approval")
                    .responseProvider(scope -> {
                        reviews.incrementAndGet();
                        return new SuspendedResponse<>("review");
                    })
                    .build();
            Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                    .subAgents(
                            AgenticServices.parallelBuilder()
                                    .subAgents(review, AgenticServices.agentAction(scope -> {
                                        siblings.incrementAndGet();
                                        scope.writeState("sibling", "done");
                                    }))
                                    .build(),
                            AgenticServices.agentAction(scope -> scope.writeState(
                                    "result", scope.readState("approval") + "|" + scope.readState("sibling"))))
                    .outputKey("result")
                    .build();

            AgenticSystemSuspendedException suspended = catchThrowableOfType(
                    AgenticSystemSuspendedException.class, () -> workflow.run(MEMORY_ID, "in"));
            suspended.scope().completePendingResponse("approved");

            assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("approved|done");
            assertThat(reviews).hasValue(1);
            assertThat(siblings).hasValue(1);
        } finally {
            AgenticScopePersister.setStore(null);
        }
    }

    @Test
    void conditional_evaluates_its_conditions_again_when_resumed_after_the_answer_of_a_human() {
        AgenticScopePersister.setStore(new JsonInMemoryAgenticScopeStore());
        try {
            AtomicInteger reviews = new AtomicInteger();
            HumanInTheLoop review = AgenticServices.humanInTheLoopBuilder()
                    .description("Review")
                    .outputKey("approval")
                    .responseProvider(scope -> {
                        reviews.incrementAndGet();
                        return new SuspendedResponse<>("review");
                    })
                    .build();
            Workflow workflow = AgenticServices.conditionalBuilder(Workflow.class)
                    .subAgents(scope -> !scope.hasState("approval"), review)
                    .subAgents(
                            scope -> scope.hasState("approval"),
                            AgenticServices.agentAction(
                                    scope -> scope.writeState("processed", "processed:" + scope.readState("approval"))))
                    .outputKey("processed")
                    .build();

            AgenticSystemSuspendedException suspended = catchThrowableOfType(
                    AgenticSystemSuspendedException.class, () -> workflow.run(MEMORY_ID, "in"));
            suspended.scope().completePendingResponse("approved");

            assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("processed:approved");
            assertThat(reviews).hasValue(1);
        } finally {
            AgenticScopePersister.setStore(null);
        }
    }

    public interface StreamingWriter {

        @UserMessage("Write a story about {{topic}}")
        @Agent(outputKey = "story")
        TokenStream write(@V("topic") String topic);
    }

    public interface StreamingWorkflow {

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
    void streaming_agent_whose_answer_is_not_in_the_saved_scope_is_invoked_again_when_resumed() throws Exception {
        MockStreamingChatModel model =
                MockStreamingChatModel.thatStreams("Once ", "upon ", "a time").thenRepeats();
        List<String> savedScopes = new CopyOnWriteArrayList<>();
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore() {
            @Override
            public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
                savedScopes.add(AgenticScopeSerializer.toJson(agenticScope));
                return super.save(key, agenticScope);
            }
        };
        AgenticScopePersister.setStore(store);
        try {
            assertThat(consume(streamingWorkflow(model).run(MEMORY_ID, "dragons"))).isEqualTo("Once upon a time");
            assertThat(model.requests()).hasSize(1);

            // the copy saved once the streaming agent returned its stream: the answer is not in it, so the sequence
            // is not recorded as completed, and resuming from it invokes that agent again
            String afterStreamingAgent = savedScopes.get(savedScopes.size() - 2);
            assertThat(afterStreamingAgent).contains("__planner_state_").doesNotContain("__done");

            JsonInMemoryAgenticScopeStore storeAfterCrash = new JsonInMemoryAgenticScopeStore();
            storeAfterCrash.save(
                    store.getAllKeys().iterator().next(), AgenticScopeSerializer.fromJson(afterStreamingAgent));
            AgenticScopePersister.setStore(storeAfterCrash);

            assertThat(consume(streamingWorkflow(model).run(MEMORY_ID, "dragons"))).isEqualTo("Once upon a time");
            assertThat(model.requests()).hasSize(2);
        } finally {
            AgenticScopePersister.setStore(null);
        }
    }

    private static StreamingWorkflow streamingWorkflow(MockStreamingChatModel model) {
        return AgenticServices.sequenceBuilder(StreamingWorkflow.class)
                .subAgents(
                        AgenticServices.agentAction(scope -> scope.writeState("prepared", true)),
                        AgenticServices.agentBuilder(StreamingWriter.class)
                                .streamingChatModel(model)
                                .build())
                .outputKey("story")
                .build();
    }

    public interface PublishingWriter {

        @UserMessage("Write a story about {{topic}}")
        @Agent(outputKey = "story")
        Flow.Publisher<String> write(@V("topic") String topic);
    }

    public interface PublishingWorkflow {

        @Agent
        Flow.Publisher<String> run(@MemoryId String memoryId, @V("topic") String topic);
    }

    private static String collect(Flow.Publisher<String> publisher) throws Exception {
        CompletableFuture<String> answer = new CompletableFuture<>();
        StringBuilder text = new StringBuilder();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String token) {
                text.append(token);
            }

            @Override
            public void onError(Throwable error) {
                answer.completeExceptionally(error);
            }

            @Override
            public void onComplete() {
                answer.complete(text.toString());
            }
        });
        return answer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void reactive_stream_returned_by_an_agent_is_left_out_of_the_saved_scope() throws Exception {
        MockStreamingChatModel model =
                MockStreamingChatModel.thatStreams("Once ", "upon ", "a time").thenRepeats();
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        PublishingWorkflow workflow = AgenticServices.sequenceBuilder(PublishingWorkflow.class)
                .subAgents(AgenticServices.agentBuilder(PublishingWriter.class)
                        .streamingChatModel(model)
                        .build())
                .outputKey("story")
                .agenticScopeStore(store)
                .build();

        assertThat(collect(workflow.run(MEMORY_ID, "dragons"))).isEqualTo("Once upon a time");

        DefaultAgenticScope saved =
                store.load(store.getAllKeys().iterator().next()).orElseThrow();
        assertThat(saved.readState("topic")).isEqualTo("dragons");
        assertThat(saved.hasState("story")).isFalse();
    }

    /** Never has an agent to call and never completes. */
    public static class IdlePlanner implements Planner {

        @Override
        public Action nextAction(PlanningContext planningContext) {
            return noOp();
        }
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void planner_with_nothing_to_do_at_its_first_action_fails_instead_of_hanging() {
        Workflow idle = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(AgenticServices.agentAction(scope -> {}))
                .planner(IdlePlanner::new)
                .build();

        assertThatThrownBy(() -> idle.run(MEMORY_ID, "in"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(IdlePlanner.class.getName())
                .hasMessageContaining("no agent to invoke");
    }

    /** Calls its first agent, then has nothing to do and does not complete. */
    public static class StuckAfterFirstAgentPlanner implements Planner {

        private List<AgentInstance> agents;

        @Override
        public void init(InitPlanningContext initPlanningContext) {
            this.agents = initPlanningContext.subagents();
        }

        @Override
        public Action firstAction(PlanningContext planningContext) {
            return call(agents.get(0));
        }

        @Override
        public Action nextAction(PlanningContext planningContext) {
            return noOp();
        }
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void planner_with_nothing_to_do_after_an_agent_fails_instead_of_hanging() {
        Workflow stuck = AgenticServices.plannerBuilder(Workflow.class)
                .subAgents(AgenticServices.agentAction(scope -> {}))
                .planner(StuckAfterFirstAgentPlanner::new)
                .build();

        assertThatThrownBy(() -> stuck.run(MEMORY_ID, "in"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(StuckAfterFirstAgentPlanner.class.getName())
                .hasMessageContaining("no agent to invoke");
    }
}
