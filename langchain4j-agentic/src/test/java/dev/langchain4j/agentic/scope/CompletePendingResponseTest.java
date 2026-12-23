package dev.langchain4j.agentic.scope;

import static org.assertj.core.api.Assertions.assertThat;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.internal.PendingResponse;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class CompletePendingResponseTest {

    @Test
    void should_complete_with_a_value() {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        PendingResponse<String> pending = new PendingResponse<>("response-1");
        scope.writeState("humanInput", pending);

        boolean completed = scope.completePendingResponse("response-1", "yes");

        assertThat(completed).isTrue();
        assertThat(pending.blockingGet()).isEqualTo("yes");
        assertThat(scope.readState("humanInput")).isEqualTo("yes");
    }

    @Test
    void should_complete_with_null_value() {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        PendingResponse<String> pending = new PendingResponse<>("response-1");
        scope.writeState("humanInput", pending);

        boolean completed = scope.completePendingResponse("response-1", null);

        assertThat(completed).isTrue();
        assertThat(pending.isDone()).isTrue();
        assertThat(pending.blockingGet()).isNull();
    }

    @Test
    void should_remove_the_key_when_completed_with_null_as_writeState_does() {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("humanInput", new PendingResponse<String>("response-1"));

        scope.completePendingResponse("response-1", null);

        assertThat(scope.hasState("humanInput")).isFalse();
        assertThat(scope.readState("humanInput")).isNull();
    }

    @Test
    void should_clear_the_pending_id_when_completed_with_null() {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("humanInput", new PendingResponse<String>("response-1"));
        assertThat(scope.pendingResponseIds()).containsExactly("response-1");

        scope.completePendingResponse("response-1", null);

        assertThat(scope.pendingResponseIds()).isEmpty();
    }

    @Test
    void should_complete_the_single_pending_response_with_null() {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        PendingResponse<String> pending = new PendingResponse<>("response-1");
        scope.writeState("humanInput", pending);

        boolean completed = scope.completePendingResponse(null);

        assertThat(completed).isTrue();
        assertThat(pending.blockingGet()).isNull();
        assertThat(scope.hasState("humanInput")).isFalse();
    }

    @Test
    void should_not_touch_the_state_when_the_response_is_already_completed() {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        PendingResponse<String> pending = new PendingResponse<>("response-1");
        pending.complete("first");
        scope.writeState("humanInput", pending);

        boolean completed = scope.completePendingResponse("response-1", null);

        assertThat(completed).isFalse();
        assertThat(scope.state()).containsEntry("humanInput", pending);
    }

    @Test
    void should_save_a_persistent_scope_with_the_answer() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        DefaultAgenticScope scope = new AgenticScopeRegistry("root", store).create("memory");
        scope.writeState("humanInput", new SuspendedResponse<String>("response-1"));

        scope.completePendingResponse("response-1", "yes");

        // what an application that was restarted finds in the store, without any call of the agentic system
        DefaultAgenticScope loaded = new AgenticScopeRegistry("root", store).get("memory");
        assertThat(loaded.pendingResponseIds()).isEmpty();
        assertThat(loaded.readState("humanInput")).isEqualTo("yes");
    }

    @Test
    void should_complete_the_response_and_tell_when_the_store_fails() {
        AtomicBoolean down = new AtomicBoolean();
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore() {
            @Override
            public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
                if (down.get()) {
                    throw new IllegalStateException("the store is down");
                }
                return super.save(key, agenticScope);
            }
        };
        DefaultAgenticScope scope = new AgenticScopeRegistry("root", store).create("memory");
        SuspendedResponse<String> pending = new SuspendedResponse<>("response-1");
        scope.writeState("humanInput", pending);
        down.set(true);

        assertThatThrownBy(() -> scope.completePendingResponse("response-1", "yes"))
                .hasMessageContaining("the store is down");

        // the caller knows that the answer is not saved, and this instance of the scope has it
        assertThat(pending.isDone()).isTrue();
        assertThat(scope.readState("humanInput")).isEqualTo("yes");
    }

    /** An id that several responses are waiting under does not tell which of them a value is for. */
    @Test
    void should_refuse_to_complete_one_of_several_pending_responses_having_the_same_id() {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        SuspendedResponse<String> first = new SuspendedResponse<>("approval");
        SuspendedResponse<String> second = new SuspendedResponse<>("approval");
        scope.writeState("firstOrder", first);
        scope.writeState("secondOrder", second);

        assertThatThrownBy(() -> scope.completePendingResponse("approval", "yes"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pending response 'approval'")
                .hasMessageContaining("firstOrder")
                .hasMessageContaining("secondOrder")
                .hasMessageContaining("writeState");
        assertThatThrownBy(() -> scope.completePendingResponse("yes")).isInstanceOf(IllegalStateException.class);
        assertThat(first.isDone()).isFalse();
        assertThat(second.isDone()).isFalse();

        // each of them is answered under its key
        scope.writeState("firstOrder", "yes");
        scope.writeState("secondOrder", "no");

        assertThat(first.blockingGet()).isEqualTo("yes");
        assertThat(second.blockingGet()).isEqualTo("no");
        assertThat(scope.pendingResponseIds()).isEmpty();
    }

    /** Once one of them is answered, the id tells which one is left. */
    @Test
    void should_complete_the_only_response_still_pending_with_an_id() {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("firstOrder", new SuspendedResponse<String>("approval"));
        scope.writeState("secondOrder", new SuspendedResponse<String>("approval"));
        scope.writeState("firstOrder", "yes");

        assertThat(scope.completePendingResponse("approval", "no")).isTrue();

        assertThat(scope.readState("firstOrder")).isEqualTo("yes");
        assertThat(scope.readState("secondOrder")).isEqualTo("no");
    }

    /** The same response under two keys is one response: its value takes its place under both. */
    @Test
    void should_complete_a_pending_response_held_under_several_keys() {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        SuspendedResponse<String> pending = new SuspendedResponse<>("approval");
        scope.writeState("approval", pending);
        scope.writeState("lastAnswer", pending);

        assertThat(scope.completePendingResponse("approval", "yes")).isTrue();

        assertThat(scope.state()).containsEntry("approval", "yes").containsEntry("lastAnswer", "yes");
    }
}
