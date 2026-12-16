package dev.langchain4j.model.mistralai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class MistralAiStreamingChatModelToolCallsTest {

    private static final String MODEL = "mistral-small-latest";

    private static final ToolExecutionRequest MUNICH = ToolExecutionRequest.builder()
            .id("aXk3mP0Qz")
            .name("getWeather")
            .arguments("{\"city\": \"Munich\"}")
            .build();

    private static final ToolExecutionRequest PARIS = ToolExecutionRequest.builder()
            .id("bQ1nT5rWd")
            .name("getWeather")
            .arguments("{\"city\": \"Paris\"}")
            .build();

    // Mistral sends whole tool calls, all of them under index 0
    private static final String MUNICH_CALL =
            "{\"id\":\"aXk3mP0Qz\",\"function\":{\"name\":\"getWeather\",\"arguments\":\"{\\\"city\\\": \\\"Munich\\\"}\"},\"index\":0}";
    private static final String PARIS_CALL =
            "{\"id\":\"bQ1nT5rWd\",\"function\":{\"name\":\"getWeather\",\"arguments\":\"{\\\"city\\\": \\\"Paris\\\"}\"},\"index\":0}";

    @Test
    void should_keep_several_tool_calls_of_one_chunk() {
        // given
        List<ServerSentEvent> events = List.of(finishingToolCalls(MUNICH_CALL, PARIS_CALL), done());

        // when
        RecordingHandler handler = chat(events);

        // then
        ChatResponse response = handler.response();
        assertThat(response.aiMessage().toolExecutionRequests()).containsExactly(MUNICH, PARIS);
        assertThat(handler.callbacks)
                .containsExactly(new CompleteToolCall(0, MUNICH), new CompleteToolCall(1, PARIS), response);
        assertThat(handler.unmappedRawEvents).isEmpty();
    }

    @Test
    void should_complete_tool_calls_with_the_chunk_that_finishes() {
        // given
        List<ServerSentEvent> events = List.of(finishingToolCalls(MUNICH_CALL, PARIS_CALL));

        // when
        RecordingHandler handler = chat(events);

        // then
        assertThat(handler.callbacks).containsExactly(new CompleteToolCall(0, MUNICH), new CompleteToolCall(1, PARIS));
    }

    @Test
    void should_keep_tool_calls_of_several_chunks() {
        // given
        List<ServerSentEvent> events = List.of(toolCalls(MUNICH_CALL), finishingToolCalls(PARIS_CALL), done());

        // when
        RecordingHandler handler = chat(events);

        // then
        ChatResponse response = handler.response();
        assertThat(response.aiMessage().toolExecutionRequests()).containsExactly(MUNICH, PARIS);
        assertThat(handler.callbacks)
                .containsExactly(new CompleteToolCall(0, MUNICH), new CompleteToolCall(1, PARIS), response);
        assertThat(handler.unmappedRawEvents).isEmpty();
    }

    @Test
    void should_keep_tool_calls_without_ids_apart() {
        // given
        List<ServerSentEvent> events = List.of(
                toolCalls("{\"function\":{\"name\":\"getWeather\",\"arguments\":\"{\\\"city\\\": \\\"Munich\\\"}\"}}"),
                finishingToolCalls("{\"function\":{\"name\":\"getTime\",\"arguments\":\"{}\"}}"),
                done());

        // when
        RecordingHandler handler = chat(events);

        // then
        assertThat(handler.response().aiMessage().toolExecutionRequests())
                .extracting(ToolExecutionRequest::name, ToolExecutionRequest::arguments)
                .containsExactly(tuple("getWeather", "{\"city\": \"Munich\"}"), tuple("getTime", "{}"));
    }

    @Test
    void should_join_tool_call_streamed_in_pieces() {
        // given
        List<ServerSentEvent> events = List.of(
                toolCalls(
                        "{\"id\":\"aXk3mP0Qz\",\"type\":\"function\",\"index\":0,\"function\":{\"name\":\"getWeather\",\"arguments\":\"\"}}"),
                toolCalls("{\"index\":0,\"function\":{\"arguments\":\"{\\\"city\\\"\"}}"),
                toolCalls("{\"index\":0,\"function\":{\"arguments\":\": \\\"Munich\\\"}\"}}"),
                finish(),
                done());

        // when
        RecordingHandler handler = chat(events);

        // then
        ChatResponse response = handler.response();
        assertThat(response.aiMessage().toolExecutionRequests()).containsExactly(MUNICH);
        assertThat(handler.callbacks).containsExactly(new CompleteToolCall(0, MUNICH), response);
        assertThat(handler.unmappedRawEvents).isEmpty();
    }

    @Test
    void should_join_tool_calls_streamed_in_pieces_one_after_another() {
        // given
        List<ServerSentEvent> events = List.of(
                toolCalls(
                        "{\"id\":\"aXk3mP0Qz\",\"index\":0,\"function\":{\"name\":\"getWeather\",\"arguments\":\"\"}}"),
                toolCalls("{\"index\":0,\"function\":{\"arguments\":\"{\\\"city\\\": \\\"Munich\\\"}\"}}"),
                toolCalls(
                        "{\"id\":\"bQ1nT5rWd\",\"index\":1,\"function\":{\"name\":\"getWeather\",\"arguments\":\"\"}}"),
                toolCalls("{\"index\":1,\"function\":{\"arguments\":\"{\\\"city\\\": \\\"Paris\\\"}\"}}"),
                finish(),
                done());

        // when
        RecordingHandler handler = chat(events);

        // then
        ChatResponse response = handler.response();
        assertThat(response.aiMessage().toolExecutionRequests()).containsExactly(MUNICH, PARIS);
        assertThat(handler.callbacks)
                .containsExactly(new CompleteToolCall(0, MUNICH), new CompleteToolCall(1, PARIS), response);
        assertThat(handler.unmappedRawEvents).isEmpty();
    }

    @Test
    void should_complete_tool_call_when_stream_ends_without_finish_reason() {
        // given
        List<ServerSentEvent> events = List.of(toolCalls(MUNICH_CALL), done());

        // when
        RecordingHandler handler = chat(events);

        // then
        ChatResponse response = handler.response();
        assertThat(response.aiMessage().toolExecutionRequests()).containsExactly(MUNICH);
        assertThat(handler.callbacks).containsExactly(new CompleteToolCall(0, MUNICH), response);
        assertThat(handler.unmappedRawEvents).isEmpty();
    }

    @Test
    void should_report_only_events_without_content_or_tool_calls_as_unmapped() {
        // given
        ServerSentEvent roleEvent = new ServerSentEvent(
                null,
                "{\"id\":\"abc123\",\"model\":\"%s\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\"}}]}"
                        .formatted(MODEL));
        List<ServerSentEvent> events = List.of(roleEvent, toolCalls(MUNICH_CALL), finish(), done());

        // when
        RecordingHandler handler = chat(events);

        // then
        ChatResponse response = handler.response();
        assertThat(handler.callbacks).containsExactly(new CompleteToolCall(0, MUNICH), response);
        assertThat(handler.unmappedRawEvents).containsExactly(roleEvent);
    }

    private static RecordingHandler chat(List<ServerSentEvent> events) {
        StreamingChatModel model = MistralAiStreamingChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(MockHttpClient.thatAlwaysResponds(events)))
                .apiKey("test-api-key")
                .modelName(MODEL)
                .build();
        RecordingHandler handler = new RecordingHandler();
        model.chat("What is the weather in Munich and Paris?", handler);
        return handler;
    }

    private static ServerSentEvent toolCalls(String... toolCalls) {
        return new ServerSentEvent(
                null,
                "{\"id\":\"abc123\",\"model\":\"%s\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[%s]}}]}"
                        .formatted(MODEL, String.join(",", toolCalls)));
    }

    private static ServerSentEvent finishingToolCalls(String... toolCalls) {
        return new ServerSentEvent(
                null,
                "{\"id\":\"abc123\",\"model\":\"%s\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\",\"tool_calls\":[%s]},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":20,\"total_tokens\":30}}"
                        .formatted(MODEL, String.join(",", toolCalls)));
    }

    private static ServerSentEvent finish() {
        return new ServerSentEvent(
                null,
                "{\"id\":\"abc123\",\"model\":\"%s\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\"},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":20,\"total_tokens\":30}}"
                        .formatted(MODEL));
    }

    private static ServerSentEvent done() {
        return new ServerSentEvent(null, "[DONE]");
    }

    private static class RecordingHandler implements StreamingChatResponseHandler {

        private final List<Object> callbacks = new ArrayList<>();
        private final List<Object> unmappedRawEvents = new ArrayList<>();
        private final CompletableFuture<ChatResponse> future = new CompletableFuture<>();

        @Override
        public void onCompleteToolCall(CompleteToolCall completeToolCall) {
            callbacks.add(completeToolCall);
        }

        @Override
        public void onUnmappedRawEvent(Object rawEvent) {
            unmappedRawEvents.add(rawEvent);
        }

        @Override
        public void onCompleteResponse(ChatResponse completeResponse) {
            callbacks.add(completeResponse);
            future.complete(completeResponse);
        }

        @Override
        public void onError(Throwable error) {
            future.completeExceptionally(error);
        }

        ChatResponse response() {
            try {
                return future.get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }
}
