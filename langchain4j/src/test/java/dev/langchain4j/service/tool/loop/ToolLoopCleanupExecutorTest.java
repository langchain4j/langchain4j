package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.service.tool.loop.ScriptedModel.USER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.createMemoryWithUserMessage;
import static dev.langchain4j.service.tool.loop.ScriptedModel.responseWithToolCalls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.scriptedTool;
import static dev.langchain4j.service.tool.loop.ScriptedModel.toolCall;
import static dev.langchain4j.service.tool.loop.ToolLoopExecutionProfile.async;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.internal.DefaultExecutorProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.service.tool.CompensatedToolExecution;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.spi.ExecutorProvider;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

// Only these tests replace the process-wide default executor.
@Isolated
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolLoopCleanupExecutorTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private final @Nullable ExecutorProvider previous = ExecutorProvider.get();
    private final CompletableFuture<Thread> fallbackThread = new CompletableFuture<>();
    private final CompletableFuture<Thread> undoThread = new CompletableFuture<>();
    private final CompletableFuture<Void> cancellation = new CompletableFuture<>();
    private final CompletableFuture<Void> rejected = new CompletableFuture<>();
    private final CompletableFuture<CompensatedToolExecution> reported = new CompletableFuture<>();

    private final MessageWindowChatMemory memory = createMemoryWithUserMessage();
    private final ToolExecutionRequest first = toolCall("1", "credit");
    private final ToolExecutionRequest second = toolCall("2", "credit");
    private final ChatResponse calls = responseWithToolCalls(first, second);
    private final CompletableFuture<ChatResponse> response = new CompletableFuture<>();
    private final CompletableFuture<Thread> toolThread = new CompletableFuture<>();
    private final CompletableFuture<Void> release = new CompletableFuture<Void>().orTimeout(5, TimeUnit.SECONDS);
    private final CompletableFuture<Void> settled = new CompletableFuture<>();
    private final CompletableFuture<List<ChatMessage>> beforeUndo = new CompletableFuture<>();
    private final List<String> events = new CopyOnWriteArrayList<>();

    @BeforeEach
    void recordDefaultExecutorThread() {
        var delegate = DefaultExecutorProvider.getDefaultExecutor();
        Executor recordingExecutor = task -> delegate.execute(() -> {
            fallbackThread.complete(Thread.currentThread());
            task.run();
        });
        ExecutorProvider.set(() -> recordingExecutor);
    }

    @AfterEach
    void restoreDefaultExecutor() {
        ExecutorProvider.set(previous);
    }

    @ParameterizedTest
    @MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#executionProfiles")
    void rejected_cleanup_uses_the_default_executor_after_the_tool_settles(ToolLoopExecutionProfile profile) {
        var result = startEagerCredit(profile);
        release.complete(null);
        assertThat(settled).succeedsWithin(TIMEOUT);

        response.complete(calls);

        assertCanceledRunAndStoredResults(result);
    }

    @ParameterizedTest
    @MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#executionProfiles")
    void rejected_cleanup_uses_the_default_executor_when_the_running_tool_finishes(ToolLoopExecutionProfile profile) {
        var result = startEagerCredit(profile);
        response.complete(calls);
        assertThat(result).isCancelled();
        assertThat(rejected).isNotDone();

        release.complete(null);

        assertCanceledRunAndStoredResults(result);
    }

    private CompletableFuture<ToolLoopResult> startEagerCredit(ToolLoopExecutionProfile profile) {
        var streaming = new CompletableFuture<ToolLoopModelRequest>();
        var config = ToolLoopConfig.builder()
                .compensateOnToolErrors(true)
                .gatekeepers(List.of(new ToolRoundGatekeeper() {
                    @Override
                    public AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall input) {
                        return (input.position() == 0)
                                ? AnnouncedToolCallVerdict.start()
                                : AnnouncedToolCallVerdict.waitForResponse();
                    }
                }));
        var accepted = new AtomicBoolean();
        config.toolExecutor(task -> {
            if (accepted.compareAndSet(false, true)) {
                new Thread(() -> {
                            task.run();
                            settled.complete(null);
                        })
                        .start();
            } else {
                rejected.complete(null);
                throw new RejectedExecutionException("executor shut down");
            }
        });
        var credit = scriptedTool("credit", (call, id) -> {
                    toolThread.complete(Thread.currentThread());
                    release.join();
                    return "credited";
                })
                .toBuilder()
                .compensatingAction(ToolCompensatingAction.from(execution -> {
                    events.add(execution.request().id());
                    beforeUndo.complete(memory.messages());
                    undoThread.complete(Thread.currentThread());
                }))
                .build();
        var request = new ScriptedModel()
                .requestBuilder(config.build(), profile)
                .cancellation(cancellation)
                .staticToolResolver(() -> List.of(credit))
                .modelInvoker(input -> {
                    streaming.complete(input);
                    return response;
                })
                .chatMemory(memory)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onIntermediateResponse(ChatResponse value) {
                        cancellation.cancel(false);
                    }

                    @Override
                    public void onToolCompensated(CompensatedToolExecution execution) {
                        reported.complete(execution);
                    }
                })
                .build();
        var result = ToolLoopRunner.instance().run(request);
        streaming.join().announce(0, first);
        streaming.join().announce(1, second);
        assertThat(toolThread).succeedsWithin(TIMEOUT);
        return result;
    }

    private void assertCanceledRunAndStoredResults(CompletableFuture<ToolLoopResult> result) {
        assertThat(result).isCancelled();
        assertThatThrownBy(result::join)
                .isInstanceOf(CancellationException.class)
                .hasNoSuppressedExceptions();
        assertRollbackOnDefaultExecutor();
        assertThat(undoThread.join()).isNotSameAs(toolThread.join());
        assertThat(events).containsExactly("1");
        assertThat(beforeUndo.join())
                .containsExactly(
                        USER,
                        calls.aiMessage(),
                        ToolExecutionResultMessage.from(first, "credited").toBuilder()
                                .isError(false)
                                .build(),
                        ToolService.cancelledResultMessage(second));
        assertThat(memory.messages())
                .hasSize(4)
                .startsWith(USER, calls.aiMessage())
                .endsWith(ToolService.cancelledResultMessage(second))
                .element(2)
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        message -> assertThat(message.text()).contains("rolled back"));
    }

    @Test
    void rejected_rollback_after_a_pending_cancellation_write_uses_the_default_executor() {
        var pendingMemory = new PendingResultsMemory();
        var tasks = new ArrayDeque<Runnable>();
        var credit = scriptedTool("credit", (call, id) -> {
                    cancellation.cancel(false);
                    return "credited";
                })
                .toBuilder()
                .compensatingAction(execution -> {
                    undoThread.complete(Thread.currentThread());
                    return completedFuture(null);
                })
                .build();
        var config = ToolLoopConfig.builder()
                .compensateOnToolErrors(true)
                .toolExecutor(task -> {
                    if (pendingMemory.savingResults.isDone()) {
                        rejected.complete(null);
                        throw new RejectedExecutionException("queue full");
                    }
                    tasks.add(task);
                })
                .build();
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "credit")));
        var request = model.requestBuilder(config, async())
                .cancellation(cancellation)
                .staticToolResolver(() -> List.of(credit))
                .chatMemory(pendingMemory)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onToolCompensated(CompensatedToolExecution execution) {
                        reported.complete(execution);
                    }
                })
                .build();

        var result = ToolLoopRunner.instance().run(request);
        tasks.remove().run();
        assertThat(result).isCancelled();
        tasks.remove().run();
        assertThat(pendingMemory.savingResults).isDone();
        assertThat(undoThread).isNotDone();
        pendingMemory.save.complete(null);

        assertRollbackOnDefaultExecutor();
        assertThat(pendingMemory.history())
                .last()
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        message -> assertThat(message.text()).contains("rolled back"));
    }

    private void assertRollbackOnDefaultExecutor() {
        assertThat(rejected).succeedsWithin(TIMEOUT);
        assertThat(reported)
                .succeedsWithin(TIMEOUT)
                .returns(CompensationReason.INVOCATION_CANCELLED, CompensatedToolExecution::reason);
        assertThat(undoThread).succeedsWithin(TIMEOUT).isNotSameAs(Thread.currentThread());
        assertThat(fallbackThread).isCompletedWithValue(undoThread.join());
    }
}
