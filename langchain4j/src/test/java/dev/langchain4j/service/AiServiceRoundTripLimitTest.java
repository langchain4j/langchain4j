package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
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
    private static final ToolSpecification PING = ToolSpecification.builder()
            .name("ping")
            .description("Pings")
            .build();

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

        Run run = run(mode, responses, memory, 1);

        assertThat(run.failure()).isNull();
        assertThat(run.answer()).isEqualTo("Done.");
        assertThat(run.requests()).hasSize(2);
        assertThat(executedCalls).containsExactly("call-1");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_text_answer_consumes_no_round(Mode mode) {
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);

        Run run = run(mode, List.of(AiMessage.from("Done.")), memory, 0);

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

        Run run = run(mode, responses, memory, 1);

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

        Run run = run(mode, responses, memory, 1);

        assertThat(run.failure()).isExactlyInstanceOf(RuntimeException.class).hasMessage(LIMIT_EXCEEDED);
        assertThat(run.requests()).hasSize(2);
        // the call of the allowed round ran once; whether a streaming style also starts the call of the round over the
        // limit, before the limit is checked, is the subject of the eager start correction (#7218)
        assertThat(executedCalls).filteredOn("call-1"::equals).hasSize(1);
        assertThat(memory.messages())
                .hasSize(3)
                .last()
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        result -> assertThat(result.id()).isEqualTo("call-1"));
    }

    private record Run(String answer, Throwable failure, List<ChatRequest> requests) {}

    private Run run(Mode mode, List<AiMessage> responses, ChatMemory memory, int maxToolCallingRoundTrips) {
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

        CompletableFuture<String> answer = start(mode, assistant);
        Throwable failure = answer.handle((ignored, error) -> error)
                .orTimeout(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                .join();
        Supplier<List<ChatRequest>> requests =
                switch (mode) {
                    case BLOCKING, COMPLETABLE_FUTURE -> chatModel::requests;
                    case TOKEN_STREAM, PUBLISHER -> streamingChatModel::requests;
                };
        return new Run((failure == null) ? answer.join() : null, unwrap(failure), requests.get());
    }

    private static CompletableFuture<String> start(Mode mode, Object assistant) {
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
            case PUBLISHER -> ((PublisherAssistant) assistant).chat("Ping").subscribe(new AnswerSubscriber(answer));
        }
        return answer;
    }

    private static Throwable unwrap(Throwable error) {
        return ((error instanceof CompletionException) && (error.getCause() != null)) ? error.getCause() : error;
    }

    /** Completes {@code answer} with the final response of a publisher invocation, or with its failure. */
    private static final class AnswerSubscriber implements Flow.Subscriber<AiServiceStreamingEvent> {

        private final CompletableFuture<String> answer;

        AnswerSubscriber(CompletableFuture<String> answer) {
            this.answer = answer;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(AiServiceStreamingEvent event) {
            if (event instanceof AiServiceStreamingEvent.FinalResponseEvent finalResponse) {
                answer.complete(finalResponse.chatResponse().aiMessage().text());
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
}
