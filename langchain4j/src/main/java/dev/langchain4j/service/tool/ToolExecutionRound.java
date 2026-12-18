package dev.langchain4j.service.tool;

import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Exceptions.restoreInterruptIfInterrupted;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static java.util.stream.Collectors.toUnmodifiableSet;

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
import dev.langchain4j.service.guardrail.GuardedToolInput;
import dev.langchain4j.service.guardrail.ToolGuardrailSteps;
import dev.langchain4j.service.guardrail.ToolGuardrailStage;
import java.util.HashMap;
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
 *     <li><b>in:</b> {@link #executeTool(int, ToolExecutionRequest, Consumer, Consumer)} (blocking, on the calling
 *     thread), {@link #executeToolAsync(int, ToolExecutionRequest, Consumer, Consumer, Executor)} (blocking a thread
 *     of an executor) or {@link #startTool(int, ToolExecutionRequest, Consumer, Consumer, Executor)} (non-blocking)
 *     executes a call, through the tool guardrails of its tool if it has any; the two that take an executor do not
 *     start a call that is still waiting for one of its threads when the round is canceled;</li>
 *     <li><b>out:</b> once every call has run, {@link #complete()} or {@link #completeAsync()} (also for a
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
 *     A round can start before the {@link AiMessage} is known (a streaming model announces each tool call before its
 *     final response), so each call is executed at its position in that message, and the round reports its calls in
 *     that order. A call is never identified by its request: a model that sends no tool call ids can make the same
 *     call twice, and two equal requests are two calls, each with its own execution and its own result. The tools of
 *     a round may run concurrently, so executing and recording calls is thread-safe.
 * </p>
 *
 * @since 1.25.0
 */
@Internal
public final class ToolExecutionRound {

    private static final Logger log = LoggerFactory.getLogger(ToolExecutionRound.class);
    private static final String OUTPUT_VALIDATION_CANCELED =
            "The invocation was canceled after this tool was executed, before its result was validated";

    private final ToolService toolService;
    private final ToolServiceContext toolServiceContext;
    private final InvocationContext invocationContext;
    private final AiServiceListenerRegistrar listenerRegistrar;
    private final CompletableFuture<?> cancellation;
    /**
     * The calls of the round, by their position in the {@link AiMessage}. Calls are kept by position, not by request:
     * a model that sends no tool call ids can make the same call twice, and two equal requests are two calls, each
     * with its own execution and its own result.
     */
    private final Map<Integer, Call> callsByIndex = new ConcurrentHashMap<>();

    private final Map<String, ToolKey> onDemandKeys = new ConcurrentHashMap<>();

    /**
     * One call of the round: the request of the LLM at a position of its {@link AiMessage}, and everything the round
     * learns about it while it runs. Written from the thread that executes the call (the tools of a round may run
     * concurrently) and read by the thread that completes the round.
     */
    static final class Call {

        private final int index;
        private final ToolExecutionRequest request;
        /** The execution of the call, once it returned. */
        private volatile GuardedToolExecution execution;
        /** The request prepared for the tool, which an input guardrail may have rewritten. */
        private volatile ToolExecutionRequest startedRequest;
        /** Whether the tool executor ran, even if cancellation raced with dispatch after input validation. */
        private volatile boolean executorInvoked;
        /** The result of the tool itself, before the output guardrails saw it. */
        private volatile ToolExecutionResult toolResult;
        /** The failure that ended the call, recorded at the entries of the round only. */
        private volatile Throwable error;
        /** The future of a call started without blocking, which settles once its failure is recorded. */
        private volatile CompletableFuture<ToolExecutionResult> future;
        /** How the call runs, when a tool call policy decided about it, before any call of the round runs. */
        private volatile DecidedCall decided;
        /** Whether the call was denied or rejected: its tool did not run. */
        private volatile boolean notRun;
        /** Whether the call was claimed for its execution. */
        private final AtomicBoolean claimed = new AtomicBoolean();
        /** Set when the call did not start because the round was canceled: it ran nothing and reported nothing. */
        private volatile boolean skipped;

        private Call(int index, ToolExecutionRequest request) {
            this.index = index;
            this.request = request;
        }

        int index() {
            return index;
        }

        ToolExecutionRequest request() {
            return request;
        }

        private <T> T invokeToolExecutor(ToolExecutionRequest guardedRequest, Function<ToolExecutionRequest, T> tool) {
            executorInvoked = true;
            return tool.apply(guardedRequest);
        }
    }

    /**
     * Claims the position of a call of the round, so that everything the round records for it stays its own.
     *
     * @throws IllegalStateException when the position was already claimed by another call
     */
    private Call claim(int index, ToolExecutionRequest call) {
        var claimed = callAt(index, call);
        if (!claimed.claimed.compareAndSet(false, true)) {
            throw new IllegalStateException("The round already has a call at position %s".formatted(index));
        }
        return claimed;
    }

    /**
     * The call at a position of the round, which a tool call policy may decide about before it is executed.
     *
     * @throws IllegalStateException when the round already has another call at that position
     */
    private Call callAt(int index, ToolExecutionRequest call) {
        ensureNotNull(call, "call");
        var known = callsByIndex.computeIfAbsent(index, i -> new Call(i, call));
        if (!known.request().equals(call)) {
            throw new IllegalStateException("The round already has another call at position %s".formatted(index));
        }
        return known;
    }

    /**
     * The calls of the round, in the order of the LLM, without the calls that did not start because the round was
     * canceled ({@link #skippedOnCancellation()}).
     */
    List<Call> calls() {
        return callsByIndex.keySet().stream()
                .sorted()
                .map(callsByIndex::get)
                .filter(call -> !call.skipped)
                .toList();
    }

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
     * @param index               the position of the call in the {@link AiMessage} of the LLM
     * @param call                the call of the LLM
     * @param beforeToolExecution called before the call is executed, with the call of the LLM; may be {@code null}
     * @param afterToolExecution  called after the call is executed, with the request it was executed with and its
     *                            result; may be {@code null}
     * @return the request the call was executed with, and its result
     */
    public GuardedToolExecution executeTool(
            int index,
            ToolExecutionRequest call,
            Consumer<BeforeToolExecution> beforeToolExecution,
            Consumer<ToolExecution> afterToolExecution) {
        return execute(claim(index, call), beforeToolExecution, afterToolExecution);
    }

    /**
     * Records that a call of the round does not start because the invocation was canceled, for a caller that executes
     * the calls one after the other with {@link #executeTool(int, ToolExecutionRequest, Consumer, Consumer)} and stops
     * when it is canceled: neither its tool nor its callbacks run, the round does not report the call, and its
     * position is among {@link #skippedOnCancellation()}.
     *
     * @param index the position of the call in the {@link AiMessage} of the LLM
     * @param call  the call of the LLM
     * @since 1.26.0
     */
    public void skipOnCancellation(int index, ToolExecutionRequest call) {
        claim(index, call).skipped = true;
    }

    /**
     * Executes a call of the round on a thread of {@code executor}, blocking that thread, as
     * {@link #executeTool(int, ToolExecutionRequest, Consumer, Consumer)} does. Nothing is thrown: every exception that ends
     * the call fails the returned future as it was thrown (not wrapped), and the round records it. When
     * {@code executor} rejects the call, the call fails with the rejection, so the round reports it like a call that
     * threw.
     *
     * <p>
     * Once the round is canceled, a call that has not started - it may have waited in the queue of {@code executor} -
     * does not start: neither its tool nor its callbacks run, the round fails it with a {@link CancellationException}
     * and records its position among {@link #skippedOnCancellation()}. A call whose tool has started is never
     * interrupted.
     *
     * @return the future of the request the call was executed with, and its result
     */
    public CompletableFuture<GuardedToolExecution> executeToolAsync(
            int index,
            ToolExecutionRequest call,
            Consumer<BeforeToolExecution> beforeToolExecution,
            Consumer<ToolExecution> afterToolExecution,
            Executor executor) {
        return failOnThrow(() -> {
            var claimed = claim(index, call);
            var execution = new CompletableFuture<GuardedToolExecution>();
            // taken by the task when it starts the tool, or by a cancellation while the task waits in the queue
            var taken = new AtomicBoolean();
            Runnable skipIfQueued = () -> {
                if (taken.compareAndSet(false, true)) {
                    var canceled = new CancellationException();
                    // recorded before the future settles, so that whoever waits for the call sees it as skipped
                    claimed.skipped = true;
                    claimed.error = canceled;
                    execution.completeExceptionally(canceled);
                }
            };
            if (isCancelled()) {
                // a call announced after the cancellation never reaches the executor
                skipIfQueued.run();
                return execution;
            }
            try {
                executor.execute(() -> {
                    if (isCancelled() || !taken.compareAndSet(false, true)) {
                        skipIfQueued.run();
                        return;
                    }
                    try {
                        execution.complete(execute(claimed, beforeToolExecution, afterToolExecution));
                    } catch (Throwable failure) {
                        execution.completeExceptionally(failure);
                    }
                });
            } catch (VirtualMachineError e) {
                throw e;
            } catch (Throwable rejected) {
                restoreInterruptIfInterrupted(rejected);
                if (taken.compareAndSet(false, true)) {
                    claimed.error = rejected;
                    execution.completeExceptionally(rejected);
                }
            }
            if (cancellation != null) {
                // an executor may never run a queued task (one that is shut down, for example), and what waits for
                // the call must not wait for that
                cancellation.whenComplete((ignored, error) -> {
                    if (cancellation.isCancelled()) {
                        skipIfQueued.run();
                    }
                });
            }
            return execution;
        });
    }

    /**
     * Executes a call whose position is already claimed, blocking, as
     * {@link #executeTool(int, ToolExecutionRequest, Consumer, Consumer)} does.
     */
    private GuardedToolExecution execute(
            Call call,
            Consumer<BeforeToolExecution> beforeToolExecution,
            Consumer<ToolExecution> afterToolExecution) {
        try {
            return toolService.executeTool(
                    this, invocationContext, toolExecutors(), call, beforeToolExecution, afterToolExecution);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (RuntimeException | Error e) {
            call.error = e;
            throw e;
        } catch (Throwable checked) {
            // nothing here declares a checked exception, but a tool error handler can throw one anyway (one written
            // in Kotlin, or one that rethrows the error of the tool through a generic method): the call fails with it
            // like with any other exception
            RuntimeException e = ToolErrors.asRuntimeException(checked);
            call.error = e;
            throw e;
        }
    }

    /**
     * Starts an asynchronous runner call. Cancellation releases the queued dispatch even if the executor
     * never runs it. Once dispatch wins, the runner waits for the tool to finish.
     *
     * @since 1.26.0
     */
    @Internal
    public CompletableFuture<ToolExecutionResult> startToolWithCancelableDispatch(
            int position, ToolExecutionRequest request, Executor executor) {
        return failOnThrow(() -> {
            var call = claim(position, request);
            var started = failOnThrow(() -> dispatchToolExecution(executor, () -> toolService.executeToolAsync(
                    invocationContext, toolExecutors(), this, call, null, null, executor)));
            call.future = started.whenComplete((ignored, failure) -> {
                if (failure != null) {
                    call.error = unwrapCompletionException(failure);
                }
            });
            return call.future;
        });
    }

    private CompletableFuture<ToolExecutionResult> dispatchToolExecution(
            Executor executor, Supplier<CompletableFuture<ToolExecutionResult>> action) {
        var ready = new CompletableFuture<Void>();
        var execution = ready.thenCompose(ignored -> action.get());
        propagateCancellation(cancellation, ready);
        if (!ready.isDone()) {
            try {
                executor.execute(() -> ready.complete(null));
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable rejected) {
                restoreInterruptIfInterrupted(rejected);
                ready.completeExceptionally(rejected);
            }
        }
        return execution;
    }

    /**
     * Starts a call of the round on {@code executor}, as
     * {@link #executeTool(int, ToolExecutionRequest, Consumer, Consumer)}
     * does, without blocking. Nothing is thrown: every failure fails the returned future, and the round records it.
     * Once the round is canceled, a call that has not started fails with a {@link CancellationException} instead of
     * starting: neither its tool nor its callbacks run.
     *
     * @return the future of the result of the call
     */
    public CompletableFuture<ToolExecutionResult> startTool(
            int index,
            ToolExecutionRequest call,
            Consumer<BeforeToolExecution> beforeToolExecution,
            Consumer<ToolExecution> afterToolExecution,
            Executor executor) {
        return failOnThrow(() -> {
            var claimed = claim(index, call);
            var started = toolService.startTool(
                    this,
                    claimed,
                    toolExecutors(),
                    invocationContext,
                    beforeToolExecution,
                    afterToolExecution,
                    executor);
            // the round waits for this future, which completes only once the failure is recorded
            CompletableFuture<ToolExecutionResult> recorded = started.whenComplete((ignored, error) -> {
                if (error != null) {
                    claimed.error = unwrapCompletionException(error);
                }
            });
            propagateCancellation(recorded, started);
            claimed.future = recorded;
            return recorded;
        });
    }

    /**
     * Fails a blocking round after all started calls have ended, including when an observer stopped the round
     * before any call started. Before the caller rethrows {@code errorToRethrow}, this method fires a
     * {@link ToolExecutedEvent} for each call that ended, with the request it was executed with,
     * tells cross-agent compensation about the successful calls and the round failure,
     * and rolls back the compensable tools that ran successfully in this round and in the earlier rounds, when
     * compensation on tool errors is enabled. A failure of a listener, of cross-agent compensation or of the rollback
     * is added as suppressed to {@code errorToRethrow}, and so is the failure of a compensating action, which does not
     * stop the others.
     *
     * <p>
     * When the LLM response of the round is in the history, the chat memory also gets a result for each of its calls,
     * including those that did not run because a callback or an earlier call failed.
     * </p>
     *
     * @param callsInHistory        the calls of the LLM response of the round, in its order, when the response is in the
     *                              history and its calls are the calls of the round; empty when the response is not in
     *                              the history (for example when a tool call policy failed before it was stored), or
     *                              when its calls cannot be matched to the calls of the round (a streaming model that
     *                              announced a call at a position its response does not have), so that no result is
     *                              saved for them
     * @param errorToRethrow        the exception the caller rethrows once this method returns
     * @param compensableExecutions the compensable tools collected across rounds, or {@code null} when compensation is
     *                              disabled
     * @param chatMemory            the chat memory, or {@code null} when the AI service has none
     * @param messages              the messages of the invocation, for the rollback when {@code chatMemory} is
     *                              {@code null}
     */
    public void failBeforeRethrow(
            List<ToolExecutionRequest> callsInHistory,
            Throwable errorToRethrow,
            List<ToolService.CompensableToolExecution> compensableExecutions,
            ChatMemory chatMemory,
            List<ChatMessage> messages) {
        var positions = IntStream.range(0, callsInHistory.size()).boxed().toList();
        failSettledRound(
                settleFailedCalls(callsInHistory, positions, null),
                !callsInHistory.isEmpty(),
                errorToRethrow,
                compensableExecutions,
                chatMemory,
                messages);
    }

    /**
     * Matches settled executions and unstarted calls to the final response in provider order.
     * An empty request list keeps the original requests when the response is missing or invalid.
     *
     * @since 1.26.0
     */
    @Internal
    public Outcome settleFailedCalls(
            List<ToolExecutionRequest> stored, List<Integer> positions, @Nullable Outcome executed) {
        // A policy can reserve every position before execution. A sequential failure may still
        // leave later decisions without their result, even when the call count matches.
        if ((executed != null) && (callsOf(executed).size() == stored.size())
                && callsOf(executed).stream().allMatch(call -> call.result() != null)) {
            return executed;
        }
        if (stored.isEmpty()) {
            return buildSettledOutcome();
        }
        for (int i = 0; i < stored.size(); i++) {
            int position = positions.get(i);
            callsByIndex.putIfAbsent(position, new Call(position, stored.get(i)));
        }
        var ordered = calls();
        for (var call : ordered) {
            if (isNotRun(call) && (call.execution == null)) {
                recordNotRun(call);
            }
        }
        // A call that was skipped on cancellation is not in the ordered calls, so match by position, not by index.
        var storedByPosition = new HashMap<Integer, ToolExecutionRequest>();
        for (int i = 0; i < stored.size(); i++) {
            storedByPosition.put(positions.get(i), stored.get(i));
        }
        var storedInOrder = ordered.stream()
                .map(call -> storedByPosition.getOrDefault(call.index(), call.request()))
                .toList();
        return reportedAs(settled(ordered), ordered.stream().map(Call::request).toList(), storedInOrder);
    }

    /**
     * Reports the correlated calls, rolls back and answers stored requests before propagating the error.
     *
     * @since 1.26.0
     */
    @Internal
    public void failSettledRound(
            Outcome outcome,
            boolean responseInHistory,
            Throwable error,
            @Nullable List<ToolService.CompensableToolExecution> compensableExecutions,
            @Nullable ChatMemory chatMemory,
            List<ChatMessage> messages) {
        ToolService.fireEventsOfFailedRound(invocationContext, this, listenerRegistrar, outcome);
        toolService.failRoundBeforeRethrow(
                this, outcome, responseInHistory, error, compensableExecutions, chatMemory, messages);
    }

    /**
     * Asynchronous counterpart of {@link #failSettledRound}. Completes after rollback and memory writes.
     *
     * @since 1.26.0
     */
    @Internal
    public CompletableFuture<Void> failSettledRoundAsync(
            Outcome outcome,
            boolean responseInHistory,
            Throwable error,
            @Nullable List<ToolService.CompensableToolExecution> compensableExecutions,
            @Nullable ChatMemory chatMemory,
            List<ChatMessage> messages) {
        return failOnThrow(() -> {
            ToolService.fireEventsOfFailedRound(invocationContext, this, listenerRegistrar, outcome);
            return toolService.failRoundBeforeRethrowAsync(
                    this, outcome, responseInHistory, error, compensableExecutions, chatMemory, messages);
        });
    }

    AiServiceListenerRegistrar listenerRegistrar() {
        return listenerRegistrar;
    }

    InvocationContext invocationContext() {
        return invocationContext;
    }

    static Optional<ToolExecutionResult> result(Call call) {
        return Optional.ofNullable(call.execution).map(GuardedToolExecution::result);
    }

    static boolean isResultReplaced(Call call) {
        return Optional.ofNullable(call.execution)
                .map(GuardedToolExecution::isResultReplaced)
                .orElse(false);
    }

    static Optional<Throwable> error(Call call) {
        return Optional.ofNullable(call.error);
    }

    Map<String, ToolExecutor> toolExecutors() {
        return (this.toolServiceContext != null) ? this.toolServiceContext.toolExecutors() : Map.of();
    }

    Map<String, AiServiceTool> tools() {
        return (this.toolServiceContext != null) ? this.toolServiceContext.tools() : Map.of();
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

    /**
     * Executes a call of a tool that exists, through its guardrails if it has any: the input guardrails, then
     * {@code tool}, then the output guardrails. A fatal guardrail failure is thrown from here, outside {@code tool}.
     * Arguments that an input guardrail could not parse ({@link ToolArgumentsException}) are handled by
     * {@code argumentsError}, as an arguments error of the tool would be: the tool is not executed.
     *
     * @param call           the call of the LLM
     * @param tool           executes the tool for a request (the call, or the call as the input guardrails rewrote
     *                       it), handling its errors
     * @param argumentsError handles the arguments error of an input guardrail, before the tool started
     */
    GuardedToolExecution execute(
            Call call,
            Function<ToolExecutionRequest, ToolExecutionResult> tool,
            Function<ToolArgumentsException, ToolExecutionResult> argumentsError) {
        var llmCall = call.request();
        Function<ToolExecutionRequest, ToolExecutionResult> recordingTool = request -> {
            call.startedRequest = request;
            var toolResult = call.invokeToolExecutor(request, tool);
            call.toolResult = toolResult;
            return toolResult;
        };

        GuardedToolExecution execution;
        DecidedCall decided = call.decided;
        if (decided == null) {
            ensureNoPolicyToSkip(llmCall);
        }
        try {
            execution = (decided != null)
                    ? executeDecided(llmCall, decided, recordingTool)
                    : binding(llmCall.name())
                            .map(binding -> ToolGuardrailSteps.guard(
                                    binding.service(), binding.key(), llmCall, guardrailRequestParams(), recordingTool))
                            .orElseGet(() -> unguarded(llmCall, recordingTool.apply(llmCall)));
        } catch (ToolArgumentsException e) {
            // once the tool has started, its own error handling already ran
            if (call.startedRequest != null) {
                throw e;
            }
            execution = unguarded(llmCall, argumentsError.apply(e));
        }

        call.execution = execution;
        return execution;
    }

    private static Optional<ToolArgumentsException> argumentsErrorBeforeTool(Call call, Throwable error) {
        return Optional.of(unwrapCompletionException(error))
                .filter(ToolArgumentsException.class::isInstance)
                .map(ToolArgumentsException.class::cast)
                .filter(ignored -> call.startedRequest == null);
    }

    /**
     * Claims the position of a call of the round and executes it without blocking, for a caller that drives one call
     * of its own; see {@link #executeAsync(Call, Function, Function, Executor)}.
     */
    CompletableFuture<ToolExecutionResult> executeAsync(
            int index,
            ToolExecutionRequest call,
            Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool,
            Function<ToolArgumentsException, CompletableFuture<ToolExecutionResult>> argumentsError,
            Executor executor) {
        return failOnThrow(() -> executeAsync(claim(index, call), tool, argumentsError, executor));
    }

    /**
     * Non-blocking counterpart of {@link #execute(Call, Function, Function)}. Nothing is thrown: a
     * fatal guardrail failure, or a failure of {@code tool}, fails the returned future. Once the round is canceled, no
     * tool is started any more, and a call whose input guardrails are in flight is canceled. A call whose tool has
     * started is canceled when its tool ends, so that output guardrails in flight do not hold up the rollback.
     *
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
            Call call,
            Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool,
            Function<ToolArgumentsException, CompletableFuture<ToolExecutionResult>> argumentsError,
            Executor executor) {

        var llmCall = call.request();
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
            call.startedRequest = request;
            CompletableFuture<ToolExecutionResult> recorded;
            if (isCancelled()) {
                recorded = CompletableFuture.failedFuture(new CancellationException());
                toolEnded.complete(null);
            } else {
                // an input guardrail that completed on another thread must not run the tool on that thread
                boolean onStartingThread = starting.get() && Thread.currentThread() == startingThread;
                var toolResult = (onStartingThread || executor == null)
                        ? failOnThrow(tool, "apply(ToolExecutionRequest)", () -> call.invokeToolExecutor(request, tool))
                        : startOn(executor, guarded -> call.invokeToolExecutor(guarded, tool), request, toolThread);
                var completed = new CompletableFuture<ToolExecutionResult>();
                // also when the tool fails, so that its failure stays on the thread of the tool
                toolResult.whenComplete((result, error) -> onToolThread(toolThread, () -> {
                    if (error != null) {
                        completed.completeExceptionally(unwrapCompletionException(error));
                    } else {
                        call.toolResult = result;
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
            DecidedCall decided = call.decided;
            // binding the tool on demand can fail too
            execution = (decided != null)
                    ? failOnThrow(() -> executeDecidedAsync(llmCall, decided, recordingTool))
                    : failOnThrow(() -> ensureNoPolicyToSkip(llmCall)
                            .binding(llmCall.name())
                            .map(binding -> ToolGuardrailSteps.guardAsync(
                                    binding.service(), binding.key(), llmCall, guardrailRequestParams(), recordingTool))
                            .orElseGet(() ->
                                    recordingTool.apply(llmCall).thenApply(result -> unguarded(llmCall, result))));
            var guarded = execution;
            execution = guarded.exceptionallyCompose(error -> argumentsErrorBeforeTool(call, error)
                    .map(argumentsException -> {
                        // the error handler of the application, like the tool, never runs on a thread of a guardrail
                        boolean onStartingThread = starting.get() && Thread.currentThread() == startingThread;
                        Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> handler =
                                ignored -> argumentsError.apply(argumentsException);
                        var handled = (onStartingThread || executor == null)
                                ? handler.apply(llmCall)
                                : startOn(executor, handler, llmCall, toolThread);
                        return handled.thenApply(result -> unguarded(llmCall, result));
                    })
                    .orElseGet(() -> CompletableFuture.failedFuture(error)));
            propagateCancellation(execution, guarded);
            cancelUnlessToolRuns(call, execution, toolEnded);
            execution = completeOnToolThread(
                    execution,
                    executor,
                    () -> (starting.get() && (Thread.currentThread() == startingThread))
                            || (Thread.currentThread() == toolThread.get()));
        }
        starting.set(false);
        return track(call, execution);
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
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable rejected) {
            restoreInterruptIfInterrupted(rejected);
            if (claimed.compareAndSet(false, true)) {
                result.completeExceptionally(rejected);
            }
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
     * Arguments that an input guardrail could not parse are handled by {@code argumentsError}, as {@link #execute(Call,
     * Function, Function)} does, and the call is then rejected with its result. A fatal failure
     * is thrown, and the round records it, as {@link #executeTool(int, ToolExecutionRequest, Consumer, Consumer)} does.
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
        Call known = callAt(position, call);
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
            known.error = e;
            throw e;
        } catch (Throwable checked) {
            // a checked exception that the tool arguments error handler threw without declaring it, as in execute
            RuntimeException e = ToolErrors.asRuntimeException(checked);
            known.error = e;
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
     *                 {@link #executeAsync(Call, Function, Function, Executor)}
     */
    CompletableFuture<GuardedToolInput> guardInputAsync(
            int position,
            ToolExecutionRequest call,
            Function<ToolArgumentsException, CompletableFuture<ToolExecutionResult>> argumentsError,
            Executor executor) {
        Call known = callAt(position, call);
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
                known.error = unwrapCompletionException(error);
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
        callAt(position, call).decided = decided;
    }

    /**
     * Whether the call does not run: the tool call policy denied it, the application rejected it when it resumed the
     * suspended invocation, or its tool changed since the call was decided (see
     * {@link ToolService#applyApprovals}). Such a call gets its result text without running its tool or anything around it:
     * {@link #executeTool(int, ToolExecutionRequest, Consumer, Consumer)} returns that result, and no
     * {@link ToolExecutedEvent} is fired for it, so a framework that fires its own events skips it.
     *
     * @param index the position of the call in the {@link AiMessage} of the LLM
     * @return {@code true} if the call does not run
     * @since 1.25.0
     */
    public boolean isNotRun(int index) {
        return Optional.ofNullable(callsByIndex.get(index))
                .map(ToolExecutionRound::isNotRun)
                .orElse(false);
    }

    static boolean isNotRun(Call call) {
        var decided = call.decided;
        return (decided != null) && (decided.notRunText() != null);
    }

    /**
     * Records a call that was denied or rejected, without running its tool or anything around it: its result is a
     * normal tool result with the text the LLM gets, and the call is reported as not run (no {@code ToolExecution},
     * no {@link ToolExecutedEvent}, never compensable).
     */
    GuardedToolExecution recordNotRun(Call call) {
        var execution = unguarded(
                call.request(),
                ToolExecutionResult.builder()
                        .resultText(call.decided.notRunText())
                        .build());
        call.notRun = true;
        call.execution = execution;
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

    GuardedToolExecution record(Call call, ToolExecutionResult result) {
        var execution = unguarded(call.request(), result);
        call.execution = execution;
        return execution;
    }

    CompletableFuture<ToolExecutionResult> recordAsync(Call call, Supplier<ToolExecutionResult> result) {
        return track(
                call,
                failOnThrow(() -> CompletableFuture.completedFuture(unguarded(call.request(), result.get()))));
    }

    /**
     * Records the execution of an asynchronous call that returned, and returns the future of its result. A failure is
     * recorded at the entry of the round
     * ({@link #startTool(int, ToolExecutionRequest, Consumer, Consumer, Executor)}).
     */
    private CompletableFuture<ToolExecutionResult> track(
            Call call, CompletableFuture<GuardedToolExecution> execution) {
        CompletableFuture<ToolExecutionResult> result = execution.thenApply(guarded -> {
            call.execution = guarded;
            return guarded.result();
        });
        propagateCancellation(result, execution);
        return result;
    }

    boolean isCancelled() {
        return (cancellation != null) && cancellation.isCancelled();
    }

    /**
     * The positions of the calls of {@link #executeToolAsync(int, ToolExecutionRequest, Consumer, Consumer, Executor)}
     * that did not start because the round was canceled, for a caller that executes the calls itself and has to tell
     * them apart from the calls that ran and failed: a call at one of these positions ran nothing, fired no event and
     * called no callback, the round failed it with a {@link CancellationException}, and the round does not report it.
     * Also the positions given to {@link #skipOnCancellation(int, ToolExecutionRequest)}.
     * A call of {@link #startTool(int, ToolExecutionRequest, Consumer, Consumer, Executor)} is never in here.
     */
    public Set<Integer> skippedOnCancellation() {
        return callsByIndex.values().stream()
                .filter(call -> call.skipped)
                .map(Call::index)
                .collect(toUnmodifiableSet());
    }

    /**
     * Cancels an execution when the round is canceled, unless its tool is running: at once if the tool has not started
     * (its input guardrails may be in flight), otherwise when the tool ends (its output guardrails may be in flight). A
     * tool is never interrupted, so that its result is known and a compensable tool can be rolled back. The rollback
     * needs the result of the tool, not what its output guardrails make of it, so it does not wait for them.
     */
    private void cancelUnlessToolRuns(
            Call call, CompletableFuture<?> execution, CompletableFuture<Void> toolEnded) {
        if (cancellation != null) {
            cancellation.whenComplete((ignored, error) -> {
                if (cancellation.isCancelled()) {
                    var cancelable = (call.startedRequest != null)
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
     * results, in the order of the LLM. The history is not touched: it keeps the calls as the LLM made them.
     */
    public Outcome complete() {
        var roundCalls = calls().stream()
                .map(call -> roundCall(
                        call,
                        ensureNotNull(call.execution, "execution of %s cannot be null", call.request())
                                .result()))
                .toList();
        return new DefaultToolExecutionRoundOutcome(roundCalls, null);
    }

    /**
     * Waits for calls dispatched by {@link #startTool} or {@link #startToolWithCancelableDispatch}.
     * Reports every call, including failures, in call order. Each failure produces an error result
     * with its failure text. The first failure is available through {@link Outcome#firstError()}.
     * A caller using {@link #executeToolAsync} waits for those futures separately.
     */
    public CompletableFuture<Outcome> completeAsync() {
        return failOnThrow(() -> {
            var calls = calls();
            var callFutures = calls.stream().map(ToolExecutionRound::future).toArray(CompletableFuture[]::new);
            return CompletableFuture.allOf(callFutures)
                    .handle((ignored, ignoredError) -> settled(calls));
        });
    }

    /**
     * As {@link #completeAsync()}, for calls started before the {@link AiMessage} was known (a streaming model
     * announces each tool call before its final response), with requests that can differ from the ones of the
     * {@link AiMessage}: a provider can give a call another id in its final response, or format its arguments
     * differently. Each call is executed as it was started, and reported with the request of the {@link AiMessage} at
     * its position, which the history keeps, with the arguments it was executed with when an input guardrail rewrote
     * them. The compensating action of a call gets the request the call was executed with; the events and the chat
     * memory get the reported request.
     *
     * @param aiMessageCalls the calls of the {@link AiMessage}, in its order; the round must hold as many calls, which
     *                       are matched to them in the order of their positions
     */
    public CompletableFuture<Outcome> completeAsync(List<ToolExecutionRequest> aiMessageCalls) {
        return failOnThrow(() -> {
            var calls = calls();
            if (calls.size() != aiMessageCalls.size()) {
                throw new IllegalArgumentException("The round has %s calls, but the AI message has %s"
                        .formatted(calls.size(), aiMessageCalls.size()));
            }
            var startedRequests =
                    calls.stream().map(Call::request).toList();
            return completeAsync().thenApply(outcome -> reportedAs(outcome, startedRequests, aiMessageCalls));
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

    /**
     * Matches the settled calls to a stored AI message after cancellation. Positions are in response
     * order. A recorded result takes precedence, including a denial or rejection. A call stopped
     * before its executor ran leaves a slot for the cancellation message. A tool that threw
     * {@link CancellationException} keeps its error. If cancellation interrupted output validation,
     * only the compensating action receives the original tool output.
     *
     * @since 1.26.0
     */
    @Internal
    public Outcome buildStoredCallsOutcomeAfterCancellation(
            List<ToolExecutionRequest> requests, List<Integer> positions) {
        var calls = IntStream.range(0, requests.size())
                .mapToObj(i -> buildCallAfterCancellation(callsByIndex.get(positions.get(i)), requests.get(i)))
                .toList();
        return new DefaultToolExecutionRoundOutcome(calls, null);
    }

    /**
     * Returns the settled eager calls when cancellation preceded the complete model response.
     * Compensation notifications use the same safe results as for a stored response.
     *
     * @since 1.26.0
     */
    @Internal
    public Outcome buildEagerCallsOutcomeAfterCancellation() {
        var eagerCalls = calls().stream()
                .map(call -> buildCallAfterCancellation(call, call.request()))
                .toList();
        return new DefaultToolExecutionRoundOutcome(eagerCalls, null);
    }

    private ToolExecutionRoundCall buildCallAfterCancellation(@Nullable Call call, ToolExecutionRequest request) {
        if ((call == null) || ((call.execution == null) && !call.executorInvoked)) {
            return ToolExecutionRoundCall.unguarded(request, null);
        } else {
            var executed = roundCall(call, findResultAfterCancellation(call).orElse(null));
            return executed.withRequest(aiMessageCall(executed.request(), call.request(), request));
        }
    }

    private static Optional<ToolExecutionResult> findResultAfterCancellation(Call call) {
        // The raw result remains in toolResult for rollback. Only a completed execution has a validated result.
        if ((call.execution == null) && (call.toolResult != null)) {
            return Optional.of(ToolExecutionResult.builder()
                    .isError(true)
                    .resultText(OUTPUT_VALIDATION_CANCELED)
                    .build());
        } else {
            return result(call);
        }
    }

    Outcome buildSettledOutcome() {
        return settled(calls());
    }

    private DefaultToolExecutionRoundOutcome settled(List<Call> calls) {
        // A failure recorded for a call that was also executed comes from after the execution (an
        // afterToolExecution callback that threw): the call failed, whatever its result.
        var roundCalls = calls.stream()
                .map(call -> roundCall(
                        call,
                        error(call)
                                .map(error -> ToolExecutionResult.builder()
                                        .isError(true)
                                        .resultText(ToolService.errorText(error))
                                        .build())
                                .or(() -> result(call))
                                .orElse(null)))
                .toList();
        var firstError = calls.stream()
                .map(ToolExecutionRound::error)
                .flatMap(Optional::stream)
                .findFirst()
                .orElse(null);
        return new DefaultToolExecutionRoundOutcome(roundCalls, firstError);
    }

    private static CompletableFuture<ToolExecutionResult> future(Call call) {
        var future = call.future;
        return (future != null) ? future : CompletableFuture.completedFuture(null);
    }

    /**
     * A completed round: the calls as they were executed, in the order of the LLM, and the first failure of a call,
     * if any. Pass it to the {@link ToolService} methods that take one: they handle the calls by position, so two
     * calls executed with equal requests keep their own results, and what they need besides the results to
     * compensate the round is kept internal. For the results themselves, see
     * {@link ToolService#resultsOf(Outcome)}.
     *
     * @since 1.25.0
     */
    public sealed interface Outcome permits DefaultToolExecutionRoundOutcome {

        /**
         * The calls as they were executed, in the order of the LLM.
         */
        List<ToolExecutionRequest> requests();

        /**
         * The first failure of a call of the round, in the order of the LLM, if a call failed.
         */
        Optional<Throwable> firstError();
    }

    static List<ToolExecutionRoundCall> callsOf(Outcome outcome) {
        return ((DefaultToolExecutionRoundOutcome) outcome).calls();
    }

    /** The outcome of a call, with a null result if it never ran. */
    private ToolExecutionRoundCall roundCall(Call call, @Nullable ToolExecutionResult result) {
        ToolExecutionRequest request = reportedRequest(call);
        ToolExecutionRoundCall roundCall = new ToolExecutionRoundCall(
                request,
                result,
                call.toolResult,
                guardrailFailure(call).orElse(null),
                call.execution,
                call.notRun,
                call.error != null,
                null,
                request);
        if (!roundCall.hasRunSuccessfully()) {
            return roundCall;
        }
        String toolName = call.request().name();
        AiServiceTool tool = (toolName == null) ? null : tools().get(toolName);
        return roundCall.withCompensatingAction(toolService.compensatingActionOf(toolName, tool));
    }

    /**
     * Why a call ended as an error result, if a tool guardrail made it one: the stage the guardrail service tells on
     * the execution of a call that returned ({@link GuardedToolExecution#failedStage()}), or the stage of a fatal
     * failure of a guarded call (a {@link ToolInputGuardrailException} or a {@link ToolOutputGuardrailException}). The
     * round does not infer it from what it saw of the call, so a call that failed for another reason (a callback that
     * threw before the guardrails ran, a tool that errored, a cancellation) is not a guardrail failure.
     */
    private Optional<CompensationReason> guardrailFailure(Call call) {
        return Optional.ofNullable(call.execution)
                .flatMap(GuardedToolExecution::failedStage)
                .or(() -> Optional.ofNullable(call.error)
                        .filter(error -> isBound(call.request().name()))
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
    ToolExecutionRequest reportedRequest(Call call) {
        return reportedRequest(call, null);
    }

    ToolExecutionRequest reportedRequest(Call call, @Nullable Throwable failure) {
        return Optional.ofNullable(call.execution)
                .map(GuardedToolExecution::toolExecutionRequest)
                .or(() -> Optional.ofNullable(call.startedRequest))
                .or(() -> Optional.ofNullable((failure != null) ? failure : call.error)
                        .filter(error -> isBound(call.request().name()))
                        .flatMap(ToolExecutionRound::rejectedRequest))
                .orElse(call.request());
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
