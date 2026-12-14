package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Exceptions.runtime;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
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
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.search.ToolSearchService;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

final class DefaultToolLoopRunner implements ToolLoopRunner {

    static final DefaultToolLoopRunner INSTANCE = new DefaultToolLoopRunner();

    private DefaultToolLoopRunner() {}

    @Override
    public CompletableFuture<ToolLoopResult> run(ToolLoopRequest request) {
        return failOnThrow(() -> new Run(request).start());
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

    private static final class Run {
        private final ToolLoopRequest request;
        private final ToolLoopConfig config;
        private final InvocationContext invocation;
        private final AiServiceListenerRegistrar registrar;
        private final List<ToolRoundGatekeeper> gatekeepers;
        private final ToolService service;
        private final InitialTools initialTools;
        private final List<ToolService.CompensableToolExecution> compensableExecutions;
        private final List<ChatMessage> history;
        private final List<ChatResponse> intermediate = new ArrayList<>();
        private final List<ToolExecution> executions = new ArrayList<>();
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
            if ((request.executionProfile() != ToolLoopExecutionProfile.sync())
                    || request.resume().isPresent()) {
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
            return first.thenCompose(this::advance).whenComplete((result, error) -> {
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

        // Iterate over completed calls on the caller's thread. An outstanding model call resumes on delivery.
        private CompletableFuture<ToolLoopResult> advance(ChatResponse response) {
            CompletableFuture<ToolLoopResult> ending = null;
            while ((ending == null) && response.aiMessage().hasToolExecutionRequests()) {
                roundNumber++;
                checkRound(response);
                var round = service.startRound(tools, invocation, registrar);
                var suspension = decideAndStore(round, response);
                if (suspension.isPresent()) {
                    ending = completedFuture(suspended(response, suspension.orElseThrow()));
                } else {
                    var before = executions.size();
                    var outcome = service.executeTools(
                            round,
                            response.aiMessage().toolExecutionRequests(),
                            compensableExecutions,
                            request.chatMemory().orElse(null),
                            history);
                    var results = processResults(outcome);
                    if (!compensationObserverFailures.isEmpty()) {
                        ending = failedFuture(compensationObserverFailures.get(0));
                    } else if (ToolService.shouldReturnImmediately(
                            results.anyToolErrored(), results.returnBehaviors())) {
                        ending = completedFuture(returnedImmediately(response, before));
                    } else {
                        intermediate.add(response);
                        var next = invokeModel(nextRequest(outcome));
                        if (next.isDone()) {
                            response = next.join();
                        } else {
                            ending = next.thenCompose(this::advance);
                        }
                    }
                }
            }
            if (ending == null) {
                addToHistory(response.aiMessage());
                ending = completedFuture(completed(response));
            }

            return ending;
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

        private Optional<ToolApprovalRequest> decideAndStore(ToolExecutionRound round, ChatResponse response) {
            var message = response.aiMessage();
            var suspension = service.toolCallPolicy(tools).flatMap(policy -> decide(round, policy, message));
            var stored = suspension
                    .map(approval -> ToolApprovalMarker.mark(message, approval))
                    .orElse(message);
            addToHistory(stored);
            try {
                request.observer().onIntermediateResponse(response);
            } catch (VirtualMachineError error) {
                throw error;
            } catch (RuntimeException | Error error) {
                round.failBeforeRethrow(
                        stored.toolExecutionRequests(),
                        error,
                        compensableExecutions,
                        request.chatMemory().orElse(null),
                        history);
                throw error;
            }
            return suspension;
        }

        private Optional<ToolApprovalRequest> decide(
                ToolExecutionRound round, ToolCallPolicy policy, AiMessage message) {
            try {
                var messages = request.chatMemory()
                        .map(memory -> CurrentInvocation.callWith(invocation, memory::messages))
                        .orElseGet(() -> List.copyOf(history));
                var calls = service.decideRound(round, policy, message, messages, tools, invocation, registrar);
                return ToolService.toolApprovalRequest(calls, tools);
            } catch (VirtualMachineError error) {
                throw error;
            } catch (RuntimeException | Error error) {
                // The undecided response has not been stored, so it must not get result messages.
                round.failBeforeRethrow(
                        List.of(),
                        error,
                        compensableExecutions,
                        request.chatMemory().orElse(null),
                        history);
                throw error;
            }
        }

        private ToolService.ToolResultsOutcome processResults(ToolExecutionRound.Outcome outcome) {
            var results = service.processToolResults(outcome, executions, invocation, tools, registrar);
            service.compensateIfNeeded(
                    outcome,
                    results.resultMessages(),
                    compensableExecutions,
                    results.anyToolErrored(),
                    request.chatMemory().orElse(null),
                    history,
                    invocation,
                    registrar);

            results.resultMessages().forEach(this::addToHistory);

            return results;
        }

        private void addToHistory(ChatMessage message) {
            request.chatMemory()
                    .ifPresentOrElse(
                            memory -> CurrentInvocation.runWith(invocation, () -> memory.add(message)),
                            () -> history.add(message));
        }

        private List<ChatMessage> messagesForModel(ChatMemory memory) {
            var messages = CurrentInvocation.callWith(invocation, memory::messages);
            return request.userMessageForModel()
                    .map(user -> UserMessage.replaceLast(messages, user))
                    .orElse(messages);
        }

        private ChatRequest nextRequest(ToolExecutionRound.Outcome outcome) {
            var messages = request.chatMemory().map(this::messagesForModel).orElseGet(() -> List.copyOf(history));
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
    }
}
