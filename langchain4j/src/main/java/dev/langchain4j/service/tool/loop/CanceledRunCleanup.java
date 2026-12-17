package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.internal.DefaultExecutorProvider;
import dev.langchain4j.invocation.CapturedContextSupport;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.service.tool.ToolExecutionRound;
import dev.langchain4j.service.tool.loop.ToolLoopOperations.RoundContext;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;

final class CanceledRunCleanup {
    private static final Logger log = LoggerFactory.getLogger(CanceledRunCleanup.class);

    private final ToolLoopRound round;
    private final boolean isRoundCollected;
    private final @Nullable StoredToolCalls unanswered;
    private final ToolLoopRequest request;
    private final ToolLoopOperations operations;

    enum MissingResults {
        NOT_COMPLETED_TEXT,
        RECORDED_OUTCOME
    }

    record StoredToolCalls(AiMessage message, MissingResults missingResults) {}

    private CanceledRunCleanup(
            ToolLoopRound round,
            boolean isRoundCollected,
            @Nullable StoredToolCalls unanswered,
            ToolLoopOperations operations) {
        this.round = round;
        this.isRoundCollected = isRoundCollected;
        this.unanswered = unanswered;
        this.request = round.context().request();
        this.operations = operations;
    }

    static void start(
            ToolLoopRound round,
            boolean isRoundCollected,
            @Nullable StoredToolCalls unanswered,
            ToolLoopOperations operations) {
        new CanceledRunCleanup(round, isRoundCollected, unanswered, operations).cleanUpCanceledRun();
    }

    static LoggingEventBuilder prepareCancellationFailureLog(Throwable failure) {
        var cause = unwrapCompletionException(failure);
        var entry = (cause instanceof VirtualMachineError) ? log.atError() : log.atWarn();
        return entry.setCause(cause);
    }

    // Only the loop collects rounds. Let dispatched tools and result writes settle before
    // filling gaps in memory and taking the accumulator for rollback.
    private void cleanUpCanceledRun() {
        var hasUnansweredCalls = unanswered != null;
        var compensableExecutions = round.context().compensableExecutions();
        var needsRollback = (compensableExecutions != null)
                && (!compensableExecutions.isEmpty() || round.hasStartedTools() || hasUnansweredCalls);
        if ((hasUnansweredCalls && request.chatMemory().isPresent()) || needsRollback) {
            var executor = createCancellationExecutor();
            round.awaitStartedTools()
                    .thenComposeAsync(ignored -> storeResultsAndRollBackCanceledRound(executor), executor)
                    .whenComplete((ignored, failure) -> {
                        if (failure != null) {
                            prepareCancellationFailureLog(failure)
                                    .log(
                                            needsRollback
                                                    ? "Failed to roll back the tools after the invocation was cancelled"
                                                    : "Failed to clean up tools after cancellation");
                        }
                    });
        }
    }

    private Executor createCancellationExecutor() {
        return CapturedContextSupport.restoringIn(
                handOffInlineExecution(round.context().service().effectiveToolExecutor()), request.invocationContext());
    }

    private static Executor handOffInlineExecution(Executor executor) {
        return task -> {
            var submittingThread = new AtomicReference<>(Thread.currentThread());
            try {
                executor.execute(() -> {
                    // Only an inline submission needs a handoff. A queued task may reuse this
                    // worker after execute returns and should stay on the configured executor.
                    if (Thread.currentThread() == submittingThread.get()) {
                        submittingThread.set(null);
                        DefaultExecutorProvider.getDefaultExecutor().execute(task);
                    } else {
                        task.run();
                    }
                });
            } catch (RejectedExecutionException rejected) {
                var fallback = DefaultExecutorProvider.getDefaultExecutor();
                // Do not retry a rejection from the default executor itself or an inline handoff.
                if ((executor == fallback) || (submittingThread.get() == null)) {
                    throw rejected;
                }
                fallback.execute(task);
            } finally {
                submittingThread.set(null);
            }
        };
    }

    private CompletableFuture<Void> storeResultsAndRollBackCanceledRound(Executor executor) {
        var context = round.context();
        if (unanswered == null) {
            var uncollected = !isRoundCollected && round.hasStartedTools()
                    ? context.round().buildEagerCallsOutcomeAfterCancellation()
                    : null;
            return compensateAfterResultStore(context, completedFuture(null), uncollected, executor);
        } else {
            return switch (unanswered.missingResults()) {
                case NOT_COMPLETED_TEXT -> {
                    var store = writeToChatMemoryIfPresent(
                            memory -> operations.storeMissingSuspensionResults(memory, unanswered.message()));
                    yield compensateAfterResultStore(context, store, null, executor);
                }
                case RECORDED_OUTCOME -> {
                    var calls = unanswered.message().toolExecutionRequests();
                    var positions = round.listPositionsInResponseOrder(calls.size());
                    var outcome = context.round().buildStoredCallsOutcomeAfterCancellation(calls, positions);
                    var store = writeToChatMemoryIfPresent(memory -> operations.addMessages(
                            memory, List.copyOf(context.service().buildResultMessagesAfterCancellation(outcome))));
                    yield compensateAfterResultStore(context, store, isRoundCollected ? null : outcome, executor);
                }
            };
        }
    }

    private CompletableFuture<Void> compensateAfterResultStore(
            RoundContext context,
            CompletableFuture<Void> store,
            ToolExecutionRound.@Nullable Outcome uncollected,
            Executor executor) {
        var stored = store.exceptionally(failure -> {
            prepareCancellationFailureLog(failure)
                    .log("Failed to store the results of the tool calls of an invocation that was canceled");
            return null;
        });
        if (!request.config().compensateOnToolErrors()) {
            return stored;
        } else if (stored.isDone()) {
            return operations.compensateOnCancellation(context, uncollected);
        } else {
            // The write can finish on a storage thread. Restore the invocation for the rollback.
            return stored.thenComposeAsync(
                    ignored -> operations.compensateOnCancellation(context, uncollected), executor);
        }
    }

    private CompletableFuture<Void> writeToChatMemoryIfPresent(Function<ChatMemory, CompletableFuture<Void>> store) {
        try {
            return request.chatMemory()
                    .map(memory -> CurrentInvocation.callWith(request.invocationContext(), () -> store.apply(memory)))
                    .orElseGet(() -> completedFuture(null));
        } catch (RuntimeException | Error failure) {
            return failedFuture(failure);
        }
    }
}
