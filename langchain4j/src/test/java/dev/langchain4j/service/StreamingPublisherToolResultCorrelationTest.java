package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatModelStreamingEvent;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import mutiny.zero.ZeroPublisher;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The reactive AI Service starts every tool as soon as its {@link CompleteToolCall} is announced, then looks up
 * what it started for each tool call of the final response. Providers do not always report the same tool call
 * identically in both places, and a tool must still be executed exactly once.
 */
class StreamingPublisherToolResultCorrelationTest {

    interface Assistant {
        Flow.Publisher<String> chat(String message);
    }

    static class Tools {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String lookup(@P(name = "city") String city, @P(name = "days") int days) {
            calls.add(city);
            return city + ":" + days;
        }
    }

    /**
     * Announces tool calls with the arguments as streamed and reports them re-serialized (different key order
     * and spacing) in the final response, the way {@code BedrockStreamingChatModel} did.
     */
    static class ReformattingArgumentsModel implements StreamingChatModel {

        final List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        private final List<ToolExecutionRequest> announced;
        private final List<ToolExecutionRequest> reported;

        ReformattingArgumentsModel(List<ToolExecutionRequest> announced, List<ToolExecutionRequest> reported) {
            this.announced = announced;
            this.reported = reported;
        }

        @Override
        public Flow.Publisher<ChatModelStreamingEvent> doChat(ChatRequest chatRequest) {
            requests.add(chatRequest);
            List<ChatModelStreamingEvent> events = new ArrayList<>();
            if (requests.size() == 1) {
                for (int i = 0; i < announced.size(); i++) {
                    events.add(new CompleteToolCall(i, announced.get(i)));
                }
                events.add(new CompleteResponse(ChatResponse.builder()
                        .aiMessage(AiMessage.from(reported))
                        .build()));
            } else {
                events.add(new CompleteResponse(
                        ChatResponse.builder().aiMessage(AiMessage.from("done")).build()));
            }
            return ZeroPublisher.fromIterable(events);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_execute_an_announced_tool_call_once(boolean announce) throws Exception {

        List<ToolExecutionRequest> announced =
                announce ? List.of(request("first", "{\"city\": \"Paris\", \"days\": 1}")) : List.of();
        List<ToolExecutionRequest> reported = List.of(request("first", "{\"days\":1,\"city\":\"Paris\"}"));

        Tools tools = new Tools();
        ReformattingArgumentsModel model = new ReformattingArgumentsModel(announced, reported);
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .tools(tools)
                .build();

        await(assistant.chat("Look up Paris"));

        assertThat(tools.calls).containsExactly("Paris");
        assertThat(resultMessagesOfSecondRequest(model)).singleElement().satisfies(result -> {
            assertThat(result.id()).isEqualTo("first");
            assertThat(result.text()).isEqualTo("Paris:1");
        });
    }

    @Test
    void should_keep_tool_calls_apart_when_they_share_an_id() throws Exception {

        List<ToolExecutionRequest> announced = List.of(
                request("same", "{\"city\": \"Paris\", \"days\": 1}"), request("same", "{\"city\": \"Rome\", \"days\": 2}"));
        List<ToolExecutionRequest> reported = List.of(
                request("same", "{\"days\":1,\"city\":\"Paris\"}"), request("same", "{\"days\":2,\"city\":\"Rome\"}"));

        Tools tools = new Tools();
        ReformattingArgumentsModel model = new ReformattingArgumentsModel(announced, reported);
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .tools(tools)
                .build();

        await(assistant.chat("Look up Paris and Rome"));

        // the two tools run concurrently, so only the number of executions is deterministic, not their order
        assertThat(tools.calls).containsExactlyInAnyOrder("Paris", "Rome");
        List<ToolExecutionResultMessage> results = resultMessagesOfSecondRequest(model);
        assertThat(results).hasSize(2);
        assertThat(results.get(0).text()).isEqualTo("Paris:1");
        assertThat(results.get(1).text()).isEqualTo("Rome:2");
    }

    @Test
    void should_execute_each_of_two_equal_announced_tool_calls_once() throws Exception {

        List<ToolExecutionRequest> announced = List.of(
                request("same", "{\"city\": \"Paris\", \"days\": 1}"),
                request("same", "{\"city\": \"Paris\", \"days\": 1}"));
        List<ToolExecutionRequest> reported = List.of(
                request("same", "{\"days\":1,\"city\":\"Paris\"}"), request("same", "{\"days\":1,\"city\":\"Paris\"}"));

        Tools tools = new Tools();
        ReformattingArgumentsModel model = new ReformattingArgumentsModel(announced, reported);
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .tools(tools)
                .build();

        await(assistant.chat("Look up Paris twice"));

        assertThat(tools.calls).containsExactly("Paris", "Paris");
        assertThat(resultMessagesOfSecondRequest(model))
                .extracting(ToolExecutionResultMessage::text)
                .containsExactly("Paris:1", "Paris:1");
    }

    @Test
    void should_answer_a_tool_call_under_its_request_in_the_final_response() throws Exception {

        List<ToolExecutionRequest> announced = List.of(request("streamed-id", "{\"city\": \"Paris\", \"days\": 1}"));
        List<ToolExecutionRequest> reported = List.of(request("final-id", "{\"days\":1,\"city\":\"Paris\"}"));

        Tools tools = new Tools();
        List<ToolExecutedEvent> events = new CopyOnWriteArrayList<>();
        ReformattingArgumentsModel model = new ReformattingArgumentsModel(announced, reported);
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .tools(tools)
                .registerListener((ToolExecutedEventListener) events::add)
                .build();

        await(assistant.chat("Look up Paris"));

        // the history holds the tool call of the final response, so its result must answer that call
        assertThat(tools.calls).containsExactly("Paris");
        assertThat(resultMessagesOfSecondRequest(model)).singleElement().satisfies(result -> {
            assertThat(result.id()).isEqualTo("final-id");
            assertThat(result.text()).isEqualTo("Paris:1");
        });
        assertThat(events).singleElement().extracting(ToolExecutedEvent::request).isEqualTo(reported.get(0));
    }

    @Test
    void should_answer_a_tool_call_whose_arguments_a_guardrail_rewrote_under_its_request_in_the_final_response()
            throws Exception {

        List<ToolExecutionRequest> announced = List.of(request("streamed-id", "{\"city\": \"Paris\", \"days\": 1}"));
        List<ToolExecutionRequest> reported = List.of(request("final-id", "{\"days\":1,\"city\":\"Paris\"}"));
        ToolInputGuardrail toRome = new ToolInputGuardrail() {
            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                return successWith("{\"city\":\"Rome\",\"days\":1}");
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                return CompletableFuture.completedFuture(validate(request));
            }
        };

        Tools tools = new Tools();
        List<ToolExecutedEvent> events = new CopyOnWriteArrayList<>();
        ReformattingArgumentsModel model = new ReformattingArgumentsModel(announced, reported);
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .tools(tools)
                .toolInputGuardrails(toRome)
                .registerListener((ToolExecutedEventListener) events::add)
                .build();

        await(assistant.chat("Look up Paris"));

        assertThat(tools.calls).containsExactly("Rome");
        assertThat(resultMessagesOfSecondRequest(model)).singleElement().satisfies(result -> {
            assertThat(result.id()).isEqualTo("final-id");
            assertThat(result.text()).endsWith("Rome:1");
        });
        assertThat(events)
                .singleElement()
                .extracting(ToolExecutedEvent::request)
                .returns("final-id", ToolExecutionRequest::id)
                .returns("{\"city\":\"Rome\",\"days\":1}", ToolExecutionRequest::arguments);
    }

    /** A tool that returns a different result on every call, so two equal calls that collapsed are visible. */
    static class CountingTools {

        final AtomicInteger runs = new AtomicInteger();

        @Tool
        String roll() {
            return "roll:" + runs.incrementAndGet();
        }
    }

    @Test
    void should_keep_tool_calls_apart_when_they_are_equal() throws Exception {

        var call = ToolExecutionRequest.builder().name("roll").arguments("{}").build();
        List<ToolExecutionRequest> announced = List.of(call, call);

        var tools = new CountingTools();
        var model = new ReformattingArgumentsModel(announced, announced);
        var assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .tools(tools)
                .build();

        await(assistant.chat("Roll twice"));

        assertThat(tools.runs).hasValue(2);
        assertThat(resultMessagesOfSecondRequest(model))
                .hasSize(2)
                .extracting(ToolExecutionResultMessage::text)
                .containsExactlyInAnyOrder("roll:1", "roll:2");
    }

    @Test
    void should_start_a_tool_call_that_was_not_announced_at_its_position() throws Exception {

        List<ToolExecutionRequest> announced = List.of(request("first", "{\"city\": \"Paris\", \"days\": 1}"));
        List<ToolExecutionRequest> reported = List.of(
                request("first", "{\"days\":1,\"city\":\"Paris\"}"), request("second", "{\"days\":2,\"city\":\"Rome\"}"));

        Tools tools = new Tools();
        ReformattingArgumentsModel model = new ReformattingArgumentsModel(announced, reported);
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .tools(tools)
                .build();

        await(assistant.chat("Look up Paris and Rome"));

        assertThat(tools.calls).containsExactlyInAnyOrder("Paris", "Rome");
        List<ToolExecutionResultMessage> results = resultMessagesOfSecondRequest(model);
        assertThat(results).hasSize(2);
        assertThat(results.get(0).text()).isEqualTo("Paris:1");
        assertThat(results.get(1).text()).isEqualTo("Rome:2");
    }

    static Stream<Arguments> announcedPositions() {
        return Stream.of(
                Arguments.of(Named.of("from position 2", Map.of(0, 2, 1, 3))),
                Arguments.of(Named.of("only the second one", Map.of(1, 1))),
                Arguments.of(Named.of("none", Map.of())));
    }

    /**
     * Each tool call is answered at its position in the response, whatever position it was announced at, also when it
     * was not announced.
     */
    @ParameterizedTest(name = "announced {0}")
    @MethodSource("announcedPositions")
    void should_answer_each_tool_call_at_its_position_whatever_position_it_was_announced_at(
            Map<Integer, Integer> announcedPositions) throws Exception {
        var tools = new Tools();
        var mock = MockStreamingChatModel.thatResponds(
                AiMessage.from(
                        request("first", "{\"city\": \"Paris\", \"days\": 1}"),
                        request("second", "{\"city\": \"Rome\", \"days\": 2}")),
                AiMessage.from("done"));
        var assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(StreamingTestModels.announcingToolCallsAt(mock, announcedPositions))
                .tools(tools)
                .build();

        await(assistant.chat("Look up Paris and Rome"));

        assertThat(tools.calls).containsExactlyInAnyOrder("Paris", "Rome");
        assertThat(mock.requests().get(1).messages().stream()
                        .filter(ToolExecutionResultMessage.class::isInstance)
                        .map(ToolExecutionResultMessage.class::cast))
                .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                .containsExactly(tuple("first", "Paris:1"), tuple("second", "Rome:2"));
    }

    @Test
    void should_fail_when_a_tool_call_is_announced_at_a_position_the_response_does_not_have() {
        var tools = new Tools();
        var memory = MessageWindowChatMemory.withMaxMessages(10);
        var mock = MockStreamingChatModel.thatResponds(
                AiMessage.from(
                        request("first", "{\"city\": \"Paris\", \"days\": 1}"),
                        request("second", "{\"city\": \"Rome\", \"days\": 2}")),
                AiMessage.from("done"));
        var assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(StreamingTestModels.announcingToolCallsAt(mock, Map.of(0, 5)))
                .tools(tools)
                .chatMemory(memory)
                .build();

        assertThat(completionOf(assistant.chat("Look up Paris and Rome")))
                .failsWithin(10, TimeUnit.SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalStateException.class)
                .withMessageContaining("announced a tool call at position 5, but its response has 2 tool calls");
        assertThat(tools.calls).containsExactly("Paris");
        assertThat(mock.requests()).hasSize(1);
        // the calls of the round cannot be matched to the calls of the response: no result is saved for them
        assertThat(memory.messages()).noneMatch(ToolExecutionResultMessage.class::isInstance);
    }

    private static ToolExecutionRequest request(String id, String arguments) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name("lookup")
                .arguments(arguments)
                .build();
    }

    private static List<ToolExecutionResultMessage> resultMessagesOfSecondRequest(ReformattingArgumentsModel model) {
        assertThat(model.requests).hasSize(2);
        return model.requests.get(1).messages().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .toList();
    }

    private static void await(Flow.Publisher<String> publisher) throws Exception {
        completionOf(publisher).get(10, TimeUnit.SECONDS);
    }

    private static CompletableFuture<Void> completionOf(Flow.Publisher<String> publisher) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        publisher.subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String partialResponse) {}

            @Override
            public void onError(Throwable error) {
                completion.completeExceptionally(error);
            }

            @Override
            public void onComplete() {
                completion.complete(null);
            }
        });
        return completion;
    }
}
