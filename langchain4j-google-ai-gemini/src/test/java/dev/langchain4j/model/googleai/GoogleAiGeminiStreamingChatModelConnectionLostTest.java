package dev.langchain4j.model.googleai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class GoogleAiGeminiStreamingChatModelConnectionLostTest {

    private static final String FIRST_CHUNK =
            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Hello\"}],\"role\":\"model\"}}]}\n\n";

    @Test
    void should_only_report_the_error_when_the_connection_is_lost_during_the_stream() {
        IOException connectionLost = new IOException("Connection reset");
        GoogleAiGeminiStreamingChatModel model = GoogleAiGeminiStreamingChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(new ConnectionLostHttpClient(FIRST_CHUNK, connectionLost)))
                .baseUrl("http://localhost")
                .apiKey("does not matter")
                .modelName("gemini-2.5-flash")
                .build();
        RecordingHandler handler = new RecordingHandler();

        model.chat("Hi", handler);

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasRootCause(connectionLost);
        assertThat(handler.completeResponses).isEmpty();
    }

    /**
     * Streams the given body and then fails with the given exception, like the connection being lost.
     * Like the JDK and OkHttp clients, it calls {@code onClose()} after the parser returns,
     * so after the parser has reported the exception with {@code onError}.
     */
    private static class ConnectionLostHttpClient implements HttpClient {

        private final String body;
        private final IOException failure;

        ConnectionLostHttpClient(String body, IOException failure) {
            this.body = body;
            this.failure = failure;
        }

        @Override
        public SuccessfulHttpResponse execute(HttpRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
            listener.onOpen(SuccessfulHttpResponse.builder().statusCode(200).build());
            InputStream failing = new InputStream() {
                @Override
                public int read() throws IOException {
                    throw failure;
                }
            };
            parser.parse(
                    new SequenceInputStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), failing),
                    listener);
            listener.onClose();
        }
    }

    private static class RecordingHandler implements StreamingChatResponseHandler {

        final List<String> partialResponses = new CopyOnWriteArrayList<>();
        final List<ChatResponse> completeResponses = new CopyOnWriteArrayList<>();
        final List<Throwable> errors = new CopyOnWriteArrayList<>();

        @Override
        public void onPartialResponse(String partialResponse) {
            partialResponses.add(partialResponse);
        }

        @Override
        public void onCompleteResponse(ChatResponse completeResponse) {
            completeResponses.add(completeResponse);
        }

        @Override
        public void onError(Throwable error) {
            errors.add(error);
        }
    }
}
