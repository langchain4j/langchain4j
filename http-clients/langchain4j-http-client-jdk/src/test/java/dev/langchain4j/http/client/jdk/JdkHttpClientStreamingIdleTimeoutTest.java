package dev.langchain4j.http.client.jdk;

import static dev.langchain4j.http.client.HttpMethod.GET;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.sse.DefaultServerSentEventParser;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class JdkHttpClientStreamingIdleTimeoutTest {

    private static final Duration IDLE_TIMEOUT = Duration.ofMillis(250);

    private final CountDownLatch testFinished = new CountDownLatch(1);
    private ServerSocket serverSocket;
    private ExecutorService serverExecutor;

    enum Api {
        LISTENER,
        PUBLISHER,
        BACKPRESSURED_PUBLISHER
    }

    private enum AfterFirstEvent {
        CONTINUE,
        CANCEL,
        STOP_REQUESTING
    }

    @BeforeEach
    void beforeEach() throws IOException {
        serverSocket = new ServerSocket(0);
        serverExecutor = Executors.newSingleThreadExecutor();
    }

    @AfterEach
    void afterEach() throws IOException {
        testFinished.countDown();
        serverExecutor.shutdownNow();
        serverSocket.close();
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    void should_fail_when_server_goes_silent(Api api) throws Exception {
        serve(out -> {
            send(out, "data: one\n\n");
            stayOpenUntilTestFinished();
        });

        Recorder recorder = new Recorder(Duration.ZERO, AfterFirstEvent.CONTINUE);
        recorder.stream(api, client(api, IDLE_TIMEOUT));

        assertThat(recorder.terminated.await(10, SECONDS)).isTrue();
        assertThat(recorder.data).containsExactly("one");
        assertThat(recorder.error)
                .isInstanceOf(TimeoutException.class)
                .hasCauseInstanceOf(HttpTimeoutException.class)
                .hasMessageContaining("250 ms");
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    void should_not_fail_when_server_keeps_sending_slowly(Api api) throws Exception {
        serve(out -> {
            send(out, "data: one\n\n");
            for (int i = 0; i < 20; i++) {
                pause(IDLE_TIMEOUT.dividedBy(10));
                send(out, ": keep-alive\n\n");
            }
            send(out, "data: two\n\n");
        });

        Recorder recorder = new Recorder(Duration.ZERO, AfterFirstEvent.CONTINUE);
        recorder.stream(api, client(api, IDLE_TIMEOUT));

        assertThat(recorder.terminated.await(10, SECONDS)).isTrue();
        assertThat(recorder.error).isNull();
        assertThat(recorder.completed).isTrue();
        assertThat(recorder.data).containsExactly("one", "two");
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    void should_not_count_time_spent_processing_events(Api api) throws Exception {
        serve(out -> send(out, "data: one\n\ndata: two\n\n"));

        Recorder recorder = new Recorder(IDLE_TIMEOUT.multipliedBy(2), AfterFirstEvent.CONTINUE);
        recorder.stream(api, client(api, IDLE_TIMEOUT));

        assertThat(recorder.terminated.await(10, SECONDS)).isTrue();
        assertThat(recorder.error).isNull();
        assertThat(recorder.completed).isTrue();
        assertThat(recorder.data).containsExactly("one", "two");
    }

    @ParameterizedTest
    @EnumSource(
            value = Api.class,
            names = {"PUBLISHER", "BACKPRESSURED_PUBLISHER"})
    void should_not_count_time_without_demand(Api api) throws Exception {
        serve(out -> send(out, "data: one\n\ndata: two\n\n"));

        Recorder recorder = new Recorder(Duration.ZERO, AfterFirstEvent.STOP_REQUESTING);
        recorder.stream(api, client(api, IDLE_TIMEOUT));

        await().atMost(Duration.ofSeconds(10)).until(() -> !recorder.data.isEmpty());
        pause(IDLE_TIMEOUT.multipliedBy(2));
        assertThat(recorder.error).isNull();

        recorder.subscription.request(1);

        assertThat(recorder.terminated.await(10, SECONDS)).isTrue();
        assertThat(recorder.error).isNull();
        assertThat(recorder.completed).isTrue();
        assertThat(recorder.data).containsExactly("one", "two");
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    void should_not_limit_silence_when_not_set(Api api) throws Exception {
        serve(out -> {
            send(out, "data: one\n\n");
            pause(IDLE_TIMEOUT.multipliedBy(2));
            send(out, "data: two\n\n");
        });

        Recorder recorder = new Recorder(Duration.ZERO, AfterFirstEvent.CONTINUE);
        recorder.stream(api, client(api, null));

        assertThat(recorder.terminated.await(10, SECONDS)).isTrue();
        assertThat(recorder.error).isNull();
        assertThat(recorder.completed).isTrue();
        assertThat(recorder.data).containsExactly("one", "two");
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    void should_stop_watching_when_stream_completes(Api api) throws Exception {
        serve(out -> send(out, "data: one\n\n"));

        Recorder recorder = new Recorder(Duration.ZERO, AfterFirstEvent.CONTINUE);
        recorder.stream(api, client(api, IDLE_TIMEOUT));

        assertThat(recorder.terminated.await(10, SECONDS)).isTrue();
        assertThat(recorder.completed).isTrue();
        assertThat(StreamingIdleWatch.SCHEDULER.getQueue()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    void should_stop_watching_when_stream_is_cancelled(Api api) throws Exception {
        serve(out -> {
            send(out, "data: one\n\n");
            stayOpenUntilTestFinished();
        });

        Recorder recorder = new Recorder(Duration.ZERO, AfterFirstEvent.CANCEL);
        recorder.stream(api, client(api, IDLE_TIMEOUT));

        assertThat(recorder.terminated.await(10, SECONDS)).isTrue();
        assertThat(recorder.data).containsExactly("one");
        assertThat(StreamingIdleWatch.SCHEDULER.getQueue()).isEmpty();
        assertThat(recorder.error).isNull();
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    void should_accept_timeout_too_long_to_count_in_nanoseconds(Api api) throws Exception {
        serve(out -> send(out, "data: one\n\ndata: two\n\n"));

        Recorder recorder = new Recorder(Duration.ZERO, AfterFirstEvent.CONTINUE);
        recorder.stream(api, client(api, Duration.ofSeconds(Long.MAX_VALUE)));

        assertThat(recorder.terminated.await(10, SECONDS)).isTrue();
        assertThat(recorder.error).isNull();
        assertThat(recorder.completed).isTrue();
        assertThat(recorder.data).containsExactly("one", "two");
        assertThat(StreamingIdleWatch.SCHEDULER.getQueue()).isEmpty();
    }

    @Test
    void should_reject_negative_timeout() {
        assertThatThrownBy(() -> JdkHttpClient.builder()
                        .streamingIdleTimeout(Duration.ofMillis(-1))
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("streamingIdleTimeout");
    }

    private JdkHttpClient client(Api api, Duration idleTimeout) {
        return JdkHttpClient.builder()
                .streamingBackpressure(api == Api.BACKPRESSURED_PUBLISHER)
                .streamingIdleTimeout(idleTimeout)
                .build();
    }

    private HttpRequest request() {
        return HttpRequest.builder()
                .method(GET)
                .url("http://localhost:" + serverSocket.getLocalPort() + "/stream")
                .build();
    }

    private void serve(ResponseBody body) {
        serverExecutor.submit(() -> {
            try (Socket socket = serverSocket.accept()) {
                InputStream in = socket.getInputStream();
                StringBuilder headers = new StringBuilder();
                int b;
                while ((b = in.read()) != -1) {
                    headers.append((char) b);
                    if (headers.toString().endsWith("\r\n\r\n")) {
                        break;
                    }
                }
                OutputStream out = socket.getOutputStream();
                send(out, "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n");
                body.write(out);
            } catch (Exception ignored) {
                // the client gave up the response
            }
        });
    }

    private void stayOpenUntilTestFinished() throws InterruptedException {
        testFinished.await();
    }

    private static void send(OutputStream out, String data) throws IOException {
        out.write(data.getBytes(UTF_8));
        out.flush();
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private interface ResponseBody {

        void write(OutputStream out) throws Exception;
    }

    /**
     * Receives the events of one stream through the given API, spending the given time on each event.
     */
    private final class Recorder implements ServerSentEventListener, Flow.Subscriber<HttpStreamingEvent> {

        private final Duration workPerEvent;
        private final AfterFirstEvent afterFirstEvent;
        private final List<String> data = new CopyOnWriteArrayList<>();
        private final CountDownLatch terminated = new CountDownLatch(1);
        private volatile Throwable error;
        private volatile boolean completed;
        private volatile Flow.Subscription subscription;

        private Recorder(Duration workPerEvent, AfterFirstEvent afterFirstEvent) {
            this.workPerEvent = workPerEvent;
            this.afterFirstEvent = afterFirstEvent;
        }

        private void stream(Api api, JdkHttpClient client) {
            if (api == Api.LISTENER) {
                client.execute(request(), new DefaultServerSentEventParser(), this);
            } else {
                client.stream(request(), new DefaultServerSentEventParser()).subscribe(this);
            }
        }

        @Override
        public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
            pause(workPerEvent);
            data.add(event.data());
            if (afterFirstEvent == AfterFirstEvent.CANCEL) {
                context.parsingHandle().cancel();
                terminated.countDown();
            }
        }

        @Override
        public void onClose() {
            completed = true;
            terminated.countDown();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(HttpStreamingEvent item) {
            if (item instanceof ServerSentEvent event) {
                pause(workPerEvent);
                data.add(event.data());
                if (data.size() == 1 && afterFirstEvent == AfterFirstEvent.CANCEL) {
                    subscription.cancel();
                    terminated.countDown();
                    return;
                }
                if (data.size() == 1 && afterFirstEvent == AfterFirstEvent.STOP_REQUESTING) {
                    return;
                }
            }
            subscription.request(1);
        }

        @Override
        public void onComplete() {
            completed = true;
            terminated.countDown();
        }

        @Override
        public void onError(Throwable throwable) {
            error = throwable;
            terminated.countDown();
        }
    }
}
