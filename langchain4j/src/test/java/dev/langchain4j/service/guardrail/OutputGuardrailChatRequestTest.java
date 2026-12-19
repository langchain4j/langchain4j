package dev.langchain4j.service.guardrail;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.guardrail.config.OutputGuardrailsConfig;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Output guardrails receive the request that produced the response they check: the last request of the tool loop, and
 * after a reprompt the request of the reprompted call, with the tool round trips it made.
 */
class OutputGuardrailChatRequestTest {

    interface SyncAssistant {
        String chat(String message);
    }

    interface AsyncAssistant {
        CompletableFuture<String> chat(String message);
    }

    interface TokenStreamAssistant {
        TokenStream chat(String message);
    }

    interface PublisherAssistant {
        Flow.Publisher<String> chat(String message);
    }

    enum Mode {
        SYNC,
        ASYNC,
        TOKEN_STREAM,
        PUBLISHER
    }

    static final AiMessage TOOL_CALL = messageWithLookupCall("call-1");

    private static AiMessage messageWithLookupCall(String id) {
        return AiMessage.from(ToolExecutionRequest.builder()
                .id(id)
                .name("lookup")
                .arguments("{}")
                .build());
    }

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"SYNC", "ASYNC"})
    void a_tool_call_during_a_reprompt_uses_the_reprompt_conversation_without_storing_it(Mode mode)
            throws Exception {
        var memory = MessageWindowChatMemory.withMaxMessages(20);
        var rejected = AiMessage.from("BAD answer");
        var question = UserMessage.from("Look it up");
        var correction = UserMessage.from("Answer better");

        var requests = chatAndCollectRequests(
                mode,
                new RecordingGuardrail(),
                services -> services.chatMemory(memory),
                rejected,
                TOOL_CALL,
                AiMessage.from("good"));

        assertThat(memory.messages()).containsExactly(question, rejected);
        assertThat(requests).hasSize(3);
        var retry = requests.get(1);
        var followUp = requests.get(2);
        assertThat(retry.messages()).containsExactly(question, rejected, correction);
        assertThat(followUp.messages())
                .hasSize(5)
                .startsWith(question, rejected, correction, TOOL_CALL)
                .last()
                .isInstanceOfSatisfying(ToolExecutionResultMessage.class, result -> assertThat(result)
                        .returns("lookup", ToolExecutionResultMessage::toolName)
                        .returns("looked up", ToolExecutionResultMessage::text));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_receive_the_last_request_of_the_tool_loop(Mode mode) throws Exception {

        RecordingGuardrail guardrail = new RecordingGuardrail();

        List<ChatRequest> modelRequests = chat(mode, guardrail, TOOL_CALL, AiMessage.from("good"));

        assertThat(modelRequests).hasSize(2);
        assertThat(guardrail.chatRequests).containsExactly(modelRequests.get(1));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_receive_the_request_of_the_reprompted_call_with_its_tool_round_trip(Mode mode) throws Exception {

        RecordingGuardrail guardrail = new RecordingGuardrail();

        List<ChatRequest> modelRequests =
                chat(mode, guardrail, AiMessage.from("BAD answer"), TOOL_CALL, AiMessage.from("good"));

        assertThat(modelRequests).hasSize(3);
        assertThat(guardrail.chatRequests).containsExactly(modelRequests.get(0), modelRequests.get(2));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_receive_the_requests_of_calls_without_tool_round_trips(Mode mode) throws Exception {

        RecordingGuardrail guardrail = new RecordingGuardrail();

        List<ChatRequest> modelRequests = chat(mode, guardrail, AiMessage.from("BAD answer"), AiMessage.from("good"));

        assertThat(modelRequests).hasSize(2);
        assertThat(guardrail.chatRequests).containsExactly(modelRequests.get(0), modelRequests.get(1));
    }

    /**
     * Each reprompt that requests tools runs its own tool loop, with its own {@code maxToolCallingRoundTrips} budget:
     * the rounds of the main loop and of earlier reprompts do not count against it.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void each_reprompt_should_get_its_own_tool_calling_round_trip_budget(Mode mode) throws Exception {

        RecordingGuardrail guardrail = new RecordingGuardrail();

        // three tool rounds in one invocation with a limit of 2: one in the main loop, one in each of two reprompts
        List<ChatRequest> modelRequests = chatAndCollectRequests(
                mode,
                guardrail,
                services -> services.maxToolCallingRoundTrips(2)
                        .outputGuardrailsConfig(
                                OutputGuardrailsConfig.builder().maxRetries(3).build()),
                messageWithLookupCall("call-1"),
                AiMessage.from("BAD answer"),
                messageWithLookupCall("call-2"),
                AiMessage.from("BAD again"),
                messageWithLookupCall("call-3"),
                AiMessage.from("good"));

        assertThat(modelRequests).hasSize(6);
        assertThat(List.of(modelRequests.get(1), modelRequests.get(3), modelRequests.get(5)))
                .extracting(request -> request.messages().get(request.messages().size() - 1))
                .allSatisfy(message -> assertThat(message).isInstanceOf(ToolExecutionResultMessage.class));
        assertThat(guardrail.chatRequests).hasSize(3);
    }

    private static List<ChatRequest> chat(Mode mode, OutputGuardrail guardrail, AiMessage... answers) throws Exception {
        return chatAndCollectRequests(mode, guardrail, services -> {}, answers);
    }

    private static List<ChatRequest> chatAndCollectRequests(
            Mode mode, OutputGuardrail guardrail, Consumer<AiServices<?>> configure, AiMessage... answers)
            throws Exception {
        return switch (mode) {
            case SYNC -> {
                var model = MockChatModel.thatResponds(List.of(answers));
                var services = AiServices.builder(SyncAssistant.class)
                        .chatModel(model)
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                        .tools(new Tools())
                        .outputGuardrails(guardrail);
                configure.accept(services);
                assertThat(services.build().chat("Look it up")).isEqualTo("good");
                yield model.requests();
            }
            case ASYNC -> {
                var model = MockChatModel.thatResponds(List.of(answers));
                var services = AiServices.builder(AsyncAssistant.class)
                        .chatModel(model)
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                        .tools(new Tools())
                        .outputGuardrails(guardrail);
                configure.accept(services);
                assertThat(services.build().chat("Look it up").get(10, SECONDS)).isEqualTo("good");
                yield model.requests();
            }
            case TOKEN_STREAM -> {
                var model = MockStreamingChatModel.thatResponds(List.of(answers));
                var future = new CompletableFuture<String>();
                var services = AiServices.builder(TokenStreamAssistant.class)
                        .streamingChatModel(model)
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                        .tools(new Tools())
                        .outputGuardrails(guardrail);
                configure.accept(services);
                services.build()
                        .chat("Look it up")
                        .onCompleteResponse(
                                response -> future.complete(response.aiMessage().text()))
                        .onError(future::completeExceptionally)
                        .start();
                assertThat(future.get(10, SECONDS)).isEqualTo("good");
                yield model.requests();
            }
            case PUBLISHER -> {
                var model = MockStreamingChatModel.thatResponds(List.of(answers));
                var services = AiServices.builder(PublisherAssistant.class)
                        .streamingChatModel(model)
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                        .tools(new Tools())
                        .outputGuardrails(guardrail);
                configure.accept(services);
                assertThat(subscribeAndAwait(services.build().chat("Look it up")))
                        .isEqualTo("good");
                yield model.requests();
            }
        };
    }

    public static class Tools {

        @Tool("looks something up")
        public String lookup() {
            return "looked up";
        }
    }

    private static final class RecordingGuardrail implements OutputGuardrail {

        final List<ChatRequest> chatRequests = new CopyOnWriteArrayList<>();

        @Override
        public OutputGuardrailResult validate(OutputGuardrailRequest request) {
            chatRequests.add(request.chatRequest());
            return request.responseFromLLM().aiMessage().text().startsWith("BAD")
                    ? reprompt("bad", "Answer better")
                    : success();
        }

        @Override
        public CompletableFuture<OutputGuardrailResult> validateAsync(OutputGuardrailRequest request) {
            return CompletableFuture.completedFuture(validate(request));
        }
    }

    private static String subscribeAndAwait(Flow.Publisher<String> publisher) throws InterruptedException {
        List<String> items = new CopyOnWriteArrayList<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String item) {
                items.add(item);
            }

            @Override
            public void onError(Throwable throwable) {
                error.set(throwable);
                latch.countDown();
            }

            @Override
            public void onComplete() {
                latch.countDown();
            }
        });
        assertThat(latch.await(10, SECONDS)).isTrue();
        assertThat(error.get()).isNull();
        return String.join("", items);
    }
}
