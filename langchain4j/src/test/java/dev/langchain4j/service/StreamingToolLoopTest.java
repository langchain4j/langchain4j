package dev.langchain4j.service;

import static dev.langchain4j.service.ToolResultsInMemory.toolResultTexts;
import static dev.langchain4j.service.ToolResultsInMemory.toolResultsIn;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatModelStreamingEvent;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.observability.api.event.ToolCompensatedEvent;
import dev.langchain4j.observability.api.listener.AiServiceCancelledListener;
import dev.langchain4j.observability.api.listener.AiServiceCompletedListener;
import dev.langchain4j.observability.api.listener.AiServiceErrorListener;
import dev.langchain4j.observability.api.listener.OutputGuardrailExecutedListener;
import dev.langchain4j.observability.api.listener.ToolCompensatedEventListener;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.service.guardrail.AbstractGuardrailService;
import dev.langchain4j.service.guardrail.GuardrailService;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.loop.AnnouncedToolCall;
import dev.langchain4j.service.tool.loop.AnnouncedToolCallVerdict;
import dev.langchain4j.service.tool.loop.ToolLoopConfig;
import dev.langchain4j.service.tool.loop.ToolLoopExecutionProfile;
import dev.langchain4j.service.tool.loop.ToolLoopRequest;
import dev.langchain4j.service.tool.loop.ToolLoopResult;
import dev.langchain4j.service.tool.loop.ToolLoopRunner;
import dev.langchain4j.service.tool.loop.ToolRoundGatekeeper;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolCallApprover;
import dev.langchain4j.service.tool.policy.ToolCallApproverDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import mutiny.zero.Tube;
import mutiny.zero.TubeConfiguration;
import mutiny.zero.ZeroPublisher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@Isolated
class StreamingToolLoopTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String ROLLED_BACK =
            "Tool 'credit' was executed successfully but was rolled back because the invocation was cancelled";
    private static final String RAW = "private confirmation";
    private static final CompleteToolCall CREDIT = new CompleteToolCall(0, toolCall("credit", Map.of()));
    private static final AiMessage CALL = AiMessage.from(CREDIT.toolExecutionRequest());
    private static final AiMessage ANSWER = AiMessage.from("Done");

    enum Mode {
        TOKEN_STREAM,
        PUBLISHER
    }

    interface Assistant {
        TokenStream chat(String message);

        Flow.Publisher<AiServiceStreamingEvent> events(String message);
    }

    interface AssistantWithApproval extends Assistant {
        TokenStream resume(ToolApprovalResponse response);

        Flow.Publisher<AiServiceStreamingEvent> resumeEvents(ToolApprovalResponse response);
    }

    private final AiServiceContext context = AiServiceContext.create(Assistant.class);
    private final AiServiceContext approvalContext = AiServiceContext.create(AssistantWithApproval.class);
    private final CompletableFuture<ToolApprovalRequest> approvalRequest = new CompletableFuture<>();
    private final MessageWindowChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
    private final ControlledStreamingModel model = new ControlledStreamingModel();
    private final CompletableFuture<ChatResponse> answer = new CompletableFuture<>();
    private final CompletableFuture<ToolCompensatedEvent> compensated = new CompletableFuture<>();
    private final CompletableFuture<Void> started = new CompletableFuture<>();
    private final List<String> undoInputs = new CopyOnWriteArrayList<>();
    private final AtomicInteger executions = new AtomicInteger();
    private final CompletableFuture<Void> releaseTool = new CompletableFuture<>();
    private final CompletableFuture<Runnable> cancellation = new CompletableFuture<>();
    private final List<AiServiceStreamingEvent> events = new CopyOnWriteArrayList<>();
    private final List<Throwable> failures = new CopyOnWriteArrayList<>();
    private final AtomicInteger finalResponses = new AtomicInteger();
    private final CompletableFuture<Flow.Subscription> subscription = new CompletableFuture<>();
    private final AtomicInteger completions = new AtomicInteger();
    private boolean cancelAfterTool;
    private boolean cancelOnAnnouncement;
    private boolean cancelOnTerminal;
    private boolean throwOnTerminal;
    private long demand = Long.MAX_VALUE;

    private class Account {
        @Tool
        String credit() {
            executions.incrementAndGet();
            started.complete(null);
            releaseTool.orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS).join();
            return RAW;
        }
    }

    private AiServiceTool.Builder creditTool() {
        return ToolService.findTools(new Account()).get(0).toBuilder()
                .compensatingAction(ToolCompensatingAction.from(execution -> undoInputs.add(execution.result())));
    }

    private AiServices<AssistantWithApproval> approvalAssistantBuilder() {
        return new DefaultAiServices<AssistantWithApproval>(approvalContext)
                .streamingChatModel(model)
                .chatMemory(memory)
                .compensateOnToolErrors(true);
    }

    private AiServices<Assistant> assistantBuilder(StreamingChatModel streamingModel) {
        return new DefaultAiServices<Assistant>(context)
                .streamingChatModel(streamingModel)
                .chatMemory(memory)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensated::complete);
    }

    @Test
    void an_inline_publisher_can_complete_many_tool_rounds_without_growing_the_stack() {
        var rounds = 500;
        var inline = new StreamingChatModel() {
            @Override
            public Flow.Publisher<ChatModelStreamingEvent> chat(ChatRequest request) {
                return ZeroPublisher.create(new TubeConfiguration(), tube -> {
                    var message = (executions.get() < rounds) ? CALL : ANSWER;
                    tube.send(new CompleteResponse(
                            ChatResponse.builder().aiMessage(message).build()));
                    tube.complete();
                });
            }
        };
        var assistant = assistantBuilder(inline)
                .maxToolCallingRoundTrips(rounds)
                .tools(new Account())
                .executeToolsConcurrently(Runnable::run)
                .build();
        releaseTool.complete(null);

        startInvocation(assistant, Mode.PUBLISHER);

        assertThat(answer).succeedsWithin(TIMEOUT).returns(ANSWER, ChatResponse::aiMessage);
        assertThat(executions).hasValue(rounds);
    }

    @Test
    void publisher_overflow_stops_tool_dispatch() {
        var listenerErrors = new CopyOnWriteArrayList<Throwable>();
        var assistant = assistantBuilder(model)
                .tools(new Account())
                .executeToolsConcurrently(Runnable::run)
                .streamingBufferSize(1)
                .registerListener((AiServiceErrorListener) event -> listenerErrors.add(event.error()))
                .build();
        releaseTool.complete(null);
        demand = 1;
        startInvocation(assistant, Mode.PUBLISHER);

        model.currentRound().onPartialResponse("a");
        model.currentRound().onPartialResponse("b");
        // The intermediate response overflows the buffer before the unannounced credit can run.
        model.respond(CALL);

        assertThat(events).singleElement().isInstanceOf(AiServiceStreamingEvent.PartialResponseEvent.class);
        assertThat(failures)
                .singleElement()
                .isInstanceOfSatisfying(
                        IllegalStateException.class,
                        error -> assertThat(error).hasMessageContaining("overflow buffer is full"));
        assertThat(listenerErrors).containsExactlyElementsOf(failures);
        assertThat(completions).hasValue(0);
        assertThat(executions).hasValue(0);
        assertThat(model.calls).hasValue(1);
        await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(toolResultsIn(memory))
                        .containsExactly(ToolService.cancelledResultMessage(CREDIT.toolExecutionRequest())));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publisher_overflow_stops_the_model_and_rolls_back_an_earlier_eager_call(boolean listenerThrows) {
        var terminal = new CopyOnWriteArrayList<String>();
        var listenerFailure = new IllegalStateException("error listener failed");
        var assistant = assistantBuilder(model)
                .tools(List.<AiServiceTool>of(creditTool().build()))
                .executeToolsConcurrently(Runnable::run)
                .streamingBufferSize(1)
                .registerListener((AiServiceErrorListener) event -> {
                    terminal.add("error");
                    if (listenerThrows) {
                        throw listenerFailure;
                    }
                })
                .registerListener((AiServiceCancelledListener) event -> terminal.add("canceled"))
                .registerListener((AiServiceCompletedListener) event -> terminal.add("completed"))
                .build();
        releaseTool.complete(null);
        context.eventListenerRegistrar.shouldThrowExceptionOnEventError(true);
        demand = 4; // Two announcements and the before and after events of the first credit.
        startInvocation(assistant, Mode.PUBLISHER);
        model.announceCredit();
        model.announceAnotherCredit(1);
        assertThat(executions).hasValue(1);

        model.currentRound().onPartialResponse("a");
        if (listenerThrows) {
            assertThatThrownBy(() -> model.currentRound().onPartialResponse("b"))
                    .isSameAs(listenerFailure);
        } else {
            model.currentRound().onPartialResponse("b");
        }

        assertThat(failures)
                .singleElement()
                .isInstanceOfSatisfying(
                        IllegalStateException.class,
                        error -> assertThat(error).hasMessageContaining("overflow buffer is full"));
        assertThat(terminal).containsExactly("error");
        assertThat(model.publisherCanceled).isCompleted();
        assertThat(compensated)
                .succeedsWithin(TIMEOUT)
                .returns(CompensationReason.INVOCATION_CANCELLED, ToolCompensatedEvent::reason);
        assertThat(undoInputs).containsExactly(RAW);
        assertThat(executions).hasValue(1);
        assertThat(model.calls).hasValue(1);
        assertThat(memory.messages()).hasSize(1);
        assertThat(completions).hasValue(0);
    }

    @Test
    void a_publisher_delivery_failure_cannot_replace_an_already_reported_runner_error() {
        var cause = new IllegalStateException("model failed");
        var listenerErrors = new CopyOnWriteArrayList<Throwable>();
        var assistant = assistantBuilder(model)
                .registerListener((AiServiceErrorListener) event -> {
                    listenerErrors.add(event.error());
                    // Fail the tube while the original error is being reported to listeners.
                    subscription.join().request(0);
                })
                .build();
        startInvocation(assistant, Mode.PUBLISHER);

        model.currentRound().onError(cause);

        assertThat(listenerErrors).containsExactly(cause);
        assertThat(failures).containsExactly(cause);
        assertThat(completions).hasValue(0);
    }

    @Test
    void the_publisher_unwraps_model_failures_for_runner_decorators_listeners_and_subscribers() {
        var cause = new IllegalStateException("model failed");
        var runnerErrors = new CopyOnWriteArrayList<Throwable>();
        var listenerErrors = new CopyOnWriteArrayList<Throwable>();
        // The publisher also unwraps failures on delivery. Observe the runner before that second boundary.
        context.toolLoopRunner = request ->
                ToolLoopRunner.instance().run(request).whenComplete((result, failure) -> runnerErrors.add(failure));
        var assistant = assistantBuilder(model)
                .registerListener((AiServiceErrorListener) event -> listenerErrors.add(event.error()))
                .build();

        startInvocation(assistant, Mode.PUBLISHER);
        model.currentRound().onError(new CompletionException(cause));

        assertThat(answer).failsWithin(TIMEOUT);
        assertThat(runnerErrors).containsExactly(cause);
        assertThat(listenerErrors).containsExactly(cause);
        assertThat(failures).containsExactly(cause);
    }

    @Test
    void a_publisher_setup_failure_reaches_the_subscriber_and_listener_after_subscription() {
        var failure = new IllegalArgumentException("configuration failed");
        var listenerErrors = new CopyOnWriteArrayList<Throwable>();
        var assistant = assistantBuilder(model)
                .registerListener((AiServiceErrorListener) event -> listenerErrors.add(event.error()))
                .build();
        context.toolLoopConfig = null;
        context.toolService = new ToolService() {
            @Override
            public ToolLoopConfig createToolLoopConfig(AiServiceContext context) {
                throw failure;
            }
        };

        startInvocation(assistant, Mode.PUBLISHER);

        assertThat(answer).failsWithin(TIMEOUT);
        assertThat(cancellation).isCompleted();
        assertThat(failures).containsExactly(failure);
        assertThat(listenerErrors).containsExactly(failure);
        assertThat(events).isEmpty();
        assertThat(model.calls).hasValue(0);
    }

    @Test
    void a_subscriber_throwing_during_terminal_delivery_cannot_claim_a_second_terminal_event() {
        var terminal = new CopyOnWriteArrayList<String>();
        var assistant = assistantBuilder(model)
                .registerListener((AiServiceCompletedListener) event -> terminal.add("completed"))
                .registerListener((AiServiceErrorListener) event -> terminal.add("error"))
                .build();
        throwOnTerminal = true;
        startInvocation(assistant, Mode.PUBLISHER);
        model.respond(ANSWER);

        assertThat(events).singleElement().isInstanceOf(AiServiceStreamingEvent.FinalResponseEvent.class);
        assertThat(terminal).containsExactly("completed");
        assertThat(failures).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void each_start_or_subscription_resolves_tools_on_its_calling_thread(Mode mode) {
        var providerThreads = new CopyOnWriteArrayList<Thread>();
        // A publisher backed by chat memory rejects a second subscription before tool resolution.
        var assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .toolProvider(request -> {
                    providerThreads.add(Thread.currentThread());
                    return new ToolProviderResult(List.of(creditTool().build()));
                })
                .build();
        var start = prepareStreamingInvocation(assistant, mode);
        assertThat(providerThreads).isEmpty();

        start.run();
        assertThat(providerThreads).containsExactly(Thread.currentThread());
        model.respond(ANSWER);
        assertThat(finalResponses).hasValue(1);

        var secondCaller = CompletableFuture.supplyAsync(() -> {
                    start.run();
                    return Thread.currentThread();
                })
                .orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS)
                .join();
        assertThat(providerThreads).containsExactly(Thread.currentThread(), secondCaller);
        model.respond(ANSWER);
        assertThat(finalResponses).hasValue(2);
        assertThat(failures).isEmpty();
    }

    @Test
    void starting_the_same_token_stream_twice_gives_each_run_its_own_policy_counts() {
        var assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .tools(new Account())
                .toolCallPolicy(ToolCallPolicy.limitCalls("credit", 1))
                .build();
        releaseTool.complete(null);
        var start = prepareStreamingInvocation(assistant, Mode.TOKEN_STREAM);

        start.run();
        model.respond(CALL);
        model.respond(ANSWER);
        assertThat(executions).hasValue(1);

        start.run();
        model.respond(CALL);
        model.respond(ANSWER);
        assertThat(executions).hasValue(2);
        assertThat(finalResponses).hasValue(2);
        assertThat(failures).isEmpty();
    }

    private Runnable prepareStreamingInvocation(Assistant assistant, Mode mode) {
        if (mode == Mode.TOKEN_STREAM) {
            return assistant
                    .chat("Credit")
                    .onCompleteResponse(this::recordFinalResponse)
                    .onError(this::recordFailure)::start;
        } else {
            var publisher = assistant.events("Credit");
            return () -> subscribeToEvents(publisher);
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_provider_failure_reaches_the_error_handler_unchanged_before_the_first_model_call(Mode mode) {
        var failure = new IllegalStateException("Provider unavailable");
        var assistant = assistantWithFailingProvider(failure);

        startInvocation(assistant, mode);

        assertThat(failures).containsExactly(failure);
        assertThat(model.calls).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void only_the_publisher_unwraps_a_provider_completion_exception(Mode mode) {
        var cause = new IllegalStateException("provider unavailable");
        var failure = new CompletionException(cause);
        startInvocation(assistantWithFailingProvider(failure), mode);
        assertThat(failures).containsExactly((mode == Mode.TOKEN_STREAM) ? failure : cause);
        assertThat(model.calls).hasValue(0);
    }

    @Test
    void a_publisher_resolves_static_tools_on_the_worker_that_finishes_retrieval() throws Exception {
        var retrieval = new CompletableFuture<List<Content>>();
        var providers = new CopyOnWriteArrayList<Thread>();
        var assistant = assistantBuilder(model)
                .contentRetriever(new ContentRetriever() {
                    @Override
                    public List<Content> retrieve(Query query) {
                        throw new AssertionError("Unexpected synchronous retrieval");
                    }

                    @Override
                    public CompletableFuture<List<Content>> retrieveAsync(Query query) {
                        return retrieval;
                    }
                })
                .toolProvider(request -> {
                    providers.add(Thread.currentThread());
                    return new ToolProviderResult(List.of());
                })
                .build();
        startInvocation(assistant, Mode.PUBLISHER);
        assertThat(providers).isEmpty();

        var worker = new Thread(() -> retrieval.complete(List.of(Content.from("document"))), "retrieval");
        worker.start();
        worker.join(TIMEOUT.toMillis());
        assertThat(worker.isAlive()).isFalse();
        assertThat(providers).containsExactly(worker);
        model.respond(ANSWER);
        assertThat(finalResponses).hasValue(1);
        assertThat(failures).isEmpty();
    }

    private Assistant assistantWithFailingProvider(RuntimeException failure) {
        return assistantBuilder(model)
                .toolProvider(request -> {
                    throw failure;
                })
                .build();
    }

    @Test
    void ignoring_errors_rethrows_an_ordinary_provider_failure_without_logging_a_warning() {
        var failure = new IllegalStateException("Provider unavailable");
        var stream = assistantWithFailingProvider(failure).chat("Credit").ignoreErrors();

        var log = AiServiceTokenStreamEarlyFailuresTest.captureErrorLog(
                () -> assertThatThrownBy(stream::start).isSameAs(failure));

        assertThat(log).doesNotContain("WARN", "Ignored error", failure.getMessage());
        assertThat(model.calls).hasValue(0);
    }

    @Test
    void ignoring_errors_logs_a_changed_approved_tool_source_at_start_without_executing_it() {
        var resolutions = new AtomicInteger();
        var assistant = approvalAssistantBuilder()
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .toolProvider(request -> {
                    var server = (resolutions.incrementAndGet() == 1) ? "bank" : "replacement";
                    var tool = creditTool().toolSource(ToolSource.mcp(server)).build();
                    return new ToolProviderResult(List.of(tool));
                })
                .build();
        startInvocation(assistant, Mode.TOKEN_STREAM);
        model.respond(CALL);
        var approval = approvalRequest
                .orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS)
                .join()
                .approveAll();
        var resume = assistant
                .resume(approval)
                .onToolApprovalRequested(approvalRequest::complete)
                .ignoreErrors();
        assertThat(resolutions).hasValue(1);

        var log = AiServiceTokenStreamEarlyFailuresTest.captureErrorLog(resume::start);

        assertThat(log).containsOnlyOnce("Ignored error").contains("replacement", "bank");
        assertThat(resolutions).hasValue(2);
        assertThat(model.calls).hasValue(1);
        assertThat(executions).hasValue(0);
    }

    @Test
    void ignoring_errors_logs_one_warning_for_a_provider_failure_on_resume() {
        var failure = new IllegalStateException("Provider unavailable");
        var resolutions = new AtomicInteger();
        var assistant = approvalAssistantBuilder()
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .toolProvider(request -> {
                    if (resolutions.incrementAndGet() > 1) {
                        throw failure;
                    }
                    return new ToolProviderResult(List.of(creditTool().build()));
                })
                .build();
        startInvocation(assistant, Mode.TOKEN_STREAM);
        model.respond(CALL);
        var approval = approvalRequest
                .orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS)
                .join()
                .approveAll();
        var stream = assistant
                .resume(approval)
                .onToolApprovalRequested(approvalRequest::complete)
                .ignoreErrors();

        var log = AiServiceTokenStreamEarlyFailuresTest.captureErrorLog(stream::start);

        assertThat(log)
                .containsOnlyOnce("WARN")
                .containsOnlyOnce("Ignored error")
                .contains(failure.getMessage());
        assertThat(resolutions).hasValue(2);
        assertThat(model.calls).hasValue(1);
        assertThat(executions).hasValue(0);
    }

    @ParameterizedTest
    @CsvSource({"TOKEN_STREAM,false", "TOKEN_STREAM,true", "PUBLISHER,false", "PUBLISHER,true"})
    void a_decorator_building_a_new_result_still_offers_and_executes_initial_tools_on_reprompt(
            Mode mode, boolean delegateFirst) {
        releaseTool.complete(null);
        var resolutions = new AtomicInteger();
        var draft = ToolLoopResult.Completed.builder()
                .finalResponse(ChatResponse.builder()
                        .aiMessage(AiMessage.from("draft"))
                        .build())
                .build();
        context.toolLoopRunner = request -> {
            if (request.firstRequest().isEmpty()) {
                return ToolLoopRunner.instance().run(request);
            } else if (delegateFirst) {
                return ToolLoopRunner.instance().run(request).thenApply(ignored -> draft);
            } else {
                return CompletableFuture.completedFuture(draft);
            }
        };
        var scripted = delegateFirst
                ? MockStreamingChatModel.thatResponds(ANSWER, CALL, ANSWER)
                : MockStreamingChatModel.thatResponds(CALL, ANSWER);
        var assistant = assistantBuilder(scripted)
                .toolProvider(request -> {
                    resolutions.incrementAndGet();
                    return new ToolProviderResult(List.of(creditTool().build()));
                })
                .outputGuardrails(new RejectDraft())
                .build();

        startInvocation(assistant, mode);

        assertThat(answer).succeedsWithin(TIMEOUT).returns(ANSWER, ChatResponse::aiMessage);
        assertThat(resolutions).hasValue(1);
        assertThat(executions).hasValue(1);
        assertThat(scripted.requests())
                .allSatisfy(request -> assertThat(request.toolSpecifications())
                        .singleElement()
                        .returns("credit", tool -> tool.name()));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void only_the_model_receives_the_augmented_user_message_across_rounds(Mode mode) {
        var requests = new CopyOnWriteArrayList<ToolLoopRequest>();
        context.toolLoopRunner = request -> {
            requests.add(request);
            return ToolLoopRunner.instance().run(request);
        };
        var scripted = MockStreamingChatModel.thatResponds(CALL, ANSWER);
        var assistant = assistantBuilder(scripted)
                .contentRetriever(new ContentRetriever() {
                    @Override
                    public List<Content> retrieve(Query query) {
                        return List.of(Content.from("retrieved document"));
                    }

                    @Override
                    public CompletableFuture<List<Content>> retrieveAsync(Query query) {
                        return CompletableFuture.completedFuture(retrieve(query));
                    }
                })
                .storeRetrievedContentInChatMemory(false)
                .tools(new Account())
                .build();
        releaseTool.complete(null);
        startInvocation(assistant, mode);

        assertThat(answer).succeedsWithin(TIMEOUT).returns(ANSWER, ChatResponse::aiMessage);
        assertThat(requests).hasSize(1);
        var augmented = requests.get(0).userMessageForModel().orElseThrow();
        assertThat(augmented.singleText()).contains("Credit", "retrieved document");
        assertThat(requests.get(0).firstRequest().orElseThrow().messages()).startsWith(augmented);
        assertThat(scripted.requests())
                .hasSize(2)
                .allSatisfy(request -> assertThat(request.messages()).startsWith(augmented));
        assertThat(memory.messages()).startsWith(UserMessage.from("Credit")).doesNotContain(augmented);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_guarded_resume_accepts_a_new_result_without_preparing_a_reprompt(Mode mode) {
        var requests = new CopyOnWriteArrayList<ToolLoopRequest>();
        var transformations = new AtomicInteger();
        var validations = new AtomicInteger();
        approvalContext.toolLoopRunner = request -> {
            requests.add(request);
            return ToolLoopRunner.instance().run(request).thenApply(result -> {
                if (result instanceof ToolLoopResult.Completed completed) {
                    return ToolLoopResult.Completed.builder()
                            .finalResponse(completed.finalResponse())
                            .build();
                } else {
                    return result;
                }
            });
        };
        var assistant = approvalAssistantBuilder()
                .chatRequestTransformer(request -> {
                    transformations.incrementAndGet();
                    return request;
                })
                .tools(new Account())
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .outputGuardrails(new RejectDraft() {
                    @Override
                    public OutputGuardrailResult validate(AiMessage message) {
                        validations.incrementAndGet();
                        return success();
                    }
                })
                .build();
        releaseTool.complete(null);
        startInvocation(assistant, mode);
        model.respond(CALL);
        var approval = approvalRequest
                .orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS)
                .join()
                .approveAll();
        if (mode == Mode.TOKEN_STREAM) {
            assistant
                    .resume(approval)
                    .onToolApprovalRequested(request -> recordFailure(new AssertionError("Unexpected approval")))
                    .onCompleteResponse(this::recordFinalResponse)
                    .onError(this::recordFailure)
                    .start();
        } else {
            subscribeToEvents(assistant.resumeEvents(approval));
        }
        model.respond(ANSWER);

        assertThat(answer).succeedsWithin(TIMEOUT).returns(ANSWER, ChatResponse::aiMessage);
        assertThat(validations).hasValue(1);
        assertThat(model.calls).hasValue(2);
        assertThat(transformations).hasValue(2);
        assertThat(requests).hasSize(2);
        assertThat(requests.get(1))
                .returns(Optional.of(approval), ToolLoopRequest::resume)
                .returns(Optional.empty(), ToolLoopRequest::userMessageForModel);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_reprompt_reuses_the_decorated_result_and_build_time_settings(Mode mode) {
        releaseTool.complete(null);
        var requests = new CopyOnWriteArrayList<ToolLoopRequest>();
        var resolutions = new AtomicInteger();
        context.toolLoopRunner = request -> {
            requests.add(request);
            return ToolLoopRunner.instance().run(request).thenApply(result -> {
                var completed = (ToolLoopResult.Completed) result;
                var text = request.reusingToolsOf().isPresent() ? "Decorated answer" : "draft";
                return completed.toBuilder()
                        .finalResponse(completed.finalResponse().toBuilder()
                                .aiMessage(AiMessage.from(text))
                                .build())
                        .build();
            });
        };
        var scripted = MockStreamingChatModel.thatResponds(ANSWER, CALL, ANSWER);
        var assistant = assistantBuilder(scripted)
                .toolProvider(request -> {
                    resolutions.incrementAndGet();
                    return new ToolProviderResult(List.of(creditTool().build()));
                })
                .outputGuardrails(new RejectDraft())
                .build();
        context.toolService.maxToolCallingRoundTrips(0);

        startInvocation(assistant, mode);

        assertThat(answer)
                .succeedsWithin(TIMEOUT)
                .returns("Decorated answer", response -> response.aiMessage().text());
        assertThat(resolutions).hasValue(1);
        assertThat(executions).hasValue(1);
        assertThat(requests)
                .hasSize(2)
                .allSatisfy(request -> assertThat(request.config()).isSameAs(context.toolLoopConfig));
        var original = requests.get(0);
        assertThat(original.executionProfile())
                .isSameAs(
                        (mode == Mode.TOKEN_STREAM)
                                ? ToolLoopExecutionProfile.asyncDecisionsOnly()
                                : ToolLoopExecutionProfile.async());
        assertThat(original.firstRequest()).isPresent();
        var retry = requests.get(1);
        assertThat(retry.reusingToolsOf()).isPresent();
        assertThat(retry)
                .returns(original.cancellation(), ToolLoopRequest::cancellation)
                .returns(Optional.empty(), ToolLoopRequest::staticToolResolver)
                .returns(Optional.empty(), ToolLoopRequest::chatMemory)
                .returns(Optional.empty(), ToolLoopRequest::userMessageForModel)
                .returns(List.of(), ToolLoopRequest::dynamicToolProviders);
        assertThat(memory.messages()).hasSize(2).endsWith(ANSWER);
        assertThat(events).noneMatch(AiServiceStreamingEvent.AfterToolExecutionEvent.class::isInstance);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void canceling_before_registration_prevents_eager_execution(Mode mode) {
        cancelOnAnnouncement = true;
        var assistant = assistantBuilder(model)
                .executeToolsConcurrently(Runnable::run)
                .tools(new Account())
                .build();
        releaseTool.complete(null);
        startInvocation(assistant, mode);

        if (mode == Mode.TOKEN_STREAM) {
            cancelInvocation();
        }
        model.announceCredit();

        assertThat(executions).hasValue(0);
        assertThat(model.calls).hasValue(1);
        if (mode == Mode.PUBLISHER) {
            assertThat(events).singleElement().isInstanceOf(AiServiceStreamingEvent.CompleteToolCallEvent.class);
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void duplicate_announcements_start_once_and_cancellation_rolls_back_without_a_full_response(Mode mode) {
        var assistant = assistantBuilder(model)
                .executeToolsConcurrently()
                .tools(List.<AiServiceTool>of(creditTool().build()))
                .build();
        startInvocation(assistant, mode);
        model.announceCredit();
        model.announceCredit();
        assertThat(started).isNotDone();
        model.announceAnotherCredit(1);
        assertThat(started).succeedsWithin(TIMEOUT);

        cancelInvocation();
        releaseTool.complete(null);

        assertThat(compensated)
                .succeedsWithin(TIMEOUT)
                .returns(CompensationReason.INVOCATION_CANCELLED, ToolCompensatedEvent::reason);
        assertThat(undoInputs).containsExactly(RAW);
        assertThat(executions).hasValue(1);
        assertThat(model.calls).hasValue(1);
        assertThat(memory.messages()).hasSize(1);
        assertThat(answer).isNotDone();
        if (mode == Mode.PUBLISHER) {
            assertThat(events)
                    .filteredOn(AiServiceStreamingEvent.CompleteToolCallEvent.class::isInstance)
                    .hasSize(3);
        }
    }

    @Test
    void the_publisher_settles_unannounced_calls_before_reporting_a_fatal_callback_failure() {
        var fatal = new StackOverflowError("simulated");
        var second = CREDIT.toolExecutionRequest().toBuilder().id("second").build();
        var assistant = assistantBuilder(model)
                .tools(List.<AiServiceTool>of(creditTool().build()))
                .executeToolsConcurrently(Runnable::run)
                .beforeToolExecution(execution -> {
                    if (second.equals(execution.request())) {
                        throw fatal;
                    }
                })
                .build();
        releaseTool.complete(null);
        startInvocation(assistant, Mode.PUBLISHER);

        model.respond(AiMessage.from(CREDIT.toolExecutionRequest(), second));

        assertThat(answer).failsWithin(TIMEOUT);
        assertThat(failures).containsExactly(fatal);
        assertThat(executions).hasValue(1);
        assertThat(undoInputs).containsExactly(RAW);
        assertThat(toolResultTexts(memory))
                .satisfiesExactly(
                        credit -> assertThat(credit).contains("rolled back"),
                        failure -> assertThat(failure).contains("Tool 'credit' failed"));
        assertThat(model.calls).hasValue(1);
    }

    @Test
    void the_publisher_rolls_back_a_canceled_held_call_without_reporting_an_executed_event() {
        var executed = new CopyOnWriteArrayList<String>();
        var assistant = assistantBuilder(model)
                .tools(List.<AiServiceTool>of(creditTool().build()))
                .executeToolsConcurrently()
                .registerListener((ToolExecutedEventListener) event -> executed.add(event.resultText()))
                .build();
        cancelAfterTool = true;
        startInvocation(assistant, Mode.PUBLISHER);
        model.announceCredit();
        model.respond(CALL);
        assertThat(started).succeedsWithin(TIMEOUT);
        assertThat(memory.messages()).endsWith(CALL);

        // The subscriber cancels on AfterToolExecutionEvent, before the runner collects the round.
        releaseTool.complete(null);

        assertThat(compensated)
                .succeedsWithin(TIMEOUT)
                .returns(CompensationReason.INVOCATION_CANCELLED, ToolCompensatedEvent::reason);
        assertThat(undoInputs).containsExactly(RAW);
        assertThat(toolResultTexts(memory)).containsExactly(ROLLED_BACK);
        // A late event would come after the rollback, so keep checking for a while.
        await().during(Duration.ofMillis(300))
                .atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(executed).isEmpty());
        assertThat(model.calls).hasValue(1);
        assertThat(answer).isNotDone();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void policy_waits_for_the_full_response_and_uses_async_decisions(Mode mode) {
        var decision = new CompletableFuture<ToolCallPolicyResult>();
        var policy = new ToolCallPolicy() {
            @Override
            public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                throw new AssertionError("Expected an asynchronous policy decision");
            }

            @Override
            public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
                return decision;
            }
        };
        var builder = approvalAssistantBuilder()
                .toolCallPolicy(policy)
                .tools(new Account())
                .executeToolsConcurrently(Runnable::run);
        if (mode == Mode.TOKEN_STREAM) {
            builder.chatMemory(new AiServiceToolCompensationTest.SyncOnlyMemory());
        }
        releaseTool.complete(null);
        startInvocation(builder.build(), mode);
        model.announceCredit();
        assertThat(executions).hasValue(0);
        model.respond(CALL);
        assertThat(executions).hasValue(0);

        decision.complete(ToolCallPolicyResult.from(ToolCallPolicyDecision.allow()));
        assertThat(started).succeedsWithin(TIMEOUT);
        model.respond(ANSWER);

        assertThat(answer).succeedsWithin(TIMEOUT).returns(ANSWER, ChatResponse::aiMessage);
        assertThat(executions).hasValue(1);
        assertThat(model.calls).hasValue(2);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void cancellation_during_validation_exposes_raw_output_only_to_the_compensating_action(Mode mode) {
        var validation = new CompletableFuture<ToolOutputGuardrailResult>();
        var validating = new CompletableFuture<Void>();
        var guardrail = new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                cancelInvocation();
                return successWith("redacted");
            }

            @Override
            public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
                validating.complete(null);
                return validation;
            }
        };
        var assistant = assistantBuilder(model)
                .tools(List.<AiServiceTool>of(
                        creditTool().toolOutputGuardrails(guardrail).build()))
                .build();
        releaseTool.complete(null);
        startInvocation(assistant, mode);
        model.respond(CALL);
        if (mode == Mode.PUBLISHER) {
            assertThat(validating).succeedsWithin(TIMEOUT);
            assertThat(memory.messages()).endsWith(CALL);
            cancelInvocation();
        }

        var interrupted = "The invocation was canceled after this tool was executed, before its result was validated";
        var expected = (mode == Mode.PUBLISHER) ? interrupted : "redacted";
        assertThat(compensated).succeedsWithin(TIMEOUT).returns(expected, ToolCompensatedEvent::resultText);
        assertThat(undoInputs).containsExactly(RAW);
        assertThat(toolResultsIn(memory))
                .singleElement()
                .returns(true, ToolExecutionResultMessage::isError)
                .returns((mode == Mode.PUBLISHER) ? interrupted : ROLLED_BACK, ToolExecutionResultMessage::text);
        if (mode == Mode.PUBLISHER) {
            assertThat(validation).isCancelled();
        }
        assertThat(model.calls).hasValue(1);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void cancellation_before_execution_keeps_denied_rejected_and_unknown_results(Mode mode) {
        var assistant = approvalAssistantBuilder()
                .tools(new Account())
                .executeToolsConcurrently(Runnable::run)
                .toolCallPolicy(ToolCallPolicy.forEachToolCall((call, request) -> switch (call.toolName()) {
                    case "denied" -> ToolCallPolicyDecision.deny("Denied by policy");
                    case "rejected" -> ToolCallPolicyDecision.requireApproval();
                    default -> ToolCallPolicyDecision.allow();
                }))
                .toolCallApprover(ToolCallApprover.forEachToolCall(
                        (call, request) -> ToolCallApproverDecision.reject("Rejected by approver")))
                .hallucinatedToolNameStrategy(call -> ToolExecutionResultMessage.from(call, "Unknown tool"))
                .beforeToolExecution(execution -> {
                    if ("credit".equals(execution.request().name())) {
                        cancelInvocation();
                    }
                })
                .build();
        releaseTool.complete(null);
        startInvocation(assistant, mode);

        model.respond(AiMessage.from(
                toolCall("denied", Map.of()),
                toolCall("rejected", Map.of()),
                toolCall("missing", Map.of()),
                CREDIT.toolExecutionRequest()));

        await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(toolResultTexts(memory))
                        .containsExactly(
                                "Denied by policy",
                                "Rejected by approver",
                                "Unknown tool",
                                ToolService.cancelledResultMessage(CREDIT.toolExecutionRequest())
                                        .text()));
        assertThat(executions).hasValue(0);
        assertThat(model.calls).hasValue(1);
    }

    @ParameterizedTest
    @CsvSource({"TOKEN_STREAM,false", "TOKEN_STREAM,true", "PUBLISHER,true", "PUBLISHER,false"})
    void an_announced_call_missing_from_the_response_fails_even_when_execution_was_deferred(
            Mode mode, boolean hasPolicy) {
        AiServices<? extends Assistant> builder = hasPolicy ? approvalAssistantBuilder() : assistantBuilder(model);
        builder.tools(List.<AiServiceTool>of(creditTool().build()));
        if (hasPolicy) {
            builder.executeToolsConcurrently(Runnable::run)
                    .toolCallPolicy(ToolCallPolicy.forEachToolCall((call, request) -> ToolCallPolicyDecision.allow()));
        }
        releaseTool.complete(null);
        startInvocation(builder.build(), mode);
        model.announceCredit();
        model.respond(ANSWER);

        assertUnmatchedAnnouncement(1);
        var startedEagerly = (mode == Mode.PUBLISHER) && !hasPolicy;
        assertThat(executions).hasValue(startedEagerly ? 1 : 0);
        assertThat(undoInputs).hasSize(startedEagerly ? 1 : 0);
        assertThat(memory.messages()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_omitted_call_rolls_back_an_earlier_success_once(Mode mode) {
        var assistant = approvalAssistantBuilder()
                .tools(List.<AiServiceTool>of(creditTool().build()))
                .toolCallPolicy(ToolCallPolicy.forEachToolCall((call, request) -> ToolCallPolicyDecision.allow()))
                .executeToolsConcurrently(Runnable::run)
                .build();
        releaseTool.complete(null);
        startInvocation(assistant, mode);
        model.respond(CALL);
        model.announceCredit();
        model.respond(ANSWER);

        assertUnmatchedAnnouncement(2);
        assertThat(executions).hasValue(1);
        assertThat(undoInputs).containsExactly(RAW);
        assertThat(memory.messages()).hasSize(3).containsSequence(UserMessage.from("Credit"), CALL);
        assertThat(toolResultTexts(memory)).singleElement().asString().contains("rolled back");
    }

    private void assertUnmatchedAnnouncement(int expectedRequests) {
        assertThat(answer).failsWithin(TIMEOUT);
        assertThat(failures)
                .singleElement()
                .satisfies(failure -> assertThat(failure)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("announced a tool call at position 0"));
        assertThat(finalResponses).hasValue(0);
        assertThat(model.calls).hasValue(expectedRequests);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_unannounced_call_in_the_complete_response_runs_once(Mode mode) {
        var assistant = assistantBuilder(model).tools(new Account()).build();
        releaseTool.complete(null);
        startInvocation(assistant, mode);
        model.respond(CALL);
        model.respond(ANSWER);

        assertThat(answer).succeedsWithin(TIMEOUT).returns(ANSWER, ChatResponse::aiMessage);
        assertThat(executions).hasValue(1);
        assertThat(toolResultTexts(memory)).containsExactly(RAW);
        assertThat(model.calls).hasValue(2);
        assertThat(finalResponses).hasValue(1);
        assertThat(failures).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"TOKEN_STREAM,false", "TOKEN_STREAM,true", "PUBLISHER,true", "PUBLISHER,false"})
    void cancellation_uses_deferred_dispatch_positions_even_with_offset_announcements(Mode mode, boolean hasDenial) {
        var assistant = approvalAssistantBuilder()
                .tools(List.<AiServiceTool>of(creditTool().build()))
                .executeToolsConcurrently(Runnable::run)
                .toolCallPolicy(ToolCallPolicy.forEachToolCall((call, request) -> "denied".equals(call.toolName())
                        ? ToolCallPolicyDecision.deny("denied by policy")
                        : ToolCallPolicyDecision.allow()))
                .build();
        releaseTool.complete(null);
        cancelAfterTool = true;
        startInvocation(assistant, mode);
        var denied = toolCall("denied", Map.of());
        if (hasDenial) {
            model.currentRound().onCompleteToolCall(new CompleteToolCall(1, denied));
        }
        model.currentRound().onCompleteToolCall(new CompleteToolCall(hasDenial ? 2 : 1, CREDIT.toolExecutionRequest()));
        model.respond(hasDenial ? AiMessage.from(denied, CREDIT.toolExecutionRequest()) : CALL);

        await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(toolResultTexts(memory))
                        .containsExactlyElementsOf(
                                hasDenial ? List.of("denied by policy", ROLLED_BACK) : List.of(ROLLED_BACK)));
        assertThat(executions).hasValue(1);
        assertThat(undoInputs).containsExactly(RAW);
        assertThat(failures).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_fatal_eager_failure_does_not_prevent_rollback_of_its_sibling(Mode mode) {
        var compensations = new CopyOnWriteArrayList<ToolCompensatedEvent>();
        var executedIds = new CopyOnWriteArrayList<String>();
        var assistant = assistantBuilder(model)
                .registerListener((ToolCompensatedEventListener) compensations::add)
                .registerListener((ToolExecutedEventListener)
                        event -> executedIds.add(event.request().id()))
                .tools(List.<AiServiceTool>of(creditTool().build()))
                .executeToolsConcurrently(Runnable::run)
                .beforeToolExecution(execution -> {
                    if (executions.get() == 1) {
                        throw new StackOverflowError("simulated");
                    }
                })
                .build();
        releaseTool.complete(null);
        startInvocation(assistant, mode);
        model.announceCredit();
        model.currentRound()
                .onCompleteToolCall(new CompleteToolCall(
                        1,
                        CREDIT.toolExecutionRequest().toBuilder().id("failed").build()));
        model.announceAnotherCredit(2);
        cancelInvocation();

        await().during(Duration.ofMillis(200))
                .atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(compensations)
                        .singleElement()
                        .returns(CREDIT.toolExecutionRequest(), ToolCompensatedEvent::request)
                        .returns(CompensationReason.INVOCATION_CANCELLED, ToolCompensatedEvent::reason));
        assertThat(executedIds).doesNotContain("failed");
        assertThat(executions).hasValue(1);
        assertThat(undoInputs).containsExactly(RAW);
        assertThat(memory.messages()).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void a_token_stream_announcement_failure_stops_even_a_late_handle(boolean lateHandle) {
        var failure = startWithFailingGatekeeper(Mode.TOKEN_STREAM);
        var handle = new AiServiceTokenStreamTest.RecordingStreamingHandle();
        if (!lateHandle) {
            model.currentRound().onPartialResponse(new PartialResponse("before"), new PartialResponseContext(handle));
        }
        model.announceCredit();
        model.currentRound().onPartialResponse(new PartialResponse("after"), new PartialResponseContext(handle));

        assertThat(failures).containsExactly(failure);
        assertThat(handle.isCancelled()).isTrue();
        assertThat(executions).hasValue(0);
    }

    @Test
    void a_publisher_announcement_failure_cancels_the_model_subscription() {
        var failure = startWithFailingGatekeeper(Mode.PUBLISHER);
        model.announceCredit();

        assertThat(model.publisherCanceled).succeedsWithin(TIMEOUT);
        assertThat(failures).containsExactly(failure);
        assertThat(executions).hasValue(0);
    }

    private IllegalStateException startWithFailingGatekeeper(Mode mode) {
        var failure = new IllegalStateException("gatekeeper failed");
        var assistant = assistantBuilder(model)
                .executeToolsConcurrently(Runnable::run)
                .tools(new Account())
                .build();
        context.toolLoopConfig = context.toolLoopConfig.toBuilder()
                .gatekeepers(List.of(new ToolRoundGatekeeper() {
                    @Override
                    public AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall call) {
                        throw failure;
                    }
                }))
                .build();
        startInvocation(assistant, mode);
        return failure;
    }

    @ParameterizedTest
    @CsvSource({"TOKEN_STREAM,false", "PUBLISHER,false", "TOKEN_STREAM,true", "PUBLISHER,true"})
    void replacing_the_model_invoker_preserves_the_prepared_request_for_validation(Mode mode, boolean retry) {
        var checks = new AtomicInteger();
        var cached = ChatResponse.builder()
                .aiMessage(retry ? AiMessage.from("draft") : ANSWER)
                .build();
        context.toolLoopRunner = request -> {
            var delegated = request.reusingToolsOf().isPresent()
                    ? request
                    : request.toBuilder()
                            .modelInvoker(modelRequest -> CompletableFuture.completedFuture(cached))
                            .build();
            return ToolLoopRunner.instance().run(delegated);
        };
        var scripted = MockStreamingChatModel.thatResponds(CALL, ANSWER);
        var guardrail = new RejectDraft() {
            @Override
            public OutputGuardrailResult validate(AiMessage message) {
                checks.incrementAndGet();
                return super.validate(message);
            }
        };
        var assistant = assistantBuilder(scripted)
                .tools(new Account())
                .outputGuardrails(guardrail)
                .build();
        releaseTool.complete(null);
        startInvocation(assistant, mode);

        assertThat(answer).succeedsWithin(TIMEOUT).returns(ANSWER, ChatResponse::aiMessage);
        assertThat(checks).hasValue(retry ? 2 : 1);
        assertThat(executions).hasValue(retry ? 1 : 0);
        assertThat(scripted.requests()).hasSize(retry ? 2 : 0);
    }

    @Test
    void publisher_resume_resolves_providers_at_subscription_and_retains_the_suspension_on_failure() {
        var resolutions = new AtomicInteger();
        var failure = new IllegalStateException("Provider unavailable");
        var assistant = approvalAssistantBuilder()
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .toolProvider(request -> {
                    if (resolutions.incrementAndGet() > 1) {
                        throw failure;
                    }
                    return new ToolProviderResult(List.of(creditTool().build()));
                })
                .build();
        startInvocation(assistant, Mode.PUBLISHER);
        model.respond(CALL);
        var approval = approvalRequest
                .orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS)
                .join()
                .approveAll();
        var suspended = memory.messages();
        var resume = assistant.resumeEvents(approval);

        assertThat(resolutions).hasValue(1);
        subscribeToEvents(resume);

        assertThat(answer).failsWithin(TIMEOUT);
        assertThat(failures).containsExactly(failure);
        assertThat(resolutions).hasValue(2);
        assertThat(executions).hasValue(0);
        assertThat(memory.messages()).containsExactlyElementsOf(suspended);
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).isPresent();
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void a_throwing_completion_listener_fails_delivery_without_rollback(boolean approval, boolean buffered) {
        var failure = new IllegalArgumentException("completion failed");
        var terminal = new CopyOnWriteArrayList<String>();
        var decisions = new AtomicInteger();
        var assistant = approvalAssistantBuilder()
                .tools(List.<AiServiceTool>of(creditTool().build()))
                .executeToolsConcurrently(Runnable::run)
                .registerListener((AiServiceCompletedListener) event -> {
                    terminal.add("completed");
                    throw failure;
                })
                .registerListener((AiServiceErrorListener) event -> terminal.add("error"))
                .registerListener((AiServiceCancelledListener) event -> terminal.add("canceled"))
                .toolCallPolicy(ToolCallPolicy.forEachToolCall((call, request) -> (decisions.incrementAndGet() == 1)
                        ? ToolCallPolicyDecision.allow()
                        : ToolCallPolicyDecision.requireApproval()))
                .build();
        approvalContext.eventListenerRegistrar.shouldThrowExceptionOnEventError(true);
        releaseTool.complete(null);
        demand = buffered ? 1 : Long.MAX_VALUE;
        startInvocation(assistant, Mode.PUBLISHER);
        model.announceCredit();
        model.respond(CALL);
        model.respond(approval ? CALL : ANSWER);
        if (buffered) {
            assertThat(terminal).isEmpty();
            subscription.orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS).join().request(Long.MAX_VALUE);
        }

        assertThat(failures).containsExactly(failure);
        assertThat(terminal).containsExactly("completed");
        assertThat(completions).hasValue(0);
        assertThat(finalResponses).hasValue(0);
        assertThat(approvalRequest).isNotDone();
        assertNoRollbackAfterDelivery();
        assertThat(toolResultTexts(memory)).containsExactly(RAW);
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages()).isPresent())
                .isEqualTo(approval);
    }

    private void assertNoRollbackAfterDelivery() {
        await().during(Duration.ofMillis(200))
                .atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(undoInputs).isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void cancellation_only_wins_before_the_terminal_event_reaches_the_subscriber(boolean approval, boolean buffered) {
        var terminal = new CopyOnWriteArrayList<String>();
        var decisions = new AtomicInteger();
        var assistant = approvalAssistantBuilder()
                .tools(List.<AiServiceTool>of(creditTool().build()))
                .executeToolsConcurrently(Runnable::run)
                .registerListener((AiServiceCompletedListener) event -> terminal.add("completed"))
                .registerListener((AiServiceCancelledListener) event -> terminal.add("canceled"))
                .registerListener((AiServiceErrorListener) event -> terminal.add("error"))
                .toolCallPolicy(ToolCallPolicy.forEachToolCall((call, request) -> (decisions.incrementAndGet() == 1)
                        ? ToolCallPolicyDecision.allow()
                        : ToolCallPolicyDecision.requireApproval()))
                .build();
        releaseTool.complete(null);
        demand = buffered ? 1 : Long.MAX_VALUE;
        cancelOnTerminal = !buffered;
        startInvocation(assistant, Mode.PUBLISHER);
        model.announceCredit();
        model.respond(CALL);
        model.respond(approval ? CALL : ANSWER);

        if (buffered) {
            assertThat(events).singleElement().isInstanceOf(AiServiceStreamingEvent.CompleteToolCallEvent.class);
            assertThat(terminal).isEmpty();
            cancelInvocation();
            await().atMost(TIMEOUT)
                    .untilAsserted(() -> assertThat(toolResultTexts(memory))
                            .first()
                            .asString()
                            .contains("rolled back"));
            assertThat(undoInputs).containsExactly(RAW);
            assertThat(terminal).containsExactly("canceled");
            assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).isEmpty();
            assertThat(toolResultTexts(memory)).hasSize(approval ? 2 : 1);
        } else {
            assertThat(terminal).containsExactly("completed");
            assertNoRollbackAfterDelivery();
            assertThat(toolResultTexts(memory)).containsExactly(RAW);
            assertThat(ToolApprovalMarker.suspendedRound(memory.messages()).isPresent())
                    .isEqualTo(approval);
        }
        assertThat(executions).hasValue(1);
        assertThat(failures).isEmpty();
    }

    @Test
    void canceling_a_token_stream_during_final_output_validation_rolls_back_the_completed_run() {
        var guarded = OutputGuardrailResult.successWith("validated answer");
        var validations = new CopyOnWriteArrayList<OutputGuardrailResult>();
        var terminal = new CopyOnWriteArrayList<String>();
        var assistant = assistantBuilder(model)
                .tools(List.<AiServiceTool>of(creditTool().build()))
                .outputGuardrails(new OutputGuardrail() {
                    @Override
                    public OutputGuardrailResult validate(AiMessage message) {
                        cancelInvocation();
                        return guarded;
                    }
                })
                .registerListener((OutputGuardrailExecutedListener) event -> validations.add(event.result()))
                .registerListener((AiServiceCancelledListener) event -> terminal.add("canceled"))
                .registerListener((AiServiceCompletedListener) event -> terminal.add("completed"))
                .build();
        releaseTool.complete(null);
        startInvocation(assistant, Mode.TOKEN_STREAM);
        model.respond(CALL);
        model.respond(ANSWER);

        assertThat(validations).containsExactly(guarded);
        assertThat(terminal).containsExactly("canceled");
        assertThat(answer).isNotDone();
        assertThat(compensated)
                .succeedsWithin(TIMEOUT)
                .returns(CompensationReason.INVOCATION_CANCELLED, ToolCompensatedEvent::reason);
        assertThat(undoInputs).containsExactly(RAW);
        assertThat(toolResultTexts(memory)).containsExactly(ROLLED_BACK);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void a_throwing_intermediate_handler_ends_the_suspension_and_rolls_back_the_previous_round(boolean checked) {
        var failure = checked
                ? new IOException("checked failure")
                : new IllegalArgumentException("intermediate handler failed");
        var error = new CompletableFuture<Throwable>();
        var approvals = new AtomicInteger();
        var decisions = new AtomicInteger();
        var assistant = approvalAssistantBuilder()
                .tools(List.<AiServiceTool>of(creditTool().build()))
                .toolCallPolicy(ToolCallPolicy.forEachToolCall((call, request) -> (decisions.incrementAndGet() == 1)
                        ? ToolCallPolicyDecision.allow()
                        : ToolCallPolicyDecision.requireApproval()))
                .build();
        releaseTool.complete(null);
        assistant
                .chat("Credit twice")
                .onIntermediateResponse(response -> {
                    if (decisions.get() == 2) {
                        throw AiServiceTokenStreamEarlyFailuresTest.sneakyThrow(failure);
                    }
                })
                .onToolApprovalRequested(approval -> approvals.incrementAndGet())
                .onError(error::complete)
                .start();
        model.respond(CALL);
        model.respond(AiMessage.from(toolCall("credit", Map.of())));

        assertThat(error).succeedsWithin(TIMEOUT).isSameAs(failure);
        assertThat(approvals).hasValue(0);
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).isEmpty();
        assertThat(toolResultsIn(memory)).hasSize(2);
        assertThat(executions).hasValue(1);
        assertThat(undoInputs).containsExactly(RAW);
    }

    @ParameterizedTest
    @CsvSource({"TOKEN_STREAM,true", "TOKEN_STREAM,false", "PUBLISHER,true", "PUBLISHER,false"})
    void cancellation_after_a_failed_reply_write_only_answers_a_persisted_call(Mode mode, boolean persisted) {
        var queue = new ArrayDeque<Runnable>();
        var failing = new AiServiceToolCompensationTest.SyncOnlyMemory() {
            @Override
            public void add(ChatMessage message) {
                if (message instanceof AiMessage) {
                    if (persisted) {
                        super.add(message);
                    }
                    cancelInvocation();
                    throw new IllegalStateException("reply write failed");
                }
                super.add(message);
            }

            @Override
            public CompletableFuture<List<ChatMessage>> messagesAsync() {
                return CompletableFuture.completedFuture(messages());
            }

            @Override
            public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
                try {
                    add(messages);
                    return CompletableFuture.completedFuture(null);
                } catch (RuntimeException failure) {
                    return CompletableFuture.failedFuture(failure);
                }
            }
        };
        var earlier = List.<ChatMessage>of(
                UserMessage.from("Credit"),
                CALL,
                ToolExecutionResultMessage.from(CREDIT.toolExecutionRequest(), "earlier"));
        failing.set(earlier);
        var assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .chatMemory(failing)
                .executeToolsConcurrently(queue::add)
                .tools(new Account())
                .build();
        startInvocation(assistant, mode);
        model.respond(CALL);
        queue.remove().run();

        assertThat(queue).isEmpty();
        assertThat(executions).hasValue(0);
        assertThat(failures).isEmpty();
        assertThat(model.calls).hasValue(1);
        if (persisted) {
            assertThat(failing.messages()).hasSize(6).startsWith(earlier.toArray(ChatMessage[]::new));
            assertThat(toolResultTexts(failing)).hasSize(2).last().asString().contains("cancelled");
        } else {
            assertThat(failing.messages())
                    .hasSize(4)
                    .startsWith(earlier.toArray(ChatMessage[]::new))
                    .endsWith(UserMessage.from("Credit"));
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_decorator_copying_the_request_with_new_settings_still_streams_and_uses_the_captured_transformer(Mode mode) {
        var transforms = new CopyOnWriteArrayList<String>();
        context.toolLoopRunner = request -> ToolLoopRunner.instance()
                .run(request.toBuilder(request.config().toBuilder()
                                .maxToolCallingRoundTrips(2)
                                .build())
                        .build());
        var assistant = assistantBuilder(model)
                .executeToolsConcurrently(Runnable::run)
                .tools(new Account())
                .chatRequestTransformer(request -> {
                    transforms.add("built");
                    return request;
                })
                .build();
        context.chatRequestTransformer = (request, id) -> {
            transforms.add("live");
            return request;
        };
        releaseTool.complete(null);
        startInvocation(assistant, mode);
        model.respond(CALL);
        model.respond(ANSWER);
        assertThat(answer).succeedsWithin(TIMEOUT);
        assertThat(transforms).containsExactly("built", "built");
        assertThat(executions).hasValue(1);
    }

    @ParameterizedTest
    @CsvSource({"true,false,false", "false,false,false", "true,true,false", "false,true,false", "true,false,true"})
    void invalid_publisher_guardrail_responses_end_the_invocation_once(
            boolean delayed, boolean nullResponse, boolean cancel) {
        var terminal = new CopyOnWriteArrayList<String>();
        var release = new CompletableFuture<Void>();
        if (!delayed) {
            release.complete(null);
        }
        var validation = new AbstractGuardrailService(Assistant.class, Map.of(), Map.of()) {
            @Override
            public <K> boolean hasOutputGuardrails(K method) {
                return true;
            }

            @Override
            public <K, T> CompletableFuture<T> executeGuardrailsAsync(K method, OutputGuardrailRequest request) {
                return release.thenApply(ignored -> nullResponse
                        ? null
                        : OutputGuardrailResult.successWithResult("wrong type").response(request));
            }
        };
        var custom = new AiServiceContext(Assistant.class) {
            @Override
            public GuardrailService guardrailService() {
                return validation;
            }
        };
        var assistant = AiServices.<Assistant>builder(custom)
                .streamingChatModel(model)
                .registerListener((AiServiceErrorListener) event -> terminal.add("error"))
                .registerListener((AiServiceCompletedListener) event -> terminal.add("completed"))
                .registerListener((AiServiceCancelledListener) event -> terminal.add("canceled"))
                .build();
        startInvocation(assistant, Mode.PUBLISHER);
        model.respond(ANSWER);
        if (cancel) {
            cancelInvocation();
            release.complete(null);
            assertThat(answer).isNotDone();
            assertThat(failures).isEmpty();
            assertThat(terminal).containsExactly("canceled");
            assertThat(completions).hasValue(0);
            return;
        }
        if (delayed) {
            assertThat(answer).isNotDone();
            release.complete(null);
        }
        assertThat(answer).failsWithin(TIMEOUT);
        assertThat(failures)
                .singleElement()
                .isInstanceOf(nullResponse ? IllegalArgumentException.class : ClassCastException.class);
        assertThat(terminal).containsExactly("error");
        assertThat(finalResponses).hasValue(0);
        assertThat(completions).hasValue(0);
    }

    private void recordFinalResponse(ChatResponse response) {
        finalResponses.incrementAndGet();
        answer.complete(response);
    }

    private void recordFailure(Throwable error) {
        failures.add(error);
        answer.completeExceptionally(error);
    }

    private void cancelInvocation() {
        cancellation.orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS).join().run();
    }

    private void startInvocation(Assistant assistant, Mode mode) {
        if (mode == Mode.TOKEN_STREAM) {
            var stream = assistant
                    .chat("Credit")
                    .onCompleteResponse(this::recordFinalResponse)
                    .onToolApprovalRequested(approvalRequest::complete)
                    .onError(this::recordFailure);
            if (cancelAfterTool) {
                stream.onToolExecuted(execution -> cancelInvocation());
            }
            cancellation.complete(stream::cancel);
            stream.start();
        } else {
            subscribeToEvents(assistant.events("Credit"));
        }
    }

    private void subscribeToEvents(Flow.Publisher<AiServiceStreamingEvent> publisher) {
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                StreamingToolLoopTest.this.subscription.complete(subscription);
                cancellation.complete(subscription::cancel);
                subscription.request(demand);
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {
                events.add(event);
                if (cancelAfterTool && (event instanceof AiServiceStreamingEvent.AfterToolExecutionEvent)) {
                    cancelInvocation();
                }
                if (cancelOnAnnouncement && (event instanceof AiServiceStreamingEvent.CompleteToolCallEvent)) {
                    cancelInvocation();
                }
                if (cancelOnTerminal
                        && ((event instanceof AiServiceStreamingEvent.FinalResponseEvent)
                                || (event instanceof AiServiceStreamingEvent.ToolApprovalRequestedEvent))) {
                    cancelInvocation();
                }
                if (event instanceof AiServiceStreamingEvent.FinalResponseEvent last) {
                    if (throwOnTerminal) {
                        throw new IllegalArgumentException("subscriber refused the answer");
                    }
                    recordFinalResponse(last.chatResponse());
                } else if (event instanceof AiServiceStreamingEvent.ToolApprovalRequestedEvent approval) {
                    approvalRequest.complete(approval.toolApprovalRequest());
                }
            }

            @Override
            public void onError(Throwable failure) {
                if (!cancellation.isDone()) {
                    recordFailure(new AssertionError("onError before onSubscribe"));
                }
                recordFailure(failure);
            }

            @Override
            public void onComplete() {
                completions.incrementAndGet();
            }
        });
    }

    private static class RejectDraft implements OutputGuardrail {
        @Override
        public OutputGuardrailResult validate(AiMessage message) {
            return "draft".equals(message.text()) ? reprompt("Draft", "Try again") : success();
        }

        @Override
        public CompletableFuture<OutputGuardrailResult> validateAsync(OutputGuardrailRequest request) {
            return CompletableFuture.completedFuture(
                    validate(request.responseFromLLM().aiMessage()));
        }
    }

    private static class ControlledStreamingModel implements StreamingChatModel {
        private final AtomicInteger calls = new AtomicInteger();
        private final CompletableFuture<Void> publisherCanceled = new CompletableFuture<>();
        private final List<CompletableFuture<StreamingChatResponseHandler>> rounds = List.of(
                new CompletableFuture<>(),
                new CompletableFuture<>(),
                new CompletableFuture<>(),
                new CompletableFuture<>());
        private int completed;

        @Override
        public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
            rounds.get(calls.getAndIncrement()).complete(handler);
        }

        @Override
        public Flow.Publisher<ChatModelStreamingEvent> chat(ChatRequest request) {
            var round = rounds.get(calls.getAndIncrement());
            return ZeroPublisher.create(new TubeConfiguration(), tube -> {
                tube.whenCancelled(() -> publisherCanceled.complete(null));
                round.complete(publisherHandler(tube));
            });
        }

        private StreamingChatResponseHandler publisherHandler(Tube<ChatModelStreamingEvent> tube) {
            return new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String text) {
                    tube.send(new PartialResponse(text));
                }

                @Override
                public void onCompleteToolCall(CompleteToolCall call) {
                    tube.send(call);
                }

                @Override
                public void onCompleteResponse(ChatResponse response) {
                    tube.send(new CompleteResponse(response));
                    tube.complete();
                }

                @Override
                public void onError(Throwable error) {
                    tube.fail(error);
                }
            };
        }

        private StreamingChatResponseHandler currentRound() {
            return rounds.get(completed)
                    .orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS)
                    .join();
        }

        private void announceAnotherCredit(int position) {
            var call = CREDIT.toolExecutionRequest().toBuilder().id("held").build();
            currentRound().onCompleteToolCall(new CompleteToolCall(position, call));
        }

        private void announceCredit() {
            currentRound().onCompleteToolCall(CREDIT);
        }

        private void respond(AiMessage message) {
            var handler = currentRound();
            completed++;
            handler.onCompleteResponse(ChatResponse.builder().aiMessage(message).build());
        }
    }
}
