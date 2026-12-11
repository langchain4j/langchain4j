package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class StreamingToolResultCorrelationTest {

    interface Assistant {
        TokenStream chat(String message);
    }

    static class Tools {
        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String lookup(@P(name = "city") String city, @P(name = "days") int days) {
            calls.add(city);
            if (days < 0) {
                throw new IllegalArgumentException("days must be positive");
            }
            return city + ":" + days;
        }
    }

    @ParameterizedTest
    @CsvSource({
        "true,false,unique", "true,true,unique", "false,false,unique", "false,true,unique",
        "true,false,missing", "true,true,missing", "true,false,duplicate", "true,true,duplicate"
    })
    void should_correlate_results_when_final_arguments_are_reformatted(
            boolean concurrent, boolean toolFails, String ids) throws Exception {
        Tools tools = new Tools();
        String secondDays = toolFails ? "-1" : "2";
        String firstId = ids.equals("missing") ? null : "first";
        String secondId = ids.equals("unique") ? "second" : firstId;
        List<ToolExecutionRequest> streamed = List.of(
                request(firstId, "{\"city\": \"Paris\", \"days\": 1}"),
                request(secondId, "{\"city\": \"Rome\", \"days\": " + secondDays + "}"));
        List<ToolExecutionRequest> completed = List.of(
                request(firstId, "{\"days\":1,\"city\":\"Paris\"}"),
                request(secondId, "{\"days\":" + secondDays + ",\"city\":\"Rome\"}"));
        List<ChatRequest> modelRequests = new ArrayList<>();
        StreamingChatModel model = new StreamingChatModel() {
            @Override
            public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
                modelRequests.add(request);
                if (modelRequests.size() == 1) {
                    for (int i = 0; i < streamed.size(); i++) {
                        handler.onCompleteToolCall(new CompleteToolCall(i, streamed.get(i)));
                    }
                    handler.onCompleteResponse(ChatResponse.builder()
                            .aiMessage(AiMessage.from(completed))
                            .build());
                } else {
                    handler.onCompleteResponse(ChatResponse.builder()
                            .aiMessage(AiMessage.from("done"))
                            .build());
                }
            }
        };
        var builder =
                AiServices.builder(Assistant.class).streamingChatModel(model).tools(tools);
        // Complete the second tool first, without timing-dependent sleeps.
        if (concurrent) {
            List<Runnable> pending = new ArrayList<>();
            builder.executeToolsConcurrently(task -> {
                pending.add(task);
                if (pending.size() == 2) {
                    pending.get(1).run();
                    pending.get(0).run();
                }
            });
        }
        Assistant assistant = builder.build();
        CompletableFuture<ChatResponse> response = new CompletableFuture<>();

        assistant
                .chat("Look up Paris and Rome")
                .onCompleteResponse(response::complete)
                .onError(response::completeExceptionally)
                .start();

        assertThat(response.get(5, TimeUnit.SECONDS).aiMessage().text()).isEqualTo("done");
        assertThat(tools.calls)
                .containsExactlyElementsOf(concurrent ? List.of("Rome", "Paris") : List.of("Paris", "Rome"));
        assertThat(modelRequests).hasSize(2);
        List<ToolExecutionResultMessage> results = modelRequests.get(1).messages().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .toList();
        assertThat(results).hasSize(2);
        assertThat(results.get(0).id()).isEqualTo(firstId);
        assertThat(results.get(0).toolName()).isEqualTo("lookup");
        assertThat(results.get(0).text()).isEqualTo("Paris:1");
        assertThat(results.get(1).id()).isEqualTo(secondId);
        assertThat(results.get(1).toolName()).isEqualTo("lookup");
        assertThat(results.get(1).text()).isEqualTo(toolFails ? "days must be positive" : "Rome:2");
    }

    /** A tool that returns a different result on every call, so two equal calls that collapsed are visible. */
    static class CountingTools {

        final AtomicInteger runs = new AtomicInteger();
        private final int failingRun;

        CountingTools(int failingRun) {
            this.failingRun = failingRun;
        }

        @Tool
        String roll() {
            var run = runs.incrementAndGet();
            if (run == failingRun) {
                throw new IllegalArgumentException("boom " + run);
            }
            return "roll:" + run;
        }
    }

    /**
     * Two tool calls of one round that are equal, as a model that sends no tool call ids makes them: each keeps its
     * own result.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_keep_two_equal_tool_calls_apart(boolean concurrent) throws Exception {
        var tools = new CountingTools(0);

        var results = runEqualCalls(tools, concurrent);

        assertThat(tools.runs).hasValue(2);
        assertThat(results)
                .hasSize(2)
                .extracting(ToolExecutionResultMessage::text)
                // the second call runs first when the tools run concurrently: each result stays at its own position
                .containsExactly(concurrent ? "roll:2" : "roll:1", concurrent ? "roll:1" : "roll:2");
    }

    /** The failure of one of two equal calls does not replace the result of the other, and is not lost. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_keep_the_failure_of_one_of_two_equal_tool_calls(boolean concurrent) throws Exception {
        var tools = new CountingTools(2);

        var results = runEqualCalls(tools, concurrent);

        assertThat(tools.runs).hasValue(2);
        assertThat(results)
                .hasSize(2)
                .extracting(ToolExecutionResultMessage::text)
                .containsExactly(concurrent ? "boom 2" : "roll:1", concurrent ? "roll:1" : "boom 2");
    }

    private static List<ToolExecutionResultMessage> runEqualCalls(CountingTools tools, boolean concurrent)
            throws Exception {
        var call = request(null, "{}", "roll");
        List<ToolExecutionRequest> announced = List.of(call, call);
        var model = MockStreamingChatModel.thatResponds(AiMessage.from(announced), AiMessage.from("done"));
        var builder =
                AiServices.builder(Assistant.class).streamingChatModel(model).tools(tools);
        if (concurrent) {
            List<Runnable> pending = new ArrayList<>();
            builder.executeToolsConcurrently(task -> {
                pending.add(task);
                if (pending.size() == 2) {
                    pending.get(1).run();
                    pending.get(0).run();
                }
            });
        }
        var assistant = builder.build();
        var response = new CompletableFuture<ChatResponse>();

        assistant
                .chat("Roll twice")
                .onCompleteResponse(response::complete)
                .onError(response::completeExceptionally)
                .start();

        assertThat(response.get(5, TimeUnit.SECONDS).aiMessage().text()).isEqualTo("done");
        assertThat(model.requests()).hasSize(2);
        return model.requests().get(1).messages().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .toList();
    }

    static Stream<Arguments> announcedPositions() {
        return Stream.of(
                Arguments.of(Named.of("from position 2", Map.of(0, 2, 1, 3))),
                Arguments.of(Named.of("only the second one", Map.of(1, 1))),
                Arguments.of(Named.of("none", Map.of())));
    }

    /**
     * The tools run concurrently, as their tool calls are announced, and each tool call is answered at its position in
     * the response, whatever position it was announced at, also when it was not announced.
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
                .executeToolsConcurrently(Runnable::run)
                .build();
        var response = new CompletableFuture<ChatResponse>();

        assistant
                .chat("Look up Paris and Rome")
                .onCompleteResponse(response::complete)
                .onError(response::completeExceptionally)
                .start();

        assertThat(response.get(5, TimeUnit.SECONDS).aiMessage().text()).isEqualTo("done");
        assertThat(tools.calls).containsExactlyInAnyOrder("Paris", "Rome");
        assertThat(mock.requests().get(1).messages().stream()
                        .filter(ToolExecutionResultMessage.class::isInstance)
                        .map(ToolExecutionResultMessage.class::cast))
                .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                .containsExactly(tuple("first", "Paris:1"), tuple("second", "Rome:2"));
    }

    /**
     * When a tool error fails the invocation, each tool call of the response gets one result in the chat memory, at
     * its position in the response, whatever position it was announced at.
     */
    @ParameterizedTest(name = "announced {0}")
    @MethodSource("announcedPositions")
    void should_answer_each_tool_call_of_a_failed_round_once_whatever_position_it_was_announced_at(
            Map<Integer, Integer> announcedPositions) {
        var tools = new Tools();
        var mock = MockStreamingChatModel.thatResponds(
                AiMessage.from(
                        request("first", "{\"city\": \"Paris\", \"days\": 1}"),
                        request("second", "{\"city\": \"Rome\", \"days\": -1}")),
                AiMessage.from("done"));
        var memory = MessageWindowChatMemory.withMaxMessages(10);
        var assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(StreamingTestModels.announcingToolCallsAt(mock, announcedPositions))
                .tools(tools)
                .chatMemory(memory)
                .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                .executeToolsConcurrently(Runnable::run)
                .build();
        var response = new CompletableFuture<ChatResponse>();

        assistant
                .chat("Look up Paris and Rome")
                .onCompleteResponse(response::complete)
                .onError(response::completeExceptionally)
                .start();

        assertThat(response).failsWithin(5, TimeUnit.SECONDS);
        assertThat(memory.messages().stream()
                        .filter(ToolExecutionResultMessage.class::isInstance)
                        .map(ToolExecutionResultMessage.class::cast))
                .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                .containsExactly(
                        tuple("first", "Paris:1"),
                        tuple("second", "Tool 'lookup' failed, so the request was stopped"));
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
                .executeToolsConcurrently(Runnable::run)
                .build();
        var response = new CompletableFuture<ChatResponse>();

        assistant
                .chat("Look up Paris and Rome")
                .onCompleteResponse(response::complete)
                .onError(response::completeExceptionally)
                .start();

        assertThat(response)
                .failsWithin(5, TimeUnit.SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalStateException.class)
                .withMessageContaining("announced a tool call at position 5, but its response has 2 tool calls");
        assertThat(tools.calls).containsExactly("Paris");
        assertThat(mock.requests()).hasSize(1);
        // the calls of the round cannot be matched to the calls of the response: no result is saved for them
        assertThat(memory.messages()).noneMatch(ToolExecutionResultMessage.class::isInstance);
        assertThat(response.handle((ignored, error) -> error).join().getSuppressed())
                .isEmpty();
    }

    private static ToolExecutionRequest request(String id, String arguments, String name) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name(name)
                .arguments(arguments)
                .build();
    }

    private static ToolExecutionRequest request(String id, String arguments) {
        return request(id, arguments, "lookup");
    }
}
