package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Exceptions.runtime;
import static java.util.concurrent.CompletableFuture.completedFuture;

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
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionRound;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolServiceContext;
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
        private final ToolServiceContext initialTools;
        private final List<ChatMessage> history;
        private final List<ChatResponse> intermediate = new ArrayList<>();
        private final List<ToolExecution> executions = new ArrayList<>();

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
                    || request.resume().isPresent()
                    || request.reusingToolsOf().isPresent()
                    || config.compensateOnToolErrors()) {
                throw new UnsupportedOperationException("This tool loop mode is not implemented yet");
            }
            this.service = createToolService(request);
            this.initialTools = CurrentInvocation.callWith(invocation, () -> resolveTools(service, request));
            this.tools = initialTools;
        }

        private static ToolService createToolService(ToolLoopRequest request) {
            var config = request.config();
            var service = new ToolService();
            service.argumentsErrorHandler(request.argumentsErrorHandler());
            service.executionErrorHandler(request.executionErrorHandler());
            service.hallucinatedToolNameStrategy(config.unknownToolHandler()::handle);
            service.toolApprovalEnabled(config.isToolApprovalEnabled());
            config.toolCallPolicy().ifPresent(service::toolCallPolicy);
            config.toolExecutor().ifPresent(service::executeToolsConcurrently);
            config.toolGuardrailService().ifPresent(service::toolGuardrailService);
            config.toolSearchStrategy().ifPresent(service::toolSearchStrategy);
            var observer = config.toolExecutionObserver();
            var invocationObserver = request.observer();
            service.beforeToolExecution(execution -> {
                observer.onBeforeToolExecution(execution);
                invocationObserver.onBeforeToolExecution(execution);
            });
            service.afterToolExecution(execution -> {
                observer.onToolExecuted(execution);
                invocationObserver.onToolExecuted(execution);
            });
            service.onToolExecutionError(observer::onToolExecutionError);
            return service;
        }

        private static ToolServiceContext resolveTools(ToolService service, ToolLoopRequest request) {
            var resolved = request.staticToolResolver().orElseThrow().resolve();
            var context = service.createContextForLoop(
                    resolved, request.dynamicToolProviders(), request.messages(), request.invocationContext());
            return (context instanceof ToolServiceContext.Empty) ? context : withInvocationInputs(context, request);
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

        private CompletableFuture<ToolLoopResult> start() {
            var first = request.firstResponse()
                    .map(CompletableFuture::completedFuture)
                    .orElseGet(() -> {
                        var input = request.firstRequest().orElseThrow();
                        var parameters = input.parameters().defaultedBy(toolParameters());
                        return invokeModel(
                                input.toBuilder().parameters(parameters).build());
                    });
            return first.thenCompose(this::advance);
        }

        // Iterate over completed calls on the caller's thread. An outstanding model call resumes on delivery.
        private CompletableFuture<ToolLoopResult> advance(ChatResponse response) {
            CompletableFuture<ToolLoopResult> ending = null;
            while (ending == null) {
                var message = response.aiMessage();
                if (message.hasToolExecutionRequests()) {
                    roundNumber++;
                    checkRound(response);
                    addToHistory(message);
                    request.observer().onIntermediateResponse(response);
                    var before = executions.size();
                    var round = service.startRound(tools, invocation, registrar);
                    var outcome = service.executeTools(
                            round,
                            message.toolExecutionRequests(),
                            null,
                            request.chatMemory().orElse(null),
                            history);
                    var results = service.processToolResults(outcome, executions, invocation, tools, registrar);
                    for (var result : results.resultMessages()) {
                        addToHistory(result);
                    }
                    if (ToolService.shouldReturnImmediately(results.anyToolErrored(), results.returnBehaviors())) {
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
                } else {
                    addToHistory(message);
                    ending = completedFuture(completed(response));
                }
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
            if (service.toolCallPolicy(tools).isPresent()) {
                throw new UnsupportedOperationException("Tool call policy decisions are not implemented yet");
            }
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
            if (config.toolSearchStrategy().isPresent()) {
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

        private ToolLoopResult.Completed completed(ChatResponse response) {
            var builder = ToolLoopResult.Completed.builder()
                    .finalResponse(response)
                    .intermediateResponses(intermediate)
                    .toolExecutions(executions)
                    .lastChatRequest(lastRequest)
                    .returnBehaviors(tools.returnBehaviors())
                    .messages(request.chatMemory().isPresent() ? List.of() : history);
            return new DefaultCompleted(builder, Optional.of(initialTools));
        }

        private ToolLoopResult.ReturnedImmediately returnedImmediately(ChatResponse response, int before) {
            var builder = ToolLoopResult.ReturnedImmediately.builder()
                    .finalResponse(response)
                    .intermediateResponses(intermediate)
                    .toolExecutions(executions)
                    .lastRoundToolExecutions(executions.subList(before, executions.size()))
                    .lastChatRequest(lastRequest)
                    .returnBehaviors(tools.returnBehaviors());
            return new DefaultReturnedImmediately(builder, Optional.of(initialTools));
        }
    }
}
