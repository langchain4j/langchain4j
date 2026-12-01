package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * In the non-blocking modes, a call whose tool guardrails complete on another thread (an HTTP client thread, for
 * example) completes on the executor of the tools, so that what follows the call (its callbacks, the listeners, the
 * rollback, the next model call) never runs on a thread of a guardrail.
 */
class ToolExecutionRoundCompletionThreadTest {

    interface Assistant {}

    private static final ToolSpecification SEARCH =
            ToolSpecification.builder().name("search").build();
    private static final ToolExecutionRequest CALL = ToolExecutionRequest.builder()
            .id("1")
            .name("search")
            .arguments("{}")
            .build();

    /** An executor that queues its tasks until the test runs them. */
    private static final class PausedExecutor implements Executor {

        final List<Runnable> tasks = new ArrayList<>();

        @Override
        public void execute(Runnable task) {
            tasks.add(task);
        }
    }

    /** An output guardrail whose non-blocking validation completes when the test completes {@link #pending}. */
    private static final class PendingOutputGuardrail implements ToolOutputGuardrail {

        final CompletableFuture<ToolOutputGuardrailResult> pending = new CompletableFuture<>();

        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            return success();
        }

        @Override
        public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
            return pending;
        }
    }

    /** An input guardrail whose non-blocking validation completes when the test completes {@link #pending}. */
    private static final class PendingInputGuardrail implements ToolInputGuardrail {

        final CompletableFuture<ToolInputGuardrailResult> pending = new CompletableFuture<>();

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return success();
        }

        @Override
        public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
            return pending;
        }
    }

    private static ToolExecutionRound round(AiServiceTool tool) {
        var service = ToolGuardrailService.builder(Assistant.class).build();
        var context = ToolServiceContext.builder()
                .toolGuardrailService(service)
                .toolGuardrailKeys(Map.of("search", service.bind(tool)))
                .build();
        return new ToolService().startRound(context, InvocationContext.builder().build(), null, null);
    }

    private static AiServiceTool.Builder searchTool() {
        return AiServiceTool.builder().toolSpecification(SEARCH).toolExecutor((request, memoryId) -> "unused");
    }

    /** A tool that completes on the thread that starts it, as a {@code @Tool} method started on the executor does. */
    private static Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> found() {
        return request -> CompletableFuture.completedFuture(
                ToolExecutionResult.builder().resultText("found").build());
    }

    private static <T> void completeOnAnotherThread(CompletableFuture<T> future, T value) throws InterruptedException {
        completeOnThread("guardrail-thread", future, value);
    }

    private static <T> void completeOnThread(String name, CompletableFuture<T> future, T value)
            throws InterruptedException {
        var thread = new Thread(() -> future.complete(value), name);
        thread.start();
        thread.join();
    }

    private static CompletableFuture<Thread> completionThreadOf(CompletableFuture<?> call) {
        var thread = new CompletableFuture<Thread>();
        call.whenComplete((ignored, error) -> thread.complete(Thread.currentThread()));
        return thread;
    }

    @Test
    void a_call_whose_output_guardrail_completes_on_another_thread_completes_on_the_executor() throws Exception {
        var guardrail = new PendingOutputGuardrail();
        var executor = new PausedExecutor();
        var call = round(searchTool().toolOutputGuardrails(guardrail).build())
                .executeAsync(0, CALL, found(), CompletableFuture::failedFuture, executor);
        var completionThread = completionThreadOf(call);

        completeOnAnotherThread(guardrail.pending, ToolOutputGuardrailResult.success());

        assertThat(call).isNotDone();
        assertThat(executor.tasks).hasSize(1);

        executor.tasks.get(0).run();

        assertThat(call).succeedsWithin(Duration.ofSeconds(5)).returns("found", ToolExecutionResult::resultText);
        assertThat(completionThread).isCompletedWithValue(Thread.currentThread());
    }

    @Test
    void a_call_whose_input_guardrail_rejects_it_on_another_thread_completes_on_the_executor() throws Exception {
        var guardrail = new PendingInputGuardrail();
        var executor = new PausedExecutor();
        var call = round(searchTool().toolInputGuardrails(guardrail).build())
                .executeAsync(0, CALL, found(), CompletableFuture::failedFuture, executor);

        completeOnAnotherThread(guardrail.pending, guardrail.failure("Not allowed"));

        assertThat(call).isNotDone();
        assertThat(executor.tasks).hasSize(1);

        executor.tasks.get(0).run();

        assertThat(call)
                .succeedsWithin(Duration.ofSeconds(5))
                .returns("Not allowed", ToolExecutionResult::resultText)
                .returns(true, ToolExecutionResult::isError);
    }

    @Test
    void a_guardrail_that_completes_on_the_thread_of_the_tool_adds_no_dispatch() {
        var guardrail = new PendingOutputGuardrail();
        guardrail.pending.complete(ToolOutputGuardrailResult.success());
        var executor = new PausedExecutor();

        var call = round(searchTool().toolOutputGuardrails(guardrail).build())
                .executeAsync(0, CALL, found(), CompletableFuture::failedFuture, executor);

        assertThat(executor.tasks).isEmpty();
        assertThat(call)
                .isCompletedWithValueMatching(result -> result.resultText().equals("found"));
    }

    @Test
    void a_tool_that_completes_on_a_thread_of_its_own_keeps_that_thread() throws Exception {
        var executor = new PausedExecutor();
        var toolFuture = new CompletableFuture<ToolExecutionResult>();
        var call = round(searchTool()
                        .toolOutputGuardrails(request -> ToolOutputGuardrailResult.success())
                        .build())
                .executeAsync(0, CALL, request -> toolFuture, CompletableFuture::failedFuture, executor);
        var completionThread = completionThreadOf(call);

        // an asynchronous tool executor completes on a thread of its own, and the output guardrail runs right there
        completeOnThread(
                "tool-thread",
                toolFuture,
                ToolExecutionResult.builder().resultText("found").build());

        assertThat(executor.tasks).isEmpty();
        assertThat(call).isDone();
        assertThat(completionThread.join().getName()).isEqualTo("tool-thread");
    }

    @Test
    void a_tool_that_fails_on_a_thread_of_its_own_keeps_that_thread() throws Exception {
        var executor = new PausedExecutor();
        var toolFuture = new CompletableFuture<ToolExecutionResult>();
        var call = round(searchTool().build())
                .executeAsync(0, CALL, request -> toolFuture, CompletableFuture::failedFuture, executor);
        var completionThread = completionThreadOf(call);

        // an asynchronous tool executor fails on a thread of its own, without any tool guardrail
        var toolThread = new Thread(
                () -> toolFuture.completeExceptionally(new IllegalStateException("tool failed")), "tool-thread");
        toolThread.start();
        toolThread.join();

        assertThat(executor.tasks).isEmpty();
        assertThat(call).isDone();
        assertThat(completionThread.join().getName()).isEqualTo("tool-thread");
    }

    @Test
    void a_virtual_machine_error_of_the_executor_fails_the_call_instead_of_being_swallowed() throws Exception {
        var guardrail = new PendingOutputGuardrail();
        var error = new OutOfMemoryError("no memory for the task");
        Executor failing = task -> {
            throw error;
        };
        var call = round(searchTool().toolOutputGuardrails(guardrail).build())
                .executeAsync(0, CALL, found(), CompletableFuture::failedFuture, failing);

        completeOnAnotherThread(guardrail.pending, ToolOutputGuardrailResult.success());

        assertThat(call)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCause(error);
    }

    @Test
    void a_call_completes_on_the_thread_of_the_guardrail_when_the_executor_rejects_the_dispatch() throws Exception {
        var guardrail = new PendingOutputGuardrail();
        var rejected = new AtomicReference<Runnable>();
        Executor rejecting = task -> {
            rejected.set(task);
            throw new RejectedExecutionException("full");
        };
        var call = round(searchTool().toolOutputGuardrails(guardrail).build())
                .executeAsync(0, CALL, found(), CompletableFuture::failedFuture, rejecting);
        var completionThread = completionThreadOf(call);

        completeOnAnotherThread(guardrail.pending, ToolOutputGuardrailResult.success());

        assertThat(rejected.get()).isNotNull();
        assertThat(call).succeedsWithin(Duration.ofSeconds(5)).returns("found", ToolExecutionResult::resultText);
        assertThat(completionThread.join().getName()).isEqualTo("guardrail-thread");
    }

    @Test
    void a_call_fails_when_the_executor_throws_anything_but_a_rejection_at_the_dispatch() throws Exception {
        var guardrail = new PendingOutputGuardrail();
        var failure = new IllegalStateException("the executor is broken");
        Executor broken = task -> {
            throw failure;
        };
        var call = round(searchTool().toolOutputGuardrails(guardrail).build())
                .executeAsync(0, CALL, found(), CompletableFuture::failedFuture, broken);

        completeOnAnotherThread(guardrail.pending, ToolOutputGuardrailResult.success());

        assertThat(call)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCause(failure);
    }

    @Test
    void the_arguments_error_handler_of_an_input_guardrail_that_failed_on_another_thread_runs_on_the_executor()
            throws Exception {
        var guardrail = new PendingInputGuardrail();
        var executor = new PausedExecutor();
        var handlerThread = new AtomicReference<Thread>();
        Function<ToolArgumentsException, CompletableFuture<ToolExecutionResult>> argumentsError = error -> {
            handlerThread.set(Thread.currentThread());
            return CompletableFuture.completedFuture(ToolExecutionResult.builder()
                    .isError(true)
                    .resultText("invalid arguments")
                    .build());
        };
        var call = round(searchTool().toolInputGuardrails(guardrail).build())
                .executeAsync(0, CALL, found(), argumentsError, executor);

        var guardrailThread = new Thread(
                () -> guardrail.pending.completeExceptionally(new ToolArgumentsException("cannot parse")),
                "guardrail-thread");
        guardrailThread.start();
        guardrailThread.join();

        assertThat(handlerThread.get()).isNull();
        assertThat(executor.tasks).hasSize(1);

        executor.tasks.get(0).run();

        assertThat(handlerThread.get()).isSameAs(Thread.currentThread());
        assertThat(call)
                .succeedsWithin(Duration.ofSeconds(5))
                .returns("invalid arguments", ToolExecutionResult::resultText);
        // the handler ran on the executor, so what follows it does not move again
        assertThat(executor.tasks).hasSize(1);
    }

    @Test
    void a_guardrail_that_completes_later_on_the_pooled_thread_of_the_tool_moves_back_to_the_executor()
            throws Exception {
        var guardrail = new PendingOutputGuardrail();
        var executor = new PausedExecutor();
        var toolFuture = new CompletableFuture<ToolExecutionResult>();
        var pool = Executors.newSingleThreadExecutor(task -> new Thread(task, "pooled-thread"));
        try {
            var call = round(searchTool().toolOutputGuardrails(guardrail).build())
                    .executeAsync(0, CALL, request -> toolFuture, CompletableFuture::failedFuture, executor);

            // the tool completes on the pooled thread, and its output guardrail is still in flight then
            pool.submit(() -> toolFuture.complete(
                            ToolExecutionResult.builder().resultText("found").build()))
                    .get();
            assertThat(call).isNotDone();

            // the guardrail completes later, in another task of the same thread, which no longer runs the tool
            pool.submit(() -> guardrail.pending.complete(ToolOutputGuardrailResult.success()))
                    .get();

            assertThat(call).isNotDone();
            assertThat(executor.tasks).hasSize(1);

            executor.tasks.get(0).run();

            assertThat(call).succeedsWithin(Duration.ofSeconds(5)).returns("found", ToolExecutionResult::resultText);
        } finally {
            pool.shutdownNow();
        }
    }
}
