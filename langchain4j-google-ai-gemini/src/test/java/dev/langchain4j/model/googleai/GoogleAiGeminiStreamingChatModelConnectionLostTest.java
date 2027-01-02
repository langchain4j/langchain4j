package dev.langchain4j.model.googleai;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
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
class GoogleAiGeminiStreamingChatModelConnectionLostTest {

    private static final String HELLO_CHUNK =
            "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Hello\"}],\"role\":\"model\"}}]}";

    private static final String WORLD_CHUNK =
            "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\" world\"}],\"role\":\"model\"}}]}";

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
        body = sse(HELLO_CHUNK);
        missingBytes = 1;

        RecordingHandler handler = chat();

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasRootCauseInstanceOf(IOException.class);
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_only_report_the_error_when_a_chunk_cannot_be_parsed() throws Exception {
        body = sse(HELLO_CHUNK) + sse("{not json") + sse(WORLD_CHUNK);
        missingBytes = 0;

        RecordingHandler handler = chat();

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.completeResponses).isEmpty();
    }

    private RecordingHandler chat() throws InterruptedException {
        GoogleAiGeminiStreamingChatModel model = GoogleAiGeminiStreamingChatModel.builder()
                .baseUrl("http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":"
                        + server.getAddress().getPort())
                .apiKey("does not matter")
                .modelName("gemini-2.5-flash")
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
