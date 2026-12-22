package dev.langchain4j.agentic.scope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class InMemoryAgenticScopeStoreTest {

    private static final AgenticScopeKey KEY = new AgenticScopeKey("agent", "memory");

    /** A type that is not registered with the {@link AgenticScopeSerializer}. */
    public static class NotRegistered {

        public String value = "not registered";
    }

    private static DefaultAgenticScope scopeHolding(String value) {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("value", value);
        return scope;
    }

    private static AgenticScopeCheckpoint checkpoint(long id, Event event) {
        return AgenticScopeCheckpoint.builder()
                .id(id)
                .event(event)
                .name(event == Event.NAMED ? "name" : null)
                .createdAt(Instant.now())
                .build();
    }

    private static List<String> described(List<AgenticScopeCheckpoint> checkpoints) {
        return checkpoints.stream()
                .map(checkpoint -> checkpoint.id() + " " + checkpoint.event())
                .toList();
    }

    @Test
    void checkpoint_is_kept_and_is_also_the_latest_copy() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();

        store.saveCheckpoint(KEY, checkpoint(1, Event.CREATED), scopeHolding("first"));
        store.saveCheckpoint(KEY, checkpoint(2, Event.AGENT_COMPLETED), scopeHolding("second"));

        assertThat(described(store.checkpoints(KEY))).containsExactly("1 CREATED", "2 AGENT_COMPLETED");
        assertThat(store.load(KEY).orElseThrow().readState("value")).isEqualTo("second");
        assertThat(store.loadCheckpoint(KEY, 1).orElseThrow().readState("value")).isEqualTo("first");
        assertThat(store.loadCheckpoint(KEY, 2).orElseThrow().readState("value")).isEqualTo("second");
        assertThat(store.getAllKeys()).containsExactly(KEY);
    }

    @Test
    void scope_that_was_never_saved_has_nothing() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();

        assertThat(store.load(KEY)).isEmpty();
        assertThat(store.checkpoints(KEY)).isEmpty();
        assertThat(store.loadCheckpoint(KEY, 1)).isEmpty();
        assertThat(store.delete(KEY)).isFalse();
    }

    @Test
    void checkpoint_that_does_not_exist_is_not_loaded() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        store.saveCheckpoint(KEY, checkpoint(1, Event.CREATED), scopeHolding("first"));

        assertThat(store.loadCheckpoint(KEY, 2)).isEmpty();
    }

    @Test
    void save_without_a_checkpoint_replaces_the_latest_copy_and_keeps_the_history() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        store.saveCheckpoint(KEY, checkpoint(1, Event.CREATED), scopeHolding("first"));

        assertThat(store.save(KEY, scopeHolding("second"))).isTrue();

        assertThat(store.load(KEY).orElseThrow().readState("value")).isEqualTo("second");
        assertThat(described(store.checkpoints(KEY))).containsExactly("1 CREATED");
    }

    @Test
    void deleting_a_scope_deletes_its_checkpoints() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        store.saveCheckpoint(KEY, checkpoint(1, Event.CREATED), scopeHolding("first"));

        assertThat(store.delete(KEY)).isTrue();

        assertThat(store.load(KEY)).isEmpty();
        assertThat(store.checkpoints(KEY)).isEmpty();
        assertThat(store.getAllKeys()).isEmpty();
    }

    @Test
    void checkpoints_of_agents_are_discarded_before_the_ones_of_calls_and_named_ones_last() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore(4);
        store.saveCheckpoint(KEY, checkpoint(1, Event.CREATED), scopeHolding("1"));
        store.saveCheckpoint(KEY, checkpoint(2, Event.AGENT_COMPLETED), scopeHolding("2"));
        store.saveCheckpoint(KEY, checkpoint(3, Event.NAMED), scopeHolding("3"));
        store.saveCheckpoint(KEY, checkpoint(4, Event.AGENT_COMPLETED), scopeHolding("4"));

        // the oldest one of an agent goes first
        store.saveCheckpoint(KEY, checkpoint(5, Event.CALL_ENDED), scopeHolding("5"));
        assertThat(described(store.checkpoints(KEY)))
                .containsExactly("1 CREATED", "3 NAMED", "4 AGENT_COMPLETED", "5 CALL_ENDED");

        // then the other one of an agent
        store.saveCheckpoint(KEY, checkpoint(6, Event.CALL_FAILED), scopeHolding("6"));
        assertThat(described(store.checkpoints(KEY)))
                .containsExactly("1 CREATED", "3 NAMED", "5 CALL_ENDED", "6 CALL_FAILED");

        // then the oldest one of a call, while the named one stays
        store.saveCheckpoint(KEY, checkpoint(7, Event.CALL_ENDED), scopeHolding("7"));
        assertThat(described(store.checkpoints(KEY)))
                .containsExactly("3 NAMED", "5 CALL_ENDED", "6 CALL_FAILED", "7 CALL_ENDED");
        assertThat(store.loadCheckpoint(KEY, 1)).isEmpty();
        assertThat(store.load(KEY).orElseThrow().readState("value")).isEqualTo("7");
    }

    @Test
    void checkpoint_of_an_answer_is_kept_as_long_as_the_ones_of_calls() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore(3);
        store.saveCheckpoint(KEY, checkpoint(1, Event.SUSPENDED), scopeHolding("1"));
        store.saveCheckpoint(KEY, checkpoint(2, Event.RESPONSE_COMPLETED), scopeHolding("2"));
        store.saveCheckpoint(KEY, checkpoint(3, Event.AGENT_COMPLETED), scopeHolding("3"));

        // the one of an agent goes first, though it is newer
        store.saveCheckpoint(KEY, checkpoint(4, Event.CALL_ENDED), scopeHolding("4"));
        assertThat(described(store.checkpoints(KEY)))
                .containsExactly("1 SUSPENDED", "2 RESPONSE_COMPLETED", "4 CALL_ENDED");

        // then the oldest of the others
        store.saveCheckpoint(KEY, checkpoint(5, Event.CALL_ENDED), scopeHolding("5"));
        assertThat(described(store.checkpoints(KEY)))
                .containsExactly("2 RESPONSE_COMPLETED", "4 CALL_ENDED", "5 CALL_ENDED");
    }

    @Test
    void checkpoint_just_saved_is_never_the_one_discarded() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore(2);
        store.saveCheckpoint(KEY, checkpoint(1, Event.NAMED), scopeHolding("1"));
        store.saveCheckpoint(KEY, checkpoint(2, Event.CALL_ENDED), scopeHolding("2"));

        store.saveCheckpoint(KEY, checkpoint(3, Event.AGENT_COMPLETED), scopeHolding("3"));

        assertThat(described(store.checkpoints(KEY))).containsExactly("1 NAMED", "3 AGENT_COMPLETED");
    }

    @Test
    void named_checkpoints_are_discarded_when_nothing_else_is_left() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore(2);
        store.saveCheckpoint(KEY, checkpoint(1, Event.NAMED), scopeHolding("1"));
        store.saveCheckpoint(KEY, checkpoint(2, Event.NAMED), scopeHolding("2"));

        store.saveCheckpoint(KEY, checkpoint(3, Event.NAMED), scopeHolding("3"));

        assertThat(described(store.checkpoints(KEY))).containsExactly("2 NAMED", "3 NAMED");
    }

    private static AgenticScopeCheckpoint rollback(long id, long to) {
        return AgenticScopeCheckpoint.builder()
                .id(id)
                .event(Event.ROLLED_BACK)
                .source(AgenticScopeCheckpoint.Source.from("memory", to))
                .createdAt(Instant.now())
                .build();
    }

    @Test
    void checkpoint_that_a_scope_is_rolled_back_to_is_not_the_one_discarded_to_save_the_rollback() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore(4);
        store.saveCheckpoint(KEY, checkpoint(1, Event.CREATED), scopeHolding("1"));
        store.saveCheckpoint(KEY, checkpoint(2, Event.AGENT_COMPLETED), scopeHolding("2"));
        store.saveCheckpoint(KEY, checkpoint(3, Event.AGENT_COMPLETED), scopeHolding("3"));
        store.saveCheckpoint(KEY, checkpoint(4, Event.CALL_ENDED), scopeHolding("4"));

        store.saveCheckpoint(KEY, rollback(5, 2), scopeHolding("2"));
        assertThat(described(store.checkpoints(KEY)))
                .containsExactly("1 CREATED", "2 AGENT_COMPLETED", "4 CALL_ENDED", "5 ROLLED_BACK");

        // again, as when a chat memory could not be written the first time: still there, before a checkpoint of a call
        store.saveCheckpoint(KEY, rollback(6, 2), scopeHolding("2"));
        assertThat(described(store.checkpoints(KEY)))
                .containsExactly("2 AGENT_COMPLETED", "4 CALL_ENDED", "5 ROLLED_BACK", "6 ROLLED_BACK");

        // the next step discards it as any other one of an agent
        store.saveCheckpoint(KEY, checkpoint(7, Event.AGENT_COMPLETED), scopeHolding("7"));
        assertThat(described(store.checkpoints(KEY)))
                .containsExactly("4 CALL_ENDED", "5 ROLLED_BACK", "6 ROLLED_BACK", "7 AGENT_COMPLETED");
    }

    private static AgenticScopeCheckpoint compensatingFailure(long id, long compensatedSince) {
        return AgenticScopeCheckpoint.builder()
                .id(id)
                .event(Event.CALL_FAILED)
                .compensatedSince(compensatedSince)
                .createdAt(Instant.now())
                .build();
    }

    @Test
    void rollback_is_kept_as_long_as_one_of_the_steps_it_discarded() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore(3);
        store.saveCheckpoint(KEY, checkpoint(1, Event.NAMED), scopeHolding("1"));
        store.saveCheckpoint(KEY, checkpoint(2, Event.NAMED), scopeHolding("2"));
        store.saveCheckpoint(KEY, rollback(3, 1), scopeHolding("1"));

        store.saveCheckpoint(KEY, checkpoint(4, Event.NAMED), scopeHolding("4"));
        assertThat(described(store.checkpoints(KEY))).containsExactly("2 NAMED", "3 ROLLED_BACK", "4 NAMED");

        store.saveCheckpoint(KEY, checkpoint(5, Event.NAMED), scopeHolding("5"));
        assertThat(described(store.checkpoints(KEY))).containsExactly("3 ROLLED_BACK", "4 NAMED", "5 NAMED");

        // it discarded nothing that is left, so it goes as any other one of the scope
        store.saveCheckpoint(KEY, checkpoint(6, Event.NAMED), scopeHolding("6"));
        assertThat(described(store.checkpoints(KEY))).containsExactly("4 NAMED", "5 NAMED", "6 NAMED");
    }

    @Test
    void failure_that_compensated_tools_is_kept_as_long_as_a_checkpoint_refused_because_of_it() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore(3);
        store.saveCheckpoint(KEY, checkpoint(1, Event.CREATED), scopeHolding("1"));
        store.saveCheckpoint(KEY, checkpoint(2, Event.NAMED), scopeHolding("2"));
        store.saveCheckpoint(KEY, compensatingFailure(3, 1), scopeHolding("3"));

        store.saveCheckpoint(KEY, checkpoint(4, Event.NAMED), scopeHolding("4"));
        assertThat(described(store.checkpoints(KEY))).containsExactly("2 NAMED", "3 CALL_FAILED", "4 NAMED");

        store.saveCheckpoint(KEY, checkpoint(5, Event.NAMED), scopeHolding("5"));
        assertThat(described(store.checkpoints(KEY))).containsExactly("3 CALL_FAILED", "4 NAMED", "5 NAMED");

        store.saveCheckpoint(KEY, checkpoint(6, Event.NAMED), scopeHolding("6"));
        assertThat(described(store.checkpoints(KEY))).containsExactly("4 NAMED", "5 NAMED", "6 NAMED");
    }

    @Test
    void failure_that_compensated_tools_is_kept_no_longer_than_another_one_for_the_checkpoints_before_those_tools() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore(3);
        store.saveCheckpoint(KEY, checkpoint(1, Event.NAMED), scopeHolding("1"));
        store.saveCheckpoint(KEY, checkpoint(2, Event.NAMED), scopeHolding("2"));
        store.saveCheckpoint(KEY, compensatingFailure(3, 2), scopeHolding("3"));

        store.saveCheckpoint(KEY, checkpoint(4, Event.NAMED), scopeHolding("4"));

        assertThat(described(store.checkpoints(KEY))).containsExactly("1 NAMED", "2 NAMED", "4 NAMED");
    }

    /** The scope is rolled back to a step that an earlier rollback discarded: that step is not discarded anymore. */
    @Test
    void checkpoint_that_a_scope_is_rolled_back_to_is_kept_longer_than_the_rollback_that_discarded_it() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore(2);
        store.saveCheckpoint(KEY, checkpoint(1, Event.NAMED), scopeHolding("1"));
        store.saveCheckpoint(KEY, checkpoint(2, Event.NAMED), scopeHolding("2"));
        store.saveCheckpoint(KEY, rollback(3, 1), scopeHolding("1"));
        assertThat(described(store.checkpoints(KEY))).containsExactly("1 NAMED", "3 ROLLED_BACK");

        store = new InMemoryAgenticScopeStore(2);
        store.saveCheckpoint(KEY, checkpoint(2, Event.NAMED), scopeHolding("2"));
        store.saveCheckpoint(KEY, rollback(3, 1), scopeHolding("1"));
        store.saveCheckpoint(KEY, rollback(4, 2), scopeHolding("2"));
        assertThat(described(store.checkpoints(KEY))).containsExactly("2 NAMED", "4 ROLLED_BACK");
    }

    @Test
    void maximum_is_respected_also_when_only_the_source_of_a_rollback_can_be_discarded() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore(1);
        store.saveCheckpoint(KEY, checkpoint(1, Event.AGENT_COMPLETED), scopeHolding("1"));

        store.saveCheckpoint(KEY, rollback(2, 1), scopeHolding("1"));

        assertThat(described(store.checkpoints(KEY))).containsExactly("2 ROLLED_BACK");
    }

    @Test
    void chat_memories_are_recorded_unless_the_store_is_told_not_to() {
        assertThat(new InMemoryAgenticScopeStore().recordsChatMemories()).isTrue();
        assertThat(new InMemoryAgenticScopeStore(10).recordsChatMemories()).isTrue();
        assertThat(InMemoryAgenticScopeStore.builder().build().recordsChatMemories())
                .isTrue();
        assertThat(InMemoryAgenticScopeStore.builder()
                        .recordsChatMemories(false)
                        .build()
                        .recordsChatMemories())
                .isFalse();
    }

    @Test
    void built_store_keeps_the_given_number_of_checkpoints_or_a_hundred() {
        InMemoryAgenticScopeStore byDefault =
                InMemoryAgenticScopeStore.builder().recordsChatMemories(false).build();
        InMemoryAgenticScopeStore limited =
                InMemoryAgenticScopeStore.builder().maxCheckpointsPerScope(2).build();

        IntStream.rangeClosed(1, 120).forEach(id -> {
            byDefault.saveCheckpoint(KEY, checkpoint(id, Event.AGENT_COMPLETED), scopeHolding("" + id));
            limited.saveCheckpoint(KEY, checkpoint(id, Event.AGENT_COMPLETED), scopeHolding("" + id));
        });

        assertThat(byDefault.checkpoints(KEY)).hasSize(InMemoryAgenticScopeStore.DEFAULT_MAX_CHECKPOINTS_PER_SCOPE);
        assertThat(described(limited.checkpoints(KEY))).containsExactly("119 AGENT_COMPLETED", "120 AGENT_COMPLETED");
    }

    @Test
    void a_hundred_checkpoints_are_kept_by_default() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();

        IntStream.rangeClosed(1, 120)
                .forEach(id -> store.saveCheckpoint(KEY, checkpoint(id, Event.AGENT_COMPLETED), scopeHolding("" + id)));

        assertThat(store.checkpoints(KEY)).hasSize(InMemoryAgenticScopeStore.DEFAULT_MAX_CHECKPOINTS_PER_SCOPE);
        assertThat(store.checkpoints(KEY).get(0).id()).isEqualTo(21);
    }

    /**
     * Choosing the checkpoint to discard, and listing the ones to go back to, took a time growing with the square of
     * the number of checkpoints: minutes for what takes less than a second.
     */
    @Test
    @Timeout(20)
    void store_keeping_thousands_of_checkpoints_saves_and_lists_them_in_a_time_that_grows_with_their_number() {
        int kept = 3_000;
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore(kept);
        AgenticScopeRegistry registry = new AgenticScopeRegistry("agent", store);
        DefaultAgenticScope scope = registry.create("memory");

        for (int i = 0; i < 2 * kept; i++) {
            scope.checkpoint("step " + i);
        }

        for (int i = 0; i < 50; i++) {
            assertThat(scope.checkpoints()).hasSize(kept);
        }
    }

    @Test
    void maximum_number_of_checkpoints_has_to_be_positive() {
        assertThatThrownBy(() -> new InMemoryAgenticScopeStore(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxCheckpointsPerScope");
        assertThatThrownBy(() -> InMemoryAgenticScopeStore.builder()
                        .maxCheckpointsPerScope(0)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxCheckpointsPerScope");
    }

    @Test
    void scopes_saved_at_once_do_not_lose_checkpoints() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();

        CompletableFuture.allOf(IntStream.range(0, 8)
                        .mapToObj(scope -> CompletableFuture.runAsync(() -> IntStream.rangeClosed(1, 50)
                                .forEach(id -> store.saveCheckpoint(
                                        new AgenticScopeKey("agent", "memory-" + scope),
                                        checkpoint(id, Event.AGENT_COMPLETED),
                                        scopeHolding("" + id)))))
                        .toArray(CompletableFuture[]::new))
                .join();

        assertThat(store.getAllKeys()).hasSize(8);
        assertThat(store.getAllKeys()).allSatisfy(key -> assertThat(store.checkpoints(key)).hasSize(50));
    }

    @Test
    void scope_holding_a_type_that_is_not_registered_is_saved_and_fails_to_load_with_the_message_of_the_serializer() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("value", new NotRegistered());

        store.saveCheckpoint(KEY, checkpoint(1, Event.AGENT_COMPLETED), scope);

        assertThatThrownBy(() -> store.load(KEY))
                .isInstanceOf(UnserializableAgenticScopeException.class)
                .hasMessageContaining("allowDeserializationType");
        assertThatThrownBy(() -> store.loadCheckpoint(KEY, 1))
                .isInstanceOf(UnserializableAgenticScopeException.class);
    }
}
