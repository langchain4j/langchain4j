package dev.langchain4j.service;

import static dev.langchain4j.service.ToolResultsInMemory.toolResultsIn;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.guardrail.config.OutputGuardrailsConfig;
import dev.langchain4j.invocation.CapturedContextSupport;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.observability.api.listener.AiServiceCompletedListener;
import dev.langchain4j.observability.api.listener.AiServiceErrorListener;
import dev.langchain4j.observability.api.listener.AiServiceRequestIssuedListener;
import dev.langchain4j.observability.api.listener.AiServiceResponseReceivedListener;
import dev.langchain4j.observability.api.listener.ToolCompensatedEventListener;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.service.guardrail.AbstractGuardrailService;
import dev.langchain4j.service.guardrail.GuardrailService;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.loop.ToolLoopRunner;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import dev.langchain4j.spi.CapturedContext;
import dev.langchain4j.spi.ExecutorProvider;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

// Replaces the process-wide ExecutorProvider in some tests, which @Isolated keeps other classes from seeing.
@Isolated
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TokenStreamDeliveryTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final UserMessage USER = UserMessage.from("Credit");
    private static final ToolExecutionRequest CREDIT = ToolExecutionRequest.builder()
            .name("credit")
            .id("1")
            .arguments("{}")
            .build();
    private static final ToolExecutionRequest HELD =
            CREDIT.toBuilder().id("held").build();
    private static final ChatResponse TWO_CALLS =
            ChatResponse.builder().aiMessage(AiMessage.from(CREDIT, HELD)).build();
    private static final ChatResponse CALL =
            ChatResponse.builder().aiMessage(AiMessage.from(CREDIT)).build();
    private static final ChatResponse ANSWER =
            ChatResponse.builder().aiMessage(AiMessage.from("done")).build();

    interface Assistant {
        TokenStream chat(String message);
    }

    private final InvocationContext invocation = InvocationContext.builder()
            .chatMemoryId("default")
            .userMessage(USER)
            .build();
    private final AiServiceTokenStreamTest.HandDrivenStreamingChatModel model =
            new AiServiceTokenStreamTest.HandDrivenStreamingChatModel();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> new Thread(task, "processor"));
    private final ExecutorService modelWorker = Executors.newSingleThreadExecutor(task -> new Thread(task, "model"));
    private final Executor modelHandoff = task -> CompletableFuture.runAsync(task, modelWorker)
            .orTimeout(TIMEOUT.toSeconds(), SECONDS)
            .join();
    private final List<String> toolThreads = new CopyOnWriteArrayList<>();
    private final Executor handoff = task -> CompletableFuture.runAsync(task, worker)
            .orTimeout(TIMEOUT.toSeconds(), SECONDS)
            .join();
    private final ArrayDeque<Runnable> queued = new ArrayDeque<>();
    private final ExecutorProvider previousProvider = ExecutorProvider.get();
    private final AtomicInteger contextDepth = new AtomicInteger();
    private final List<Integer> toolDepths = new CopyOnWriteArrayList<>();
    private final List<Integer> undoDepths = new CopyOnWriteArrayList<>();
    private final List<String> undos = new CopyOnWriteArrayList<>();
    private final List<Throwable> errors = new CopyOnWriteArrayList<>();
    private final List<Throwable> listenerErrors = new CopyOnWriteArrayList<>();
    private final List<ToolExecutedEvent> executed = new CopyOnWriteArrayList<>();
    private final AtomicInteger entries = new AtomicInteger();
    private final AtomicInteger processorSubmissions = new AtomicInteger();
    private final CompletableFuture<ChatResponse> answer = new CompletableFuture<>();
    private final CompletableFuture<String> errorThread = new CompletableFuture<>();
    private final AiServiceToolCompensationTest.SyncOnlyMemory memory =
            new AiServiceToolCompensationTest.SyncOnlyMemory();
    private final IllegalArgumentException toolFailure = new IllegalArgumentException("withdrawal failed");
    private final AiServiceContext context = createServiceContext();

    private class Account {
        @Tool
        String withdraw() {
            throw toolFailure;
        }

        @Tool
        String credit() {
            toolDepths.add(contextDepth.get());
            toolThreads.add(Thread.currentThread().getName());
            entries.incrementAndGet();
            return "credited";
        }

        @CompensateFor("credit")
        void undoCredit() {
            undoDepths.add(contextDepth.get());
            undos.add(Thread.currentThread().getName());
        }
    }

    private AiServiceContext createServiceContext() {
        var context = AiServiceContext.create(Assistant.class);
        context.streamingChatModel = model;
        context.toolService.tools(List.of(new Account()));
        context.toolService.compensateOnToolErrors(true);
        context.eventListenerRegistrar.register((ToolExecutedEventListener) executed::add);
        context.eventListenerRegistrar.register((AiServiceErrorListener) event -> listenerErrors.add(event.error()));
        context.initChatMemories(memory);
        memory.add(USER);
        return context;
    }

    @AfterEach
    void stopWorker() {
        ExecutorProvider.set(previousProvider);
        worker.shutdownNow();
        modelWorker.shutdownNow();
    }

    private TokenStream createFrameworkStream(Executor processor, Executor toolExecutor) throws NoSuchMethodException {
        var invocation =
                CapturedContextSupport.captureInto(this.invocation.toBuilder()).build();
        var tools = context.toolService.createContext(invocation, USER, List.of(USER)).toBuilder()
                .methodKey("Assistant#chat")
                .build();
        var guardrails = GuardrailRequestParams.builder()
                .invocationContext(invocation)
                .userMessageTemplate("")
                .variables(Map.of())
                .build();
        return new AiServiceTokenStream(AiServiceTokenStreamParameters.builder()
                .messages(List.of(USER))
                .context(context)
                .invocationContext(invocation)
                .methodKey(Assistant.class.getMethod("chat", String.class))
                .commonGuardrailParams(guardrails)
                .toolServiceContext(tools)
                .toolExecutor(toolExecutor)
                .completeResponseProcessingExecutor(processor)
                .build());
    }

    private TokenStream startFrameworkStream(Executor processor, Executor toolExecutor) throws NoSuchMethodException {
        var stream = createFrameworkStream(processor, toolExecutor)
                .onToolApprovalRequested(
                        approval -> answer.completeExceptionally(new AssertionError("Unexpected approval")))
                .onCompleteResponse(answer::complete)
                .onError(failure -> {
                    errors.add(failure);
                    answer.completeExceptionally(failure);
                    errorThread.complete(Thread.currentThread().getName());
                });
        stream.start();
        return stream;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void reprompt_tools_can_share_the_only_processing_worker(boolean separateWrappers) throws Exception {
        var second = CREDIT.toBuilder().id("2").build();
        context.streamingChatModel = MockStreamingChatModel.thatResponds(
                AiMessage.from("draft"), AiMessage.from(CREDIT, second), ANSWER.aiMessage());
        context.guardrailServiceBuilder.outputGuardrails(List.of(new OutputGuardrail() {
            @Override
            public OutputGuardrailResult validate(AiMessage message) {
                return "draft".equals(message.text()) ? reprompt("draft", "retry") : success();
            }
        }));

        startFrameworkStream(separateWrappers ? worker::execute : worker, separateWrappers ? worker::execute : worker);

        assertThat(answer).succeedsWithin(TIMEOUT).returns(ANSWER.aiMessage(), ChatResponse::aiMessage);
        assertThat(entries).hasValue(2);
        assertThat(toolThreads).containsExactly("processor", "processor");
        assertThat(executed).extracting(ToolExecutedEvent::request).containsExactly(CREDIT, second);
    }

    /**
     * A model that answers on the calling thread: a tool call, a draft, a reprompt that asks for {@code first} and
     * {@code second}, and the final answer.
     */
    private static StreamingChatModel inlineModelThatDraftsThenRepromptsWith(
            AtomicInteger calls, ToolExecutionRequest first, ToolExecutionRequest second) {
        return new StreamingChatModel() {
            @Override
            public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                var message =
                        switch (calls.incrementAndGet()) {
                            case 1 -> CALL.aiMessage();
                            case 2 -> AiMessage.from("draft");
                            case 3 -> AiMessage.from(first, second);
                            case 4 -> ANSWER.aiMessage();
                            default -> throw new AssertionError("Unexpected model call");
                        };
                handler.onCompleteResponse(
                        ChatResponse.builder().aiMessage(message).build());
            }
        };
    }

    /** An output guardrail that reprompts for the answer "draft" and records every text it validated. */
    private static OutputGuardrail rejectingTheDraft(List<String> validations) {
        return new OutputGuardrail() {
            @Override
            public OutputGuardrailResult validate(AiMessage message) {
                validations.add(message.text());
                return "draft".equals(message.text()) ? reprompt("draft", "retry") : success();
            }
        };
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void an_inline_draft_releases_the_only_tool_worker_before_a_multi_tool_reprompt(boolean fails) throws Exception {
        var tasks = new LinkedBlockingQueue<Runnable>();
        captureContextDepth(worker);
        var calls = new AtomicInteger();
        var second = CREDIT.toBuilder().id("2").build();
        var first = fails ? CREDIT.toBuilder().name("withdraw").build() : CREDIT;
        var validations = new CopyOnWriteArrayList<String>();
        var deliveryThread = new CompletableFuture<String>();
        var inline = inlineModelThatDraftsThenRepromptsWith(calls, first, second);
        var assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(inline)
                .chatMemory(new AiServiceToolCompensationTest.SyncOnlyMemory())
                .executeToolsConcurrently(tasks::add)
                .tools(new Account())
                .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                .compensateOnToolErrors(true)
                .outputGuardrails(rejectingTheDraft(validations))
                .build();

        assistant
                .chat("Credit")
                .onCompleteResponse(result -> {
                    answer.complete(result);
                    deliveryThread.complete(Thread.currentThread().getName());
                })
                .onError(error -> {
                    errors.add(error);
                    deliveryThread.complete(Thread.currentThread().getName());
                })
                .start();

        var original = worker.submit(tasks.remove());
        try {
            // A blocking join would occupy this worker with both reprompt tools queued behind it.
            original.get(3, SECONDS);
            assertThat(tasks).hasSize(2);
            assertThat(deliveryThread).isNotDone();
            handoff.execute(tasks.remove());
            assertThat(deliveryThread).isNotDone();
            handoff.execute(tasks.remove());
        } finally {
            // Release a regressed implementation even if its join ignores interruption.
            while (!tasks.isEmpty()) {
                tasks.remove().run();
            }
        }

        assertThat(deliveryThread).succeedsWithin(TIMEOUT).isEqualTo("processor");
        assertThat(toolThreads).containsOnly("processor");
        assertThat(toolDepths).hasSize(entries.get()).containsOnly(1);
        assertThat(contextDepth).hasValue(0);
        if (fails) {
            assertThat(errors).containsExactly(toolFailure);
            assertThat(calls).hasValue(3);
            assertThat(entries).hasValue(2);
            assertThat(undos).hasSize(1);
            assertThat(validations).containsExactly("draft");
        } else {
            assertThat(errors).isEmpty();
            assertThat(answer).succeedsWithin(TIMEOUT).returns(ANSWER.aiMessage(), ChatResponse::aiMessage);
            assertThat(calls).hasValue(4);
            assertThat(entries).hasValue(3);
            assertThat(validations).containsExactly("draft", "done");
        }
    }

    @Test
    void a_guardrail_returning_an_incompatible_result_reports_an_error_instead_of_losing_delivery() throws Exception {
        context.guardrailServiceBuilder.outputGuardrails(List.of(new OutputGuardrail() {
            @Override
            public OutputGuardrailResult validate(AiMessage message) {
                return OutputGuardrailResult.successWithResult("wrong type");
            }
        }));
        startFrameworkStream(null, queued::add);
        model.nextCall().onCompleteResponse(ANSWER);

        assertThat(errors).singleElement().isInstanceOf(ClassCastException.class);
        assertThat(listenerErrors).containsExactlyElementsOf(errors);
        assertThat(answer).isCompletedExceptionally();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void a_custom_service_can_request_an_async_answer_from_a_handler_only_model(boolean cancel) throws Exception {
        var pending = new AtomicReference<CompletableFuture<?>>();
        var validation = new AbstractGuardrailService(Assistant.class, Map.of(), Map.of()) {
            @Override
            public <K> boolean hasOutputGuardrails(K method) {
                return true;
            }

            @Override
            public <K, T> CompletableFuture<T> executeGuardrailsWithAsyncReprompts(
                    K method, OutputGuardrailRequest request) {
                CompletableFuture<T> result = request.chatExecutor()
                        .executeAsync(List.of(USER))
                        .thenApply(response -> OutputGuardrailResult.successWithResult(response)
                                .response(request));
                pending.set(result);
                return result;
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
                .tools(new Account())
                .executeToolsConcurrently(queued::add)
                .build();
        var stream =
                assistant.chat("Credit").onCompleteResponse(answer::complete).onError(errors::add);
        stream.start();
        model.nextCall().onCompleteResponse(ANSWER);

        assertThat(errors).isEmpty();
        assertThat(answer).isNotDone();
        var retry = model.nextCall();
        if (cancel) {
            stream.cancel();
            retry.onCompleteResponse(CALL);
            assertThat(pending.get()).isCancelled();
            assertThat(entries).hasValue(0);
            assertThat(answer).isNotDone();
            assertThat(model.wasCalledAgain()).isFalse();
        } else {
            retry.onCompleteResponse(CALL);
            model.nextCall().onCompleteResponse(ANSWER);
            assertThat(answer).succeedsWithin(TIMEOUT).returns(ANSWER.aiMessage(), ChatResponse::aiMessage);
            assertThat(entries).hasValue(1);
        }
        assertThat(queued).isEmpty();
        assertThat(errors).isEmpty();
    }

    @Test
    void repeated_async_reprompts_pair_each_exchange_and_reuse_the_original_memory() throws Exception {
        var issued = new CopyOnWriteArrayList<ChatRequest>();
        var received = new CopyOnWriteArrayList<ChatRequest>();
        var validated = new CopyOnWriteArrayList<ChatRequest>();
        var order = new CopyOnWriteArrayList<String>();
        context.eventListenerRegistrar.register((AiServiceRequestIssuedListener) event -> {
            issued.add(event.request());
            order.add("request");
        });
        context.eventListenerRegistrar.register((AiServiceResponseReceivedListener) event -> {
            received.add(event.request());
            order.add("response");
        });
        context.guardrailServiceBuilder
                .outputGuardrailsConfig(
                        OutputGuardrailsConfig.builder().maxRetries(3).build())
                .outputGuardrails(List.of(new OutputGuardrail() {
                    @Override
                    public OutputGuardrailResult validate(OutputGuardrailRequest request) {
                        validated.add(request.chatRequest());
                        order.add("validate");
                        return (validated.size() == 3) ? success() : reprompt("draft", "retry");
                    }
                }));
        startFrameworkStream(null, queued::add);
        var draft = ChatResponse.builder().aiMessage(AiMessage.from("draft")).build();
        model.nextCall().onCompleteResponse(draft);
        model.nextCall().onCompleteResponse(CALL);
        model.nextCall().onCompleteResponse(draft);
        model.nextCall().onCompleteResponse(ANSWER);

        assertThat(answer).succeedsWithin(TIMEOUT).returns(ANSWER.aiMessage(), ChatResponse::aiMessage);
        assertThat(order)
                .containsExactly(
                        "request",
                        "response",
                        "validate",
                        "request",
                        "response",
                        "request",
                        "response",
                        "validate",
                        "request",
                        "response",
                        "validate");
        assertThat(received).containsExactlyElementsOf(issued);
        assertThat(validated).containsExactly(issued.get(0), issued.get(2), issued.get(3));
        assertThat(issued.get(1).messages()).containsExactly(USER, draft.aiMessage(), UserMessage.from("retry"));
        assertThat(issued.get(3).messages())
                .containsExactlyElementsOf(issued.get(1).messages());
        assertThat(memory.messages()).containsExactly(USER, draft.aiMessage());
        assertThat(entries).hasValue(1);
        assertThat(errors).isEmpty();
    }

    @Test
    void concurrent_reprompt_tools_can_finish_out_of_order_but_are_reported_in_request_order() throws Exception {
        var second = CREDIT.toBuilder().id("2").build();
        var firstStarted = new CompletableFuture<Void>();
        var releaseFirst = new CompletableFuture<Void>();
        context.toolService.beforeToolExecution(execution -> {
            if (CREDIT.equals(execution.request())) {
                firstStarted.complete(null);
                releaseFirst.orTimeout(TIMEOUT.toSeconds(), SECONDS).join();
            }
        });
        context.guardrailServiceBuilder.outputGuardrails(List.of(new OutputGuardrail() {
            @Override
            public OutputGuardrailResult validate(AiMessage message) {
                return "draft".equals(message.text()) ? reprompt("draft", "retry") : success();
            }
        }));
        startFrameworkStream(null, queued::add);
        model.nextCall()
                .onCompleteResponse(ChatResponse.builder()
                        .aiMessage(AiMessage.from("draft"))
                        .build());
        model.nextCall()
                .onCompleteResponse(ChatResponse.builder()
                        .aiMessage(AiMessage.from(CREDIT, second))
                        .build());

        var first = CompletableFuture.runAsync(queued.remove(), worker);
        try {
            assertThat(firstStarted).succeedsWithin(TIMEOUT);
            modelHandoff.execute(queued.remove());
            assertThat(entries).hasValue(1);
            assertThat(model.wasCalledAgain()).isFalse();
        } finally {
            releaseFirst.complete(null);
        }
        assertThat(first).succeedsWithin(TIMEOUT);
        model.nextCall().onCompleteResponse(ANSWER);

        assertThat(answer).succeedsWithin(TIMEOUT).returns(ANSWER.aiMessage(), ChatResponse::aiMessage);
        assertThat(toolThreads).containsExactly("model", "processor");
        assertThat(executed).extracting(ToolExecutedEvent::request).containsExactly(CREDIT, second);
        assertThat(errors).isEmpty();
    }

    @Test
    void cancellation_between_reprompt_tools_skips_the_queued_call_and_rolls_back_the_first() throws Exception {
        var second = CREDIT.toBuilder().id("2").build();
        var validations = new CopyOnWriteArrayList<String>();
        context.guardrailServiceBuilder.outputGuardrails(List.of(new OutputGuardrail() {
            @Override
            public OutputGuardrailResult validate(AiMessage message) {
                validations.add(message.text());
                return reprompt("draft", "retry");
            }
        }));

        var stream = startFrameworkStream(null, queued::add);
        model.nextCall()
                .onCompleteResponse(ChatResponse.builder()
                        .aiMessage(AiMessage.from("draft"))
                        .build());
        model.nextCall()
                .onCompleteResponse(ChatResponse.builder()
                        .aiMessage(AiMessage.from(CREDIT, second))
                        .build());
        assertThat(queued).hasSize(2);
        queued.remove().run();
        stream.cancel();
        while (!queued.isEmpty()) {
            queued.remove().run();
        }

        assertThat(entries).hasValue(1);
        assertThat(undos).hasSize(1);
        assertThat(validations).containsExactly("draft");
        assertThat(toolResultsIn(memory)).isEmpty();
        assertThat(answer).isNotDone();
        assertThat(errors).isEmpty();
        assertThat(model.wasCalledAgain()).isFalse();
    }

    private void captureContextDepth(Executor fallback) {
        ExecutorProvider.set(new ExecutorProvider() {
            @Override
            public Executor executor() {
                return fallback;
            }

            @Override
            public CapturedContext captureContext() {
                return task -> () -> {
                    contextDepth.incrementAndGet();
                    try {
                        task.run();
                    } finally {
                        contextDepth.decrementAndGet();
                    }
                };
            }
        });
    }

    private Executor rejectContinuations(RuntimeException rejection) {
        return task -> {
            if (processorSubmissions.incrementAndGet() > 1) {
                throw rejection;
            }
            task.run();
        };
    }

    @Test
    void a_rejected_continuation_keeps_the_tool_failure_primary_and_rolls_back_its_sibling() throws Exception {
        var rejection = new RejectedExecutionException("continuation refused");
        var tools = new ArrayDeque<Runnable>();
        context.toolService.executionErrorHandler(ToolExecutionErrorHandler.failInvocation());
        var reasons = new CopyOnWriteArrayList<CompensationReason>();
        context.eventListenerRegistrar.register((ToolCompensatedEventListener) event -> reasons.add(event.reason()));
        var withdrawal = CREDIT.toBuilder().id("2").name("withdraw").build();
        startFrameworkStream(rejectContinuations(rejection), tools::add);
        model.nextCall()
                .onCompleteResponse(ChatResponse.builder()
                        .aiMessage(AiMessage.from(CREDIT, withdrawal))
                        .build());
        handoff.execute(tools.remove());
        handoff.execute(tools.remove());

        assertThat(errors).containsExactly(toolFailure);
        assertThat(listenerErrors).containsExactly(toolFailure);
        assertThat(toolFailure.getSuppressed()).containsExactly(rejection);
        assertThat(processorSubmissions).hasValue(2);
        assertThat(reasons).containsExactly(CompensationReason.TOOL_EXECUTION_FAILED);
        assertThat(undos).hasSize(1);
        assertThat(toolResultsIn(memory))
                .extracting(ToolExecutionResultMessage::text)
                .satisfiesExactly(
                        credit -> assertThat(credit).contains("rolled back", "withdraw"),
                        failure -> assertThat(failure)
                                .contains("Tool 'withdraw' failed")
                                .doesNotContain("continuation refused"));
        assertThat(model.wasCalledAgain()).isFalse();
    }

    @Test
    void a_rejected_continuation_records_success_before_reporting_the_rejection() throws Exception {
        var rejection = new RejectedExecutionException("continuation refused");
        var tools = new ArrayDeque<Runnable>();
        startFrameworkStream(rejectContinuations(rejection), tools::add);
        model.nextCall().onCompleteResponse(CALL);
        assertThat(answer).isNotDone();
        handoff.execute(tools.remove());

        assertThat(errors).containsExactly(rejection);
        assertThat(listenerErrors).containsExactly(rejection);
        assertThat(executed).singleElement().returns("credited", ToolExecutedEvent::resultText);
        assertThat(toolResultsIn(memory))
                .extracting(ToolExecutionResultMessage::text)
                .containsExactly("credited");
        assertThat(undos).isEmpty();
        assertThat(entries).hasValue(1);
        assertThat(model.wasCalledAgain()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"1,2", "1,1", ","})
    void a_canceled_partial_write_only_adds_the_missing_positions(String firstId, String secondId) throws Exception {
        var first = CREDIT.toBuilder().id(firstId).build();
        var second = CREDIT.toBuilder().id(secondId).build();
        var stored = toolResultsIn(cancelDuringWrite(AiMessage.from(first, second), 2, false, List.of()));

        assertThat(stored).extracting(ToolExecutionResultMessage::id).containsExactly(firstId, secondId);
        assertThat(stored).allSatisfy(result -> assertThat(result.text()).contains("rolled back"));
        assertThat(undos).hasSize(2);
    }

    @Test
    void a_write_that_persists_then_throws_is_not_replayed() throws Exception {
        var stored = toolResultsIn(cancelDuringWrite(CALL.aiMessage(), 1, true, List.of()));

        assertThat(stored)
                .singleElement()
                .satisfies(result -> assertThat(result.text()).contains("rolled back"));
        assertThat(undos).hasSize(1);
    }

    @Test
    void delayed_cleanup_inserts_missing_results_before_the_next_turn() throws Exception {
        var calls = AiMessage.from(CREDIT, CREDIT);
        var next = UserMessage.from("Next");
        var laterResult = ToolExecutionResultMessage.from(CREDIT, "credited");
        var later = List.<ChatMessage>of(next, calls, laterResult, laterResult);

        var repaired = cancelDuringWrite(calls, 2, false, later);

        assertThat(repaired.messages())
                .hasSize(8)
                .startsWith(USER, calls)
                .endsWith(next, calls, laterResult, laterResult);
        assertThat(toolResultsIn(repaired).subList(0, 2))
                .allSatisfy(result -> assertThat(result.text()).contains("rolled back"));
        assertThat(undos).hasSize(2);
    }

    @ParameterizedTest
    @CsvSource({"1,true", "1,false", ",true", ",false"})
    void copied_identical_turns_keep_their_own_results(String id, boolean failWrite) throws Exception {
        var call = CREDIT.toBuilder().id(id).build();
        var calls = AiMessage.from(call, call);
        var successful = ToolExecutionResultMessage.from(call, "credited");
        var later = List.<ChatMessage>of(USER, calls, successful, successful);

        var repaired = cancelDuringWrite(calls, failWrite ? 2 : 0, false, later);

        assertThat(repaired.messages())
                .hasSize(8)
                .startsWith(USER, calls)
                .endsWith(USER, calls, successful, successful);
        assertThat(toolResultsIn(repaired).subList(0, 2))
                .allSatisfy(result -> assertThat(result.text()).contains("rolled back"));
        assertThat(undos).hasSize(2);
    }

    @Test
    void eviction_before_rollback_does_not_rewrite_a_later_credit() throws Exception {
        var stream = startFrameworkStream(queued::add, null);
        model.nextCall().onCompleteResponse(CALL);
        queued.remove().run();
        stream.cancel();
        var later = List.<ChatMessage>of(
                UserMessage.from("Different turn"),
                AiMessage.from(CREDIT),
                ToolExecutionResultMessage.from(CREDIT, "credited"));
        memory.set(later);

        var log = AiServiceTokenStreamEarlyFailuresTest.captureErrorLog(queued.remove());

        assertThat(undos).hasSize(1);
        assertThat(memory.messages()).containsExactlyElementsOf(later);
        assertThat(log).contains("WARN", "Cannot identify the canceled turn");
    }

    private AiServiceToolCompensationTest.SyncOnlyMemory cancelDuringWrite(
            AiMessage calls, int failAt, boolean persistFirst, List<ChatMessage> later) throws Exception {
        var stream = new AtomicReference<TokenStream>();
        var failing = new AiServiceToolCompensationTest.SyncOnlyMemory() {
            private int attempts;

            @Override
            public List<ChatMessage> messages() {
                return super.messages().stream().map(this::copyMessage).toList();
            }

            private ChatMessage copyMessage(ChatMessage message) {
                if (message instanceof UserMessage user) {
                    return user.toBuilder().build();
                } else if (message instanceof AiMessage ai) {
                    return ai.toBuilder().build();
                } else {
                    return ((ToolExecutionResultMessage) message).toBuilder().build();
                }
            }

            @Override
            public void add(ChatMessage message) {
                if ((message instanceof ToolExecutionResultMessage) && (++attempts == failAt)) {
                    if (persistFirst) {
                        super.add(message);
                    }
                    stream.get().cancel();
                    throw new IllegalArgumentException("write failed");
                }
                super.add(message);
            }
        };
        failing.add(USER);
        context.initChatMemories(failing);
        stream.set(startFrameworkStream(queued::add, null));
        model.nextCall()
                .onCompleteResponse(ChatResponse.builder().aiMessage(calls).build());
        queued.remove().run();
        if (failAt == 0) {
            stream.get().cancel();
        }
        for (var message : later) {
            failing.add(message);
        }
        queued.remove().run();
        assertThat(queued).isEmpty();
        return failing;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void delayed_cleanup_rewrites_only_the_canceled_turn(boolean hasIdenticalResult) throws Exception {
        var stream = startFrameworkStream(queued::add, null);
        model.nextCall().onCompleteResponse(CALL);
        queued.remove().run();
        stream.cancel();
        memory.add(UserMessage.from("Next"));
        if (hasIdenticalResult) {
            memory.add(AiMessage.from(CREDIT));
            memory.add(ToolExecutionResultMessage.from(CREDIT, "credited"));
        }
        queued.remove().run();

        assertThat(undos).hasSize(1);
        var stored = toolResultsIn(memory);
        assertThat(stored).hasSize(hasIdenticalResult ? 2 : 1);
        assertThat(stored.get(0).text()).contains("rolled back");
        if (hasIdenticalResult) {
            assertThat(stored.get(1).text()).isEqualTo("credited");
        }
    }

    @Test
    void failed_async_policy_decision_rolls_back_and_reports_on_the_processor() throws Exception {
        var pending = new CompletableFuture<ToolCallPolicyResult>();
        context.toolService.toolCallPolicy(new ToolCallPolicy() {
            @Override
            public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                throw new AssertionError("Unexpected synchronous decision");
            }

            @Override
            public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
                return (entries.get() == 0)
                        ? CompletableFuture.completedFuture(ToolCallPolicyResult.from(ToolCallPolicyDecision.allow()))
                        : pending;
            }
        });
        var failure = new IllegalArgumentException("decision failed");
        startFrameworkStream(worker, null);
        model.nextCall().onCompleteResponse(CALL);
        model.nextCall().onCompleteResponse(CALL);
        handoff.execute(() -> {});
        pending.completeExceptionally(failure);

        assertThat(errorThread).succeedsWithin(TIMEOUT).isEqualTo("processor");
        assertThat(errors).containsExactly(failure);
        assertThat(undos).containsExactly("processor");
        assertThat(toolResultsIn(memory))
                .singleElement()
                .satisfies(result -> assertThat(result.text()).contains("rolled back"));
    }

    @Test
    void fast_processing_failure_stays_on_the_processor_when_the_error_handler_throws() throws Exception {
        context.streamingChatModel =
                StreamingTestModels.streamingOnCallingThread(MockStreamingChatModel.thatResponds(CALL.aiMessage()));
        var failure = new IllegalArgumentException("intermediate failed");
        var stream = createFrameworkStream(handoff, null)
                .onIntermediateResponse(response -> {
                    throw failure;
                })
                .onError(error -> {
                    errors.add(error);
                    errorThread.complete(Thread.currentThread().getName());
                    throw new IllegalStateException("handler failed");
                });

        assertThatCode(stream::start).doesNotThrowAnyException();
        assertThat(errorThread).succeedsWithin(TIMEOUT).isEqualTo("processor");
        assertThat(errors).containsExactly(failure);
    }

    @Test
    void model_worker_delivers_the_answer_even_when_chat_waits_for_that_worker() throws Exception {
        var deliveryThread = new CompletableFuture<String>();
        context.streamingChatModel = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                modelHandoff.execute(() -> handler.onCompleteResponse(ANSWER));
            }
        };
        createFrameworkStream(null, null)
                .onCompleteResponse(response ->
                        deliveryThread.complete(Thread.currentThread().getName()))
                .onError(deliveryThread::completeExceptionally)
                .start();

        assertThat(deliveryThread).succeedsWithin(TIMEOUT).isEqualTo("model");
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void a_throwing_processor_reports_the_failure_once(boolean afterTool, boolean ignoreErrors) throws Exception {
        var failure = new IllegalStateException("processor closed");
        Executor processor = task -> {
            if (processorSubmissions.incrementAndGet() == (afterTool ? 2 : 1)) {
                throw failure;
            }
            task.run();
        };
        var stream = createFrameworkStream(processor, null).onCompleteResponse(answer::complete);
        if (ignoreErrors) {
            stream.ignoreErrors().start();
        } else {
            stream.onError(errors::add).start();
        }
        if (afterTool) {
            model.nextCall().onCompleteResponse(CALL);
        }
        var handler = model.nextCall();
        var log = AiServiceTokenStreamEarlyFailuresTest.captureErrorLog(() -> handler.onCompleteResponse(ANSWER));

        assertThat(listenerErrors).containsExactly(failure);
        assertThat(processorSubmissions).hasValue(afterTool ? 2 : 1);
        assertThat(entries).hasValue(afterTool ? 1 : 0);
        assertThat(answer).isNotDone();
        if (ignoreErrors) {
            assertThat(log).contains("WARN", failure.getMessage()).containsOnlyOnce("Ignored error");
        } else {
            assertThat(errors).containsExactly(failure);
        }
    }

    @Test
    void a_throwing_processor_reports_a_failed_final_handoff_once() throws Exception {
        var failure = new IllegalStateException("processor closed after validation");
        var releaseResult = new CompletableFuture<Void>();
        context.toolLoopRunner = request -> ToolLoopRunner.instance()
                .run(request)
                .thenCompose(result -> releaseResult.thenApply(ignored -> result));
        startFrameworkStream(rejectContinuations(failure), null);
        model.nextCall().onCompleteResponse(ANSWER);

        assertThat(answer).isNotDone();
        releaseResult.complete(null);

        assertThat(processorSubmissions).hasValue(2);
        assertThat(errors).containsExactly(failure);
        assertThat(listenerErrors).containsExactly(failure);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void a_processor_that_accepts_the_final_handoff_then_throws_delivers_only_one_outcome(boolean runsInline)
            throws Exception {
        var failure = new IllegalStateException("processor threw after accepting the final handoff");
        var releaseResult = new CompletableFuture<Void>();
        context.toolLoopRunner = request -> ToolLoopRunner.instance()
                .run(request)
                .thenCompose(result -> releaseResult.thenApply(ignored -> result));
        var trace = new CopyOnWriteArrayList<String>();
        context.guardrailServiceBuilder.outputGuardrails(List.of(rejectingTheDraft(trace)));
        context.eventListenerRegistrar.register((AiServiceCompletedListener) event -> trace.add("completed"));
        Executor processor = task -> {
            if (processorSubmissions.incrementAndGet() == 1) {
                task.run();
            } else {
                if (runsInline) {
                    task.run();
                } else {
                    queued.add(task);
                }
                throw failure;
            }
        };
        createFrameworkStream(processor, null)
                .onPartialResponse(text -> trace.add(text))
                .onCompleteResponse(response -> trace.add("answer"))
                .onError(error -> {
                    errors.add(error);
                    trace.add("error");
                })
                .start();
        var handler = model.nextCall();
        handler.onPartialResponse("partial");
        handler.onCompleteResponse(ANSWER);
        assertThat(trace).isEmpty();

        var log = AiServiceTokenStreamEarlyFailuresTest.captureErrorLog(() -> releaseResult.complete(null));

        assertThat(processorSubmissions).hasValue(2);
        if (runsInline) {
            assertThat(trace).containsExactly("done", "partial", "completed", "answer");
            assertThat(errors).isEmpty();
            assertThat(listenerErrors).isEmpty();
            assertThat(log).contains("WARN", failure.getMessage());
        } else {
            assertThat(trace).containsExactly("error");
            queued.remove().run();
            assertThat(trace).containsExactly("error");
            assertThat(errors).containsExactly(failure);
            assertThat(listenerErrors).containsExactly(failure);
        }
    }

    @Test
    void a_fatal_completion_callback_error_escapes_on_the_model_thread_after_one_completed_event() throws Exception {
        var fatal = new StackOverflowError("simulated");
        var escaped = new AtomicReference<StackOverflowError>();
        var completions = new AtomicInteger();
        context.eventListenerRegistrar.register((AiServiceCompletedListener) event -> completions.incrementAndGet());
        createFrameworkStream(null, null)
                .onCompleteResponse(response -> {
                    throw fatal;
                })
                .onError(errors::add)
                .start();
        model.nextCall().onCompleteResponse(CALL);
        var handler = model.nextCall();

        modelHandoff.execute(() -> {
            try {
                handler.onCompleteResponse(ANSWER);
            } catch (StackOverflowError error) {
                escaped.set(error);
            }
        });

        assertThat(escaped).hasValue(fatal);
        assertThat(errors).isEmpty();
        assertThat(completions).hasValue(1);
        assertThat(listenerErrors).isEmpty();
        assertThat(toolResultsIn(memory)).singleElement().returns("credited", ToolExecutionResultMessage::text);
        assertThat(undos).isEmpty();
    }

    @Test
    void a_fatal_processor_failure_escapes_without_error_callbacks() throws Exception {
        var fatal = new StackOverflowError("simulated");
        var controlled = new AiServiceTokenStreamTest.HandDrivenStreamingChatModel() {
            @Override
            public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                doChat(request, handler);
            }
        };
        context.streamingChatModel = controlled;
        startFrameworkStream(
                task -> {
                    throw fatal;
                },
                null);
        var handler = controlled.nextCall();

        var log = AiServiceTokenStreamEarlyFailuresTest.captureErrorLog(() ->
                assertThatThrownBy(() -> handler.onCompleteResponse(ANSWER)).isSameAs(fatal));
        assertThat(log).doesNotContain("captured a fatal error");
        assertThat(listenerErrors).isEmpty();
        assertThat(errors).isEmpty();
        assertThat(answer).isNotDone();
    }

    @Test
    void a_fatal_processor_continuation_stops_without_settlement_or_callbacks() throws Exception {
        var fatal = new StackOverflowError("continuation failed");
        startFrameworkStream(
                task -> {
                    if (processorSubmissions.incrementAndGet() > 1) {
                        throw fatal;
                    }
                    task.run();
                },
                queued::add);
        model.nextCall().onCompleteResponse(CALL);

        var log = AiServiceTokenStreamEarlyFailuresTest.captureErrorLog(queued.remove());

        assertThat(log).contains("ERROR", "continuation failed").containsOnlyOnce("captured a fatal error");
        assertThat(entries).hasValue(1);
        assertThat(memory.messages()).containsExactly(USER, CALL.aiMessage());
        assertThat(executed).isEmpty();
        assertThat(undos).isEmpty();
        assertThat(errors).isEmpty();
        assertThat(listenerErrors).isEmpty();
        assertThat(answer).isNotDone();
        assertThat(model.wasCalledAgain()).isFalse();
    }

    @Test
    void a_fatal_completion_handler_error_after_a_decorator_releases_the_result_is_logged_once() throws Exception {
        var release = new CompletableFuture<Void>();
        var completions = new AtomicInteger();
        context.eventListenerRegistrar.register((AiServiceCompletedListener) event -> completions.incrementAndGet());
        context.toolLoopRunner = request ->
                ToolLoopRunner.instance().run(request).thenCompose(result -> release.thenApply(ignored -> result));
        createFrameworkStream(null, null)
                .onCompleteResponse(response -> {
                    throw new StackOverflowError("delayed completion");
                })
                .onError(errors::add)
                .start();
        model.nextCall().onCompleteResponse(ANSWER);

        var log = AiServiceTokenStreamEarlyFailuresTest.captureErrorLog(() -> release.complete(null));

        assertThat(log).contains("ERROR", "delayed completion").containsOnlyOnce("captured a fatal error");
        assertThat(completions).hasValue(1);
        assertThat(errors).isEmpty();
        assertThat(listenerErrors).isEmpty();
    }

    private static void announceTwoCalls(StreamingChatResponseHandler handler) {
        handler.onCompleteToolCall(new CompleteToolCall(0, CREDIT));
        handler.onCompleteToolCall(new CompleteToolCall(1, HELD));
    }

    @Test
    void a_fatal_error_handler_failure_after_eager_settlement_is_logged_once() throws Exception {
        var modelFailure = new IllegalArgumentException("model failed");
        createFrameworkStream(null, queued::add)
                .onError(error -> {
                    errors.add(error);
                    throw new StackOverflowError("delayed failure");
                })
                .start();
        var handler = model.nextCall();
        announceTwoCalls(handler);
        handler.onError(modelFailure);
        assertThat(errors).isEmpty();

        var log = AiServiceTokenStreamEarlyFailuresTest.captureErrorLog(queued.remove());

        assertThat(log).contains("ERROR", "delayed failure").containsOnlyOnce("captured a fatal error");
        assertThat(listenerErrors).containsExactly(modelFailure);
        assertThat(errors).containsExactly(modelFailure);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejected_first_response_accounts_for_eager_tools_before_reporting_failure(boolean completed) throws Exception {
        var rejection = new RejectedExecutionException("first response");
        var order = new CopyOnWriteArrayList<String>();
        context.eventListenerRegistrar.register((ToolExecutedEventListener) event -> order.add("tool"));
        context.eventListenerRegistrar.register((AiServiceErrorListener) event -> order.add("error"));
        startFrameworkStream(
                task -> {
                    throw rejection;
                },
                queued::add);
        var handler = model.nextCall();
        announceTwoCalls(handler);
        var tool = queued.remove();
        if (completed) {
            tool.run();
        }
        handler.onCompleteResponse(TWO_CALLS);
        if (!completed) {
            assertThat(errors).isEmpty();
            tool.run();
        }

        assertThat(order).containsExactly("tool", "error");
        assertThat(errors).containsExactly(rejection);
        assertThat(listenerErrors).containsExactly(rejection);
        assertThat(entries).hasValue(1);
        assertThat(memory.messages()).containsExactly(USER);
        assertThat(undos).isEmpty();
        assertThat(model.wasCalledAgain()).isFalse();
    }

    @Test
    void canceling_while_a_rejected_response_waits_for_a_queued_tool_prevents_execution() throws Exception {
        var stream = startFrameworkStream(
                task -> {
                    throw new RejectedExecutionException("first response");
                },
                queued::add);
        var handler = model.nextCall();
        announceTwoCalls(handler);
        handler.onCompleteResponse(TWO_CALLS);
        stream.cancel();
        queued.remove().run();
        assertThat(errors).isEmpty();
        assertThat(entries).hasValue(0);
        assertThat(executed).isEmpty();
        assertThat(memory.messages()).containsExactly(USER);
    }

    @ParameterizedTest
    @ValueSource(strings = {"queued", "rejected", "closed", "queuedThenThrown", "startedThenThrown"})
    void cancellation_restores_context_once_and_runs_one_undo_even_if_submission_throws(String behavior)
            throws Exception {
        var fallback = new ArrayDeque<Runnable>();
        captureContextDepth(fallback::add);
        Executor processor = task -> {
            switch (behavior) {
                case "queued" -> queued.add(task);
                case "rejected" -> throw new RejectedExecutionException();
                case "closed" -> throw new IllegalStateException();
                case "queuedThenThrown" -> {
                    queued.add(task);
                    throw new IllegalStateException();
                }
                case "startedThenThrown" -> {
                    handoff.execute(task);
                    throw new IllegalStateException();
                }
                default -> throw new AssertionError(behavior);
            }
        };
        var events = new CopyOnWriteArrayList<CompensationReason>();
        context.eventListenerRegistrar.register((ToolCompensatedEventListener) event -> events.add(event.reason()));
        var stream = startFrameworkStream(processor, Runnable::run);
        announceTwoCalls(model.nextCall());
        stream.cancel();
        for (var task : queued) {
            task.run();
        }
        for (var task : fallback) {
            task.run();
        }

        assertThat(undoDepths).containsExactly(1);
        assertThat(contextDepth).hasValue(0);
        assertThat(events).containsExactly(CompensationReason.INVOCATION_CANCELLED);
        assertThat(undos).hasSize(1);
        assertThat(model.wasCalledAgain()).isFalse();
    }

    @Test
    void a_checked_failure_from_the_second_model_call_reaches_the_error_handler() throws Exception {
        var failure = new IOException("model failed");
        context.streamingChatModel = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                if (entries.get() == 0) {
                    model.doChat(request, handler);
                } else {
                    throw AiServiceTokenStreamEarlyFailuresTest.sneakyThrow(failure);
                }
            }
        };
        startFrameworkStream(null, null);
        model.nextCall().onCompleteResponse(CALL);

        assertThat(errors).containsExactly(failure);
        assertThat(listenerErrors).containsExactly(failure);
        assertThat(toolResultsIn(memory)).singleElement().returns("credited", ToolExecutionResultMessage::text);
    }

    @ParameterizedTest
    @CsvSource({
        "false,false,false",
        "false,true,false",
        "true,false,false",
        "true,true,false",
        "false,false,true",
        "false,true,true"
    })
    void a_fast_second_round_delivers_on_the_model_worker_or_configured_processor(
            boolean fails, boolean guarded, boolean hasProcessor) throws Exception {
        var failure = new IllegalArgumentException("second call failed");
        var deliveryThread = new CompletableFuture<String>();
        BlockingQueue<Runnable> tools = new LinkedBlockingQueue<>();
        if (guarded) {
            context.guardrailServiceBuilder.outputGuardrails(List.of(new OutputGuardrail() {
                @Override
                public OutputGuardrailResult validate(AiMessage message) {
                    return success();
                }
            }));
        }
        context.streamingChatModel = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                if (entries.get() == 0) {
                    handler.onCompleteResponse(CALL);
                } else {
                    modelHandoff.execute(() -> {
                        if (fails) {
                            handler.onError(failure);
                        } else {
                            handler.onCompleteResponse(ANSWER);
                        }
                    });
                }
            }
        };
        createFrameworkStream(hasProcessor ? worker : null, tools::add)
                .onCompleteResponse(response -> {
                    answer.complete(response);
                    deliveryThread.complete(Thread.currentThread().getName());
                })
                .onError(error -> {
                    errors.add(error);
                    deliveryThread.complete(Thread.currentThread().getName());
                })
                .start();
        var task = tools.poll(TIMEOUT.toSeconds(), SECONDS);
        assertThat(task).isNotNull();
        var tool = new Thread(task, "tool");
        tool.start();
        tool.join(TIMEOUT.toMillis());
        assertThat(tool.isAlive()).isFalse();

        assertThat(deliveryThread).succeedsWithin(TIMEOUT).isEqualTo(hasProcessor ? "processor" : "model");
        if (fails) {
            assertThat(errors).containsExactly(failure);
        } else {
            assertThat(answer).succeedsWithin(TIMEOUT).returns(ANSWER.aiMessage(), ChatResponse::aiMessage);
        }
    }
}
