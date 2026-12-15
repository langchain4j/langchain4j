package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatModelStreamingEvent;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.service.AiServiceStreamingEvent.CompleteToolCallEvent;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * {@link AiServices#maxToolCallingRoundTrips(int)} in every return style of an AI Service: each model response that
 * requests tools consumes one round, whatever the number of calls it holds, and a final text answer consumes none.
 */
class AiServiceRoundTripLimitTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String LIMIT_EXCEEDED =
            "Something is wrong, exceeded 1 tool calling round trips (maxToolCallingRoundTrips)";
    private static final ToolSpecification PING =
            ToolSpecification.builder().name("ping").description("Pings").build();

    enum Mode {
        BLOCKING,
        COMPLETABLE_FUTURE,
        TOKEN_STREAM,
        PUBLISHER
    }

    interface BlockingAssistant {
        String chat(String message);
    }

    interface FutureAssistant {
        CompletableFuture<String> chat(String message);
    }

    interface TokenStreamAssistant {
        TokenStream chat(String message);
    }

    interface PublisherAssistant {
        Flow.Publisher<AiServiceStreamingEvent> chat(String message);
    }

    private final List<String> executedCalls = new CopyOnWriteArrayList<>();
    private final List<String> announcedCalls = new CopyOnWriteArrayList<>();

    /** Runs in every return style: the non-blocking ones need {@link ToolExecutor#executeAsync}. */
    private final ToolExecutor ping = new ToolExecutor() {
        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            executedCalls.add(request.id());
            return "pong";
        }

        @Override
        public CompletableFuture<ToolExecutionResult> executeAsync(
                ToolExecutionRequest request, InvocationContext context) {
            return CompletableFuture.completedFuture(ToolExecutionResult.builder()
                    .resultText(execute(request, context.chatMemoryId()))
                    .build());
        }
    };

    private static ToolExecutionRequest pingCall(String id) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name("ping")
                .arguments("{}")
                .build();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_text_answer_after_the_last_allowed_tool_round_completes_the_invocation(Mode mode) {
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        List<AiMessage> responses = List.of(AiMessage.from(pingCall("call-1")), AiMessage.from("Done."));

        Run run = runWithRoundLimit(mode, responses, memory, 1);

        assertThat(run.failure()).isNull();
        assertThat(run.answer()).isEqualTo("Done.");
        assertThat(run.requests()).hasSize(2);
        assertThat(executedCalls).containsExactly("call-1");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_text_answer_consumes_no_round(Mode mode) {
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);

        Run run = runWithRoundLimit(mode, List.of(AiMessage.from("Done.")), memory, 0);

        assertThat(run.failure()).isNull();
        assertThat(run.answer()).isEqualTo("Done.");
        assertThat(run.requests()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_response_with_two_tool_calls_consumes_one_round(Mode mode) {
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        List<AiMessage> responses =
                List.of(AiMessage.from(pingCall("call-1"), pingCall("call-2")), AiMessage.from("Done."));

        Run run = runWithRoundLimit(mode, responses, memory, 1);

        assertThat(run.failure()).isNull();
        assertThat(run.answer()).isEqualTo("Done.");
        assertThat(run.requests()).hasSize(2);
        assertThat(executedCalls).containsExactlyInAnyOrder("call-1", "call-2");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_tool_round_over_the_limit_fails_the_invocation_and_keeps_only_the_answered_round_in_memory(Mode mode) {
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        List<AiMessage> responses = List.of(AiMessage.from(pingCall("call-1")), AiMessage.from(pingCall("call-2")));

        Run run = runWithRoundLimit(mode, responses, memory, 1);

        assertThat(run.failure()).isExactlyInstanceOf(RuntimeException.class).hasMessage(LIMIT_EXCEEDED);
        assertThat(run.requests()).hasSize(2);
        assertThat(executedCalls).containsExactly("call-1");
        assertThat(memory.messages())
                .hasSize(3)
                .last()
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        result -> assertThat(result.id()).isEqualTo("call-1"));
    }

    /**
     * A call that the model announces while it streams the response of a round over the limit is not started, even
     * when tools start as soon as they are announced. The limit error is reported once the complete response arrives.
     */
    @ParameterizedTest
    @EnumSource(
            value = Mode.class,
            names = {"TOKEN_STREAM", "PUBLISHER"})
    void a_tool_announced_in_a_round_over_the_limit_never_starts(Mode mode) {
        ManualExecutor toolExecutor = new ManualExecutor();
        GatedStreamingChatModel model = new GatedStreamingChatModel(
                List.of(AiMessage.from(pingCall("call-1")), AiMessage.from(pingCall("call-2"))), 1);
        Object assistant = buildStreamingAssistant(mode, model, toolExecutor);

        CompletableFuture<String> answer = startAssistantInvocation(mode, assistant);
        // runs call-1, after which the second request is sent and the model announces call-2
        toolExecutor.runTasksUntil(model.toolCallsAnnounced());
        toolExecutor.runPendingTasks();

        assertThat(answer).isNotDone();
        assertThat(executedCalls).containsExactly("call-1");

        model.releaseResponse();
        Throwable failure = awaitInvocationFailure(answer, toolExecutor);

        assertThat(failure).isExactlyInstanceOf(RuntimeException.class).hasMessage(LIMIT_EXCEEDED);
        assertThat(executedCalls).containsExactly("call-1");
        if (mode == Mode.PUBLISHER) {
            assertThat(announcedCalls).containsExactly("call-1", "call-2");
        }
    }

    /**
     * The calls that the model announces in the last round within the limit can all start before the complete response
     * arrives: the round, not each call, consumes the budget.
     */
    @ParameterizedTest
    @EnumSource(
            value = Mode.class,
            names = {"TOKEN_STREAM", "PUBLISHER"})
    void every_tool_announced_in_the_last_allowed_round_starts_before_the_response_completes(Mode mode) {
        ManualExecutor toolExecutor = new ManualExecutor();
        GatedStreamingChatModel model = new GatedStreamingChatModel(
                List.of(AiMessage.from(pingCall("call-1"), pingCall("call-2")), AiMessage.from("Done.")), 0);
        Object assistant = buildStreamingAssistant(mode, model, toolExecutor);

        CompletableFuture<String> answer = startAssistantInvocation(mode, assistant);
        toolExecutor.runTasksUntil(model.toolCallsAnnounced());
        toolExecutor.runPendingTasks();

        assertThat(answer).isNotDone();
        assertThat(executedCalls).containsExactlyInAnyOrder("call-1", "call-2");

        model.releaseResponse();
        toolExecutor.runTasksUntil(answer);

        assertThat(answer).isCompletedWithValue("Done.");
        assertThat(executedCalls).containsExactlyInAnyOrder("call-1", "call-2");
        assertThat(model.requests()).hasSize(2);
    }

    private record Run(String answer, Throwable failure, List<ChatRequest> requests) {}

    private Run runWithRoundLimit(
            Mode mode, List<AiMessage> responses, ChatMemory memory, int maxToolCallingRoundTrips) {
        MockChatModel chatModel = MockChatModel.thatResponds(responses);
        MockStreamingChatModel streamingChatModel = MockStreamingChatModel.thatResponds(responses);
        AiServices<?> builder =
                switch (mode) {
                    case BLOCKING -> AiServices.builder(BlockingAssistant.class).chatModel(chatModel);
                    case COMPLETABLE_FUTURE ->
                        AiServices.builder(FutureAssistant.class).chatModel(chatModel);
                    case TOKEN_STREAM ->
                        AiServices.builder(TokenStreamAssistant.class).streamingChatModel(streamingChatModel);
                    case PUBLISHER ->
                        AiServices.builder(PublisherAssistant.class).streamingChatModel(streamingChatModel);
                };

        Object assistant = builder.chatMemory(memory)
                .tools(Map.of(PING, ping))
                .maxToolCallingRoundTrips(maxToolCallingRoundTrips)
                .build();

        CompletableFuture<String> answer = startAssistantInvocation(mode, assistant);
        Throwable failure = answer.handle((ignored, error) -> error)
                .orTimeout(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                .join();
        Supplier<List<ChatRequest>> requests =
                switch (mode) {
                    case BLOCKING, COMPLETABLE_FUTURE -> chatModel::requests;
                    case TOKEN_STREAM, PUBLISHER -> streamingChatModel::requests;
                };
        return new Run((failure == null) ? answer.join() : null, unwrapCompletionException(failure), requests.get());
    }

    /** Starts the announced tool calls on {@code toolExecutor} as soon as the model announces them. */
    private Object buildStreamingAssistant(Mode mode, StreamingChatModel model, Executor toolExecutor) {
        AiServices<?> builder =
                switch (mode) {
                    case TOKEN_STREAM -> AiServices.builder(TokenStreamAssistant.class);
                    case PUBLISHER -> AiServices.builder(PublisherAssistant.class);
                    case BLOCKING, COMPLETABLE_FUTURE ->
                        throw new IllegalArgumentException("Not a streaming mode: " + mode);
                };
        return builder.streamingChatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                .tools(Map.of(PING, ping))
                .executeToolsConcurrently(toolExecutor)
                .maxToolCallingRoundTrips(1)
                .build();
    }

    private CompletableFuture<String> startAssistantInvocation(Mode mode, Object assistant) {
        var answer = new CompletableFuture<String>();
        switch (mode) {
            case BLOCKING -> {
                try {
                    answer.complete(((BlockingAssistant) assistant).chat("Ping"));
                } catch (RuntimeException e) {
                    answer.completeExceptionally(e);
                }
            }
            case COMPLETABLE_FUTURE ->
                ((FutureAssistant) assistant).chat("Ping").whenComplete((text, error) -> {
                    if (error != null) {
                        answer.completeExceptionally(error);
                    } else {
                        answer.complete(text);
                    }
                });
            case TOKEN_STREAM ->
                ((TokenStreamAssistant) assistant)
                        .chat("Ping")
                        .onPartialResponse(ignored -> {})
                        .onCompleteResponse(
                                response -> answer.complete(response.aiMessage().text()))
                        .onError(answer::completeExceptionally)
                        .start();
            case PUBLISHER ->
                ((PublisherAssistant) assistant)
                        .chat("Ping")
                        .subscribe(new AnswerSubscriber(answer, announcedCalls::add));
        }
        return answer;
    }

    private static Throwable awaitInvocationFailure(CompletableFuture<String> answer, ManualExecutor toolExecutor) {
        toolExecutor.runTasksUntil(answer);
        return unwrapCompletionException(
                answer.handle((ignored, error) -> error).join());
    }

    private static Throwable unwrapCompletionException(Throwable error) {
        return ((error instanceof CompletionException) && (error.getCause() != null)) ? error.getCause() : error;
    }

    /**
     * Completes {@code answer} with the final response of a publisher invocation, or with its failure, and reports the
     * id of each announced tool call.
     */
    private static final class AnswerSubscriber implements Flow.Subscriber<AiServiceStreamingEvent> {

        private final CompletableFuture<String> answer;
        private final Consumer<String> announcedCalls;

        AnswerSubscriber(CompletableFuture<String> answer, Consumer<String> announcedCalls) {
            this.answer = answer;
            this.announcedCalls = announcedCalls;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(AiServiceStreamingEvent event) {
            if (event instanceof AiServiceStreamingEvent.FinalResponseEvent finalResponse) {
                answer.complete(finalResponse.chatResponse().aiMessage().text());
            } else if (event instanceof CompleteToolCallEvent completeToolCall) {
                announcedCalls.accept(completeToolCall
                        .completeToolCall()
                        .toolExecutionRequest()
                        .id());
            }
        }

        @Override
        public void onError(Throwable error) {
            answer.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            answer.complete(null);
        }
    }

    /** Runs the tasks given to it only when the test asks, on the test's thread. */
    private static final class ManualExecutor implements Executor {

        private final BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();

        @Override
        public void execute(Runnable task) {
            tasks.add(task);
        }

        /** Runs the tasks as they arrive until {@code condition} completes. */
        void runTasksUntil(CompletableFuture<?> condition) {
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (!condition.isDone()) {
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("Timed out waiting for the condition");
                }
                Runnable task = pollNextTask(10);
                if (task != null) {
                    task.run();
                }
            }
        }

        /** Runs the tasks given so far, and the tasks that they give. */
        void runPendingTasks() {
            for (Runnable task = tasks.poll(); task != null; task = tasks.poll()) {
                task.run();
            }
        }

        private Runnable pollNextTask(long millis) {
            try {
                return tasks.poll(millis, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    /**
     * Streams scripted responses, each on a new thread: a {@link CompleteToolCall} per tool call, then the complete
     * response. For the response at {@code gatedResponse}, it reports {@link #toolCallsAnnounced()} once its tool calls are
     * announced, and holds the complete response back until {@link #releaseResponse()}.
     */
    private static final class GatedStreamingChatModel implements StreamingChatModel {

        private final List<AiMessage> responses;
        private final int gatedResponse;
        private final List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        private final CompletableFuture<Void> announced = new CompletableFuture<>();
        private final CompletableFuture<Void> release = new CompletableFuture<>();

        GatedStreamingChatModel(List<AiMessage> responses, int gatedResponse) {
            this.responses = responses;
            this.gatedResponse = gatedResponse;
        }

        CompletableFuture<Void> toolCallsAnnounced() {
            return announced;
        }

        void releaseResponse() {
            release.complete(null);
        }

        List<ChatRequest> requests() {
            return requests;
        }

        @Override
        public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
            int index = recordRequest(chatRequest);
            runOnModelThread(
                    () -> streamResponse(index, event -> {
                        if (event instanceof CompleteToolCall completeToolCall) {
                            handler.onCompleteToolCall(completeToolCall);
                        } else if (event instanceof CompleteResponse completeResponse) {
                            handler.onCompleteResponse(completeResponse.chatResponse());
                        }
                    }),
                    handler::onError);
        }

        @Override
        public Flow.Publisher<ChatModelStreamingEvent> doChat(ChatRequest chatRequest) {
            int index = recordRequest(chatRequest);
            return subscriber -> {
                // delivers each event on the thread that submits it
                SubmissionPublisher<ChatModelStreamingEvent> publisher = new SubmissionPublisher<>(Runnable::run, 16);
                publisher.subscribe(subscriber);
                runOnModelThread(
                        () -> {
                            streamResponse(index, publisher::submit);
                            publisher.close();
                        },
                        publisher::closeExceptionally);
            };
        }

        private synchronized int recordRequest(ChatRequest chatRequest) {
            requests.add(chatRequest);
            return requests.size() - 1;
        }

        private void streamResponse(int index, Consumer<ChatModelStreamingEvent> events) {
            AiMessage aiMessage = responses.get(index);
            List<ToolExecutionRequest> toolCalls =
                    aiMessage.hasToolExecutionRequests() ? aiMessage.toolExecutionRequests() : List.of();
            for (int i = 0; i < toolCalls.size(); i++) {
                events.accept(new CompleteToolCall(i, toolCalls.get(i)));
            }
            if (index == gatedResponse) {
                announced.complete(null);
                awaitResponseRelease();
            }
            events.accept(new CompleteResponse(
                    ChatResponse.builder().aiMessage(aiMessage).build()));
        }

        private void awaitResponseRelease() {
            try {
                release.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            } catch (Exception e) {
                throw new IllegalStateException("The response was not released", e);
            }
        }

        private static void runOnModelThread(Runnable streaming, Consumer<Throwable> onError) {
            Thread thread = new Thread(
                    () -> {
                        try {
                            streaming.run();
                        } catch (RuntimeException e) {
                            onError.accept(e);
                        }
                    },
                    "gated-model");
            thread.setDaemon(true);
            thread.start();
        }
    }
}
