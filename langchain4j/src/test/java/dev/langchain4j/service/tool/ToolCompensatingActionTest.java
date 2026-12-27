package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

class ToolCompensatingActionTest {

    private static final ToolExecution EXECUTION = ToolExecution.builder()
            .request(ToolExecutionRequest.builder().name("credit").arguments("{}").build())
            .result(ToolExecutionResult.builder().resultText("TX-42").build())
            .invocationContext(InvocationContext.builder().build())
            .build();

    @Test
    void from_should_run_the_consumer_on_the_calling_thread_and_complete() {
        List<String> calls = new ArrayList<>();
        Thread caller = Thread.currentThread();

        CompletableFuture<Void> future = ToolCompensatingAction.from(toolExecution -> {
                    assertThat(Thread.currentThread()).isSameAs(caller);
                    calls.add("reverse " + toolExecution.result());
                })
                .compensate(EXECUTION);

        assertThat(future).isCompleted().isNotCompletedExceptionally();
        assertThat(calls).containsExactly("reverse TX-42");
    }

    @Test
    void from_should_return_a_failed_future_when_the_consumer_throws() {
        IllegalStateException failure = new IllegalStateException("cannot reverse");

        CompletableFuture<Void> future = ToolCompensatingAction.from(toolExecution -> {
                    throw failure;
                })
                .compensate(EXECUTION);

        assertThat(future).isCompletedExceptionally();
        assertThatThrownBy(future::get).isInstanceOf(ExecutionException.class).hasCause(failure);
    }

    @Test
    void from_should_return_a_failed_future_when_the_consumer_throws_an_error() {
        AssertionError failure = new AssertionError("cannot reverse");

        CompletableFuture<Void> future = ToolCompensatingAction.from(toolExecution -> {
                    throw failure;
                })
                .compensate(EXECUTION);

        assertThat(future).isCompletedExceptionally();
        assertThatThrownBy(future::get).isInstanceOf(ExecutionException.class).hasCause(failure);
    }

    @Test
    void from_should_keep_the_interrupt_flag_when_the_consumer_is_interrupted() {
        InterruptedException interrupted = new InterruptedException("interrupted while reversing");

        try {
            CompletableFuture<Void> future = ToolCompensatingAction.from(toolExecution -> {
                        sneakyThrow(interrupted);
                    })
                    .compensate(EXECUTION);

            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(future).isCompletedExceptionally();
            assertThatThrownBy(future::join).hasCause(interrupted);
        } finally {
            Thread.interrupted();
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneakyThrow(Throwable throwable) throws E {
        throw (E) throwable;
    }

    @Test
    void from_should_fail_for_a_null_consumer() {
        assertThatThrownBy(() -> ToolCompensatingAction.from(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("action");
    }
}
