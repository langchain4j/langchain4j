package dev.langchain4j.agentic.scope;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.internal.AsyncResponse;
import dev.langchain4j.agentic.internal.PendingResponse;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Reading a response that suspends the agentic system, while it is still to be completed, suspends instead of
 * blocking the calling thread, wherever the response is found.
 */
// on a thread of their own, since a thread blocked by a read cannot be interrupted
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SuspendedResponseReadTest {

    @Test
    void reading_a_suspended_response_still_to_be_completed_suspends() {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("answer", new SuspendedResponse<String>("question"));

        assertThatThrownBy(() -> scope.readState("answer"))
                .isInstanceOf(AgenticSystemSuspendedException.class)
                .hasMessageContaining("question");
        assertThatThrownBy(() -> scope.readState("answer", "default"))
                .isInstanceOf(AgenticSystemSuspendedException.class);

        // the question is still there, and its answer is read as any value
        assertThat(scope.pendingResponseIds()).containsExactly("question");
        scope.completePendingResponse("question", "yes");
        assertThat(scope.readState("answer")).isEqualTo("yes");
    }

    @Test
    void reading_the_result_of_an_asynchronous_agent_that_is_a_question_suspends() {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("answer", new AsyncResponse<>(() -> new SuspendedResponse<String>("question")));

        assertThatThrownBy(() -> scope.readState("answer")).isInstanceOf(AgenticSystemSuspendedException.class);

        // the question took the place of the response of the agent, where it can be answered
        assertThat(scope.pendingResponseIds()).containsExactly("question");
        scope.completePendingResponse("question", "yes");
        assertThat(scope.readState("answer")).isEqualTo("yes");
    }

    @Test
    void reading_the_result_of_an_asynchronous_agent_that_is_an_answered_question_returns_the_answer() {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        SuspendedResponse<String> answered = new SuspendedResponse<>("question");
        answered.complete("yes");
        scope.writeState("answer", new AsyncResponse<>(() -> answered));

        assertThat(scope.readState("answer")).isEqualTo("yes");
        assertThat(scope.state().get("answer")).isEqualTo("yes");
    }

    @Test
    void reading_a_pending_response_still_blocks_until_it_is_completed() throws Exception {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("answer", new PendingResponse<String>("question"));

        CompletableFuture<Object> read = CompletableFuture.supplyAsync(() -> scope.readState("answer"));
        assertThatThrownBy(() -> read.get(200, MILLISECONDS)).isInstanceOf(TimeoutException.class);

        scope.completePendingResponse("question", "yes");
        assertThat(read.get(10, SECONDS)).isEqualTo("yes");
    }
}
