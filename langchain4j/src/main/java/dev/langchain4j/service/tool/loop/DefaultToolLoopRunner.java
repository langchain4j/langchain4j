package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Exceptions.restoreInterruptIfInterrupted;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.ResponseTruncatedException;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.CompensatedToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionRound;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.loop.CanceledRunCleanup.MissingResults;
import dev.langchain4j.service.tool.loop.CanceledRunCleanup.StoredToolCalls;
import dev.langchain4j.service.tool.loop.ToolLoopOperations.RoundContext;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyUtils;
import dev.langchain4j.service.tool.policy.ToolRoundDecider;
import dev.langchain4j.service.tool.search.ToolSearchService;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

final class DefaultToolLoopRunner implements ToolLoopRunner {
    static final DefaultToolLoopRunner INSTANCE = new DefaultToolLoopRunner();

    private DefaultToolLoopRunner() {}

    @Override
    public CompletableFuture<ToolLoopResult> run(ToolLoopRequest request) {
        return failOnThrow(() -> {
            var input = (DefaultToolLoopRequest) request;
            // A framework claim already removed the mark. Start the round so cancellation repairs its missing results.
            if (input.cancellation().isCancelled() && input.claimedSuspension().isEmpty()) {
                return failedFuture(new CancellationException());
            } else {
                return new Run(input).startRun();
            }
        });
    }

    static InitialTools resolveInitialTools(DefaultToolLoopRequest request, List<ChatMessage> messages) {
        var config = request.config();
        var search = config.toolSearchStrategy().map(ToolSearchService::new).orElse(null);
        var service = createToolBindingService(config, search);
        return buildInitialTools(request, service, search, resolveStaticTools(request), messages);
    }

    private static List<AiServiceTool> resolveStaticTools(ToolLoopRequest request) {
        var resolver = request.staticToolResolver().orElseThrow();
        // Snapshot the resolver's answer now because the run may use it on another thread.
        return CurrentInvocation.callWith(request.invocationContext(), () -> List.copyOf(resolver.resolve()));
    }

    private static InitialTools buildInitialTools(
            ToolLoopRequest request,
            ToolService service,
            @Nullable ToolSearchService search,
            List<AiServiceTool> resolved,
            List<ChatMessage> messages) {
        var invocation = request.invocationContext();
        var context = CurrentInvocation.callWith(
                invocation,
                () -> service.createContextForLoop(resolved, request.dynamicToolProviders(), messages, invocation));
        ensureGuardrailsCanRun(request.config(), context.tools().values().stream());
        return new InitialTools(context, Optional.ofNullable(search));
    }

    /**
     * Rejects tools whose guardrails would be skipped because the configuration has no service to run them.
     * Only guardrails set on the {@link AiServiceTool} are visible here. The service itself finds the annotations.
     */
    private static void ensureGuardrailsCanRun(ToolLoopConfig config, Stream<AiServiceTool> tools) {
        if (config.toolGuardrailService().isEmpty()) {
            tools.filter(tool -> !tool.toolInputGuardrails().isEmpty()
                            || !tool.toolOutputGuardrails().isEmpty())
                    .findFirst()
                    .ifPresent(tool -> {
                        throw new IllegalStateException(
                                "Tool '%s' has guardrails, but ToolLoopConfig has no toolGuardrailService to run them"
                                        .formatted(tool.name()));
                    });
        }
    }

    private static ToolService createToolBindingService(ToolLoopConfig config, @Nullable ToolSearchService search) {
        var service = new ToolService();
        service.toolApprovalEnabled(config.isToolApprovalEnabled());
        config.toolCallPolicy().ifPresent(service::toolCallPolicy);
        config.toolGuardrailService().ifPresent(service::toolGuardrailService);
        if (search != null) {
            service.toolSearchService(search);
        }
        return service;
    }

    private static final class Run {
        private final DefaultToolLoopRequest request;
        private final ToolLoopConfig config;
        private final @Nullable Executor responseExecutor;
        private final boolean preserveExceptionIdentity;
        private final boolean preserveModelExceptionIdentity;
        private final Executor afterRegistration;
        private final ThreadLocal<ArrayDeque<Runnable>> inlineCalls = new ThreadLocal<>();
        private final ToolLoopOperations operations;
        private final InvocationContext invocation;
        private final AiServiceListenerRegistrar registrar;
        private final CompletableFuture<ToolLoopResult> result = new CompletableFuture<>();
        private final ToolService service;
        // InitialTools shares search with later runs. A resume needs it for ToolService before InitialTools exists.
        private final @Nullable ToolSearchService search;
        private final @Nullable List<ToolService.CompensableToolExecution> compensableExecutions;
        private final List<ChatMessage> history;
        private final List<ChatResponse> intermediate = new ArrayList<>();
        private final List<ToolExecution> executions = new ArrayList<>();
        // ToolService reports sequentially inside the rollback stage. The run awaits it before reading failures.
        private final List<Throwable> settlementObserverFailures = new ArrayList<>();

        // A resume initializes both fields when it checks the approved tools, before round one.
        private InitialTools initialTools;
        private ToolServiceContext tools;
        private ChatRequest firstRequest;
        private ChatRequest lastRequest;
        private int roundNumber;
        private volatile @Nullable ToolLoopRound currentRound;
        private volatile boolean isRoundCollected;
        private volatile @Nullable StoredToolCalls unanswered;

        private Run(DefaultToolLoopRequest request) {
            this.request = request;
            this.config = request.config();
            this.responseExecutor = request.streamingOptions()
                    .flatMap(StreamingOptions::responseExecutor)
                    .orElse(null);
            this.afterRegistration = request.streamingOptions()
                    .map(StreamingOptions::afterRegistration)
                    .orElse(Runnable::run);
            this.operations = ToolLoopOperations.from(request.executionProfile());
            this.preserveExceptionIdentity = request.streamingOptions()
                    .filter(StreamingOptions::preserveExceptionIdentity)
                    .isPresent();
            this.preserveModelExceptionIdentity =
                    preserveExceptionIdentity || operations.preservesModelExceptionIdentity();
            this.invocation = request.invocationContext();
            this.registrar = config.eventListenerRegistrar();
            this.history = new ArrayList<>(request.messages());

            var suppliedTools = request.reusingToolsOf()
                    .flatMap(RunnerResult::initialToolsOf)
                    .or(request::preparedTools);
            // Reuse the original run's tool search, even if it had none. Only fresh runs use the configured strategy.
            this.search = suppliedTools
                    .map(InitialTools::search)
                    .orElseGet(() -> config.toolSearchStrategy().map(ToolSearchService::new))
                    .orElse(null);
            this.service = createToolService();
            this.compensableExecutions = service.newCompensableExecutionsAccumulator();
            if (request.resume().isEmpty()) {
                initializeTools(suppliedTools.orElseGet(() ->
                        buildInitialTools(request, service, search, resolveStaticTools(request), request.messages())));
            }
        }

        private void initializeTools(InitialTools suppliedTools) {
            this.initialTools = suppliedTools.withPolicyHistory(config);
            var context = initialTools.context();
            this.tools =
                    (context instanceof ToolServiceContext.Empty) ? context : withInvocationInputs(context, request);
        }

        private ToolService createToolService() {
            var service = createToolBindingService(config, search);
            service.argumentsErrorHandler(request.argumentsErrorHandler());
            service.executionErrorHandler(request.executionErrorHandler());
            service.hallucinatedToolNameStrategy(config.unknownToolHandler()::handle);
            service.compensateOnToolErrors(config.compensateOnToolErrors());
            config.toolCallApprover().ifPresent(service::toolCallApprover);
            config.toolExecutor().ifPresent(service::executeToolsConcurrently);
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
                service.onCompensableToolExecutionWithAction((execution, action) ->
                        notifySettlementObserver(() -> observer.onCompensableToolExecution(execution, action)));
                service.onToolExecutionError(
                        context -> notifySettlementObserver(() -> observer.onToolExecutionError(context)));
            }

            if (hasInvocationObserver) {
                service.onToolCompensated(this::reportCompensation);
            }
        }

        private void notifySettlementObserver(Runnable notification) {
            try {
                notification.run();
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable failure) {
                restoreInterruptIfInterrupted(failure);
                // Finish the remaining registrations, rollback and writes before failing the run.
                settlementObserverFailures.add(failure);
            }
        }

        private void reportCompensation(CompensatedToolExecution execution) {
            if (execution.reason() == CompensationReason.INVOCATION_CANCELLED) {
                try {
                    request.observer().onToolCompensated(execution);
                } catch (Throwable error) {
                    restoreInterruptIfInterrupted(error);
                    CanceledRunCleanup.prepareCancellationFailureLog(error)
                            .log(
                                    "Failed to report cancellation compensation for tool '{}'",
                                    execution.toolExecution().request().name());
                }
            } else {
                notifySettlementObserver(() -> request.observer().onToolCompensated(execution));
            }
        }

        private static ToolServiceContext withInvocationInputs(ToolServiceContext context, ToolLoopRequest request) {
            var builder = context.toBuilder().retrievedTextsForReview(request.retrievedTextsForReview());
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
            advanceLoop(failOnThrow(this::runLoop));
            return result;
        }

        private CompletableFuture<LoopStep> runLoop() {
            return request.resume().map(this::resumeLoop).orElseGet(this::startLoop);
        }

        private CompletableFuture<LoopStep> startLoop() {
            var initial = request.messages();
            if (request.userMessageForModel().isPresent() && (invocation.originalUserMessage() != null)) {
                initial = UserMessage.replaceLast(initial, invocation.originalUserMessage());
            }
            startRound(initial);
            return request.firstResponse().map(this::dispatchModelResponse).orElseGet(() -> {
                var input = request.firstRequest().orElseThrow();
                var parameters = input.parameters().defaultedBy(buildToolParameters());
                return completedFuture(new NextModelCall(
                        input.toBuilder().parameters(parameters).build()));
            });
        }

        private CompletableFuture<LoopStep> resumeLoop(ToolApprovalResponse response) {
            return request.claimedSuspension()
                    .map(suspension -> resumeAfterFrameworkClaim(response, suspension))
                    .orElseGet(() -> claimAndResume(response));
        }

        private CompletableFuture<LoopStep> resumeAfterFrameworkClaim(
                ToolApprovalResponse response, UnmarkedSuspension suspension) {
            // The framework already removed the mark and owns missing results on failure.
            initializeTools(request.preparedTools().orElseThrow());
            service.ensureResumable(response, tools);
            return executeResumedRound(response, suspension);
        }

        private CompletableFuture<LoopStep> claimAndResume(ToolApprovalResponse response) {
            return ToolRoundDecider.whileClaimedAsync(response, () -> {
                        var toolSource = request.preparedTools()
                                .map(this::usePreparedTools)
                                .orElseGet(this::resolveStaticToolsUnderClaim);
                        checkCancellation();
                        return readHistory().thenCompose(messages -> removeSuspension(response, toolSource, messages));
                    })
                    .thenCompose(suspension -> executeResumedRound(response, suspension))
                    .exceptionallyCompose(this::failResume);
        }

        private Function<List<ChatMessage>, InitialTools> usePreparedTools(InitialTools prepared) {
            return ignored -> prepared;
        }

        private Function<List<ChatMessage>, InitialTools> resolveStaticToolsUnderClaim() {
            // Resolve under the claim on the caller's thread, before the async read.
            var resolved = resolveStaticTools(request);
            return messages -> buildInitialTools(request, service, search, resolved, messages);
        }

        private ChatMemory requireChatMemory() {
            // ToolLoopRequest.Builder.build() requires chat memory for a resume.
            return request.chatMemory().orElseThrow();
        }

        private CompletableFuture<UnmarkedSuspension> removeSuspension(
                ToolApprovalResponse response,
                Function<List<ChatMessage>, InitialTools> toolSource,
                List<ChatMessage> messages) {
            checkCancellation();
            ToolApprovalMarker.suspendedReplyAnsweredBy(response, messages, invocation.chatMemoryId());
            initializeTools(toolSource.apply(messages));
            service.ensureResumable(response, tools);
            var unmarked = ToolApprovalMarker.withoutMark(messages);
            var reply = (AiMessage) unmarked.get(unmarked.size() - 1);
            var memory = requireChatMemory();
            checkCancellation();
            // Keep the claim until the write settles, even when the caller cancels during the write.
            return failOnThrow(() ->
                            CurrentInvocation.callWith(invocation, () -> operations.replaceMessages(memory, unmarked)))
                    .exceptionallyCompose(failure -> reconcileFailedReplacement(memory, unmarked, reply, failure))
                    .thenApply(ignored -> new UnmarkedSuspension(reply, unmarked));
        }

        private CompletableFuture<Void> reconcileFailedReplacement(
                ChatMemory memory, List<ChatMessage> unmarked, AiMessage reply, Throwable failure) {
            var cause = unwrapCompletionException(failure);
            if (cause instanceof VirtualMachineError fatal) {
                throw fatal;
            }
            // Only repair the exact unmarked turn while this invocation holds its claim.
            var repair = failOnThrow(
                            () -> CurrentInvocation.callWith(invocation, () -> operations.readMessages(memory)))
                    .thenCompose(actual -> actual.equals(unmarked)
                            ? CurrentInvocation.callWith(
                                    invocation,
                                    () -> operations.addMessages(
                                            memory, ToolApprovalMarker.missingResults(actual, reply)))
                            : completedFuture(null));
            return propagateAfterCleanup(cause, repair);
        }

        private CompletableFuture<LoopStep> executeResumedRound(
                ToolApprovalResponse response, UnmarkedSuspension suspension) {
            var message = suspension.reply();
            // Cancellation needs the unanswered calls even when the framework removed the mark.
            unanswered = new StoredToolCalls(message, MissingResults.NOT_COMPLETED_TEXT);
            var messages = suspension.messages();
            startRound(messages.subList(0, messages.size() - 1));
            checkCancellation();
            // A framework can record the turn itself before handing off the claimed round.
            if (request.claimedSuspension().isEmpty() || tools.callsOfTheTurn().isEmpty()) {
                ToolService.recordCallsOfTheTurn(
                        tools, ToolCallPolicyUtils.callsSinceTheUserMessage(suspension.messages()));
            }
            var context = requireCurrentRound().context();
            service.applyApprovals(context.round(), message.toolExecutionRequests(), response, invocation, registrar);
            checkCancellation();
            unanswered = new StoredToolCalls(message, MissingResults.RECORDED_OUTCOME);
            return scheduleResponseProcessing(() -> executeRound(
                    context, ChatResponse.builder().aiMessage(message).build()));
        }

        private CompletableFuture<LoopStep> failResume(Throwable failure) {
            var cause = (failure instanceof PreservedFailure) ? failure : unwrapCompletionException(failure);
            var stored = unanswered;
            if (request.cancellation().isCancelled() || (stored == null) || (cause instanceof VirtualMachineError)) {
                return failedFuture(cause);
            } else {
                var memory = requireChatMemory();
                // Preserve the legacy "not completed" result for unanswered calls, even when the tool already ran.
                var cleanup = CurrentInvocation.callWith(
                        invocation, () -> operations.storeMissingSuspensionResults(memory, stored.message()));
                return propagateAfterCleanup(cause, cleanup.thenRun(() -> unanswered = null));
            }
        }

        private void startRound(List<ChatMessage> precedingMessages) {
            var round = service.startRound(tools, invocation, registrar, request.cancellation());
            var context = new RoundContext(
                    request,
                    service,
                    tools,
                    round,
                    compensableExecutions,
                    history,
                    request.chatMemory().isPresent() ? List.copyOf(precedingMessages) : List.of());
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
                var primary = (error instanceof PreservedFailure) ? error.getCause() : unwrapCompletionException(error);
                suppressSettlementObserverFailures(primary);
                result.completeExceptionally(primary);
            } else if (result.complete(ending)
                    && request.streamingOptions()
                            .filter(StreamingOptions::cancelableAfterCompletion)
                            .isPresent()) {
                // The adapter can still be validating the answer when the application cancels.
                request.cancellation().whenComplete((ignored, failure) -> {
                    if (request.cancellation().isCancelled()) {
                        CanceledRunCleanup.start(requireCurrentRound(), isRoundCollected, unanswered, operations);
                    }
                });
            }

            // Cancellation can also win a race with either completion above.
            var round = currentRound;
            if (result.isCancelled() && request.cancellation().isCancelled() && (round != null)) {
                CanceledRunCleanup.start(round, isRoundCollected, unanswered, operations);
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

        private void suppressSettlementObserverFailures(Throwable primary) {
            for (var failure : settlementObserverFailures) {
                if (failure != primary) {
                    primary.addSuppressed(failure);
                }
            }
        }

        // Process inline rounds iteratively. For a streaming call, register the entire
        // response path before the provider can hand the answer to another thread.
        private void advanceLoop(CompletableFuture<LoopStep> pending) {
            while (pending.isDone() && !pending.isCompletedExceptionally()) {
                var step = pending.join();
                if (step instanceof RunEnding ending) {
                    finishRun(ending.result(), null);
                    return;
                }

                var next = (NextModelCall) step;
                var registration = new ModelCallRegistration();
                pending = failOnThrow(() -> invokeModel(next.request(), registration))
                        .thenCompose(this::dispatchModelResponse);
                var starts = registration.finishRegistration();
                if (!starts.isEmpty()) {
                    pending.whenComplete(this::continueAfterRound);
                    startRegisteredCalls(starts);
                    return;
                }
            }
            pending.whenComplete(this::continueAfterRound);
        }

        // A synchronous publisher can finish another round inside subscribe(). Drain
        // follow-up calls on that same thread without nesting one subscription per round.
        private void startRegisteredCalls(List<Runnable> starts) {
            var queue = inlineCalls.get();
            if (queue != null) {
                queue.addAll(starts);
            } else {
                queue = new ArrayDeque<>(starts);
                inlineCalls.set(queue);
                try {
                    while (!queue.isEmpty()) {
                        afterRegistration.execute(queue.remove());
                    }
                } finally {
                    inlineCalls.remove();
                }
            }
        }

        private void continueAfterRound(LoopStep step, Throwable failure) {
            if (failure != null) {
                finishRun(null, failure);
            } else {
                advanceLoop(completedFuture(step));
            }
        }

        // An invoker can delegate immediately or from a later callback. Never run
        // provider code while holding the registration lock.
        private static final class ModelCallRegistration implements Executor {
            private @Nullable List<Runnable> pending = new ArrayList<>();

            @Override
            public void execute(Runnable action) {
                synchronized (this) {
                    if (pending != null) {
                        pending.add(action);
                        return;
                    }
                }
                action.run();
            }

            private synchronized List<Runnable> finishRegistration() {
                var starts = Objects.requireNonNull(pending);
                pending = null;
                return starts;
            }
        }

        private CompletableFuture<LoopStep> dispatchModelResponse(ChatResponse response) {
            return (lastRequest == null)
                    ? processModelResponse(response)
                    : scheduleResponseProcessing(
                            () -> {
                                checkCancellation();
                                try {
                                    registrar.fireEvent(AiServiceResponseReceivedEvent.builder()
                                            .invocationContext(invocation)
                                            .request(lastRequest)
                                            .response(response)
                                            .build());
                                } catch (VirtualMachineError fatal) {
                                    throw fatal;
                                } catch (Throwable failure) {
                                    restoreInterruptIfInterrupted(failure);
                                    return failAfterEagerStarts(failure, preserveExceptionIdentity);
                                }
                                return processModelResponse(response);
                            },
                            failure -> failAfterEagerStarts(failure, preserveExceptionIdentity));
        }

        private <T> CompletableFuture<T> scheduleResponseProcessing(Supplier<CompletableFuture<T>> action) {
            return scheduleResponseProcessing(action, CompletableFuture::failedFuture);
        }

        private <T> CompletableFuture<T> scheduleResponseProcessing(
                Supplier<CompletableFuture<T>> action, Function<Throwable, CompletableFuture<T>> onRejection) {
            if (responseExecutor == null) {
                return action.get();
            }

            // Cancellation releases a queued response, but must wait for processing that already started.
            var ready = new CompletableFuture<Throwable>();
            var processing =
                    ready.thenCompose(rejection -> (rejection == null) ? action.get() : onRejection.apply(rejection));
            propagateCancellation(request.cancellation(), ready);

            afterRegistration.execute(() -> {
                try {
                    responseExecutor.execute(() -> ready.complete(null));
                } catch (VirtualMachineError fatal) {
                    ready.completeExceptionally(fatal);
                    throw fatal;
                } catch (RuntimeException | Error failure) {
                    ready.complete(failure);
                }
            });
            return processing;
        }

        // TokenStream owns a response once it starts notifying listeners. After an eager start,
        // cancellation must still store that reply and report the calls that actually ran.
        // The round itself prevents any further dispatch when canceled.
        private void checkCancellationBeforeToolDispatch() {
            if (!requireCurrentRound().hasStartedTools() || !shouldRecordEagerResults()) {
                checkCancellation();
            }
        }

        private boolean shouldRecordEagerResults() {
            return request.streamingOptions()
                    .filter(StreamingOptions::recordEagerResults)
                    .isPresent();
        }

        private CompletableFuture<LoopStep> processModelResponse(ChatResponse response) {
            var round = requireCurrentRound();
            var context = round.context();
            checkCancellationBeforeToolDispatch();
            var message = response.aiMessage();
            if (message.hasToolExecutionRequests()) {
                Optional<RuntimeException> rejection;
                try {
                    rejection = round.findToolCallResponseError(response);
                } catch (VirtualMachineError fatal) {
                    throw fatal;
                } catch (Throwable failure) {
                    restoreInterruptIfInterrupted(failure);
                    return failAfterEagerStarts(failure, false);
                }
                if (rejection.isPresent()) {
                    return failAfterEagerStarts(rejection.orElseThrow(), true);
                }
                var truncation = ToolService.truncatedToolCallsError(response, round.hasStartedTools());
                if (truncation != null) {
                    return failTruncatedRound(round, truncation);
                }
            }

            round.startHeldBackCall();
            return round.findAnnouncementPositionError(
                            message.toolExecutionRequests().size())
                    .<CompletableFuture<LoopStep>>map(error -> failRound(context, List.of(), error))
                    .orElseGet(() -> processToolCallsOrFinalAnswer(context, response));
        }

        private CompletableFuture<LoopStep> failTruncatedRound(ToolLoopRound round, ResponseTruncatedException error) {
            if (!round.hasStartedTools()) {
                return failedFuture(error);
            }
            var cleanup = settleFailedRound(
                    List.of(),
                    Optional.empty(),
                    outcome -> service.settleTruncatedRoundAsync(
                            round.context().round(),
                            outcome,
                            error,
                            compensableExecutions,
                            request.chatMemory().orElse(null),
                            history));
            return propagateAfterCleanup(error, cleanup);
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
            var decision = requireCurrentRound()
                    .policy()
                    .map(policy -> decideToolCalls(context, policy, message))
                    .orElseGet(() -> completedFuture(Optional.empty()));

            return resumeProcessing(
                    decision,
                    completed -> completed
                            .exceptionallyCompose(error -> failDecision(context, error))
                            .thenCompose(approval -> storeIntermediateResponse(context, response, approval)),
                    rejected -> failDecision(context, rejected));
        }

        private CompletableFuture<Optional<ToolApprovalRequest>> failDecision(RoundContext context, Throwable error) {
            checkCancellation();
            var cause = unwrapCompletionException(error);
            if (cause instanceof VirtualMachineError fatal) {
                throw fatal;
            }
            return failRound(context, List.of(), cause);
        }

        private CompletableFuture<Optional<ToolApprovalRequest>> storeIntermediateResponse(
                RoundContext context, ChatResponse response, Optional<ToolApprovalRequest> suspension) {
            checkCancellationBeforeToolDispatch();
            var message = response.aiMessage();
            var stored = suspension
                    .map(approval -> ToolApprovalMarker.mark(message, approval))
                    .orElse(message);

            // A store may commit the reply before failing its acknowledgment. Cleanup checks the
            // actual memory at this round's position before adding any result.
            var missingResults =
                    suspension.isPresent() ? MissingResults.NOT_COMPLETED_TEXT : MissingResults.RECORDED_OUTCOME;
            unanswered = new StoredToolCalls(stored, missingResults);
            return failOnThrow(() -> addToHistory(List.of(stored)))
                    .exceptionallyCompose(failure ->
                            failAfterEagerStarts(unwrapCompletionException(failure), preserveExceptionIdentity))
                    .thenCompose(ignored -> {
                        checkCancellationBeforeToolDispatch();
                        if (context.isCanceled()) {
                            return completedFuture(suspension);
                        }

                        try {
                            request.observer().onIntermediateResponse(response);
                            return completedFuture(suspension);
                        } catch (VirtualMachineError error) {
                            throw error;
                        } catch (Throwable error) {
                            restoreInterruptIfInterrupted(error);
                            return failRound(context, stored.toolExecutionRequests(), error);
                        }
                    });
        }

        private <T, U> CompletableFuture<U> resumeProcessing(
                CompletableFuture<T> stage,
                Function<CompletableFuture<T>, CompletableFuture<U>> continuation,
                Function<Throwable, CompletableFuture<U>> onRejection) {
            if (stage.isDone() || (responseExecutor == null)) {
                return continuation.apply(stage);
            }
            // Both successful and failed decisions resume with the captured processing context.
            return stage.handle((value, failure) -> stage)
                    .thenCompose(
                            completed -> scheduleResponseProcessing(() -> continuation.apply(completed), onRejection));
        }

        private CompletableFuture<Optional<ToolApprovalRequest>> decideToolCalls(
                RoundContext context, ToolCallPolicy policy, AiMessage message) {
            checkCancellation();
            // The undecided response has not been stored, so it must not get result messages.
            return failOnThrow(this::readHistory)
                    .thenCompose(messages -> {
                        checkCancellation();
                        var decision = operations.decideRound(context, policy, message, messages);
                        // The round owns the decision and propagates cancellation to guards, policy and approver.
                        if (!decision.isDone()) {
                            propagateCancellation(request.cancellation(), decision);
                        }
                        return decision;
                    })
                    .thenApply(calls -> ToolService.toolApprovalRequest(calls, tools));
        }

        // Failure before tool processing keeps successful effects. A failed write may already
        // have committed the reply, so verify it before adding any results.
        private <T> CompletableFuture<T> failAfterEagerStarts(Throwable primary, boolean preserveIdentity) {
            var round = requireCurrentRound();
            var pending = unanswered;
            if (request.cancellation().isCancelled()
                    || (!round.hasStartedTools() && (pending == null))
                    || (primary instanceof VirtualMachineError)) {
                return failedFuture(preserveIdentity ? preserveFailure(primary) : primary);
            }
            var reply = Optional.ofNullable(pending)
                    .filter(calls -> calls.missingResults() == MissingResults.RECORDED_OUTCOME)
                    .map(StoredToolCalls::message);
            var stored = reply.map(AiMessage::toolExecutionRequests).orElseGet(List::of);
            var cleanup = settleFailedRound(stored, Optional.empty(), outcome -> {
                round.suppressStartedToolFailures(primary);
                service.recordEagerToolResultsWithoutErrorSignal(outcome, invocation, registrar, primary);
                return reply.map(message -> repairFailedReplyWrite(round.context(), message, outcome, primary))
                        .orElseGet(() -> completedFuture(null));
            });
            return propagateAfterCleanup(primary, cleanup, preserveIdentity);
        }

        private CompletableFuture<Void> repairFailedReplyWrite(
                RoundContext context, AiMessage reply, ToolExecutionRound.Outcome outcome, Throwable primary) {
            var memory = new ToolTurnMemory(requireChatMemory(), context.precedingMessages(), Optional.of(reply));
            return CurrentInvocation.callWith(invocation, () -> operations.readMessages(memory))
                    .thenCompose(messages -> {
                        var position = memory.storedReplyPosition();
                        if (position.isPresent() && (position.orElseThrow() == messages.size() - 1)) {
                            var results = service.buildResultsAfterFailedWrite(context.round(), outcome, primary);
                            return CurrentInvocation.callWith(
                                    invocation, () -> operations.addMessages(memory, results));
                        }
                        return completedFuture(null);
                    });
        }

        private <T> CompletableFuture<T> failRound(
                RoundContext context, List<ToolExecutionRequest> stored, Throwable error) {
            return failRound(context, stored, error, Optional.empty());
        }

        private <T> CompletableFuture<T> failRound(
                RoundContext context,
                List<ToolExecutionRequest> stored,
                Throwable error,
                Optional<ToolExecutionRound.Outcome> executed) {
            var cleanup = settleFailedRound(
                    stored, executed, outcome -> operations.failRound(context, outcome, !stored.isEmpty(), error));
            return propagateAfterCleanup(error, cleanup, preserveExceptionIdentity);
        }

        private CompletableFuture<Void> settleFailedRound(
                List<ToolExecutionRequest> stored,
                Optional<ToolExecutionRound.Outcome> executed,
                Function<ToolExecutionRound.Outcome, CompletableFuture<Void>> settlement) {
            var round = requireCurrentRound();
            return round.awaitStartedTools()
                    .thenCompose(ignored -> {
                        checkCancellation();
                        return settlement.apply(round.settleFailedCalls(stored, executed));
                    })
                    .thenRun(() -> {
                        isRoundCollected = true;
                        unanswered = null;
                    });
        }

        private static <T> CompletableFuture<T> propagateAfterCleanup(
                Throwable primary, CompletableFuture<Void> cleanup) {
            return propagateAfterCleanup(primary, cleanup, false);
        }

        private static <T> CompletableFuture<T> propagateAfterCleanup(
                Throwable primary, CompletableFuture<Void> cleanup, boolean preserveIdentity) {
            return cleanup.handle((ignored, failure) -> {
                        if (failure != null) {
                            var cause = unwrapCompletionException(failure);
                            if (cause != primary) {
                                primary.addSuppressed(cause);
                            }
                        }
                        return preserveIdentity ? preserveFailure(primary) : primary;
                    })
                    .thenCompose(CompletableFuture::failedFuture);
        }

        private CompletableFuture<LoopStep> executeRound(RoundContext context, ChatResponse response) {
            var calls = response.aiMessage().toolExecutionRequests();
            checkCancellationBeforeToolDispatch();
            var execution = requireCurrentRound().executeRemainingTools(calls);
            return resumeProcessing(
                    execution,
                    completed -> completed.thenCompose(outcome -> processToolResults(context, response, outcome)),
                    rejected -> execution.thenCompose(
                            outcome -> settleRejectedContinuation(context, calls, outcome, rejected)));
        }

        private CompletableFuture<LoopStep> settleRejectedContinuation(
                RoundContext context,
                List<ToolExecutionRequest> calls,
                ToolExecutionRound.Outcome outcome,
                Throwable rejected) {
            // Processing was refused after dispatch. Account for each execution exactly once
            // and answer the stored calls, but never start another model round.
            return outcome.firstError()
                    .<CompletableFuture<LoopStep>>map(error -> {
                        if (error != rejected) {
                            error.addSuppressed(rejected);
                        }
                        return failRound(context, calls, error, Optional.of(outcome));
                    })
                    .orElseGet(() -> propagateAfterCleanup(
                            rejected,
                            failOnThrow(() -> storeToolResults(context, outcome).thenApply(ignored -> null))));
        }

        private CompletableFuture<LoopStep> processToolResults(
                RoundContext context, ChatResponse response, ToolExecutionRound.Outcome outcome) {
            var calls = response.aiMessage().toolExecutionRequests();
            if (context.isCanceled() && shouldRecordEagerResults()) {
                var settled = requireCurrentRound().storedOutcomeAfterCancellation(calls);
                service.recordEagerToolResultsWithoutErrorSignal(settled, invocation, registrar, null);
            }
            checkCancellation();
            var before = executions.size();
            return outcome.firstError()
                    .<CompletableFuture<LoopStep>>map(error -> failRound(context, calls, error, Optional.of(outcome)))
                    .orElseGet(() -> storeToolResults(context, outcome)
                            .thenCompose(results -> finishRound(response, outcome, results, before)));
        }

        private CompletableFuture<ToolService.ToolResultsOutcome> storeToolResults(
                RoundContext context, ToolExecutionRound.Outcome outcome) {
            var results = service.processToolResults(outcome, executions, invocation, tools, registrar);

            checkCancellation();
            isRoundCollected = true;
            return operations
                    .compensateIfNeeded(context, outcome, results)
                    .thenCompose(ignored -> addToHistory(results.resultMessages()))
                    .thenApply(ignored -> {
                        unanswered = null;
                        return results;
                    });
        }

        private CompletableFuture<LoopStep> finishRound(
                ChatResponse response,
                ToolExecutionRound.Outcome outcome,
                ToolService.ToolResultsOutcome results,
                int before) {
            checkCancellation();
            if (!settlementObserverFailures.isEmpty()) {
                return failedFuture(settlementObserverFailures.get(0));
            } else if (ToolService.shouldReturnImmediately(results.anyToolErrored(), results.returnBehaviors())) {
                return completedFuture(new RunEnding(buildImmediateReturnResult(response, before)));
            } else {
                intermediate.add(response);
                return readHistory().thenApply(messages -> {
                    var input = buildNextRequest(outcome, messages);
                    startRound(messages);
                    return new NextModelCall(input);
                });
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
            tools = refreshDynamicTools(messages);
            if (search != null) {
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

        private ToolServiceContext refreshDynamicTools(List<ChatMessage> messages) {
            var refreshed = CurrentInvocation.callWith(
                    invocation, () -> ToolService.refreshDynamicProviders(tools, messages, invocation));
            // A caller of the legacy ToolService loop methods prepares its own tools, possibly without a service.
            if (request.preparedTools().isEmpty()) {
                var known = tools.tools().keySet();
                ensureGuardrailsCanRun(
                        config, refreshed.tools().values().stream().filter(tool -> !known.contains(tool.name())));
            }
            return refreshed;
        }

        private ChatRequestParameters buildToolParameters() {
            return ChatRequestParameters.builder()
                    .toolSpecifications(tools.effectiveTools())
                    .build();
        }

        private CompletableFuture<ChatResponse> invokeModel(ChatRequest input, ModelCallRegistration registration) {
            checkCancellation();
            var transformed = CurrentInvocation.callWith(
                    invocation, () -> config.chatRequestTransformer().transform(input, invocation.chatMemoryId()));
            if ((lastRequest == null) && request.firstRequest().isPresent()) {
                firstRequest = transformed;
            }
            lastRequest = transformed;
            registrar.fireEvent(AiServiceRequestIssuedEvent.builder()
                    .invocationContext(invocation)
                    .request(transformed)
                    .build());

            checkCancellation();
            var round = requireCurrentRound();
            var builder =
                    ToolLoopModelRequest.builder().chatRequest(transformed).onAnnouncement(round);
            builder.afterRegistration = registration;
            var modelRequest = builder.build();
            var invoker = request.modelInvoker();

            var modelFuture = failOnThrow(
                    invoker,
                    "invoke(ToolLoopModelRequest)",
                    () -> CurrentInvocation.callWith(invocation, () -> invoker.invoke(modelRequest)));

            return round.awaitModelResponse(modelFuture)
                    .exceptionallyCompose(error -> failAfterEagerStarts(
                            preserveModelExceptionIdentity ? error : unwrapCompletionException(error),
                            preserveModelExceptionIdentity));
        }

        // CompletableFuture adds a CompletionException only when the cause is not already one.
        // Mark explicit wrappers so the terminal stage can distinguish them from those it added.
        private static Throwable preserveFailure(Throwable failure) {
            return ((failure instanceof CompletionException) || (failure instanceof ExecutionException))
                    ? new PreservedFailure(failure)
                    : failure;
        }

        private static final class PreservedFailure extends CompletionException {
            private PreservedFailure(Throwable cause) {
                super(cause);
            }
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
                    .build(new ToolLoopContexts(invocation, initialTools, tools, Optional.empty()));
        }

        private ToolLoopResult.Completed buildCompletedResult(ChatResponse response) {
            var completed = ToolLoopResult.Completed.builder()
                    .finalResponse(response)
                    .intermediateResponses(intermediate)
                    .toolExecutions(executions)
                    .lastChatRequest(lastRequest)
                    .returnBehaviors(tools.returnBehaviors())
                    .messages(request.chatMemory().isPresent() ? List.of() : history)
                    .build(new ToolLoopContexts(invocation, initialTools, tools, Optional.ofNullable(firstRequest)));
            // Retain only the tool state and first request if a decorator replaces this result.
            request.streamingOptions()
                    .filter(StreamingOptions::recordsRepromptSource)
                    .ifPresent(options -> ToolLoopContexts.of(completed).ifPresent(options.repromptContexts()::set));
            return completed;
        }

        private ToolLoopResult.ReturnedImmediately buildImmediateReturnResult(ChatResponse response, int before) {
            return ToolLoopResult.ReturnedImmediately.builder()
                    .finalResponse(response)
                    .intermediateResponses(intermediate)
                    .toolExecutions(executions)
                    .lastRoundToolExecutions(executions.subList(before, executions.size()))
                    .lastChatRequest(lastRequest)
                    .returnBehaviors(tools.returnBehaviors())
                    .build(new ToolLoopContexts(invocation, initialTools, tools, Optional.empty()));
        }

        private sealed interface LoopStep permits NextModelCall, RunEnding {}

        private record NextModelCall(ChatRequest request) implements LoopStep {}

        private record RunEnding(ToolLoopResult result) implements LoopStep {}
    }
}
