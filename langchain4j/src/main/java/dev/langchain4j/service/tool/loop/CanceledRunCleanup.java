package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.internal.DefaultExecutorProvider;
import dev.langchain4j.invocation.CapturedContextSupport;
import dev.langchain4j.service.tool.ToolExecutionRound;
import dev.langchain4j.service.tool.loop.ToolLoopOperations.RoundContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private final Optional<ToolTurnMemory> turnMemory;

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
        this.turnMemory = request.chatMemory()
                .map(memory -> new ToolTurnMemory(
                        memory,
                        round.context().precedingMessages(),
                        Optional.ofNullable(unanswered).map(StoredToolCalls::message)));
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
            round.awaitSettlementForCancellation()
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
        var executor = ((DefaultToolLoopRequest) request)
                .streamingOptions()
                .flatMap(StreamingOptions::cleanupExecutor)
                .orElseGet(round.context().service()::effectiveToolExecutor);
        return CapturedContextSupport.restoringIn(handOffInlineExecution(executor), request.invocationContext());
    }

    private static Executor handOffInlineExecution(Executor executor) {
        return task -> {
            var submittingThread = new AtomicReference<>(Thread.currentThread());
            // An executor can accept the task and still throw. Only one submission may run cleanup.
            var claimed = new AtomicBoolean();
            try {
                executor.execute(() -> {
                    if (claimed.compareAndSet(false, true)) {
                        if (Thread.currentThread() == submittingThread.get()) {
                            DefaultExecutorProvider.getDefaultExecutor().execute(task);
                        } else {
                            task.run();
                        }
                    }
                });
            } catch (RuntimeException failure) {
                var fallback = DefaultExecutorProvider.getDefaultExecutor();
                if (executor == fallback) {
                    throw failure;
                }
                if (claimed.compareAndSet(false, true)) {
                    fallback.execute(task);
                } else {
                    log.warn("The executor threw after accepting cancellation cleanup", failure);
                }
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
                    var outcome = round.storedOutcomeAfterCancellation(calls);
                    var results = context.service().buildResultMessagesAfterCancellation(outcome);
                    var store = writeToChatMemoryIfPresent(memory -> storeMissingResults(memory, List.copyOf(results)));
                    yield compensateAfterResultStore(context, store, isRoundCollected ? null : outcome, executor);
                }
            };
        }
    }

    private CompletableFuture<Void> storeMissingResults(ToolTurnMemory memory, List<ChatMessage> results) {
        // A failed batch may have committed any prefix, including the write that threw.
        // Match positions after this reply, even for repeated or missing IDs.
        return operations.readMessages(memory).thenCompose(messages -> {
            var position = memory.storedReplyPosition();
            if (position.isEmpty()) {
                log.warn("Cannot restore missing tool results because the canceled reply is no longer in chat memory");
                return completedFuture(null);
            }
            int reply = position.orElseThrow();
            int insertAt = reply + 1;
            while ((insertAt < messages.size()) && (messages.get(insertAt) instanceof ToolExecutionResultMessage)) {
                insertAt++;
            }
            int saved = insertAt - reply - 1;
            if (saved >= results.size()) {
                return completedFuture(null);
            }
            var missing = results.subList(saved, results.size());
            if (insertAt == messages.size()) {
                return operations.addMessages(memory, missing);
            } else {
                var repaired = new ArrayList<>(messages);
                repaired.addAll(insertAt, missing);
                return operations.replaceMessages(memory, repaired);
            }
        });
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
            return operations.compensateOnCancellation(context, uncollected, turnMemory.orElse(null));
        } else {
            // The write can finish on a storage thread. Restore the invocation for the rollback.
            return stored.thenComposeAsync(
                    ignored -> operations.compensateOnCancellation(context, uncollected, turnMemory.orElse(null)),
                    executor);
        }
    }

    private CompletableFuture<Void> writeToChatMemoryIfPresent(
            Function<ToolTurnMemory, CompletableFuture<Void>> store) {
        try {
            return turnMemory
                    .map(memory -> CurrentInvocation.callWith(request.invocationContext(), () -> store.apply(memory)))
                    .orElseGet(() -> completedFuture(null));
        } catch (RuntimeException | Error failure) {
            return failedFuture(failure);
        }
    }
}
