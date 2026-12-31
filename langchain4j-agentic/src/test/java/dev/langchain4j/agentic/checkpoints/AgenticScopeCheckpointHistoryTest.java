package dev.langchain4j.agentic.checkpoints;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * With a store that keeps checkpoints, every save of a scope is kept as a checkpoint, and the scope lists them.
 */
class AgenticScopeCheckpointHistoryTest {

    private static final String MEMORY_ID = "history";

    public interface Workflow extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    public interface WorkflowWithoutMemory {

        @Agent
        ResultWithAgenticScope<String> run(@V("input") String input);
    }

    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void releaseTheAgentsLeftRunning() {
        release.countDown();
    }

    private static Object agent(String name) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> name + "-done")
                .name(name)
                .outputKey(name)
                .build();
    }

    private static Workflow threeSteps(AgenticScopeStore store) {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(agent("a"), agent("b"), agent("c"))
                .outputKey("c")
                .agenticScopeStore(store)
                .build();
    }

    private static List<String> described(List<AgenticScopeCheckpoint> checkpoints) {
        return checkpoints.stream()
                .map(checkpoint -> checkpoint.id() + " " + checkpoint.event()
                        + (checkpoint.agentName() == null ? "" : " " + checkpoint.agentName()))
                .toList();
    }

    @Test
    void every_save_of_a_call_is_a_checkpoint_with_its_event_and_its_agent() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());

        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("c-done");

        List<AgenticScopeCheckpoint> checkpoints =
                workflow.getAgenticScope(MEMORY_ID).history();
        assertThat(described(checkpoints))
                .containsExactly(
                        "1 CREATED",
                        "2 CALL_STARTED",
                        "3 AGENT_COMPLETED a",
                        "4 AGENT_COMPLETED b",
                        "5 AGENT_COMPLETED c",
                        "6 CALL_ENDED");
        assertThat(checkpoints)
                .extracting(AgenticScopeCheckpoint::agentId)
                .containsExactly(null, null, "a$0", "b$1", "c$2", null);
        assertThat(checkpoints).allSatisfy(checkpoint -> {
            assertThat(checkpoint.createdAt()).isNotNull();
            assertThat(checkpoint.name()).isNull();
            assertThat(checkpoint.source()).isNull();
        });
    }

    @Test
    void second_call_on_the_same_memory_id_goes_on_with_the_ids() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "one");

        workflow.run(MEMORY_ID, "two");

        assertThat(described(workflow.getAgenticScope(MEMORY_ID).history()))
                .hasSize(11)
                .endsWith(
                        "7 CALL_STARTED",
                        "8 AGENT_COMPLETED a",
                        "9 AGENT_COMPLETED b",
                        "10 AGENT_COMPLETED c",
                        "11 CALL_ENDED");
    }

    @Test
    void ids_go_on_after_the_scope_is_loaded_by_another_instance_of_the_system() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        threeSteps(store).run(MEMORY_ID, "one");

        Workflow restarted = threeSteps(store);
        restarted.run(MEMORY_ID, "two");

        assertThat(restarted.getAgenticScope(MEMORY_ID).history())
                .extracting(AgenticScopeCheckpoint::id)
                .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L);
    }

    @Test
    void skipped_agent_is_a_checkpoint_of_its_own_kind() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        agent("a"),
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> "never")
                                .name("skipped")
                                .outputKey("skipped")
                                .activationCondition("never", scope -> false)
                                .build())
                .outputKey("a")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();

        workflow.run(MEMORY_ID, "in");

        assertThat(described(workflow.getAgenticScope(MEMORY_ID).history()))
                .containsExactly(
                        "1 CREATED", "2 CALL_STARTED", "3 AGENT_COMPLETED a", "4 AGENT_SKIPPED skipped", "5 CALL_ENDED");
    }

    @Test
    void suspension_is_a_checkpoint_naming_the_agent_that_suspended() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        agent("a"),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Asks for an approval")
                                .outputKey("approval")
                                .responseProvider(scope -> new SuspendedResponse<>("approval"))
                                .build())
                .outputKey("approval")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);

        // the last checkpoint is the one of the step that suspended, holding its pending response: the call did not end
        List<AgenticScopeCheckpoint> checkpoints =
                workflow.getAgenticScope(MEMORY_ID).history();
        assertThat(checkpoints)
                .extracting(AgenticScopeCheckpoint::event)
                .containsExactly(Event.CREATED, Event.CALL_STARTED, Event.AGENT_COMPLETED, Event.SUSPENDED);
        assertThat(checkpoints.get(3).agentId()).isNotNull();
    }

    @Test
    void answer_is_a_checkpoint_and_going_back_before_it_gives_the_question_back() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        agent("a"),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Asks for an approval")
                                .outputKey("approval")
                                .responseProvider(scope -> new SuspendedResponse<>("approval"))
                                .build())
                .outputKey("approval")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);

        // saved when it is given, without waiting for the call that resumes the system
        scope.completePendingResponse("approval", "yes");

        List<AgenticScopeCheckpoint> checkpoints = scope.history();
        assertThat(checkpoints)
                .extracting(AgenticScopeCheckpoint::event)
                .containsExactly(
                        Event.CREATED,
                        Event.CALL_STARTED,
                        Event.AGENT_COMPLETED,
                        Event.SUSPENDED,
                        Event.RESPONSE_COMPLETED);

        scope.rollback(checkpoints.get(3).id());
        assertThat(scope.pendingResponseIds()).containsExactly("approval");
        scope.completePendingResponse("approval", "no");
        assertThat(workflow.run(MEMORY_ID, "in")).isEqualTo("no");
    }

    @Test
    void failed_call_ends_with_a_checkpoint_of_its_own_kind() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(agent("a"), AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                            throw new IllegalStateException("b failed");
                        })
                        .name("b")
                        .outputKey("b")
                        .build())
                .outputKey("b")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();

        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in")).hasRootCauseMessage("b failed");

        assertThat(described(workflow.getAgenticScope(MEMORY_ID).history()))
                .containsExactly("1 CREATED", "2 CALL_STARTED", "3 AGENT_COMPLETED a", "4 CALL_FAILED");
    }

    @Test
    void asynchronous_agent_completing_after_its_call_is_a_checkpoint_of_its_own_kind() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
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
                        agent("b"))
                .outputKey("b")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(scope.history()).last().extracting(AgenticScopeCheckpoint::event).isEqualTo(Event.CALL_ENDED);

        release.countDown();

        await().atMost(10, SECONDS)
                .until(() -> scope.checkpoints().get(0).event() == Event.ASYNC_COMPLETED);
        assertThat(scope.history()).last().extracting(AgenticScopeCheckpoint::agentName).isEqualTo("late");
    }

    @Test
    void steps_of_a_nested_system_are_checkpoints_like_the_others() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        agent("a"),
                        AgenticServices.loopBuilder()
                                .name("loop")
                                .subAgents(agent("b"), agent("c"))
                                .maxIterations(2)
                                .exitCondition(scope -> false)
                                .build())
                .outputKey("c")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();

        workflow.run(MEMORY_ID, "in");

        assertThat(described(workflow.getAgenticScope(MEMORY_ID).history()))
                .containsExactly(
                        "1 CREATED",
                        "2 CALL_STARTED",
                        "3 AGENT_COMPLETED a",
                        "4 AGENT_COMPLETED b",
                        "5 AGENT_COMPLETED c",
                        "6 AGENT_COMPLETED b",
                        "7 AGENT_COMPLETED c",
                        "8 AGENT_COMPLETED loop",
                        "9 CALL_ENDED");
    }

    @Test
    void agents_of_a_parallel_block_get_distinct_ids_in_the_order_they_are_saved() {
        Workflow workflow = AgenticServices.parallelBuilder(Workflow.class)
                .subAgents(agent("a"), agent("b"), agent("c"), agent("d"))
                .output(scope -> "done")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();

        workflow.run(MEMORY_ID, "in");

        List<AgenticScopeCheckpoint> checkpoints =
                workflow.getAgenticScope(MEMORY_ID).history();
        assertThat(checkpoints).extracting(AgenticScopeCheckpoint::id).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L);
        assertThat(checkpoints)
                .filteredOn(checkpoint -> checkpoint.event() == Event.AGENT_COMPLETED)
                .extracting(AgenticScopeCheckpoint::agentName)
                .containsExactlyInAnyOrder("a", "b", "c", "d");
    }

    @Test
    void scope_in_a_store_that_keeps_no_checkpoints_has_no_history_and_is_saved_as_before() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        Workflow workflow = threeSteps(store);

        workflow.run(MEMORY_ID, "in");

        assertThat(workflow.getAgenticScope(MEMORY_ID).history()).isEmpty();
        assertThat(workflow.getAgenticScope(MEMORY_ID).checkpoints()).isEmpty();
        assertThat(store.getJson(new AgenticScopeKey(Workflow.class.getName(), MEMORY_ID)))
                .doesNotContain("lastCheckpointId");
    }

    @Test
    void scope_without_a_store_has_no_history() {
        Workflow workflow = threeSteps(null);

        workflow.run(MEMORY_ID, "in");

        assertThat(workflow.getAgenticScope(MEMORY_ID).history()).isEmpty();
        assertThat(workflow.getAgenticScope(MEMORY_ID).checkpoints()).isEmpty();
    }

    @Test
    void scope_without_a_memory_id_has_no_history() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        WorkflowWithoutMemory workflow = AgenticServices.sequenceBuilder(WorkflowWithoutMemory.class)
                .subAgents(agent("a"), agent("b"))
                .outputKey("b")
                .agenticScopeStore(store)
                .build();

        ResultWithAgenticScope<String> result = workflow.run("in");

        assertThat(result.result()).isEqualTo("b-done");
        assertThat(result.agenticScope().history()).isEmpty();
        assertThat(result.agenticScope().checkpoints()).isEmpty();
        assertThat(store.getAllKeys()).isEmpty();
    }

    @Test
    void checkpoints_are_sorted_by_their_id_whatever_the_order_the_store_returns_them_in() {
        InMemoryAgenticScopeStore shuffling = new InMemoryAgenticScopeStore() {
            @Override
            public List<AgenticScopeCheckpoint> checkpoints(AgenticScopeKey key) {
                List<AgenticScopeCheckpoint> shuffled = new ArrayList<>(super.checkpoints(key));
                Collections.shuffle(shuffled, new Random(42));
                return shuffled;
            }
        };
        Workflow workflow = threeSteps(shuffling);
        workflow.run(MEMORY_ID, "in");
        AgenticScope scope = workflow.getAgenticScope(MEMORY_ID);
        assertThat(shuffling.checkpoints(new AgenticScopeKey(Workflow.class.getName(), MEMORY_ID)))
                .as("the store does not return them in order")
                .isNotEqualTo(scope.history());

        assertThat(scope.history()).extracting(AgenticScopeCheckpoint::id).containsExactly(1L, 2L, 3L, 4L, 5L, 6L);
        assertThat(scope.checkpoints()).extracting(AgenticScopeCheckpoint::id).containsExactly(6L, 5L, 4L, 3L, 2L, 1L);
    }

    @Test
    void evicting_a_scope_deletes_its_checkpoints() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        Workflow workflow = threeSteps(store);
        workflow.run(MEMORY_ID, "in");
        AgenticScopeKey key = new AgenticScopeKey(Workflow.class.getName(), MEMORY_ID);
        assertThat(store.checkpoints(key)).hasSize(6);

        assertThat(workflow.evictAgenticScope(MEMORY_ID)).isTrue();

        assertThat(store.checkpoints(key)).isEmpty();
        assertThat(store.load(key)).isEmpty();
    }

    @Test
    void evicted_scope_does_not_show_the_history_of_a_new_scope_with_its_memory_id() {
        Workflow workflow = threeSteps(new InMemoryAgenticScopeStore());
        workflow.run(MEMORY_ID, "in");
        AgenticScope evicted = workflow.getAgenticScope(MEMORY_ID);
        workflow.evictAgenticScope(MEMORY_ID);

        workflow.run(MEMORY_ID, "again");

        assertThat(workflow.getAgenticScope(MEMORY_ID).history()).isNotEmpty();
        assertThat(evicted.history()).isEmpty();
        assertThat(evicted.checkpoints()).isEmpty();
    }

    @Test
    void scope_saved_with_a_history_holds_its_last_checkpoint_id() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        threeSteps(store).run(MEMORY_ID, "in");

        String saved = AgenticScopeSerializer.toJson(
                store.load(new AgenticScopeKey(Workflow.class.getName(), MEMORY_ID)).orElseThrow());

        assertThat(saved).contains("\"lastCheckpointId\":6");
    }

    @Test
    void scope_saved_before_checkpoints_existed_is_loaded() {
        String savedBefore = "{\"memoryId\":\"history\",\"kind\":\"PERSISTENT\","
                + "\"state\":[\"java.util.concurrent.ConcurrentHashMap\",{\"@MemoryId\":\"history\",\"a\":\"a-done\"}],"
                + "\"agentInvocations\":[\"java.util.concurrent.CopyOnWriteArrayList\",[]],"
                + "\"context\":[\"java.util.concurrent.CopyOnWriteArrayList\",[]]}";

        AgenticScope loaded = AgenticScopeSerializer.fromJson(savedBefore);

        assertThat(loaded.readState("a")).isEqualTo("a-done");
        assertThat(loaded.history()).isEmpty();
        assertThat(loaded.checkpoints()).isEmpty();
    }
}
