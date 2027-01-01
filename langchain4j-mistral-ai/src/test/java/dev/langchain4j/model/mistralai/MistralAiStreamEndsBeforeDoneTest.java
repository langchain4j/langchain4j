package dev.langchain4j.model.mistralai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.exception.RetriableException;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.Response;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class MistralAiStreamEndsBeforeDoneTest {

    private static final String MODEL = "mistral-large-latest";

    private static final ServerSentEvent TEXT_EVENT = new ServerSentEvent(
            null,
            "{\"id\":\"abc\",\"model\":\"%s\",\"choices\":[{\"index\":0,\"delta\":{\"content\":[{\"type\":\"text\",\"text\":\"Hi\"}]}}]}"
                    .formatted(MODEL));
    private static final ServerSentEvent FINISH_EVENT = new ServerSentEvent(
            null,
            "{\"id\":\"abc\",\"model\":\"%s\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}"
                    .formatted(MODEL));
    private static final ServerSentEvent DONE_EVENT = new ServerSentEvent(null, "[DONE]");

    @Test
    void chat_should_fail_when_the_stream_ends_before_DONE() {
        RecordingChatHandler handler = chat(List.of(TEXT_EVENT));

        assertThat(handler.completeResponses).isEmpty();
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0))
                .isInstanceOf(RetriableException.class)
                .hasMessage("Mistral AI stream ended before the [DONE] event");
    }

    @Test
    void chat_should_name_the_finish_reason_when_the_stream_ends_after_it_but_before_DONE() {
        RecordingChatHandler handler = chat(List.of(TEXT_EVENT, FINISH_EVENT));

        assertThat(handler.completeResponses).isEmpty();
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0))
                .isInstanceOf(RetriableException.class)
                .hasMessage("Mistral AI stream ended before the [DONE] event (finish reason STOP was received)");
    }

    @Test
    void chat_should_complete_once_and_not_fail_when_the_stream_ends_after_DONE() {
        RecordingChatHandler handler = chat(List.of(TEXT_EVENT, FINISH_EVENT, DONE_EVENT));

        assertThat(handler.errors).isEmpty();
        assertThat(handler.completeResponses).hasSize(1);
        assertThat(handler.completeResponses.get(0).aiMessage().text()).isEqualTo("Hi");
    }

    @Test
    void fim_should_fail_when_the_stream_ends_before_DONE() {
        RecordingFimHandler handler = fim(List.of(TEXT_EVENT, FINISH_EVENT));

        assertThat(handler.completeResponses).isEmpty();
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0))
                .isInstanceOf(RetriableException.class)
                .hasMessage("Mistral AI stream ended before the [DONE] event (finish reason STOP was received)");
    }

    @Test
    void fim_should_complete_once_and_not_fail_when_the_stream_ends_after_DONE() {
        RecordingFimHandler handler = fim(List.of(TEXT_EVENT, FINISH_EVENT, DONE_EVENT));

        assertThat(handler.errors).isEmpty();
        assertThat(handler.completeResponses).hasSize(1);
        assertThat(handler.completeResponses.get(0).content()).isEqualTo("Hi");
    }

    private static RecordingChatHandler chat(List<ServerSentEvent> events) {
        StreamingChatModel model = MistralAiStreamingChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(MockHttpClient.thatAlwaysResponds(events)))
                .apiKey("test-api-key")
                .modelName(MODEL)
                .build();
        RecordingChatHandler handler = new RecordingChatHandler();
        model.chat("hello", handler); // MockHttpClient delivers all events and onClose() synchronously
        return handler;
    }

    private static RecordingFimHandler fim(List<ServerSentEvent> events) {
        MistralAiStreamingFimModel model = MistralAiStreamingFimModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(MockHttpClient.thatAlwaysResponds(events)))
                .apiKey("test-api-key")
                .modelName("codestral-latest")
                .build();
        RecordingFimHandler handler = new RecordingFimHandler();
        model.generate("def add", handler);
        return handler;
    }

    private static class RecordingChatHandler implements StreamingChatResponseHandler {

        final List<ChatResponse> completeResponses = new CopyOnWriteArrayList<>();
        final List<Throwable> errors = new CopyOnWriteArrayList<>();

        @Override
        public void onCompleteResponse(ChatResponse completeResponse) {
            completeResponses.add(completeResponse);
        }

        @Override
        public void onError(Throwable error) {
            errors.add(error);
        }
    }

    private static class RecordingFimHandler implements StreamingResponseHandler<String> {

        final List<Response<String>> completeResponses = new CopyOnWriteArrayList<>();
        final List<Throwable> errors = new CopyOnWriteArrayList<>();

        @Override
        public void onNext(String token) {}

        @Override
        public void onComplete(Response<String> response) {
            completeResponses.add(response);
        }

        @Override
        public void onError(Throwable error) {
            errors.add(error);
        }
    }
}
