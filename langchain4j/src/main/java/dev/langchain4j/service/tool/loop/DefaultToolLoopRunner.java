package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.internal.DefaultExecutorProvider;
import dev.langchain4j.invocation.CapturedContextSupport;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.service.tool.CompensatedToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionRound;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.loop.ToolLoopOperations.RoundContext;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.search.ToolSearchService;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;

final class DefaultToolLoopRunner implements ToolLoopRunner {
    private static final Logger log = LoggerFactory.getLogger(DefaultToolLoopRunner.class);

    static final DefaultToolLoopRunner INSTANCE = new DefaultToolLoopRunner();

    private DefaultToolLoopRunner() {}

    @Override
    public CompletableFuture<ToolLoopResult> run(ToolLoopRequest request) {
        return failOnThrow(() -> request.cancellation().isCancelled()
                ? failedFuture(new CancellationException())
                : new Run(request).startRun());
    }

    private static final class Run {
        private final ToolLoopRequest request;
        private final ToolLoopConfig config;
        private final ToolLoopOperations operations;
        private final InvocationContext invocation;
        private final AiServiceListenerRegistrar registrar;
        private final CompletableFuture<ToolLoopResult> result = new CompletableFuture<>();
        private final ToolService service;
        private final InitialTools initialTools;
        private final @Nullable List<ToolService.CompensableToolExecution> compensableExecutions;
        private final List<ChatMessage> history;
        private final List<ChatResponse> intermediate = new ArrayList<>();
        private final List<ToolExecution> executions = new ArrayList<>();
        // ToolService reports sequentially inside the rollback stage. The run awaits it before reading failures.
        private final List<Throwable> compensationObserverFailures = new ArrayList<>();

        private ToolServiceContext tools;
        private ChatRequest lastRequest;
        private int roundNumber;
        private volatile @Nullable ToolLoopRound currentRound;
        private volatile boolean isRoundCollected;
        private volatile @Nullable StoredToolCalls unanswered;

        private record StoredToolCalls(AiMessage message, boolean isSuspended) {}

        private Run(ToolLoopRequest request) {
            this.request = request;
            this.config = request.config();
            this.invocation = request.invocationContext();
            this.registrar = config.eventListenerRegistrar();
            this.history = new ArrayList<>(request.messages());
            this.operations = ToolLoopOperations.from(request.executionProfile());

            if (request.resume().isPresent()) {
                throw new UnsupportedOperationException("This tool loop mode is not implemented yet");
            }

            var reused = request.reusingToolsOf().map(RunnerResult.class::cast).flatMap(RunnerResult::initialTools);
            var search = reused.map(InitialTools::search)
                    .orElseGet(() -> config.toolSearchStrategy().map(ToolSearchService::new));
            this.service = createToolService(search);
            this.compensableExecutions = service.newCompensableExecutionsAccumulator();
            this.initialTools =
                    reused.orElseGet(() -> CurrentInvocation.callWith(invocation, () -> resolveInitialTools(search)));
            var context = initialTools.context();
            this.tools = ((context instanceof ToolServiceContext.Empty) && !config.isToolApprovalEnabled())
                    ? context
                    : withInvocationInputs(context, request);
        }

        private ToolService createToolService(Optional<ToolSearchService> search) {
            var service = new ToolService();
            service.argumentsErrorHandler(request.argumentsErrorHandler());
            service.executionErrorHandler(request.executionErrorHandler());
            service.hallucinatedToolNameStrategy(config.unknownToolHandler()::handle);
            service.toolApprovalEnabled(config.isToolApprovalEnabled());
            service.compensateOnToolErrors(config.compensateOnToolErrors());
            config.toolCallPolicy().ifPresent(service::toolCallPolicy);
            config.toolCallApprover().ifPresent(service::toolCallApprover);
            config.toolExecutor().ifPresent(service::executeToolsConcurrently);
            config.toolGuardrailService().ifPresent(service::toolGuardrailService);
            search.ifPresent(service::toolSearchService);
            registerObservers(service);
            return service;
        }

        private void registerObservers(ToolService service) {
            var observer = config.toolExecutionObserver();
            var invocationObserver = request.observer();
            var hasServiceObserver = observer != ToolLoopConfig.Builder.NO_OP_OBSERVER;
            var hasInvocationObserver = invocationObserver != ToolLoopRequest.Builder.NO_OP_OBSERVER;

            if (hasServiceObserver || hasInvocationObserver) {
                service.beforeToolExecution(execution -> {
                    observer.onBeforeToolExecution(execution);
                    invocationObserver.onBeforeToolExecution(execution);
                    checkCancellation();
                });
                service.afterToolExecution(execution -> {
                    observer.onToolExecuted(execution);
                    invocationObserver.onToolExecuted(execution);
                });
            }

            if (hasServiceObserver) {
                service.onCompensableToolExecutionWithAction(observer::onCompensableToolExecution);
                service.onToolExecutionError(observer::onToolExecutionError);
            }

            if (hasInvocationObserver) {
                service.onToolCompensated(this::reportCompensation);
            }
        }

        private void reportCompensation(CompensatedToolExecution execution) {
            try {
                request.observer().onToolCompensated(execution);
            } catch (RuntimeException | Error error) {
                if (execution.reason() == CompensationReason.INVOCATION_CANCELLED) {
                    prepareCancellationFailureLog(error)
                            .log(
                                    "Failed to report cancellation compensation for tool '{}'",
                                    execution.toolExecution().request().name());
                } else if (error instanceof VirtualMachineError fatal) {
                    throw fatal;
                } else {
                    // Finish reporting the rollback and storing the round before failing the run.
                    compensationObserverFailures.add(error);
                }
            }
        }

        private static LoggingEventBuilder prepareCancellationFailureLog(Throwable failure) {
            var cause = unwrapCompletionException(failure);
            var entry = (cause instanceof VirtualMachineError) ? log.atError() : log.atWarn();
            return entry.setCause(cause);
        }

        private InitialTools resolveInitialTools(Optional<ToolSearchService> search) {
            var resolved = request.staticToolResolver().orElseThrow().resolve();
            var context = service.createContextForLoop(
                    resolved, request.dynamicToolProviders(), request.messages(), invocation);
            return new InitialTools(context, search);
        }

        private static ToolServiceContext withInvocationInputs(ToolServiceContext context, ToolLoopRequest request) {
            var builder =
                    (context instanceof ToolServiceContext.Empty) ? ToolServiceContext.builder() : context.toBuilder();
            builder.retrievedTextsForReview(request.retrievedTextsForReview());
            request.guardrailRequestParams()
                    .map(params -> params.toBuilder()
                            .aiServiceListenerRegistrar(request.config().eventListenerRegistrar())
                            .build())
                    .ifPresent(builder::guardrailRequestParams);
            request.methodKey().ifPresent(builder::methodKey);
            request.userMessageForReview().ifPresent(builder::userMessageForReview);
            return builder.build();
        }

        private void checkCancellation() {
            if (request.cancellation().isCancelled()) {
                throw new CancellationException();
            }
        }

        private CompletableFuture<ToolLoopResult> startRun() {
            propagateCancellation(request.cancellation(), result);
            failOnThrow(this::runLoop).whenComplete(this::finishRun);
            return result;
        }

        private CompletableFuture<ToolLoopResult> runLoop() {
            startRound();
            var first = request.firstResponse()
                    .map(CompletableFuture::completedFuture)
                    .orElseGet(() -> {
                        var input = request.firstRequest().orElseThrow();
                        var parameters = input.parameters().defaultedBy(buildToolParameters());
                        return invokeModel(
                                input.toBuilder().parameters(parameters).build());
                    });

            return first.thenCompose(this::advanceLoop);
        }

        private void startRound() {
            var round = service.startRound(tools, invocation, registrar, request.cancellation());
            var context = new RoundContext(request, service, tools, round, compensableExecutions, history);
            currentRound = new ToolLoopRound(context, ++roundNumber, operations);
            isRoundCollected = false;
        }

        private ToolLoopRound requireCurrentRound() {
            return Objects.requireNonNull(currentRound, "The tool loop has not started a round");
        }

        private void finishRun(ToolLoopResult ending, Throwable error) {
            if (request.cancellation().isCancelled()) {
                result.cancel(false);
            } else if (error != null) {
                var primary = unwrapCompletionException(error);
                suppressCompensationObserverFailures(primary);
                result.completeExceptionally(primary);
            } else {
                result.complete(ending);
            }

            // Cancellation can also win a race with either completion above.
            var round = currentRound;
            if (result.isCancelled() && request.cancellation().isCancelled() && (round != null)) {
                cleanUpCanceledRun(round);
            }
        }

        // Only the loop collects rounds. Let dispatched tools and result writes settle before
        // filling gaps in memory and taking the accumulator for rollback.
        private void cleanUpCanceledRun(ToolLoopRound round) {
            var hasUnansweredCalls = unanswered != null;
            var needsRollback = (compensableExecutions != null)
                    && (!compensableExecutions.isEmpty() || round.hasStartedTools() || hasUnansweredCalls);
            if ((hasUnansweredCalls && request.chatMemory().isPresent()) || needsRollback) {
                var executor = createCancellationExecutor();
                round.awaitStartedTools()
                        .thenComposeAsync(ignored -> storeResultsAndRollBackCanceledRound(round, executor), executor)
                        .whenComplete((ignored, failure) -> {
                            if (failure != null) {
                                prepareCancellationFailureLog(failure)
                                        .log("Failed to clean up tools after cancellation");
                            }
                        });
            }
        }

        private Executor createCancellationExecutor() {
            return CapturedContextSupport.restoringIn(
                    handOffInlineExecution(service.effectiveToolExecutor()), invocation);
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

        private CompletableFuture<Void> storeResultsAndRollBackCanceledRound(ToolLoopRound round, Executor executor) {
            var context = round.context();
            var stored = unanswered;
            if (stored == null) {
                var uncollected = !isRoundCollected && round.hasStartedTools()
                        ? context.round().buildEagerCallsOutcomeAfterCancellation()
                        : null;
                return compensateAfterResultStore(context, completedFuture(null), uncollected, executor);
            } else if (stored.isSuspended()) {
                var store = writeToChatMemoryIfPresent(
                        memory -> operations.storeMissingSuspensionResults(memory, stored.message()));
                return compensateAfterResultStore(context, store, null, executor);
            } else {
                var calls = stored.message().toolExecutionRequests();
                var positions = round.listPositionsInResponseOrder(calls.size());
                var outcome = context.round().buildStoredCallsOutcomeAfterCancellation(calls, positions);
                var store = writeToChatMemoryIfPresent(memory -> operations.addMessages(
                        memory, List.copyOf(service.buildResultMessagesAfterCancellation(outcome))));
                return compensateAfterResultStore(context, store, isRoundCollected ? null : outcome, executor);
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
            if (!config.compensateOnToolErrors()) {
                return stored;
            } else if (stored.isDone()) {
                return operations.compensateOnCancellation(context, uncollected);
            } else {
                // The write can finish on a storage thread. Restore the invocation for the rollback.
                return stored.thenComposeAsync(
                        ignored -> operations.compensateOnCancellation(context, uncollected), executor);
            }
        }

        private CompletableFuture<Void> writeToChatMemoryIfPresent(
                Function<ChatMemory, CompletableFuture<Void>> store) {
            try {
                return request.chatMemory()
                        .map(memory -> CurrentInvocation.callWith(invocation, () -> store.apply(memory)))
                        .orElseGet(() -> completedFuture(null));
            } catch (RuntimeException | Error failure) {
                return failedFuture(failure);
            }
        }

        private <T> CompletableFuture<T> awaitUnlessCanceled(CompletableFuture<T> stage) {
            // Stop waiting without completing or canceling a future owned by the adapter.
            var pending = stage.isDone() ? stage : stage.copy();
            if (!pending.isDone()) {
                propagateCancellation(request.cancellation(), pending);
            }

            return pending;
        }

        private void suppressCompensationObserverFailures(Throwable primary) {
            for (var failure : compensationObserverFailures) {
                if (failure != primary) {
                    primary.addSuppressed(failure);
                }
            }
        }

        // Iterate over already completed rounds without growing the stack or scheduling a thread hop.
        private CompletableFuture<ToolLoopResult> advanceLoop(ChatResponse response) {
            var pending = processModelResponse(response);

            while (pending.isDone()
                    && !pending.isCompletedExceptionally()
                    && (pending.join() instanceof NextModelResponse next)) {
                pending = processModelResponse(next.response());
            }

            return pending.thenCompose(step -> (step instanceof NextModelResponse next)
                    ? advanceLoop(next.response())
                    : completedFuture(((RunEnding) step).result()));
        }

        private CompletableFuture<LoopStep> processModelResponse(ChatResponse response) {
            var round = requireCurrentRound();
            var context = round.context();
            checkCancellation();
            var message = response.aiMessage();
            if (message.hasToolExecutionRequests()) {
                try {
                    round.checkToolCallResponse(response);
                } catch (VirtualMachineError fatal) {
                    throw fatal;
                } catch (RuntimeException | Error failure) {
                    return failAfterEagerStarts(failure);
                }
            }

            return round.findAnnouncementPositionError(
                            message.toolExecutionRequests().size())
                    .<CompletableFuture<LoopStep>>map(error -> failRound(context, List.of(), error))
                    .orElseGet(() -> processToolCallsOrFinalAnswer(context, response));
        }

        private CompletableFuture<LoopStep> processToolCallsOrFinalAnswer(RoundContext context, ChatResponse response) {
            var message = response.aiMessage();
            if (message.hasToolExecutionRequests()) {
                return decideAndStoreResponse(context, response)
                        .thenCompose(suspension -> suspension
                                .<CompletableFuture<LoopStep>>map(approval ->
                                        completedFuture(new RunEnding(buildSuspendedResult(response, approval))))
                                .orElseGet(() -> executeRound(context, response)));
            } else {
                return addToHistory(List.of(message))
                        .thenApply(ignored -> new RunEnding(buildCompletedResult(response)));
            }
        }

        private CompletableFuture<Optional<ToolApprovalRequest>> decideAndStoreResponse(
                RoundContext context, ChatResponse response) {
            var message = response.aiMessage();
            checkCancellation();
            var decision = requireCurrentRound()
                    .policy()
                    .map(policy -> decideToolCalls(context, policy, message))
                    .orElseGet(() -> completedFuture(Optional.empty()));

            return decision.thenCompose(suspension -> {
                checkCancellation();
                var stored = suspension
                        .map(approval -> ToolApprovalMarker.mark(message, approval))
                        .orElse(message);

                return addToHistory(List.of(stored)).thenCompose(ignored -> {
                    unanswered = new StoredToolCalls(stored, suspension.isPresent());
                    checkCancellation();

                    try {
                        request.observer().onIntermediateResponse(response);
                        return completedFuture(suspension);
                    } catch (VirtualMachineError error) {
                        throw error;
                    } catch (RuntimeException | Error error) {
                        return failRound(context, stored.toolExecutionRequests(), error);
                    }
                });
            });
        }

        private CompletableFuture<Optional<ToolApprovalRequest>> decideToolCalls(
                RoundContext context, ToolCallPolicy policy, AiMessage message) {
            // The undecided response has not been stored, so it must not get result messages.
            return failOnThrow(this::readHistory)
                    .thenCompose(messages -> {
                        checkCancellation();
                        return awaitUnlessCanceled(operations.decideRound(context, policy, message, messages));
                    })
                    .thenApply(calls -> ToolService.toolApprovalRequest(calls, tools))
                    .exceptionallyCompose(error -> {
                        checkCancellation();
                        var cause = unwrapCompletionException(error);
                        if (cause instanceof VirtualMachineError fatal) {
                            throw fatal;
                        }
                        return failRound(context, List.of(), cause);
                    });
        }

        // A model or gatekeeper failure leaves successful calls in place. Report those calls to
        // listeners and workflows before exposing the failure, without signaling a tool error.
        private <T> CompletableFuture<T> failAfterEagerStarts(Throwable primary) {
            var round = requireCurrentRound();
            if (request.cancellation().isCancelled()
                    || !round.hasStartedTools()
                    || (primary instanceof VirtualMachineError)) {
                return failedFuture(primary);
            } else {
                var recorded = round.awaitStartedTools()
                        .thenCompose(ignored -> round.context().round().completeAsync())
                        .thenAccept(outcome -> {
                            if (!request.cancellation().isCancelled()) {
                                round.suppressStartedToolFailures(primary);
                                service.recordEagerToolResultsWithoutErrorSignal(outcome, invocation, registrar);
                            }
                        });
                return propagateAfterCleanup(primary, recorded);
            }
        }

        private <T> CompletableFuture<T> failRound(
                RoundContext context, List<ToolExecutionRequest> stored, Throwable error) {
            var cleanup = requireCurrentRound().awaitStartedTools().thenCompose(ignored -> {
                checkCancellation();
                isRoundCollected = true;
                return operations.failRound(context, stored, error).thenRun(() -> unanswered = null);
            });
            return propagateAfterCleanup(error, cleanup);
        }

        private static <T> CompletableFuture<T> propagateAfterCleanup(
                Throwable primary, CompletableFuture<Void> cleanup) {
            return cleanup.handle((ignored, failure) -> {
                        if (failure != null) {
                            var cause = unwrapCompletionException(failure);
                            if (cause != primary) {
                                primary.addSuppressed(cause);
                            }
                        }
                        return primary;
                    })
                    .thenCompose(CompletableFuture::failedFuture);
        }

        private CompletableFuture<LoopStep> executeRound(RoundContext context, ChatResponse response) {
            var calls = response.aiMessage().toolExecutionRequests();
            checkCancellation();
            return requireCurrentRound().executeRemainingTools(calls).thenCompose(outcome -> {
                checkCancellation();
                return outcome.firstError()
                        .<CompletableFuture<LoopStep>>map(error -> failRound(context, calls, error))
                        .orElseGet(() -> processToolResults(context, response, outcome));
            });
        }

        private CompletableFuture<LoopStep> processToolResults(
                RoundContext context, ChatResponse response, ToolExecutionRound.Outcome outcome) {
            var before = executions.size();
            var results = service.processToolResults(outcome, executions, invocation, tools, registrar);

            checkCancellation();
            isRoundCollected = true;
            return operations
                    .compensateIfNeeded(context, outcome, results)
                    .thenCompose(ignored -> addToHistory(results.resultMessages()))
                    .thenCompose(ignored -> {
                        unanswered = null;
                        return finishRound(response, outcome, results, before);
                    });
        }

        private CompletableFuture<LoopStep> finishRound(
                ChatResponse response,
                ToolExecutionRound.Outcome outcome,
                ToolService.ToolResultsOutcome results,
                int before) {
            checkCancellation();
            if (!compensationObserverFailures.isEmpty()) {
                return failedFuture(compensationObserverFailures.get(0));
            } else if (ToolService.shouldReturnImmediately(results.anyToolErrored(), results.returnBehaviors())) {
                return completedFuture(new RunEnding(buildImmediateReturnResult(response, before)));
            } else {
                intermediate.add(response);
                return readHistory()
                        .thenApply(messages -> buildNextRequest(outcome, messages))
                        .thenCompose(input -> {
                            startRound();
                            return invokeModel(input);
                        })
                        .thenApply(NextModelResponse::new);
            }
        }

        private CompletableFuture<Void> addToHistory(List<? extends ChatMessage> messages) {
            return request.chatMemory()
                    .map(memory -> CurrentInvocation.callWith(
                            invocation, () -> operations.addMessages(memory, List.copyOf(messages))))
                    .orElseGet(() -> {
                        history.addAll(messages);
                        return completedFuture(null);
                    });
        }

        private CompletableFuture<List<ChatMessage>> readHistory() {
            return request.chatMemory()
                    .map(memory -> awaitUnlessCanceled(
                            CurrentInvocation.callWith(invocation, () -> operations.readMessages(memory))))
                    .orElseGet(() -> completedFuture(List.copyOf(history)));
        }

        private ChatRequest buildNextRequest(ToolExecutionRound.Outcome outcome, List<ChatMessage> historyMessages) {
            checkCancellation();
            var messages = request.userMessageForModel()
                    .filter(user -> request.chatMemory().isPresent())
                    .map(user -> UserMessage.replaceLast(historyMessages, user))
                    .orElse(historyMessages);
            tools = CurrentInvocation.callWith(
                    invocation, () -> ToolService.refreshDynamicProviders(tools, messages, invocation));
            if (initialTools.search().isPresent()) {
                tools = ToolSearchService.addFoundTools(tools, ToolService.resultsOf(outcome));
            }

            var parameters = request.requestParametersAfterTools()
                    .map(request.parameters()::defaultedBy)
                    .orElse(request.parameters())
                    .overrideWith(buildToolParameters());

            return ChatRequest.builder()
                    .messages(messages)
                    .parameters(parameters)
                    .build();
        }

        private ChatRequestParameters buildToolParameters() {
            return ChatRequestParameters.builder()
                    .toolSpecifications(tools.effectiveTools())
                    .build();
        }

        private CompletableFuture<ChatResponse> invokeModel(ChatRequest input) {
            checkCancellation();
            var transformed = CurrentInvocation.callWith(
                    invocation, () -> config.chatRequestTransformer().transform(input, invocation.chatMemoryId()));
            lastRequest = transformed;
            registrar.fireEvent(AiServiceRequestIssuedEvent.builder()
                    .invocationContext(invocation)
                    .request(transformed)
                    .build());

            checkCancellation();
            var round = requireCurrentRound();
            var modelRequest = ToolLoopModelRequest.builder()
                    .chatRequest(transformed)
                    .onAnnouncement(round)
                    .build();
            var invoker = request.modelInvoker();

            var modelFuture = failOnThrow(
                    invoker,
                    "invoke(ToolLoopModelRequest)",
                    () -> CurrentInvocation.callWith(invocation, () -> invoker.invoke(modelRequest)));

            return round.awaitModelResponse(modelFuture)
                    .exceptionallyCompose(error -> failAfterEagerStarts(unwrapCompletionException(error)))
                    .thenApply(response -> {
                        checkCancellation();
                        registrar.fireEvent(AiServiceResponseReceivedEvent.builder()
                                .invocationContext(invocation)
                                .request(transformed)
                                .response(response)
                                .build());
                        return response;
                    });
        }

        private ToolLoopResult.Suspended buildSuspendedResult(ChatResponse response, ToolApprovalRequest approval) {
            return ToolLoopResult.Suspended.builder()
                    .suspendedResponse(response)
                    .toolApprovalRequest(approval)
                    .intermediateResponses(intermediate)
                    .toolExecutions(executions)
                    .lastChatRequest(lastRequest)
                    .returnBehaviors(tools.returnBehaviors())
                    .messages(request.chatMemory().isPresent() ? List.of() : history)
                    .build(initialTools);
        }

        private ToolLoopResult.Completed buildCompletedResult(ChatResponse response) {
            return ToolLoopResult.Completed.builder()
                    .finalResponse(response)
                    .intermediateResponses(intermediate)
                    .toolExecutions(executions)
                    .lastChatRequest(lastRequest)
                    .returnBehaviors(tools.returnBehaviors())
                    .messages(request.chatMemory().isPresent() ? List.of() : history)
                    .build(initialTools);
        }

        private ToolLoopResult.ReturnedImmediately buildImmediateReturnResult(ChatResponse response, int before) {
            return ToolLoopResult.ReturnedImmediately.builder()
                    .finalResponse(response)
                    .intermediateResponses(intermediate)
                    .toolExecutions(executions)
                    .lastRoundToolExecutions(executions.subList(before, executions.size()))
                    .lastChatRequest(lastRequest)
                    .returnBehaviors(tools.returnBehaviors())
                    .build(initialTools);
        }

        private sealed interface LoopStep permits NextModelResponse, RunEnding {}

        private record NextModelResponse(ChatResponse response) implements LoopStep {}

        private record RunEnding(ToolLoopResult result) implements LoopStep {}
    }
}
