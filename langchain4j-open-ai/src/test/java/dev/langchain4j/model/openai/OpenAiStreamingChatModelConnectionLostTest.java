package dev.langchain4j.model.openai;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.Response;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A local {@link HttpServer} sends a canned SSE body. To simulate a lost connection, it announces one byte more
 * than it sends and then closes the connection, so the HTTP client fails while reading the body.
 */
class OpenAiStreamingChatModelConnectionLostTest {

    private static final String HELLO_CHUNK =
            "{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello\"}}]}";

    private static final String WORLD_CHUNK =
            "{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\" world\"}}]}";

    private static final String ERROR_EVENT = "event: error\ndata: {\"error\":{\"message\":\"overloaded\"}}\n\n";

    private HttpServer server;
    private volatile String body;
    private volatile int missingBytes;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = body.getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length + missingBytes);
            exchange.getResponseBody().write(bytes);
            exchange.getResponseBody().flush();
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void should_only_report_the_error_when_the_connection_is_lost_during_the_stream() throws Exception {
        loseConnectionAfter(sse(HELLO_CHUNK));

        RecordingHandler handler = chat();

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasRootCauseInstanceOf(IOException.class);
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_complete_when_the_connection_is_lost_after_the_end_of_the_stream() throws Exception {
        loseConnectionAfter(sse(HELLO_CHUNK) + sse(WORLD_CHUNK) + sse("[DONE]"));

        RecordingHandler handler = chat();

        assertThat(handler.partialResponses).containsExactly("Hello", " world");
        assertThat(handler.errors).isEmpty();
        assertThat(handler.completeResponses).hasSize(1);
        assertThat(handler.completeResponses.get(0).aiMessage().text()).isEqualTo("Hello world");
    }

    @Test
    void should_report_only_one_error_when_the_connection_is_lost_before_the_first_event() throws Exception {
        loseConnectionAfter("");

        RecordingHandler handler = chat();

        assertThat(handler.partialResponses).isEmpty();
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasRootCauseInstanceOf(IOException.class);
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_only_report_the_error_when_the_stream_contains_an_error_event() throws Exception {
        respondWith(sse(HELLO_CHUNK) + ERROR_EVENT + sse("[DONE]"));

        RecordingHandler handler = chat();

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasMessageContaining("overloaded");
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_ignore_events_after_an_error_event() throws Exception {
        respondWith(sse(HELLO_CHUNK) + ERROR_EVENT + sse(WORLD_CHUNK) + sse("[DONE]"));

        RecordingHandler handler = chat();

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasMessageContaining("overloaded");
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_report_only_one_error_when_the_connection_is_lost_after_an_error_event() throws Exception {
        loseConnectionAfter(sse(HELLO_CHUNK) + ERROR_EVENT);

        RecordingHandler handler = chat();

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasMessageContaining("overloaded");
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_only_report_the_error_when_a_chunk_cannot_be_parsed() throws Exception {
        respondWith(sse(HELLO_CHUNK) + sse("{not json") + sse(WORLD_CHUNK) + sse("[DONE]"));

        RecordingHandler handler = chat();

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_keep_streaming_and_complete_when_a_language_model_callback_throws() throws Exception {
        respondWith(sse(completionChunk("Hello")) + sse(completionChunk(" world")) + sse("[DONE]"));
        OpenAiStreamingLanguageModel model = OpenAiStreamingLanguageModel.builder()
                .baseUrl(baseUrl())
                .apiKey("does not matter")
                .modelName("gpt-3.5-turbo-instruct")
                .build();
        RuntimeException userException = new RuntimeException("user code failed");
        List<String> tokens = new CopyOnWriteArrayList<>();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        List<Response<String>> completeResponses = new CopyOnWriteArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        model.generate("Hi", new StreamingResponseHandler<>() {

            @Override
            public void onNext(String token) {
                tokens.add(token);
                throw userException;
            }

            @Override
            public void onComplete(Response<String> response) {
                completeResponses.add(response);
                completed.countDown();
            }

            @Override
            public void onError(Throwable error) {
                errors.add(error);
            }
        });

        assertThat(completed.await(10, SECONDS)).isTrue();
        assertThat(tokens).containsExactly("Hello", " world");
        assertThat(errors).hasSize(2);
        assertThat(errors).containsOnly(userException);
        assertThat(completeResponses).hasSize(1);
        assertThat(completeResponses.get(0).content()).isEqualTo("Hello world");
    }

    private void respondWith(String body) {
        this.body = body;
        this.missingBytes = 0;
    }

    private void loseConnectionAfter(String body) {
        this.body = body;
        this.missingBytes = 1;
    }

    private String baseUrl() {
        return "http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":"
                + server.getAddress().getPort();
    }

    private RecordingHandler chat() throws InterruptedException {
        OpenAiStreamingChatModel model = OpenAiStreamingChatModel.builder()
                .baseUrl(baseUrl())
                .apiKey("does not matter")
                .modelName("gpt-4o-mini")
                .build();
        RecordingHandler handler = new RecordingHandler();
        model.chat("Hi", handler);
        assertThat(handler.terminated.await(10, SECONDS)).isTrue();
        Thread.sleep(500); // proves that no second error or completion follows
        return handler;
    }

    private static String sse(String data) {
        return "data: " + data + "\n\n";
    }

    private static String completionChunk(String text) {
        return "{\"id\":\"cmpl-1\",\"object\":\"text_completion\",\"created\":1,\"model\":\"gpt-3.5-turbo-instruct\",\"choices\":[{\"index\":0,\"text\":\""
                + text + "\"}]}";
    }

    private static class RecordingHandler implements StreamingChatResponseHandler {

        final List<String> partialResponses = new CopyOnWriteArrayList<>();
        final List<ChatResponse> completeResponses = new CopyOnWriteArrayList<>();
        final List<Throwable> errors = new CopyOnWriteArrayList<>();
        final CountDownLatch terminated = new CountDownLatch(1);

        @Override
        public void onPartialResponse(String partialResponse) {
            partialResponses.add(partialResponse);
        }

        @Override
        public void onCompleteResponse(ChatResponse completeResponse) {
            completeResponses.add(completeResponse);
            terminated.countDown();
        }

        @Override
        public void onError(Throwable error) {
            errors.add(error);
            terminated.countDown();
        }
    }
}
