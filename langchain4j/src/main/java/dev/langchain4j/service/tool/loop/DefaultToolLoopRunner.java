package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Exceptions.runtime;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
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

final class DefaultToolLoopRunner implements ToolLoopRunner {

    static final DefaultToolLoopRunner INSTANCE = new DefaultToolLoopRunner();

    private DefaultToolLoopRunner() {}

    @Override
    public CompletableFuture<ToolLoopResult> run(ToolLoopRequest request) {
        return failOnThrow(() -> new Run(request).start());
    }

    private static final class Run {
        private final ToolLoopRequest request;
        private final ToolLoopConfig config;
        private final ToolLoopOperations operations;
        private final InvocationContext invocation;
        private final AiServiceListenerRegistrar registrar;
        private final List<ToolRoundGatekeeper> gatekeepers;
        private final ToolService service;
        private final InitialTools initialTools;
        private final List<ToolService.CompensableToolExecution> compensableExecutions;
        private final List<ChatMessage> history;
        private final List<ChatResponse> intermediate = new ArrayList<>();
        private final List<ToolExecution> executions = new ArrayList<>();
        // ToolService reports sequentially inside the rollback stage. The run awaits it before reading failures.
        private final List<Throwable> compensationObserverFailures = new ArrayList<>();

        private ToolServiceContext tools;
        private ChatRequest lastRequest;
        private int roundNumber;

        private Run(ToolLoopRequest request) {
            this.request = request;
            this.config = request.config();
            this.invocation = request.invocationContext();
            this.registrar = config.eventListenerRegistrar();
            this.gatekeepers = Stream.concat(
                            Stream.of(new RoundLimit(config.maxToolCallingRoundTrips())), config.gatekeepers().stream())
                    .toList();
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
                    reused.orElseGet(() -> CurrentInvocation.callWith(invocation, () -> resolveTools(search)));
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
            } catch (VirtualMachineError error) {
                throw error;
            } catch (RuntimeException | Error error) {
                // Finish reporting the rollback and storing the round before failing the run.
                compensationObserverFailures.add(error);
            }
        }

        private InitialTools resolveTools(Optional<ToolSearchService> search) {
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

        private CompletableFuture<ToolLoopResult> start() {
            var first = request.firstResponse()
                    .map(CompletableFuture::completedFuture)
                    .orElseGet(() -> {
                        var input = request.firstRequest().orElseThrow();
                        var parameters = input.parameters().defaultedBy(toolParameters());
                        return invokeModel(
                                input.toBuilder().parameters(parameters).build());
                    });

            return first.thenCompose(this::advance)
                    .whenComplete((result, error) -> {
                if ((error != null) && !compensationObserverFailures.isEmpty()) {
                    suppressObserverFailures(unwrapCompletionException(error));
                }
            });
        }

        private void suppressObserverFailures(Throwable primary) {
            for (var failure : compensationObserverFailures) {
                if (failure != primary) {
                    primary.addSuppressed(failure);
                }
            }
        }

        // Iterate over already completed rounds without growing the stack or scheduling a thread hop.
        private CompletableFuture<ToolLoopResult> advance(ChatResponse response) {
            var pending = processResponse(response);

            while (pending.isDone() && !pending.isCompletedExceptionally() && (pending.join() instanceof Next next)) {
                pending = processResponse(next.response());
            }

            return pending.thenCompose(step ->
                    (step instanceof Next next) ? advance(next.response()) : completedFuture(((End) step).result()));
        }

        private CompletableFuture<Step> processResponse(ChatResponse response) {
            var message = response.aiMessage();

            if (message.hasToolExecutionRequests()) {
                roundNumber++;
                checkRound(response);
                var context = new RoundContext(
                        request,
                        service,
                        tools,
                        service.startRound(tools, invocation, registrar),
                        compensableExecutions,
                        history);
                return decideAndStore(context, response)
                        .thenCompose(suspension -> suspension
                                .<CompletableFuture<Step>>map(
                                        approval -> completedFuture(new End(suspended(response, approval))))
                                .orElseGet(() -> execute(context, response)));
            } else {
                return addToHistory(List.of(message)).thenApply(ignored -> new End(completed(response)));
            }
        }

        private void checkRound(ChatResponse response) {
            var input = ToolCallResponse.builder()
                    .response(response)
                    .round(roundNumber)
                    .invocationContext(invocation)
                    .build();

            for (var gatekeeper : gatekeepers) {
                var verdict = gatekeeper.decideOnResponse(input);
                if (verdict == null) {
                    throw new IllegalStateException("The gatekeeper %s returned null for decideOnResponse"
                            .formatted(gatekeeper.getClass().getName()));
                }
                if (verdict instanceof Failure failure) {
                    throw failure.error();
                }
            }
        }

        private CompletableFuture<Optional<ToolApprovalRequest>> decideAndStore(
                RoundContext context, ChatResponse response) {
            var message = response.aiMessage();
            var decision = service.toolCallPolicy(tools)
                    .map(policy -> decide(context, policy, message))
                    .orElseGet(() -> completedFuture(Optional.empty()));

            return decision.thenCompose(suspension -> {
                var stored = suspension
                        .map(approval -> ToolApprovalMarker.mark(message, approval))
                        .orElse(message);
                return addToHistory(List.of(stored)).thenCompose(ignored -> {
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

        private CompletableFuture<Optional<ToolApprovalRequest>> decide(
                RoundContext context, ToolCallPolicy policy, AiMessage message) {
            // The undecided response has not been stored, so it must not get result messages.
            return failOnThrow(this::messages)
                    .thenCompose(messages -> operations.decide(context, policy, message, messages))
                    .thenApply(calls -> ToolService.toolApprovalRequest(calls, tools))
                    .exceptionallyCompose(error -> {
                        var cause = unwrapCompletionException(error);
                        if (cause instanceof VirtualMachineError fatal) {
                            throw fatal;
                        }
                        return failRound(context, List.of(), cause);
                    });
        }

        private <T> CompletableFuture<T> failRound(
                RoundContext context, List<ToolExecutionRequest> stored, Throwable error) {
            return failOnThrow(() -> operations.fail(context, stored, error))
                    .handle((ignored, failure) -> {
                        if (failure != null) {
                            var cause = unwrapCompletionException(failure);

                            if (cause != error) {
                                error.addSuppressed(cause);
                            }
                        }
                        return error;
                    })
                    .thenCompose(CompletableFuture::failedFuture);
        }

        private CompletableFuture<Step> execute(RoundContext context, ChatResponse response) {
            var calls = response.aiMessage().toolExecutionRequests();
            return operations
                    .execute(context, calls)
                    .thenCompose(outcome -> outcome.firstError()
                            .<CompletableFuture<Step>>map(error -> failRound(context, calls, error))
                            .orElseGet(() -> processResults(context, response, outcome)));
        }

        private CompletableFuture<Step> processResults(
                RoundContext context, ChatResponse response, ToolExecutionRound.Outcome outcome) {
            var before = executions.size();
            var results = service.processToolResults(outcome, executions, invocation, tools, registrar);

            return operations
                    .compensate(context, outcome, results)
                    .thenCompose(ignored -> addToHistory(results.resultMessages()))
                    .thenCompose(ignored -> finishRound(response, outcome, results, before));
        }

        private CompletableFuture<Step> finishRound(
                ChatResponse response,
                ToolExecutionRound.Outcome outcome,
                ToolService.ToolResultsOutcome results,
                int before) {
            if (!compensationObserverFailures.isEmpty()) {
                return failedFuture(compensationObserverFailures.get(0));
            } else if (ToolService.shouldReturnImmediately(results.anyToolErrored(), results.returnBehaviors())) {
                return completedFuture(new End(returnedImmediately(response, before)));
            } else {
                intermediate.add(response);
                return messages()
                        .thenApply(messages -> nextRequest(outcome, messages))
                        .thenCompose(this::invokeModel)
                        .thenApply(Next::new);
            }
        }

        private CompletableFuture<Void> addToHistory(List<? extends ChatMessage> messages) {
            return request.chatMemory()
                    .map(memory ->
                            CurrentInvocation.callWith(invocation, () -> operations.add(memory, List.copyOf(messages))))
                    .orElseGet(() -> {
                        history.addAll(messages);
                        return completedFuture(null);
                    });
        }

        private CompletableFuture<List<ChatMessage>> messages() {
            return request.chatMemory()
                    .map(memory -> CurrentInvocation.callWith(invocation, () -> operations.messages(memory)))
                    .orElseGet(() -> completedFuture(List.copyOf(history)));
        }

        private ChatRequest nextRequest(ToolExecutionRound.Outcome outcome, List<ChatMessage> historyMessages) {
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
                    .overrideWith(toolParameters());

            return ChatRequest.builder()
                    .messages(messages)
                    .parameters(parameters)
                    .build();
        }

        private ChatRequestParameters toolParameters() {
            return ChatRequestParameters.builder()
                    .toolSpecifications(tools.effectiveTools())
                    .build();
        }

        private CompletableFuture<ChatResponse> invokeModel(ChatRequest input) {
            var transformed = CurrentInvocation.callWith(
                    invocation, () -> config.chatRequestTransformer().transform(input, invocation.chatMemoryId()));
            lastRequest = transformed;
            registrar.fireEvent(AiServiceRequestIssuedEvent.builder()
                    .invocationContext(invocation)
                    .request(transformed)
                    .build());

            var modelRequest =
                    ToolLoopModelRequest.builder().chatRequest(transformed).build();
            var invoker = request.modelInvoker();

            return failOnThrow(
                            invoker,
                            "invoke(ToolLoopModelRequest)",
                            () -> CurrentInvocation.callWith(invocation, () -> invoker.invoke(modelRequest)))
                    .thenApply(response -> {
                        registrar.fireEvent(AiServiceResponseReceivedEvent.builder()
                                .invocationContext(invocation)
                                .request(transformed)
                                .response(response)
                                .build());
                        return response;
                    });
        }

        private ToolLoopResult.Suspended suspended(ChatResponse response, ToolApprovalRequest approval) {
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

        private ToolLoopResult.Completed completed(ChatResponse response) {
            return ToolLoopResult.Completed.builder()
                    .finalResponse(response)
                    .intermediateResponses(intermediate)
                    .toolExecutions(executions)
                    .lastChatRequest(lastRequest)
                    .returnBehaviors(tools.returnBehaviors())
                    .messages(request.chatMemory().isPresent() ? List.of() : history)
                    .build(initialTools);
        }

        private ToolLoopResult.ReturnedImmediately returnedImmediately(ChatResponse response, int before) {
            return ToolLoopResult.ReturnedImmediately.builder()
                    .finalResponse(response)
                    .intermediateResponses(intermediate)
                    .toolExecutions(executions)
                    .lastRoundToolExecutions(executions.subList(before, executions.size()))
                    .lastChatRequest(lastRequest)
                    .returnBehaviors(tools.returnBehaviors())
                    .build(initialTools);
        }

        private sealed interface Step permits Next, End {}
        private record Next(ChatResponse response) implements Step {}
        private record End(ToolLoopResult result) implements Step {}
    }

    private record RoundLimit(int maximum) implements ToolRoundGatekeeper {
        @Override
        public ToolCallResponseVerdict decideOnResponse(ToolCallResponse response) {
            return (response.round() > maximum)
                    ? ToolCallResponseVerdict.fail(runtime(
                            "Something is wrong, exceeded %s tool calling round trips (maxToolCallingRoundTrips)",
                            maximum))
                    : ToolCallResponseVerdict.proceed();
        }
    }
}
