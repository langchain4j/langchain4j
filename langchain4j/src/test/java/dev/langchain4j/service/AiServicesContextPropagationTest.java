package dev.langchain4j.service;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.internal.AsyncNotSupported;
import dev.langchain4j.invocation.CapturedContextSupport;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.test.mock.MockEmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingRequest;
import dev.langchain4j.model.embedding.response.EmbeddingResponse;
import dev.langchain4j.model.moderation.Moderation;
import dev.langchain4j.model.moderation.ModerationRequest;
import dev.langchain4j.model.moderation.ModerationResponse;
import dev.langchain4j.test.mock.MockModerationModel;
import dev.langchain4j.rag.DefaultRetrievalAugmentor;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.rag.query.transformer.QueryTransformer;
import dev.langchain4j.spi.CapturedContext;
import dev.langchain4j.spi.ExecutorProvider;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * In a non-blocking AI Service call, the work LangChain4j offloads after the model has answered (tools) is submitted
 * from the thread that delivered the answer, not from the caller's thread. The context captured with
 * {@link ExecutorProvider#captureContext()} when the invocation starts is restored in that work.
 * <p>
 * {@link ExecutorProvider#set(ExecutorProvider)} is process-wide, so this class runs alone and sequentially.
 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class AiServicesContextPropagationTest {

    private static final ThreadLocal<String> REQUEST_ID = new ThreadLocal<>();

    private static final String USER_MESSAGE = "What is the capital of Germany?";

    private static final String GUARDRAIL_THREAD = "guardrail-thread";

    private final ExecutorService executor = Executors.newCachedThreadPool();

    @AfterEach
    void cleanUp() {
        ExecutorProvider.set(null);
        REQUEST_ID.remove();
        executor.shutdownNow();
    }

    interface Assistant {

        String chat(String userMessage);

        CompletableFuture<String> chatAsync(String userMessage);

        Flow.Publisher<AiServiceStreamingEvent> chatEvents(String userMessage);

        TokenStream chatTokenStream(String userMessage);
    }

    interface ModeratedAssistant {

        @Moderate
        String chat(String userMessage);
    }

    static class Tools {

        final List<String> requestIdsSeen = new CopyOnWriteArrayList<>();
        final List<String> threadsSeen = new CopyOnWriteArrayList<>();

        @Tool
        String capitalOfGermany() {
            requestIdsSeen.add(String.valueOf(REQUEST_ID.get()));
            threadsSeen.add(Thread.currentThread().getName());
            return "Berlin";
        }
    }

    @Test
    void should_run_tools_with_the_context_captured_when_the_invocation_started() throws Exception {

        // given
        CapturingExecutorProvider executorProvider = new CapturingExecutorProvider(executor);
        ExecutorProvider.set(executorProvider);
        Tools tools = new Tools();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(toolCall("1"), toolCall("2"), AiMessage.from("Berlin")))
                .tools(tools)
                .build();

        // when: two tool rounds, each submitted from the thread that delivered the model's answer
        String answer = withRequestId("request-42", () -> assistant.chatAsync(USER_MESSAGE)).get(10, SECONDS);

        // then
        assertThat(answer).isEqualTo("Berlin");
        assertThat(tools.requestIdsSeen).containsExactly("request-42", "request-42");
        assertThat(executorProvider.capturingThreads())
                .as("the context is captured once per invocation, on the caller's thread")
                .containsExactly(Thread.currentThread());
    }

    @Test
    void should_run_a_tool_with_the_captured_context_when_its_input_guardrail_completes_on_another_thread()
            throws Exception {

        // given: an input guardrail whose validation completes on a thread of its own, with another request ID
        ExecutorProvider.set(new CapturingExecutorProvider(executor));
        Tools tools = new Tools();
        ToolInputGuardrail guardrail = new ToolInputGuardrail() {
            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                return success();
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                return completedOnTheGuardrailThread(success());
            }
        };
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(toolCall("1"), AiMessage.from("Berlin")))
                .tools(tools)
                .toolInputGuardrails(guardrail)
                .build();

        // when
        String answer = withRequestId("request-42", () -> assistant.chatAsync(USER_MESSAGE)).get(10, SECONDS);

        // then: the tool moved off the thread of the guardrail, onto the tool executor with the captured context
        assertThat(answer).isEqualTo("Berlin");
        assertThat(tools.requestIdsSeen).containsExactly("request-42");
        assertThat(tools.threadsSeen).singleElement().isNotEqualTo(GUARDRAIL_THREAD);
    }

    @Test
    void should_continue_with_the_captured_context_when_an_output_guardrail_completes_on_another_thread()
            throws Exception {

        // given: an output guardrail whose validation completes on a thread of its own, with another request ID
        ExecutorProvider.set(new CapturingExecutorProvider(executor));
        Tools tools = new Tools();
        List<String> requestIdsAfterTheTool = new CopyOnWriteArrayList<>();
        List<String> threadsAfterTheTool = new CopyOnWriteArrayList<>();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(toolCall("1"), AiMessage.from("Berlin")))
                .tools(tools)
                .toolOutputGuardrails(outputGuardrailCompletingOnItsOwnThread())
                .afterToolExecution(execution -> {
                    requestIdsAfterTheTool.add(String.valueOf(REQUEST_ID.get()));
                    threadsAfterTheTool.add(Thread.currentThread().getName());
                })
                .build();

        // when
        String answer = withRequestId("request-42", () -> assistant.chatAsync(USER_MESSAGE)).get(10, SECONDS);

        // then: what follows the call moved off the thread of the guardrail, back to the tool executor with the
        // captured context
        assertThat(answer).isEqualTo("Berlin");
        assertThat(requestIdsAfterTheTool).containsExactly("request-42");
        assertThat(threadsAfterTheTool).singleElement().isNotEqualTo(GUARDRAIL_THREAD);
    }

    @Test
    void should_continue_a_reactive_invocation_with_the_captured_context_when_an_output_guardrail_completes_on_another_thread()
            throws Exception {

        // given
        ExecutorProvider.set(new CapturingExecutorProvider(executor));
        Tools tools = new Tools();
        List<String> requestIdsAfterTheTool = new CopyOnWriteArrayList<>();
        List<String> threadsAfterTheTool = new CopyOnWriteArrayList<>();
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(toolCall("1"), AiMessage.from("Berlin")))
                .tools(tools)
                .toolOutputGuardrails(outputGuardrailCompletingOnItsOwnThread())
                .afterToolExecution(execution -> {
                    requestIdsAfterTheTool.add(String.valueOf(REQUEST_ID.get()));
                    threadsAfterTheTool.add(Thread.currentThread().getName());
                })
                .build();
        Flow.Publisher<AiServiceStreamingEvent> events =
                withRequestId("request-42", () -> assistant.chatEvents(USER_MESSAGE));

        // when
        CompletableFuture<Void> completed = new CompletableFuture<>();
        events.subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {}

            @Override
            public void onError(Throwable throwable) {
                completed.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                completed.complete(null);
            }
        });
        completed.get(10, SECONDS);

        // then
        assertThat(tools.requestIdsSeen).containsExactly("request-42");
        assertThat(requestIdsAfterTheTool).containsExactly("request-42");
        assertThat(threadsAfterTheTool).singleElement().isNotEqualTo(GUARDRAIL_THREAD);
    }

    @Test
    void should_capture_context_with_a_provider_that_keeps_the_built_in_executor() throws Exception {

        // given: a provider that only captures context, and returns null to keep the built-in executor
        ExecutorProvider.set(new CapturingExecutorProvider(null));
        Tools tools = new Tools();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(toolCall("1"), AiMessage.from("Berlin")))
                .tools(tools)
                .build();

        // when
        String answer = withRequestId("request-42", () -> assistant.chatAsync(USER_MESSAGE)).get(10, SECONDS);

        // then
        assertThat(answer).isEqualTo("Berlin");
        assertThat(tools.requestIdsSeen).containsExactly("request-42");
    }

    @Test
    void should_lose_the_context_with_an_executor_that_captures_it_on_submit() throws Exception {

        // given: an executor that propagates the context of the submitting thread, as a TaskDecorator does
        ExecutorProvider.set(() -> task -> {
            String submitterRequestId = REQUEST_ID.get();
            executor.execute(() -> runWithRequestId(submitterRequestId, task));
        });
        // and: a model that answers only once the invocation has returned, so the answer is delivered from the
        // model's own thread rather than continued on the caller's thread
        CountDownLatch invocationReturned = new CountDownLatch(1);
        AtomicInteger modelCalls = new AtomicInteger();
        MockChatModel chatModel = MockChatModel.thatResponds(request -> {
            if (modelCalls.incrementAndGet() > 1) {
                return AiMessage.from("Berlin");
            }
            try {
                invocationReturned.await(10, SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return toolCall("1");
        }).thenRepeats();
        Tools tools = new Tools();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(chatModel)
                .tools(tools)
                .build();

        // when
        CompletableFuture<String> future = withRequestId("request-42", () -> assistant.chatAsync(USER_MESSAGE));
        invocationReturned.countDown();
        String answer = future.get(10, SECONDS);

        // then: the tool was submitted from the thread that delivered the model's answer, which has no context
        assertThat(answer).isEqualTo("Berlin");
        assertThat(tools.requestIdsSeen).containsExactly("null");
    }

    @Test
    void should_run_tools_of_streamed_events_with_the_captured_context() throws Exception {

        // given
        ExecutorProvider.set(new CapturingExecutorProvider(executor));
        Tools tools = new Tools();
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(toolCall("1"), AiMessage.from("Berlin")))
                .tools(tools)
                .build();
        Flow.Publisher<AiServiceStreamingEvent> events =
                withRequestId("request-42", () -> assistant.chatEvents(USER_MESSAGE));

        // when: subscribed from another thread, so the stream (and the tool submission) runs without the context
        CompletableFuture<Void> completed = new CompletableFuture<>();
        CompletableFuture.runAsync(() -> events.subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {}

            @Override
            public void onError(Throwable throwable) {
                completed.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                completed.complete(null);
            }
        }));
        completed.get(10, SECONDS);

        // then
        assertThat(tools.requestIdsSeen).containsExactly("request-42");
    }

    @Test
    void should_run_tools_of_a_token_stream_with_the_captured_context() throws Exception {

        // given: MockStreamingChatModel streams on a thread of its own
        ExecutorProvider.set(new CapturingExecutorProvider(executor));
        Tools tools = new Tools();
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(toolCall("1"), AiMessage.from("Berlin")))
                .tools(tools)
                .executeToolsConcurrently(executor)
                .build();

        // when
        CompletableFuture<ChatResponse> response = new CompletableFuture<>();
        withRequestId("request-42", () -> assistant.chatTokenStream(USER_MESSAGE))
                .onPartialResponse(ignored -> {})
                .onCompleteResponse(response::complete)
                .onError(response::completeExceptionally)
                .start();

        // then
        assertThat(response.get(10, SECONDS).aiMessage().text()).isEqualTo("Berlin");
        assertThat(tools.requestIdsSeen).containsExactly("request-42");
    }

    @Test
    void should_process_complete_responses_of_a_token_stream_with_the_captured_context() throws Exception {

        // given: no concurrent tool execution, so the tool runs on the complete response processing executor
        ExecutorProvider.set(new CapturingExecutorProvider(executor));
        Tools tools = new Tools();
        AiServiceContext context = AiServiceContext.create(Assistant.class);
        context.streamingChatModel =
                MockStreamingChatModel.thatResponds(toolCall("1"), AiMessage.from("Berlin"));
        context.toolService.tools(List.of(tools));
        UserMessage userMessage = UserMessage.from(USER_MESSAGE);
        InvocationContext invocationContext = withRequestId("request-42", () -> CapturedContextSupport.captureInto(
                        InvocationContext.builder().chatMemoryId("default").userMessage(userMessage))
                .build());
        TokenStream tokenStream = new AiServiceTokenStream(AiServiceTokenStreamParameters.builder()
                .messages(List.of(userMessage))
                .toolServiceContext(
                        context.toolService.createContext(invocationContext, userMessage, List.of(userMessage)))
                .toolArgumentsErrorHandler(context.toolService.argumentsErrorHandler())
                .toolExecutionErrorHandler(context.toolService.executionErrorHandler())
                .completeResponseProcessingExecutor(executor)
                .context(context)
                .invocationContext(invocationContext)
                .build());

        // when
        CompletableFuture<ChatResponse> response = new CompletableFuture<>();
        tokenStream
                .onPartialResponse(ignored -> {})
                .onCompleteResponse(response::complete)
                .onError(response::completeExceptionally)
                .start();

        // then
        assertThat(response.get(10, SECONDS).aiMessage().text()).isEqualTo("Berlin");
        assertThat(tools.requestIdsSeen).containsExactly("request-42");
    }

    @Test
    void should_run_concurrent_tools_of_a_blocking_call_with_the_captured_context() {

        // given
        ExecutorProvider.set(new CapturingExecutorProvider(executor));
        Tools tools = new Tools();
        // two tool calls in one response, so that they run concurrently
        AiMessage twoToolCalls = AiMessage.from(toolRequest("1"), toolRequest("2"));
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(twoToolCalls, AiMessage.from("Berlin")))
                .tools(tools)
                .executeToolsConcurrently(executor)
                .build();

        // when
        String answer = withRequestId("request-42", () -> assistant.chat(USER_MESSAGE));

        // then
        assertThat(answer).isEqualTo("Berlin");
        assertThat(tools.requestIdsSeen).containsExactly("request-42", "request-42");
    }

    @Test
    void should_run_offloaded_retrieval_with_the_captured_context() throws Exception {

        // given: the query transformation completes on another thread, from which the blocking retrieval is offloaded
        ExecutorProvider.set(new CapturingExecutorProvider(executor));
        List<String> requestIdsSeen = new CopyOnWriteArrayList<>();
        QueryTransformer asyncQueryTransformer = new QueryTransformer() {

            @Override
            public Collection<Query> transform(Query query) {
                return List.of(query);
            }

            @Override
            public CompletableFuture<Collection<Query>> transformAsync(Query query) {
                return CompletableFuture.supplyAsync(() -> List.of(query));
            }
        };
        ContentRetriever blockingRetriever = query -> {
            requestIdsSeen.add(String.valueOf(REQUEST_ID.get()));
            return List.of(Content.from("Berlin is the capital of Germany"));
        };
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds("Berlin"))
                .retrievalAugmentor(DefaultRetrievalAugmentor.builder()
                        .queryTransformer(asyncQueryTransformer)
                        .contentRetriever(blockingRetriever)
                        .offloadBlocking(true)
                        .build())
                .build();

        // when
        String answer = withRequestId("request-42", () -> assistant.chatAsync(USER_MESSAGE)).get(10, SECONDS);

        // then
        assertThat(answer).isEqualTo("Berlin");
        assertThat(requestIdsSeen).containsExactly("request-42");
    }

    @Test
    void should_run_offloaded_embedding_of_the_content_retriever_with_the_captured_context() throws Exception {

        // given: MockEmbeddingModel is blocking only, so the retriever offloads the embedding of the query
        ExecutorProvider.set(new CapturingExecutorProvider(executor));
        List<String> requestIdsSeen = new CopyOnWriteArrayList<>();
        MockEmbeddingModel embeddingModel = spy(MockEmbeddingModel.thatEmbeds(text -> {
                    requestIdsSeen.add(String.valueOf(REQUEST_ID.get()));
                    return new float[] {1f, 2f, 3f};
                })
                .thenRepeats()); // blocking only, without asynchronous support
        doAnswer(invocation -> AsyncNotSupported.failedFuture(MockEmbeddingModel.class, "doEmbedAsync"))
                .when(embeddingModel)
                .doEmbedAsync(any());
        InMemoryEmbeddingStore<TextSegment> embeddingStore = new InMemoryEmbeddingStore<>();
        TextSegment segment = TextSegment.from("Berlin is the capital of Germany");
        embeddingStore.add(embeddingModel.embed(segment).content(), segment);
        requestIdsSeen.clear();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds("Berlin"))
                .contentRetriever(EmbeddingStoreContentRetriever.builder()
                        .embeddingStore(embeddingStore)
                        .embeddingModel(embeddingModel)
                        .offloadBlocking(true)
                        .build())
                .build();

        // when
        String answer = withRequestId("request-42", () -> assistant.chatAsync(USER_MESSAGE)).get(10, SECONDS);

        // then
        assertThat(answer).isEqualTo("Berlin");
        assertThat(requestIdsSeen).containsExactly("request-42");
    }

    @Test
    void should_run_moderation_with_the_captured_context() {

        // given: moderation is only supported for blocking methods, and runs on the executor
        ExecutorProvider.set(new CapturingExecutorProvider(executor));
        List<String> requestIdsSeen = new CopyOnWriteArrayList<>();
        MockModerationModel moderationModel = MockModerationModel.thatModerates(request -> {
            requestIdsSeen.add(String.valueOf(REQUEST_ID.get()));
            return Moderation.notFlagged();
        });
        ModeratedAssistant assistant = AiServices.builder(ModeratedAssistant.class)
                .chatModel(MockChatModel.thatResponds("Berlin"))
                .moderationModel(moderationModel)
                .build();

        // when
        String answer = withRequestId("request-42", () -> assistant.chat(USER_MESSAGE));

        // then
        assertThat(answer).isEqualTo("Berlin");
        assertThat(requestIdsSeen).containsExactly("request-42");
    }

    @Test
    void should_keep_the_context_of_each_invocation_separate() throws Exception {

        // given: the model asks for the tool until it receives the tool's result, so both invocations are independent
        ExecutorProvider.set(new CapturingExecutorProvider(executor));
        Tools tools = new Tools();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(request -> request.messages().get(request.messages().size() - 1)
                                instanceof dev.langchain4j.data.message.ToolExecutionResultMessage
                        ? AiMessage.from("Berlin")
                        : toolCall("1")).thenRepeats())
                .tools(tools)
                .build();

        // when
        CompletableFuture<String> first = withRequestId("request-1", () -> assistant.chatAsync(USER_MESSAGE));
        CompletableFuture<String> second = withRequestId("request-2", () -> assistant.chatAsync(USER_MESSAGE));
        CompletableFuture.allOf(first, second).get(10, SECONDS);

        // then
        assertThat(tools.requestIdsSeen).containsExactlyInAnyOrder("request-1", "request-2");
    }

    @Test
    void should_run_concurrent_retrieval_of_a_blocking_call_with_the_captured_context() {

        // given: two retrievers, so the retrieval augmentor retrieves from both concurrently on its own executor
        ExecutorProvider.set(new CapturingExecutorProvider(executor));
        List<String> requestIdsSeen = new CopyOnWriteArrayList<>();
        ContentRetriever retriever = query -> {
            requestIdsSeen.add(String.valueOf(REQUEST_ID.get()));
            return List.of(Content.from("Berlin is the capital of Germany"));
        };
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds("Berlin"))
                .retrievalAugmentor(DefaultRetrievalAugmentor.builder()
                        .queryRouter(query -> List.of(retriever, retriever))
                        .executor(executor)
                        .build())
                .build();

        // when
        String answer = withRequestId("request-42", () -> assistant.chat(USER_MESSAGE));

        // then
        assertThat(answer).isEqualTo("Berlin");
        assertThat(requestIdsSeen).containsExactly("request-42", "request-42");
    }

    @Test
    void should_fail_a_non_blocking_call_through_its_future_when_the_context_cannot_be_captured() {

        // given
        ExecutorProvider.set(new FailingExecutorProvider());
        MockChatModel chatModel = MockChatModel.thatResponds("Berlin");
        Assistant assistant = AiServices.builder(Assistant.class).chatModel(chatModel).build();

        // when
        CompletableFuture<String> answer = assistant.chatAsync(USER_MESSAGE);

        // then: delivered through the future, like any other failure before the model is called
        assertThat(answer).isCompletedExceptionally();
        assertThatThrownBy(() -> answer.get(10, SECONDS)).hasMessageContaining("cannot capture the context");
        assertThat(chatModel.requests()).isEmpty();
    }

    @Test
    void should_fail_a_blocking_call_when_the_context_cannot_be_captured() {

        // given
        ExecutorProvider.set(new FailingExecutorProvider());
        MockChatModel chatModel = MockChatModel.thatResponds("Berlin");
        Assistant assistant = AiServices.builder(Assistant.class).chatModel(chatModel).build();

        // when-then
        assertThatThrownBy(() -> assistant.chat(USER_MESSAGE)).hasMessageContaining("cannot capture the context");
        assertThat(chatModel.requests()).isEmpty();
    }

    @Test
    void should_work_with_a_provider_that_does_not_capture_context() throws Exception {

        // given: a provider written before captureContext() existed
        ExecutorProvider.set(() -> Runnable::run);
        Tools tools = new Tools();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(toolCall("1"), AiMessage.from("Berlin")))
                .tools(tools)
                .build();

        // when
        String answer = assistant.chatAsync(USER_MESSAGE).get(10, SECONDS);

        // then
        assertThat(answer).isEqualTo("Berlin");
        assertThat(tools.requestIdsSeen).containsExactly("null");
    }

    @Test
    void should_link_ai_service_called_by_tool_to_its_parent_and_keep_the_captured_context() throws Exception {

        // given: the outer tool runs on an executor thread where the captured context is restored, and calls an
        // inner AI Service that captures the context again on that thread
        ExecutorProvider.set(new CapturingExecutorProvider(executor));
        InnerTools innerTools = new InnerTools();
        Assistant inner = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(
                        AiMessage.from(ToolExecutionRequest.builder()
                                .id("1")
                                .name("recordInner")
                                .arguments("{}")
                                .build()),
                        AiMessage.from("Berlin")))
                .tools(innerTools)
                .build();
        OuterTools outerTools = new OuterTools(inner);
        Assistant outer = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(
                        AiMessage.from(ToolExecutionRequest.builder()
                                .id("1")
                                .name("askInner")
                                .arguments("{}")
                                .build()),
                        AiMessage.from("Berlin")))
                .tools(outerTools)
                .build();

        // when
        String answer = withRequestId("request-42", () -> outer.chatAsync(USER_MESSAGE)).get(10, SECONDS);

        // then
        assertThat(answer).isEqualTo("Berlin");
        assertThat(innerTools.requestIdsSeen).containsExactly("request-42");
        assertThat(innerTools.parentInvocationIdsSeen).containsExactly(outerTools.outerInvocationId.get());
        assertThat(outerTools.outerParentInvocationId.get()).isNull();
    }

    static class OuterTools {

        final Assistant inner;
        final AtomicReference<UUID> outerInvocationId = new AtomicReference<>();
        final AtomicReference<UUID> outerParentInvocationId = new AtomicReference<>();

        OuterTools(Assistant inner) {
            this.inner = inner;
        }

        @Tool
        String askInner(InvocationContext invocationContext) {
            outerInvocationId.set(invocationContext.invocationId());
            outerParentInvocationId.set(invocationContext.parentInvocationId());
            return inner.chatAsync(USER_MESSAGE).join();
        }
    }

    static class InnerTools {

        final List<String> requestIdsSeen = new CopyOnWriteArrayList<>();
        final List<UUID> parentInvocationIdsSeen = new CopyOnWriteArrayList<>();

        @Tool
        String recordInner(InvocationContext invocationContext) {
            requestIdsSeen.add(String.valueOf(REQUEST_ID.get()));
            parentInvocationIdsSeen.add(invocationContext.parentInvocationId());
            return "Berlin";
        }
    }

    private static AiMessage toolCall(String id) {
        return AiMessage.from(toolRequest(id));
    }

    private static ToolExecutionRequest toolRequest(String id) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name("capitalOfGermany")
                .arguments("{}")
                .build();
    }

    private static ToolOutputGuardrail outputGuardrailCompletingOnItsOwnThread() {
        return new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                return success();
            }

            @Override
            public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
                return completedOnTheGuardrailThread(success());
            }
        };
    }

    /**
     * A future that a thread of its own completes, with another request ID, once the AI Service waits for it: the AI
     * Service would continue on that thread unless it moves back to the tool executor.
     */
    private static <R> CompletableFuture<R> completedOnTheGuardrailThread(R result) {
        CompletableFuture<R> future = new CompletableFuture<>();
        Thread thread = new Thread(
                () -> runWithRequestId("guardrail", () -> {
                    long deadline = System.nanoTime() + SECONDS.toNanos(10);
                    while ((future.getNumberOfDependents() == 0) && (System.nanoTime() < deadline)) {
                        Thread.onSpinWait();
                    }
                    future.complete(result);
                }),
                GUARDRAIL_THREAD);
        thread.setDaemon(true);
        thread.start();
        return future;
    }

    private static <T> T withRequestId(String requestId, Supplier<T> call) {
        REQUEST_ID.set(requestId);
        try {
            return call.get();
        } finally {
            REQUEST_ID.remove();
        }
    }

    private static void runWithRequestId(String requestId, Runnable task) {
        String previous = REQUEST_ID.get();
        REQUEST_ID.set(requestId);
        try {
            task.run();
        } finally {
            REQUEST_ID.set(previous);
        }
    }

    /**
     * Captures {@link #REQUEST_ID}, as a context-propagation library would capture MDC or a tracing span.
     */
    private record CapturingExecutorProvider(ExecutorService executor, List<Thread> capturingThreads)
            implements ExecutorProvider {

        CapturingExecutorProvider(ExecutorService executor) {
            this(executor, new CopyOnWriteArrayList<>());
        }

        @Override
        public CapturedContext captureContext() {
            capturingThreads.add(Thread.currentThread());
            String captured = REQUEST_ID.get();
            return task -> () -> runWithRequestId(captured, task);
        }
    }

    private static class FailingExecutorProvider implements ExecutorProvider {

        @Override
        public java.util.concurrent.Executor executor() {
            return null;
        }

        @Override
        public CapturedContext captureContext() {
            throw new IllegalStateException("cannot capture the context");
        }
    }
}
