package dev.langchain4j.service.tool;

import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Exceptions.restoreInterruptIfInterrupted;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.ToolInputGuardrailException;
import dev.langchain4j.guardrail.ToolOutputGuardrailException;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.service.guardrail.GuardedToolExecution;
import dev.langchain4j.service.guardrail.ToolGuardrailSteps;
import dev.langchain4j.service.guardrail.GuardedToolInput;
import dev.langchain4j.service.guardrail.ToolGuardrailStage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.service.guardrail.ToolGuardrailService.ToolKey;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * One round of tool execution: the tool calls of one {@link AiMessage}, in every AI service mode (blocking,
 * {@code CompletableFuture}, {@code TokenStream}, reactive). A round is started by
 * {@link ToolService#startRound(ToolServiceContext, InvocationContext, AiServiceListenerRegistrar)} and is the single
 * way in and out of executing its calls:
 * <ul>
 *     <li><b>in:</b> {@link #executeTool(ToolExecutionRequest, Consumer, Consumer)} (blocking, on the calling thread or
 *     on an executor) or {@link #startTool(ToolExecutionRequest, Consumer, Consumer, Executor)} (non-blocking)
 *     executes a call, through the tool guardrails of its tool if it has any;</li>
 *     <li><b>out:</b> once every call has run, {@link #complete(List)} or {@link #completeAsync(List)} (also for a
 *     canceled round) reports the round: the calls as they were executed and their results
 *     ({@link #failBeforeRethrow(List, Throwable, List, ChatMemory, List)} for a blocking round that fails with an
 *     exception).</li>
 * </ul>
 * <p>
 *     The loop does not need to know that the calls it gets back can differ from the ones of the LLM: an input
 *     guardrail can rewrite the arguments of a call, and the rewritten call is then what the tool runs with and what
 *     the events report. The history keeps the call as the LLM made it.
 * </p>
 * <p>
 *     Each call is identified by its position in the LLM response, so that equal calls (the same id, name and
 *     arguments, as from an LLM that sends no ids) each keep their own decision, execution and result. A call passed to
 *     the round is the call at the position of the same object, or else the first equal call that was not executed
 *     yet. A round can start before the {@link AiMessage} is known (a streaming model announces each tool call before
 *     its final response): the round then learns the positions from the order in which its calls are executed, so the
 *     caller executes them in the order of the LLM, and passes them in that order when it completes the round. The
 *     tools of a round may run concurrently, so executing and recording calls is thread-safe.
 * </p>
 *
 * @since 1.25.0
 */
@Internal
public final class ToolExecutionRound {

    private static final Logger log = LoggerFactory.getLogger(ToolExecutionRound.class);

    private final ToolService toolService;
    private final ToolServiceContext toolServiceContext;
    private final InvocationContext invocationContext;
    private final AiServiceListenerRegistrar listenerRegistrar;
    private final CompletableFuture<?> cancellation;
    /**
     * The calls of the round, by their position in the LLM response; {@code null} at a position the round does not
     * know yet. Guarded by {@code this}.
     */
    private final List<@Nullable ToolExecutionRequest> calls = new ArrayList<>();
    /**
     * The positions of the calls whose execution has started. Guarded by {@code this}.
     */
    private final Set<Integer> executedPositions = new HashSet<>();
    // every map below is keyed by the position of the call in the LLM response
    private final Map<Integer, GuardedToolExecution> executions = new ConcurrentHashMap<>();
    private final Map<Integer, ToolExecutionRequest> startedRequests = new ConcurrentHashMap<>();
    private final Map<Integer, ToolExecutionResult> toolResults = new ConcurrentHashMap<>();
    /**
     * The failure of each call that ended with an exception, recorded at the entries of the round only.
     */
    private final Map<Integer, Throwable> errors = new ConcurrentHashMap<>();
    /**
     * The future of each call started without blocking, which settles once its failure is recorded.
     */
    private final Map<Integer, CompletableFuture<ToolExecutionResult>> futures = new ConcurrentHashMap<>();
    private final Map<String, ToolKey> onDemandKeys = new ConcurrentHashMap<>();
    /**
     * The calls a tool call policy decided about, with how each one runs: set before any call of the round runs.
     */
    private final Map<Integer, DecidedCall> decidedCalls = new ConcurrentHashMap<>();
    /**
     * The calls that were denied or rejected: their tools did not run.
     */
    private final Set<Integer> notRunCalls = ConcurrentHashMap.newKeySet();

    private ToolExecutionRound(
            ToolService toolService,
            ToolServiceContext toolServiceContext,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar,
            CompletableFuture<?> cancellation) {
        this.toolService = ensureNotNull(toolService, "toolService");
        this.toolServiceContext = toolServiceContext;
        this.invocationContext = invocationContext;
        this.listenerRegistrar = listenerRegistrar;
        this.cancellation = cancellation;
    }

    /**
     * Starts a round of {@code toolService}; see {@link ToolService#startRound(ToolServiceContext, InvocationContext,
     * AiServiceListenerRegistrar, CompletableFuture)}.
     *
     * @param toolServiceContext the context of the tools of the round; {@code null} for a round without tools
     * @param listenerRegistrar the registrar of the invocation, for the events of the round, and of the tool guardrails
     *                          when the context carries no {@link GuardrailRequestParams}; may be {@code null}
     * @param cancellation canceled when the invocation is canceled; may be {@code null}
     */
    static ToolExecutionRound start(
            ToolService toolService,
            ToolServiceContext toolServiceContext,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar,
            CompletableFuture<?> cancellation) {
        return new ToolExecutionRound(
                toolService, toolServiceContext, invocationContext, listenerRegistrar, cancellation);
    }

    /**
     * Executes a call of the round, blocking: its tool, through the tool guardrails of the tool if it has any, with
     * the callbacks of the {@link ToolService} and the given ones. Every exception that ends the call is thrown (a
     * fatal guardrail failure, an error of the tool that its error handler rethrows, a failing callback), and the round
     * records it, for {@link #failBeforeRethrow(List, Throwable, List, ChatMemory, List)}; a {@link VirtualMachineError}
     * is rethrown without being recorded.
     *
     * @param call                the call of the LLM
     * @param beforeToolExecution called before the call is executed, with the call of the LLM; may be {@code null}
     * @param afterToolExecution  called after the call is executed, with the request it was executed with and its
     *                            result; may be {@code null}
     * @return the request the call was executed with, and its result
     */
    public GuardedToolExecution executeTool(
            ToolExecutionRequest call,
            Consumer<BeforeToolExecution> beforeToolExecution,
            Consumer<ToolExecution> afterToolExecution) {
        return executeTool(positionToExecute(call), call, beforeToolExecution, afterToolExecution);
    }

    private GuardedToolExecution executeTool(
            int position,
            ToolExecutionRequest call,
            Consumer<BeforeToolExecution> beforeToolExecution,
            Consumer<ToolExecution> afterToolExecution) {
        try {
            return toolService.executeTool(
                    this, position, invocationContext, toolExecutors(), call, beforeToolExecution, afterToolExecution);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (RuntimeException | Error e) {
            errors.put(position, e);
            throw e;
        }
    }

    /**
     * Executes a call of the round on a thread of {@code executor}, blocking that thread, as
     * {@link #executeTool(ToolExecutionRequest, Consumer, Consumer)} does. Nothing is thrown: every exception that ends
     * the call fails the returned future as it was thrown (not wrapped), and the round records it. When
     * {@code executor} rejects the call, the call fails with the rejection, so the round reports it like a call that
     * threw.
     *
     * @return the future of the request the call was executed with, and its result
     */
    public CompletableFuture<GuardedToolExecution> executeToolAsync(
            ToolExecutionRequest call,
            Consumer<BeforeToolExecution> beforeToolExecution,
            Consumer<ToolExecution> afterToolExecution,
            Executor executor) {
        return failOnThrow(() -> {
            ensureNotNull(call, "call");
            int position = positionToExecute(call);
            var execution = new CompletableFuture<GuardedToolExecution>();
            try {
                executor.execute(() -> {
                    try {
                        execution.complete(executeTool(position, call, beforeToolExecution, afterToolExecution));
                    } catch (Throwable failure) {
                        execution.completeExceptionally(failure);
                    }
                });
                return execution;
            } catch (VirtualMachineError e) {
                throw e;
            } catch (RuntimeException | Error rejected) {
                errors.put(position, rejected);
                throw rejected;
            }
        });
    }

    /**
     * Starts a call of the round on {@code executor}, as {@link #executeTool(ToolExecutionRequest, Consumer, Consumer)}
     * does, without blocking. Nothing is thrown: every failure fails the returned future, and the round records it.
     * Once the round is canceled, a call that has not started fails with a {@link CancellationException} instead of
     * starting: neither its tool nor its callbacks run.
     *
     * @return the future of the result of the call
     */
    public CompletableFuture<ToolExecutionResult> startTool(
            ToolExecutionRequest call,
            Consumer<BeforeToolExecution> beforeToolExecution,
            Consumer<ToolExecution> afterToolExecution,
            Executor executor) {
        return failOnThrow(() -> {
            ensureNotNull(call, "call");
            int position = positionToExecute(call);
            var started = toolService.startTool(
                    this,
                    position,
                    call,
                    toolExecutors(),
                    invocationContext,
                    beforeToolExecution,
                    afterToolExecution,
                    executor);
            // the round waits for this future, which completes only once the failure is recorded
            CompletableFuture<ToolExecutionResult> recorded = started.whenComplete((ignored, error) -> {
                if (error != null) {
                    errors.put(position, unwrapCompletionException(error));
                }
            });
            propagateCancellation(recorded, started);
            futures.put(position, recorded);
            return recorded;
        });
    }

    /**
     * Fails a blocking round whose calls have all ended, when a call failed with an exception that ends the invocation,
     * right before the caller rethrows {@code errorToRethrow}, the way the non-blocking modes fail a round: it fires a
     * {@link ToolExecutedEvent} for each call that ended, with the request it
     * was executed with, tells cross-agent compensation about the calls that ran successfully and that a call failed,
     * and rolls back the compensable tools that ran successfully in this round and in the earlier rounds, when
     * compensation on tool errors is enabled. A failure of a listener, of cross-agent compensation or of the rollback
     * is added as suppressed to {@code errorToRethrow}, and so is the failure of a compensating action, which does not
     * stop the others.
     *
     * @param calls                 the calls of the round, as they were started, in the order of the LLM
     * @param errorToRethrow        the exception the caller rethrows once this method returns
     * @param compensableExecutions the compensable tools collected across rounds, or {@code null} when compensation is
     *                              disabled
     * @param chatMemory            the chat memory, or {@code null} when the AI service has none
     * @param messages              the messages of the invocation, for the rollback when {@code chatMemory} is
     *                              {@code null}
     */
    public void failBeforeRethrow(
            List<ToolExecutionRequest> calls,
            Throwable errorToRethrow,
            List<ToolService.CompensableToolExecution> compensableExecutions,
            ChatMemory chatMemory,
            List<ChatMessage> messages) {
        ToolService.fireEventsOfFailedRound(invocationContext, calls, this, listenerRegistrar);
        toolService.failRoundBeforeRethrow(
                this, settled(calls), errorToRethrow, compensableExecutions, chatMemory, messages);
    }

    /**
     * The position of a call that starts executing: the position of the same object, else of the first equal call,
     * that has not started executing yet. A call the round does not know yet (a round without decisions, a call that
     * a streaming model announced) gets the next position.
     */
    synchronized int positionToExecute(ToolExecutionRequest call) {
        int position = find(call, executedPositions::contains);
        if (position < 0) {
            position = calls.size();
            calls.add(call);
        }
        executedPositions.add(position);
        return position;
    }

    /**
     * The position of a call: the position of the same object, else of the first equal call, preferring a call that
     * has not started executing yet; {@code -1} for a call the round does not know.
     */
    synchronized int positionOf(ToolExecutionRequest call) {
        int position = find(call, executedPositions::contains);
        return (position >= 0) ? position : find(call, ignored -> false);
    }

    /**
     * The positions of calls passed in the order of the LLM: each one is the position of the same object, else of the
     * first equal call, that is not already taken by an earlier call of the list; {@code -1} for a call the round does
     * not know.
     */
    synchronized List<Integer> positionsOf(List<ToolExecutionRequest> requests) {
        Set<Integer> taken = new HashSet<>();
        List<Integer> positions = new ArrayList<>(requests.size());
        for (ToolExecutionRequest request : requests) {
            int position = find(request, taken::contains);
            if (position >= 0) {
                taken.add(position);
            }
            positions.add(position);
        }
        return positions;
    }

    /**
     * Sets the call at a position of the LLM response, when the round learns it from the caller.
     */
    private synchronized void register(int position, ToolExecutionRequest call) {
        while (calls.size() <= position) {
            calls.add(null);
        }
        if (calls.get(position) == null) {
            calls.set(position, call);
        }
    }

    private int find(ToolExecutionRequest call, Predicate<Integer> isExcluded) {
        for (int i = 0; i < calls.size(); i++) {
            if (calls.get(i) == call && !isExcluded.test(i)) {
                return i;
            }
        }
        for (int i = 0; i < calls.size(); i++) {
            if (call.equals(calls.get(i)) && !isExcluded.test(i)) {
                return i;
            }
        }
        return -1;
    }

    AiServiceListenerRegistrar listenerRegistrar() {
        return listenerRegistrar;
    }

    InvocationContext invocationContext() {
        return invocationContext;
    }

    Optional<ToolExecutionResult> result(int position) {
        return Optional.ofNullable(executions.get(position)).map(GuardedToolExecution::result);
    }

    boolean isResultReplaced(int position) {
        return Optional.ofNullable(executions.get(position))
                .map(GuardedToolExecution::isResultReplaced)
                .orElse(false);
    }

    Optional<Throwable> error(int position) {
        return Optional.ofNullable(errors.get(position));
    }

    private Map<String, ToolExecutor> toolExecutors() {
        return (this.toolServiceContext != null) ? this.toolServiceContext.toolExecutors() : Map.of();
    }

    Map<String, AiServiceTool> tools() {
        return (this.toolServiceContext != null) ? this.toolServiceContext.tools() : Map.of();
    }

    /**
     * Executes a call of a tool that exists, through its guardrails if it has any: the input guardrails, then
     * {@code tool}, then the output guardrails. A fatal guardrail failure is thrown from here, outside {@code tool}.
     * Arguments that an input guardrail could not parse ({@link ToolArgumentsException}) are handled by
     * {@code argumentsError}, as an arguments error of the tool would be: the tool is not executed.
     *
     * @param position       the position of the call in the LLM response
     * @param call           the call of the LLM
     * @param tool           executes the tool for a request (the call, or the call as the input guardrails rewrote
     *                       it), handling its errors
     * @param argumentsError handles the arguments error of an input guardrail, before the tool started
     */
    GuardedToolExecution execute(
            int position,
            ToolExecutionRequest call,
            Function<ToolExecutionRequest, ToolExecutionResult> tool,
            Function<ToolArgumentsException, ToolExecutionResult> argumentsError) {
        Function<ToolExecutionRequest, ToolExecutionResult> recordingTool = request -> {
            startedRequests.put(position, request);
            var toolResult = tool.apply(request);
            toolResults.put(position, toolResult);
            return toolResult;
        };

        GuardedToolExecution execution;
        DecidedCall decided = decidedCalls.get(position);
        if (decided == null) {
            ensureNoPolicyToSkip(call);
        }
        try {
            execution = (decided != null)
                    ? executeDecided(call, decided, recordingTool)
                    : binding(call.name())
                            .map(binding -> ToolGuardrailSteps.guard(
                                    binding.service(), binding.key(), call, guardrailRequestParams(), recordingTool))
                            .orElseGet(() -> unguarded(call, recordingTool.apply(call)));
        } catch (ToolArgumentsException e) {
            // once the tool has started, its own error handling already ran
            if (startedRequests.containsKey(position)) {
                throw e;
            }
            execution = unguarded(call, argumentsError.apply(e));
        }

        executions.put(position, execution);
        return execution;
    }

    /**
     * Fails a call that runs without a decision of the tool call policy of its round, which would skip the policy: a
     * framework that runs a round itself decides its calls with {@code ToolService.decideRound(...)} first.
     *
     * @return this round
     */
    private ToolExecutionRound ensureNoPolicyToSkip(ToolExecutionRequest call) {
        if (toolService.toolCallPolicy(toolServiceContext).isPresent()) {
            throw new UnsupportedFeatureException(("The call of the tool '%s' was not decided by the tool call policy of"
                            + " the AI Service: decide the calls of the round with ToolService.decideRound(...) or"
                            + " decideRoundAsync(...) before running them")
                    .formatted(call.name()));
        }
        return this;
    }

    private Optional<ToolArgumentsException> argumentsErrorBeforeTool(int position, Throwable error) {
        return Optional.of(unwrapCompletionException(error))
                .filter(ToolArgumentsException.class::isInstance)
                .map(ToolArgumentsException.class::cast)
                .filter(ignored -> !startedRequests.containsKey(position));
    }

    /**
     * Non-blocking counterpart of {@link #execute(int, ToolExecutionRequest, Function, Function)}. Nothing is thrown: a
     * fatal guardrail failure, or a failure of {@code tool}, fails the returned future. Once the round is canceled, no
     * tool is started any more, and a call whose input guardrails are in flight is canceled. A call whose tool has
     * started is canceled when its tool ends, so that output guardrails in flight do not hold up the rollback.
     *
     * @param position       the position of the call in the LLM response
     * @param call           the call of the LLM
     * @param tool           starts the tool for a request (the call, or the call as the input guardrails rewrote
     *                       it), handling its errors
     * @param argumentsError handles the arguments error of an input guardrail, before the tool started
     * @param executor       the executor of the tools: the tool, or the handler of an arguments error of an input
     *                       guardrail, is started on it when the input guardrails complete on another thread, so it
     *                       never runs on a thread of a guardrail; and the returned future
     *                       completes on it when the guardrails complete on another thread than the tool (than the
     *                       starting thread, for a call whose tool did not run), so that what follows the call (its
     *                       callbacks, the listeners, the rollback, the next model call) does not run on a thread of a
     *                       guardrail either. A tool that completes on a thread of its own (an asynchronous
     *                       {@link ToolExecutor}) keeps that thread.
     * @return the future of the result to send to the LLM
     */
    CompletableFuture<ToolExecutionResult> executeAsync(
            int position,
            ToolExecutionRequest call,
            Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool,
            Function<ToolArgumentsException, CompletableFuture<ToolExecutionResult>> argumentsError,
            Executor executor) {

        Thread startingThread = Thread.currentThread();
        AtomicBoolean starting = new AtomicBoolean(true);
        // the thread of the tool while it completes, and while what follows its completion runs on that thread: once
        // that is over, the thread can run anything else (a pooled thread), so it is no longer the thread of the tool
        var toolThread = new AtomicReference<Thread>();
        // completes when the tool of the call has ended, or will not run because the round was canceled
        var toolEnded = new CompletableFuture<Void>();
        Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> recordingTool = request -> {
            // recorded before checking the cancellation, so that a cancellation either sees the tool as started (and
            // lets it run to completion) or stops it here
            startedRequests.put(position, request);
            CompletableFuture<ToolExecutionResult> recorded;
            if (isCancelled()) {
                recorded = CompletableFuture.failedFuture(new CancellationException());
                toolEnded.complete(null);
            } else {
                // an input guardrail that completed on another thread must not run the tool on that thread
                boolean onStartingThread = starting.get() && Thread.currentThread() == startingThread;
                var toolResult = (onStartingThread || executor == null)
                        ? failOnThrow(tool, "apply(ToolExecutionRequest)", () -> tool.apply(request))
                        : startOn(executor, tool, request, toolThread);
                var completed = new CompletableFuture<ToolExecutionResult>();
                // also when the tool fails, so that its failure stays on the thread of the tool
                toolResult.whenComplete((result, error) -> onToolThread(toolThread, () -> {
                    if (error != null) {
                        completed.completeExceptionally(unwrapCompletionException(error));
                    } else {
                        toolResults.put(position, result);
                        completed.complete(result);
                    }
                }));
                recorded = completed;
                propagateCancellation(recorded, toolResult);
                // after the result of the tool is recorded, which is all that its rollback needs
                recorded.whenComplete((ignored, error) -> toolEnded.complete(null));
            }
            return recorded;
        };

        CompletableFuture<GuardedToolExecution> execution;
        if (isCancelled()) {
            execution = CompletableFuture.failedFuture(new CancellationException());
        } else {
            DecidedCall decided = decidedCalls.get(position);
            // binding the tool on demand can fail too
            execution = (decided != null)
                    ? failOnThrow(() -> executeDecidedAsync(call, decided, recordingTool))
                    : failOnThrow(() -> ensureNoPolicyToSkip(call)
                            .binding(call.name())
                            .map(binding -> ToolGuardrailSteps.guardAsync(
                                    binding.service(), binding.key(), call, guardrailRequestParams(), recordingTool))
                            .orElseGet(() -> recordingTool.apply(call).thenApply(result -> unguarded(call, result))));
            var guarded = execution;
            execution = guarded.exceptionallyCompose(error -> argumentsErrorBeforeTool(position, error)
                    .map(argumentsException -> {
                        // the error handler of the application, like the tool, never runs on a thread of a guardrail
                        boolean onStartingThread = starting.get() && Thread.currentThread() == startingThread;
                        Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> handler =
                                ignored -> argumentsError.apply(argumentsException);
                        var handled = (onStartingThread || executor == null)
                                ? handler.apply(call)
                                : startOn(executor, handler, call, toolThread);
                        return handled.thenApply(result -> unguarded(call, result));
                    })
                    .orElseGet(() -> CompletableFuture.failedFuture(error)));
            propagateCancellation(execution, guarded);
            cancelUnlessToolRuns(position, execution, toolEnded);
            execution = completeOnToolThread(
                    execution,
                    executor,
                    () -> (starting.get() && (Thread.currentThread() == startingThread))
                            || (Thread.currentThread() == toolThread.get()));
        }
        starting.set(false);
        return track(position, execution);
    }

    /**
     * The execution, completing on {@code executor} when it completes on a thread where {@code isOnToolThread} is
     * {@code false}: a guardrail never decides which thread the code that follows the call runs on. When the executor
     * rejects the task (a full queue, a shutdown), the execution completes on the current thread: the tool has
     * already run, so only what follows it moves. Anything else the executor throws fails the execution, since it
     * cannot be thrown from here. Canceling the returned future cancels the execution.
     */
    private static CompletableFuture<GuardedToolExecution> completeOnToolThread(
            CompletableFuture<GuardedToolExecution> execution, Executor executor, BooleanSupplier isOnToolThread) {
        var result = new CompletableFuture<GuardedToolExecution>();
        execution.whenComplete((value, error) -> {
            Runnable complete = () -> {
                if (error != null) {
                    result.completeExceptionally(unwrapCompletionException(error));
                } else {
                    result.complete(value);
                }
            };
            if ((executor == null) || isOnToolThread.getAsBoolean()) {
                complete.run();
            } else {
                try {
                    executor.execute(complete);
                } catch (RejectedExecutionException rejected) {
                    complete.run();
                } catch (Throwable failure) {
                    restoreInterruptIfInterrupted(failure);
                    result.completeExceptionally(failure);
                }
            }
        });
        propagateCancellation(result, execution);
        return result;
    }

    /**
     * Starts the tool on the executor. Canceling the returned future cancels the future of the tool. A tool that waits
     * in the queue of the executor while the returned future or the round is canceled does not start, and the returned
     * future fails at once with a {@link CancellationException}: an executor may never run a queued task (one that is
     * shut down, for example), and the rollback waits for the tool.
     *
     * @param toolThread the thread of the executor the task runs on, while it runs
     */
    private CompletableFuture<ToolExecutionResult> startOn(
            Executor executor,
            Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool,
            ToolExecutionRequest request,
            AtomicReference<Thread> toolThread) {
        var result = new CompletableFuture<ToolExecutionResult>();
        // claimed by the task when it starts the tool, or by a cancellation while the task waits in the queue
        var claimed = new AtomicBoolean();
        Runnable cancelIfQueued = () -> {
            if (claimed.compareAndSet(false, true)) {
                result.completeExceptionally(new CancellationException());
            }
        };
        try {
            executor.execute(() -> {
                if (isCancelled() || result.isDone() || !claimed.compareAndSet(false, true)) {
                    cancelIfQueued.run();
                    return;
                }
                onToolThread(toolThread, () -> {
                    var toolResult = failOnThrow(tool, "apply(ToolExecutionRequest)", () -> tool.apply(request));
                    propagateCancellation(result, toolResult);
                    toolResult.whenComplete((value, error) -> {
                        if (error != null) {
                            result.completeExceptionally(unwrapCompletionException(error));
                        } else {
                            result.complete(value);
                        }
                    });
                });
            });
        } catch (Throwable rejected) {
            restoreInterruptIfInterrupted(rejected);
            result.completeExceptionally(rejected);
            return result;
        }
        if (cancellation != null) {
            cancellation.whenComplete((ignored, error) -> {
                if (cancellation.isCancelled()) {
                    cancelIfQueued.run();
                }
            });
        }
        result.whenComplete((ignored, error) -> {
            if (result.isCancelled()) {
                cancelIfQueued.run();
            }
        });
        return result;
    }

    private static void onToolThread(AtomicReference<Thread> toolThread, Runnable action) {
        Thread current = Thread.currentThread();
        Thread previous = toolThread.getAndSet(current);
        try {
            action.run();
        } finally {
            toolThread.compareAndSet(current, previous);
        }
    }

    /**
     * Runs the input guardrails of a call of the round, blocking, before a tool call policy decides about the round:
     * the call runs later, as decided, without them (see {@link #decide(int, ToolExecutionRequest, DecidedCall)}).
     * Arguments that an input guardrail could not parse are handled by {@code argumentsError}, as {@link #execute(int,
     * ToolExecutionRequest, Function, Function)} does, and the call is then rejected with its result. A fatal failure
     * is thrown, and the round records it, as {@link #executeTool(ToolExecutionRequest, Consumer, Consumer)} does.
     *
     * @param position       the position of the call in the LLM response
     * @param call           the call of the LLM
     * @param argumentsError handles the arguments error of an input guardrail
     * @return the call as the input guardrails left it, and its execution when they rejected it
     */
    GuardedToolInput guardInput(
            int position,
            ToolExecutionRequest call,
            Function<ToolArgumentsException, ToolExecutionResult> argumentsError) {
        register(position, call);
        try {
            try {
                return binding(call.name())
                        .map(binding -> binding.service()
                                .guardInput(binding.key(), call, guardrailRequestParams()))
                        .orElseGet(() -> GuardedToolInput.passed(call));
            } catch (ToolArgumentsException e) {
                return GuardedToolInput.rejected(unguarded(call, argumentsError.apply(e)));
            }
        } catch (VirtualMachineError e) {
            throw e;
        } catch (RuntimeException | Error e) {
            errors.put(position, e);
            throw e;
        }
    }

    /**
     * Non-blocking counterpart of {@link #guardInput(int, ToolExecutionRequest, Function)}. Nothing is thrown: every failure
     * fails the returned future, and the round records it. Cancelling the returned future cancels the input guardrails
     * in flight.
     *
     * @param executor the executor of the tools: the handler of an arguments error is started on it when the input
     *                 guardrails complete on another thread, so it never runs on a thread of a guardrail, as in
     *                 {@link #executeAsync(int, ToolExecutionRequest, Function, Function, Executor)}
     */
    CompletableFuture<GuardedToolInput> guardInputAsync(
            int position,
            ToolExecutionRequest call,
            Function<ToolArgumentsException, CompletableFuture<ToolExecutionResult>> argumentsError,
            Executor executor) {
        register(position, call);
        Thread startingThread = Thread.currentThread();
        AtomicBoolean starting = new AtomicBoolean(true);
        CompletableFuture<GuardedToolInput> outcome = failOnThrow(() -> binding(call.name())
                .map(binding -> failOnThrow(
                        binding.service(),
                        "guardInputAsync(ToolKey, ToolExecutionRequest, GuardrailRequestParams)",
                        () -> binding.service()
                                .guardInputAsync(binding.key(), call, guardrailRequestParams())))
                .orElseGet(() -> CompletableFuture.completedFuture(GuardedToolInput.passed(call))));
        CompletableFuture<GuardedToolInput> handled = outcome.exceptionallyCompose(error -> {
            if (!(unwrapCompletionException(error) instanceof ToolArgumentsException argumentsException)) {
                return CompletableFuture.failedFuture(error);
            }
            boolean onStartingThread = starting.get() && Thread.currentThread() == startingThread;
            Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> handler =
                    ignored -> argumentsError.apply(argumentsException);
            var result = (onStartingThread || executor == null)
                    ? failOnThrow(() -> handler.apply(call))
                    : startOn(executor, handler, call, new AtomicReference<>());
            return result.thenApply(value -> GuardedToolInput.rejected(unguarded(call, value)));
        });
        starting.set(false);
        propagateCancellation(handled, outcome);
        CompletableFuture<GuardedToolInput> recorded = handled.whenComplete((ignored, error) -> {
            if (error != null) {
                errors.put(position, unwrapCompletionException(error));
            }
        });
        propagateCancellation(recorded, handled);
        return recorded;
    }

    /**
     * Sets how a call of the round runs, as a tool call policy (and, for a call that needed approval, the approver
     * or the application) decided, before any call of the round runs.
     *
     * @param position the position of the call in the LLM response
     * @param call     the call of the LLM
     */
    void decide(int position, ToolExecutionRequest call, DecidedCall decided) {
        register(position, call);
        decidedCalls.put(position, decided);
    }

    /**
     * Whether the call does not run: the tool call policy denied it, the application rejected it when it resumed the
     * suspended invocation, or its tool changed since the call was decided (see
     * {@link ToolService#applyApprovals}). Such a call gets its result text without running its tool or anything around it:
     * {@link #executeTool(ToolExecutionRequest, Consumer, Consumer)} returns that result, and no
     * {@link ToolExecutedEvent} is fired for it, so a framework that fires its own events skips it.
     * <p>
     * Of equal calls (the same id, name and arguments), {@code call} is the one of the same object, else the first
     * one that has not been executed yet.
     *
     * @param call the call of the LLM
     * @return {@code true} if the call does not run
     * @since 1.25.0
     */
    public boolean isNotRun(ToolExecutionRequest call) {
        return isNotRun(positionOf(call));
    }

    boolean isNotRun(int position) {
        return Optional.ofNullable(decidedCalls.get(position))
                .map(decided -> decided.notRunText() != null)
                .orElse(false);
    }

    /**
     * Records a call that was denied or rejected, without running its tool or anything around it: its result is a
     * normal tool result with the text the LLM gets, and the call is reported as not run (no {@code ToolExecution},
     * no {@link ToolExecutedEvent}, never compensable).
     */
    GuardedToolExecution recordNotRun(int position, ToolExecutionRequest call) {
        var execution = unguarded(
                call,
                ToolExecutionResult.builder()
                        .resultText(decidedCalls.get(position).notRunText())
                        .build());
        notRunCalls.add(position);
        executions.put(position, execution);
        return execution;
    }

    private GuardedToolExecution executeDecided(
            ToolExecutionRequest call, DecidedCall decided, Function<ToolExecutionRequest, ToolExecutionResult> tool) {
        if (decided.blocked() != null) {
            return decided.blocked();
        }
        return binding(call.name())
                .map(binding -> binding.service()
                        .executeToolAndOutputGuardrails(
                        binding.key(),
                        call,
                        decided.guardedRequest(),
                        guardrailRequestParams(),
                        tool))
                .orElseGet(() -> unguarded(decided.guardedRequest(), tool.apply(decided.guardedRequest())));
    }

    private CompletableFuture<GuardedToolExecution> executeDecidedAsync(
            ToolExecutionRequest call,
            DecidedCall decided,
            Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool) {
        if (decided.blocked() != null) {
            return CompletableFuture.completedFuture(decided.blocked());
        }
        return binding(call.name())
                .map(binding -> failOnThrow(
                        binding.service(),
                        "executeToolAndOutputGuardrailsAsync(ToolKey, ToolExecutionRequest, ToolExecutionRequest,"
                                + " GuardrailRequestParams, Function)",
                        () -> binding.service()
                                .executeToolAndOutputGuardrailsAsync(
                                binding.key(),
                                call,
                                decided.guardedRequest(),
                                guardrailRequestParams(),
                                tool)))
                .orElseGet(() -> tool.apply(decided.guardedRequest())
                        .thenApply(result -> unguarded(decided.guardedRequest(), result)));
    }

    /**
     * How a call that a tool call policy decided about runs.
     *
     * @param guardedRequest the call as its input guardrails left it, which its tool runs with
     * @param blocked        for a call its input guardrails rejected, its execution: its tool does not run
     * @param notRunText     for a call that was denied or rejected, the result text the LLM gets: its tool does not
     *                       run
     */
    record DecidedCall(
            ToolExecutionRequest guardedRequest,
            @Nullable GuardedToolExecution blocked,
            @Nullable String notRunText) {

        static DecidedCall run(ToolExecutionRequest guardedRequest) {
            return new DecidedCall(guardedRequest, null, null);
        }

        static DecidedCall blocked(GuardedToolExecution blocked) {
            return new DecidedCall(blocked.toolExecutionRequest(), blocked, null);
        }

        static DecidedCall notRun(ToolExecutionRequest guardedRequest, String resultText) {
            return new DecidedCall(guardedRequest, null, resultText);
        }
    }

    GuardedToolExecution record(int position, ToolExecutionRequest call, ToolExecutionResult result) {
        var execution = unguarded(call, result);
        executions.put(position, execution);
        return execution;
    }

    CompletableFuture<ToolExecutionResult> recordAsync(
            int position, ToolExecutionRequest call, Supplier<ToolExecutionResult> result) {
        return track(position, failOnThrow(() -> CompletableFuture.completedFuture(unguarded(call, result.get()))));
    }

    /**
     * Records the execution of an asynchronous call that returned, and returns the future of its result. A failure is
     * recorded at the entry of the round ({@link #startTool(ToolExecutionRequest, Consumer, Consumer, Executor)}).
     */
    private CompletableFuture<ToolExecutionResult> track(
            int position, CompletableFuture<GuardedToolExecution> execution) {
        CompletableFuture<ToolExecutionResult> result = execution.thenApply(guarded -> {
            executions.put(position, guarded);
            return guarded.result();
        });
        propagateCancellation(result, execution);
        return result;
    }

    boolean isCancelled() {
        return (cancellation != null) && cancellation.isCancelled();
    }

    /**
     * Cancels an execution when the round is canceled, unless its tool is running: at once if the tool has not started
     * (its input guardrails may be in flight), otherwise when the tool ends (its output guardrails may be in flight). A
     * tool is never interrupted, so that its result is known and a compensable tool can be rolled back. The rollback
     * needs the result of the tool, not what its output guardrails make of it, so it does not wait for them.
     */
    private void cancelUnlessToolRuns(
            int position, CompletableFuture<?> execution, CompletableFuture<Void> toolEnded) {
        if (cancellation != null) {
            cancellation.whenComplete((ignored, error) -> {
                if (cancellation.isCancelled()) {
                    var cancelable = startedRequests.containsKey(position)
                            ? toolEnded
                            : CompletableFuture.<Void>completedFuture(null);
                    cancelable.whenComplete((ignoredResult, ignoredError) -> execution.cancel(true));
                }
            });
        }
    }

    private static GuardedToolExecution unguarded(ToolExecutionRequest call, ToolExecutionResult result) {
        return GuardedToolExecution.builder().toolExecutionRequest(call).result(result).build();
    }

    /**
     * Completes the round once every call has been executed, and reports the calls as they were executed with their
     * results. The history is not touched: it keeps the calls as the LLM made them.
     *
     * @param calls the calls of the round, as the LLM made them, in its order
     */
    public Outcome complete(List<ToolExecutionRequest> calls) {
        List<Integer> positions = positionsOf(calls);
        var roundCalls = IntStream.range(0, calls.size())
                .mapToObj(i -> roundCall(
                        positions.get(i),
                        calls.get(i),
                        ensureNotNull(executions.get(positions.get(i)), "execution of %s cannot be null", calls.get(i))
                                .result()))
                .toList();
        return new DefaultToolExecutionRoundOutcome(roundCalls, null);
    }

    /**
     * Non-blocking counterpart of {@link #complete(List)}, for calls started with
     * {@link #startTool(ToolExecutionRequest, Consumer, Consumer, Executor)}: waits until every call has ended, normally
     * or not, and reports them all. A call that failed is reported with an error result carrying the text of its
     * failure, and the first failure, in the order of the calls, is the {@link Outcome#firstError()} of the round. Also
     * for a round that is canceled.
     *
     * @param calls the calls of the round, as the LLM made them, in its order
     */
    public CompletableFuture<Outcome> completeAsync(List<ToolExecutionRequest> calls) {
        return failOnThrow(() -> {
            var callFutures = positionsOf(calls).stream().map(this::future).toArray(CompletableFuture[]::new);
            return CompletableFuture.allOf(callFutures)
                    .handle((ignored, ignoredError) -> settled(calls));
        });
    }

    /**
     * As {@link #completeAsync(List)}, for calls started before the {@link AiMessage} was known (a streaming model
     * announces each tool call before its final response), with requests that can differ from the ones of the
     * {@link AiMessage}: a provider can give a call another id in its final response, or format its arguments
     * differently. Each call is executed as it was started, and reported with the request of the {@link AiMessage} at
     * its position, which the history keeps, with the arguments it was executed with when an input guardrail rewrote
     * them.
     *
     * @param calls          the calls of the round, as they were started, in the order of the LLM
     * @param aiMessageCalls the calls of the {@link AiMessage}, in the same order
     */
    public CompletableFuture<Outcome> completeAsync(
            List<ToolExecutionRequest> calls, List<ToolExecutionRequest> aiMessageCalls) {
        return failOnThrow(() -> {
            if (calls.size() != aiMessageCalls.size()) {
                throw new IllegalArgumentException("The round has %s calls, but the AI message has %s"
                        .formatted(calls.size(), aiMessageCalls.size()));
            }
            return completeAsync(calls).thenApply(outcome -> reportedAs(outcome, calls, aiMessageCalls));
        });
    }

    private static Outcome reportedAs(
            Outcome outcome, List<ToolExecutionRequest> calls, List<ToolExecutionRequest> aiMessageCalls) {
        var roundCalls = callsOf(outcome);
        var reportedCalls = IntStream.range(0, roundCalls.size())
                .mapToObj(i -> roundCalls
                        .get(i)
                        .withRequest(aiMessageCall(roundCalls.get(i).request(), calls.get(i), aiMessageCalls.get(i))))
                .toList();
        return new DefaultToolExecutionRoundOutcome(reportedCalls, outcome.firstError().orElse(null));
    }

    private static ToolExecutionRequest aiMessageCall(
            ToolExecutionRequest executed, ToolExecutionRequest started, ToolExecutionRequest aiMessageCall) {
        return Objects.equals(executed.arguments(), started.arguments())
                ? aiMessageCall
                : aiMessageCall.toBuilder().arguments(executed.arguments()).build();
    }

    private DefaultToolExecutionRoundOutcome settled(List<ToolExecutionRequest> calls) {
        List<Integer> positions = positionsOf(calls);
        // A failure recorded for a call that was also executed comes from after the execution (an
        // afterToolExecution callback that threw): the call failed, whatever its result.
        var roundCalls = IntStream.range(0, calls.size())
                .mapToObj(i -> roundCall(
                        positions.get(i),
                        calls.get(i),
                        error(positions.get(i))
                                .map(error -> ToolExecutionResult.builder()
                                        .isError(true)
                                        .resultText(ToolService.errorText(error))
                                        .build())
                                .or(() -> result(positions.get(i)))
                                .orElse(null)))
                .toList();
        var firstError = positions.stream()
                .map(this::error)
                .flatMap(Optional::stream)
                .findFirst()
                .orElse(null);
        return new DefaultToolExecutionRoundOutcome(roundCalls, firstError);
    }

    private CompletableFuture<ToolExecutionResult> future(int position) {
        return futures.getOrDefault(position, CompletableFuture.completedFuture(null));
    }

    /**
     * A completed round: the calls as they were executed, in the order of the LLM, the result of each call, and the
     * first failure of a call, if any. Pass it to the {@link ToolService} methods that take one: they handle the calls
     * by position, so two calls executed with equal requests keep their own results, and what they need besides the
     * results to compensate the round is kept internal.
     *
     * @since 1.25.0
     */
    public sealed interface Outcome permits DefaultToolExecutionRoundOutcome {

        /**
         * The calls as they were executed, in the order of the LLM.
         */
        List<ToolExecutionRequest> requests();

        /**
         * The result of each call, by the call as it was executed. Of calls executed with equal requests, only the
         * first one is in the map: use the {@link ToolService} methods that take the outcome to handle every call.
         */
        Map<ToolExecutionRequest, ToolExecutionResult> results();

        /**
         * The first failure of a call of the round, in the order of the LLM, if a call failed.
         */
        Optional<Throwable> firstError();
    }

    static List<ToolExecutionRoundCall> callsOf(Outcome outcome) {
        return ((DefaultToolExecutionRoundOutcome) outcome).calls();
    }

    private ToolExecutionRoundCall roundCall(int position, ToolExecutionRequest call, ToolExecutionResult result) {
        return new ToolExecutionRoundCall(
                reportedRequest(position, call),
                result,
                toolResults.get(position),
                guardrailFailure(position, call).orElse(null),
                executions.get(position),
                notRunCalls.contains(position));
    }

    /**
     * Why a call ended as an error result, if a tool guardrail made it one: the stage the guardrail service tells on
     * the execution of a call that returned ({@link GuardedToolExecution#failedStage()}), or the stage of a fatal
     * failure of a guarded call (a {@link ToolInputGuardrailException} or a {@link ToolOutputGuardrailException}). The
     * round does not infer it from what it saw of the call, so a call that failed for another reason (a callback that
     * threw before the guardrails ran, a tool that errored, a cancellation) is not a guardrail failure.
     */
    private Optional<CompensationReason> guardrailFailure(int position, ToolExecutionRequest call) {
        return Optional.ofNullable(executions.get(position))
                .flatMap(GuardedToolExecution::failedStage)
                .or(() -> Optional.ofNullable(errors.get(position))
                        .filter(error -> isBound(call.name()))
                        .flatMap(ToolExecutionRound::fatalStage))
                .map(ToolExecutionRound::compensationReason);
    }

    private static Optional<ToolGuardrailStage> fatalStage(Throwable error) {
        Throwable cause = unwrapCompletionException(error);
        ToolGuardrailStage stage = null;

        if (cause instanceof ToolInputGuardrailException) {
            stage = ToolGuardrailStage.INPUT;
        } else if (cause instanceof ToolOutputGuardrailException) {
            stage = ToolGuardrailStage.OUTPUT;
        }

        return Optional.ofNullable(stage);
    }

    private static CompensationReason compensationReason(ToolGuardrailStage stage) {
        return switch (stage) {
            case INPUT -> CompensationReason.TOOL_INPUT_GUARDRAIL_FAILED;
            case OUTPUT -> CompensationReason.TOOL_OUTPUT_GUARDRAIL_FAILED;
        };
    }

    /**
     * The request to report for a call, also when it failed: the request the call was executed with, as far as it is
     * known. That is the one of its execution if it returned, the one its tool was started with if it failed after
     * that, the one a fatal input failure of a guarded call carries (see
     * {@link ToolInputGuardrailException#toolExecutionRequest()}), otherwise the call of the LLM.
     */
    ToolExecutionRequest reportedRequest(int position, ToolExecutionRequest call) {
        return reportedRequest(position, call, null);
    }

    ToolExecutionRequest reportedRequest(int position, ToolExecutionRequest call, @Nullable Throwable failure) {
        return Optional.ofNullable(executions.get(position))
                .map(GuardedToolExecution::toolExecutionRequest)
                .or(() -> Optional.ofNullable(startedRequests.get(position)))
                .or(() -> Optional.ofNullable(failure != null ? failure : errors.get(position))
                        .filter(error -> isBound(call.name()))
                        .flatMap(ToolExecutionRound::rejectedRequest))
                .orElse(call);
    }

    private static Optional<ToolExecutionRequest> rejectedRequest(Throwable error) {
        return (unwrapCompletionException(error) instanceof ToolInputGuardrailException inputFailure)
                ? inputFailure.toolExecutionRequest()
                : Optional.empty();
    }

    /**
     * The guardrail service of the context and the key of a tool in it, which decide what runs for the tool (only the
     * tool, when it has no guardrails). A tool of the context without a key is bound on demand (fail closed), so it
     * gets at least the guardrails that apply to every tool. Absent without a context, without a guardrail service, and
     * for a tool that the context has no executor for (a tool name that the LLM made up).
     */
    private Optional<Binding> binding(String toolName) {
        return Optional.ofNullable(toolServiceContext).flatMap(context -> context.toolGuardrailService()
                .flatMap(service -> Optional.ofNullable(context.toolGuardrailKeys().get(toolName))
                        .or(() -> Optional.ofNullable(
                                onDemandKeys.computeIfAbsent(toolName, name -> bindOnDemand(context, service, name))))
                        .map(key -> new Binding(service, key))));
    }

    /**
     * Whether the tool has a key to run its guardrails with: the one of the context, or the one it was bound with on
     * demand. Unlike {@link #binding(String)}, it never binds the tool, so reporting a call whose binding failed does
     * not bind it again.
     */
    private boolean isBound(String toolName) {
        return (toolServiceContext != null)
                && toolServiceContext.toolGuardrailService().isPresent()
                && (toolServiceContext.toolGuardrailKeys().containsKey(toolName)
                        || onDemandKeys.containsKey(toolName));
    }

    /**
     * Binds a tool of the context that has no key: with its specification and its executor, so its source is the one
     * of its executor ({@link AiServiceTool}), and its guardrails are the ones that apply to every tool, plus the
     * ones its executor carries. {@code null} when the context has no executor for the tool. A service that returns no
     * key fails with an {@link IllegalStateException}.
     */
    private static ToolKey bindOnDemand(ToolServiceContext context, ToolGuardrailService service, String toolName) {
        return Optional.ofNullable(context.toolExecutors().get(toolName))
                .map(executor -> ToolService.ensureKey(
                        service.bind(AiServiceTool.builder()
                                .toolSpecification(specificationOf(context, toolName))
                                .toolExecutor(executor)
                                .build()),
                        service,
                        toolName))
                .orElse(null);
    }

    private static ToolSpecification specificationOf(ToolServiceContext context, String toolName) {
        return Stream.concat(context.effectiveTools().stream(), context.availableTools().stream())
                .filter(specification -> specification.name().equals(toolName))
                .findFirst()
                .orElseGet(() -> ToolSpecification.builder().name(toolName).build());
    }

    private record Binding(ToolGuardrailService service, ToolKey key) {}

    /**
     * The parameters of the tool guardrail requests: the ones of the AI service invocation, so tool guardrails see the
     * same context as the AI service guardrails. When the context carries none (it was not created by an AI service
     * invocation), minimal parameters are used, with the registrar of the invocation if there is one. Without a
     * registrar, the events of the tool guardrails are lost.
     */
    private GuardrailRequestParams guardrailRequestParams() {
        return toolServiceContext.guardrailRequestParams().orElseGet(() -> {
            if (listenerRegistrar == null) {
                log.debug("No listener registrar for the tool guardrails: their events are not delivered to listeners");
            }
            return GuardrailRequestParams.builder()
                    .userMessageTemplate("")
                    .variables(Map.of())
                    .invocationContext(invocationContext)
                    .aiServiceListenerRegistrar(listenerRegistrar)
                    .build();
        });
    }
}
