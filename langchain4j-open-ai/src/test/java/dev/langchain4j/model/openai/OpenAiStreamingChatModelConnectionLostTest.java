package dev.langchain4j.model.openai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEvent;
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

class OpenAiStreamingChatModelConnectionLostTest {

    private static final String FIRST_CHUNK =
            "data: {\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello\"}}]}\n\n";

    @Test
    void should_only_report_the_error_when_the_connection_is_lost_during_the_stream() {
        IOException connectionLost = new IOException("Connection reset");
        RecordingHandler handler = chat(new ConnectionLostHttpClient(FIRST_CHUNK, connectionLost));

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasRootCause(connectionLost);
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_report_only_one_error_when_the_connection_is_lost_before_the_first_event() {
        IOException connectionLost = new IOException("Connection reset");
        RecordingHandler handler = chat(new ConnectionLostHttpClient("", connectionLost));

        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasRootCause(connectionLost);
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_only_report_the_error_when_the_stream_contains_an_error_event() {
        String chunk = FIRST_CHUNK.substring("data: ".length()).trim();
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(List.of(
                new ServerSentEvent(null, chunk),
                new ServerSentEvent("error", "{\"error\":{\"message\":\"overloaded\"}}"),
                new ServerSentEvent(null, "[DONE]")));

        RecordingHandler handler = chat(httpClient);

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasMessageContaining("overloaded");
        assertThat(handler.completeResponses).isEmpty();
    }

    private static RecordingHandler chat(HttpClient httpClient) {
        OpenAiStreamingChatModel model = OpenAiStreamingChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .baseUrl("http://localhost")
                .apiKey("does not matter")
                .modelName("gpt-4o-mini")
                .build();
        RecordingHandler handler = new RecordingHandler();
        model.chat("Hi", handler);
        return handler;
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
