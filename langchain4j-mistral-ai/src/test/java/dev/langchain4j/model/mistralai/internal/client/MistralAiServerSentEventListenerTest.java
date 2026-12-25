package dev.langchain4j.model.mistralai.internal.client;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventParsingHandle;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.Response;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class MistralAiServerSentEventListenerTest {

    private static final ServerSentEvent TEXT_EVENT = new ServerSentEvent(
            null,
            "{\"id\":\"abc\",\"model\":\"mistral-large-latest\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hi\"}}]}");

    @Test
    void should_not_report_an_error_when_the_stream_is_closed_after_the_caller_cancelled_it() {
        RecordingChatHandler handler = new RecordingChatHandler();
        MistralAiServerSentEventListener listener = new MistralAiServerSentEventListener(handler, false);
        TestParsingHandle parsingHandle = new TestParsingHandle();

        listener.onEvent(TEXT_EVENT, new ServerSentEventContext(parsingHandle));
        parsingHandle.cancel();
        listener.onClose();

        assertThat(handler.errors).isEmpty();
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void chat_should_report_only_the_transport_error_when_the_stream_is_closed_after_it() {
        RecordingChatHandler handler = new RecordingChatHandler();
        MistralAiServerSentEventListener listener = new MistralAiServerSentEventListener(handler, false);
        RuntimeException transportError = new RuntimeException("connection reset");

        listener.onEvent(TEXT_EVENT, new ServerSentEventContext(new TestParsingHandle()));
        listener.onError(transportError);
        listener.onClose();

        assertThat(handler.errors).containsExactly(transportError);
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void fim_should_report_only_the_transport_error_when_the_stream_is_closed_after_it() {
        RecordingFimHandler handler = new RecordingFimHandler();
        MistralAiFimServerSentEventListener listener =
                new MistralAiFimServerSentEventListener(handler, (content, toolExecutionRequests) -> content);
        RuntimeException transportError = new RuntimeException("connection reset");

        listener.onEvent(TEXT_EVENT);
        listener.onError(transportError);
        listener.onClose();

        assertThat(handler.errors).containsExactly(transportError);
        assertThat(handler.completeResponses).isEmpty();
    }

    private static class TestParsingHandle implements ServerSentEventParsingHandle {

        private volatile boolean cancelled;

        @Override
        public void cancel() {
            cancelled = true;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }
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
