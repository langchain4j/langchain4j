package dev.langchain4j.http.client.apache;

import static dev.langchain4j.http.client.HttpMethod.GET;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.DefaultServerSentEventParser;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hc.client5.http.HttpRequestRetryStrategy;
import org.apache.hc.client5.http.impl.DefaultHttpRequestRetryStrategy;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.util.TimeValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies how {@link ApacheHttpClient} delivers the events of a stream to a {@link ServerSentEventListener}.
 */
class ApacheHttpClientStreamingTest {

    private HttpServer server;
    private ExecutorService serverExecutor;
    private final AtomicInteger requests = new AtomicInteger();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        serverExecutor = Executors.newCachedThreadPool();
        server.setExecutor(serverExecutor);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
        serverExecutor.shutdownNow();
    }

    @Test
    void should_deliver_event_before_response_ends() throws Exception {
        RecordingListener listener = new RecordingListener();
        CountDownLatch deliveredBeforeEnd = new CountDownLatch(1);
        respondWith(body -> {
            write(body, "data: first\n\n");
            if (listener.firstEvent.await(5, SECONDS)) {
                deliveredBeforeEnd.countDown();
            }
            write(body, "data: second\n\n");
        });

        execute(ApacheHttpClient.builder().build(), new DefaultServerSentEventParser(), listener);

        assertThat(deliveredBeforeEnd.getCount()).isZero();
        assertThat(listener.signals).containsExactly("open", "first", "second", "close");
    }

    @Test
    void should_deliver_events_of_parser_without_incremental_support() throws Exception {
        respondWith(body -> write(body, "data: first\n\ndata: second\n\n"));
        ServerSentEventParser parser = (body, listener) -> new DefaultServerSentEventParser().parse(body, listener);
        RecordingListener listener = new RecordingListener();

        execute(ApacheHttpClient.builder().build(), parser, listener);

        assertThat(listener.signals).containsExactly("open", "first", "second", "close");
    }

    @Test
    void should_not_deliver_events_after_cancellation() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        CountDownLatch closedBeforeEnd = new CountDownLatch(1);
        respondWith(body -> {
            write(body, "data: first\n\ndata: second\n\n");
            if (closed.await(5, SECONDS)) {
                closedBeforeEnd.countDown();
            }
            write(body, "data: third\n\n");
        });
        RecordingListener listener = new RecordingListener() {
            @Override
            public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
                super.onEvent(event, context);
                context.parsingHandle().cancel();
            }

            @Override
            public void onClose() {
                super.onClose();
                closed.countDown();
            }
        };

        execute(ApacheHttpClient.builder().build(), new DefaultServerSentEventParser(), listener);

        assertThat(closedBeforeEnd.await(5, SECONDS)).isTrue();
        assertThat(listener.signals).containsExactly("open", "first", "close");
    }

    @Test
    void should_close_and_abort_request_when_cancelled_while_server_is_idle() throws Exception {
        CountDownLatch sendAgain = new CountDownLatch(1);
        CountDownLatch aborted = new CountDownLatch(1);
        respondWith(body -> {
            write(body, "data: first\n\n");
            sendAgain.await(5, SECONDS);
            try {
                while (true) {
                    write(body, ": ping\n\n");
                    Thread.sleep(10);
                }
            } catch (IOException e) {
                aborted.countDown();
            }
        });
        RecordingListener listener = new RecordingListener();
        ApacheHttpClient.builder().build().execute(streamRequest(), new DefaultServerSentEventParser(), listener);
        assertThat(listener.firstEvent.await(5, SECONDS)).isTrue();

        listener.context.parsingHandle().cancel();

        assertThat(listener.terminated.await(2, SECONDS)).isTrue();
        sendAgain.countDown();
        assertThat(aborted.await(5, SECONDS)).isTrue();
        assertThat(listener.signals).containsExactly("open", "first", "close");
    }

    @Test
    void should_report_error_response_once() throws Exception {
        server.createContext("/stream", exchange -> {
            byte[] bytes = "too many requests".getBytes(UTF_8);
            exchange.sendResponseHeaders(429, bytes.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(bytes);
            }
        });
        RecordingListener listener = new RecordingListener();

        execute(ApacheHttpClient.builder().build(), new DefaultServerSentEventParser(), listener);

        assertThat(listener.signals).containsExactly("error");
        assertThat(listener.errors).singleElement().isInstanceOfSatisfying(HttpException.class, e -> {
            assertThat(e.statusCode()).isEqualTo(429);
            assertThat(e.getMessage()).isEqualTo("too many requests");
        });
    }

    @Test
    void should_report_read_timeout_once_after_delivered_events() throws Exception {
        CountDownLatch failed = new CountDownLatch(1);
        respondWith(body -> {
            write(body, "data: first\n\n");
            failed.await(5, SECONDS);
        });
        RecordingListener listener = new RecordingListener() {
            @Override
            public void onError(Throwable error) {
                super.onError(error);
                failed.countDown();
            }
        };

        execute(
                ApacheHttpClient.builder().readTimeout(Duration.ofMillis(300)).build(),
                new DefaultServerSentEventParser(),
                listener);

        assertThat(listener.signals).containsExactly("open", "first", "error", "close");
        assertThat(listener.errors).singleElement().isInstanceOf(TimeoutException.class);
    }

    @Test
    void should_deliver_all_events_to_listener_that_is_slower_than_read_timeout() throws Exception {
        respondWith(body -> {
            write(body, "data: first\n\n");
            Thread.sleep(50);
            write(body, "data: second\n\n");
        });
        RecordingListener listener = new RecordingListener() {
            @Override
            public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
                super.onEvent(event, context);
                try {
                    Thread.sleep(600);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };

        execute(
                ApacheHttpClient.builder().readTimeout(Duration.ofMillis(300)).build(),
                new DefaultServerSentEventParser(),
                listener);

        assertThat(listener.signals).containsExactly("open", "first", "second", "close");
    }

    @Test
    void should_close_when_cancelled_after_connection_was_lost() throws Exception {
        CountDownLatch received = new CountDownLatch(1);
        respondWith(body -> {
            write(body, "data: first\n\n");
            received.await(5, SECONDS);
            throw new IOException("connection lost");
        });
        RecordingListener listener = new RecordingListener() {
            @Override
            public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
                super.onEvent(event, context);
                received.countDown();
                try {
                    Thread.sleep(300); // the connection is lost in the meantime
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                context.parsingHandle().cancel();
            }
        };

        execute(ApacheHttpClient.builder().build(), new DefaultServerSentEventParser(), listener);

        assertThat(listener.signals).containsExactly("open", "first", "close");
    }

    @Test
    void should_not_deliver_events_twice_when_user_configured_retry_repeats_request() throws Exception {
        respondWith(body -> {
            write(body, "data: first\n\n");
            Thread.sleep(200);
            throw new IOException("connection lost");
        });
        HttpRequestRetryStrategy retryTwice = new DefaultHttpRequestRetryStrategy(2, TimeValue.ofMilliseconds(1)) {
            @Override
            public boolean retryRequest(
                    org.apache.hc.core5.http.HttpRequest request, IOException e, int execCount, HttpContext context) {
                return execCount <= 2;
            }
        };
        HttpClient client = ApacheHttpClient.builder()
                .httpAsyncClientBuilder(HttpAsyncClients.custom().setRetryStrategy(retryTwice))
                .build();
        RecordingListener listener = new RecordingListener();

        execute(client, new DefaultServerSentEventParser(), listener);

        assertThat(requests).hasValueGreaterThan(1);
        assertThat(listener.signals).containsExactly("open", "first", "error", "close");
        assertThat(listener.errors).singleElement().isInstanceOf(IOException.class);
    }

    private void execute(HttpClient client, ServerSentEventParser parser, RecordingListener listener)
            throws InterruptedException {
        client.execute(streamRequest(), parser, listener);
        assertThat(listener.terminated.await(10, SECONDS)).isTrue();
        Thread.sleep(300); // to make sure that nothing else comes afterwards
    }

    private HttpRequest streamRequest() {
        return HttpRequest.builder()
                .method(GET)
                .url("http://localhost:" + server.getAddress().getPort() + "/stream")
                .build();
    }

    private void respondWith(BodyWriter writer) {
        server.createContext("/stream", exchange -> {
            requests.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try {
                writer.write(exchange.getResponseBody());
                exchange.close();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private static void write(OutputStream body, String text) throws IOException {
        body.write(text.getBytes(UTF_8));
        body.flush();
    }

    private interface BodyWriter {

        void write(OutputStream body) throws IOException, InterruptedException;
    }

    private static class RecordingListener implements ServerSentEventListener {

        final List<String> signals = new CopyOnWriteArrayList<>();
        final List<Throwable> errors = new CopyOnWriteArrayList<>();
        final CountDownLatch firstEvent = new CountDownLatch(1);
        final CountDownLatch terminated = new CountDownLatch(1);
        volatile ServerSentEventContext context;

        @Override
        public void onOpen(SuccessfulHttpResponse response) {
            signals.add("open");
        }

        @Override
        public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
            this.context = context;
            signals.add(event.data());
            firstEvent.countDown();
        }

        @Override
        public void onError(Throwable error) {
            signals.add("error");
            errors.add(error);
            terminated.countDown();
        }

        @Override
        public void onClose() {
            signals.add("close");
            terminated.countDown();
        }
    }
}
