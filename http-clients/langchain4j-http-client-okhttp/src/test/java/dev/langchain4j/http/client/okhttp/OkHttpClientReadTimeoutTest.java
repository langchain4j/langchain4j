package dev.langchain4j.http.client.okhttp;

import static dev.langchain4j.http.client.HttpMethod.GET;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.DefaultServerSentEventParser;
import dev.langchain4j.http.client.sse.HttpResponseReceived;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.EventListener;
import okhttp3.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class OkHttpClientReadTimeoutTest {

    private static final Duration READ_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration NON_TIMEOUT_READ_TIMEOUT = Duration.ofSeconds(15);
    private static final long AWAIT_SECONDS = 15;
    private static final int SERVER_SO_TIMEOUT_MS = 15_000;

    private ServerSocket serverSocket;
    private ExecutorService serverExecutor;
    private final AtomicReference<Socket> acceptedSocket = new AtomicReference<>();
    private final List<Dispatcher> dispatchers = new ArrayList<>();
    private final List<ConnectionPool> connectionPools = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        try {
            Socket socket = acceptedSocket.getAndSet(null);
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
            if (serverSocket != null) {
                try {
                    serverSocket.close();
                } catch (IOException ignored) {
                }
                serverSocket = null;
            }
            if (serverExecutor != null) {
                serverExecutor.shutdownNow();
                serverExecutor.awaitTermination(AWAIT_SECONDS, SECONDS);
                serverExecutor = null;
            }
        } finally {
            for (Dispatcher dispatcher : dispatchers) {
                dispatcher.cancelAll();
                dispatcher.executorService().shutdown();
            }
            dispatchers.clear();
            for (ConnectionPool connectionPool : connectionPools) {
                connectionPool.evictAll();
            }
            connectionPools.clear();
        }
    }

    @Test
    void executeAsync_mid_body_read_timeout_should_fail_with_TimeoutException() throws Exception {
        CountDownLatch releaseServer = startPartialBodyServer();
        CompletableFuture<Integer> responseHeadersStatus = new CompletableFuture<>();

        HttpRequest request = request("/slow-body");

        try {
            CompletableFuture<SuccessfulHttpResponse> future = newClient(
                            READ_TIMEOUT, new okhttp3.OkHttpClient.Builder().eventListener(new EventListener() {
                                        @Override
                                        public void responseHeadersEnd(Call call, Response response) {
                                            responseHeadersStatus.complete(response.code());
                                        }

                                        @Override
                                        public void callFailed(Call call, IOException ioe) {
                                            responseHeadersStatus.completeExceptionally(ioe);
                                        }
                                    }))
                    .executeAsync(request);

            // Prove the timeout happens post-header (mid-body inside onResponse), not pre-header in onFailure
            assertThat(responseHeadersStatus)
                    .succeedsWithin(AWAIT_SECONDS, SECONDS)
                    .isEqualTo(200);

            Throwable thrown = catchThrowable(() -> future.get(AWAIT_SECONDS, SECONDS));
            assertThat(thrown)
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isExactlyInstanceOf(TimeoutException.class)
                    .hasCauseExactlyInstanceOf(SocketTimeoutException.class);
        } finally {
            releaseServer.countDown();
        }
    }

    @Test
    void execute_sse_mid_stream_read_timeout_with_default_parser_should_deliver_TimeoutException() throws Exception {
        CountDownLatch releaseServer = startHalfOpenSseServer();

        CompletableFuture<SuccessfulHttpResponse> opened = new CompletableFuture<>();
        CompletableFuture<ServerSentEvent> firstEvent = new CompletableFuture<>();
        AtomicReference<ServerSentEventContext> capturedContext = new AtomicReference<>();
        CompletableFuture<Throwable> error = new CompletableFuture<>();

        try {
            newClient(READ_TIMEOUT)
                    .execute(request("/sse"), new DefaultServerSentEventParser(), new ServerSentEventListener() {
                        @Override
                        public void onOpen(SuccessfulHttpResponse response) {
                            opened.complete(response);
                        }

                        @Override
                        public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
                            capturedContext.set(context);
                            firstEvent.complete(event);
                        }

                        @Override
                        public void onError(Throwable throwable) {
                            opened.completeExceptionally(throwable);
                            firstEvent.completeExceptionally(throwable);
                            error.complete(throwable);
                        }
                    });

            assertThat(opened)
                    .succeedsWithin(AWAIT_SECONDS, SECONDS)
                    .extracting(SuccessfulHttpResponse::statusCode)
                    .isEqualTo(200);
            assertThat(firstEvent)
                    .succeedsWithin(AWAIT_SECONDS, SECONDS)
                    .extracting(ServerSentEvent::data)
                    .isEqualTo("first");
            assertThat(capturedContext.get()).isNotNull();

            Throwable thrown = error.get(AWAIT_SECONDS, SECONDS);
            assertThat(thrown)
                    .isExactlyInstanceOf(TimeoutException.class)
                    .hasCauseExactlyInstanceOf(SocketTimeoutException.class);
        } finally {
            releaseServer.countDown();
        }
    }

    @Test
    void execute_sse_mid_stream_read_timeout_with_rethrowing_parser_should_deliver_TimeoutException() throws Exception {
        CountDownLatch releaseServer = startHalfOpenSseServer();

        CompletableFuture<ServerSentEvent> firstEvent = new CompletableFuture<>();
        CompletableFuture<Throwable> error = new CompletableFuture<>();

        ServerSentEventParser rethrowingParser = (inputStream, listener) -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("data: ")) {
                        listener.onEvent(new ServerSentEvent(null, line.substring("data: ".length())));
                    }
                }
            } catch (IOException e) {
                sneakyThrow(e);
            }
        };

        try {
            newClient(READ_TIMEOUT).execute(request("/sse"), rethrowingParser, new ServerSentEventListener() {
                @Override
                public void onEvent(ServerSentEvent event) {
                    firstEvent.complete(event);
                }

                @Override
                public void onError(Throwable throwable) {
                    firstEvent.completeExceptionally(throwable);
                    error.complete(throwable);
                }
            });

            assertThat(firstEvent)
                    .succeedsWithin(AWAIT_SECONDS, SECONDS)
                    .extracting(ServerSentEvent::data)
                    .isEqualTo("first");

            Throwable thrown = error.get(AWAIT_SECONDS, SECONDS);
            assertThat(thrown)
                    .isExactlyInstanceOf(TimeoutException.class)
                    .hasCauseExactlyInstanceOf(SocketTimeoutException.class);
        } finally {
            releaseServer.countDown();
        }
    }

    @Test
    void execute_sse_mid_stream_read_timeout_with_unchecked_io_parser_should_deliver_TimeoutException()
            throws Exception {
        CountDownLatch releaseServer = startHalfOpenSseServer();

        CompletableFuture<ServerSentEvent> firstEvent = new CompletableFuture<>();
        CompletableFuture<Throwable> error = new CompletableFuture<>();

        ServerSentEventParser uncheckedIoParser = (inputStream, listener) -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("data: ")) {
                        listener.onEvent(new ServerSentEvent(null, line.substring("data: ".length())));
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };

        try {
            newClient(READ_TIMEOUT).execute(request("/sse"), uncheckedIoParser, new ServerSentEventListener() {
                @Override
                public void onEvent(ServerSentEvent event) {
                    firstEvent.complete(event);
                }

                @Override
                public void onError(Throwable throwable) {
                    firstEvent.completeExceptionally(throwable);
                    error.complete(throwable);
                }
            });

            assertThat(firstEvent)
                    .succeedsWithin(AWAIT_SECONDS, SECONDS)
                    .extracting(ServerSentEvent::data)
                    .isEqualTo("first");

            Throwable thrown = error.get(AWAIT_SECONDS, SECONDS);
            assertThat(thrown)
                    .isExactlyInstanceOf(TimeoutException.class)
                    .hasCauseExactlyInstanceOf(SocketTimeoutException.class);
        } finally {
            releaseServer.countDown();
        }
    }

    @Test
    void stream_mid_stream_read_timeout_should_fail_with_TimeoutException() throws Exception {
        CountDownLatch releaseServer = startHalfOpenSseServer();

        CompletableFuture<HttpResponseReceived> head = new CompletableFuture<>();
        CompletableFuture<ServerSentEvent> firstEvent = new CompletableFuture<>();
        CompletableFuture<Throwable> error = new CompletableFuture<>();
        AtomicInteger onErrorCount = new AtomicInteger();
        AtomicInteger onCompleteCount = new AtomicInteger();
        CountDownLatch dispatcherIdle = new CountDownLatch(1);
        Dispatcher dispatcher = new Dispatcher();
        dispatcher.setIdleCallback(dispatcherIdle::countDown);

        try {
            newClient(READ_TIMEOUT, dispatcher).stream(request("/sse")).subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(HttpStreamingEvent item) {
                    if (item instanceof HttpResponseReceived received) {
                        head.complete(received);
                    } else if (item instanceof ServerSentEvent sse) {
                        firstEvent.complete(sse);
                    }
                }

                @Override
                public void onError(Throwable throwable) {
                    onErrorCount.incrementAndGet();
                    head.completeExceptionally(throwable);
                    firstEvent.completeExceptionally(throwable);
                    error.complete(throwable);
                }

                @Override
                public void onComplete() {
                    onCompleteCount.incrementAndGet();
                    AssertionError unexpected = new AssertionError("expected TimeoutException, got onComplete");
                    head.completeExceptionally(unexpected);
                    firstEvent.completeExceptionally(unexpected);
                    error.completeExceptionally(unexpected);
                }
            });

            assertThat(head)
                    .succeedsWithin(AWAIT_SECONDS, SECONDS)
                    .extracting(h -> h.response().statusCode())
                    .isEqualTo(200);
            assertThat(firstEvent)
                    .succeedsWithin(AWAIT_SECONDS, SECONDS)
                    .extracting(ServerSentEvent::data)
                    .isEqualTo("first");

            Throwable thrown = error.get(AWAIT_SECONDS, SECONDS);
            assertThat(thrown)
                    .isExactlyInstanceOf(TimeoutException.class)
                    .hasCauseExactlyInstanceOf(SocketTimeoutException.class);
            assertThat(dispatcherIdle.await(AWAIT_SECONDS, SECONDS)).isTrue();
            assertThat(onErrorCount).hasValue(1);
            assertThat(onCompleteCount).hasValue(0);
        } finally {
            releaseServer.countDown();
        }
    }

    @Test
    void execute_sse_cancel_via_context_through_timeout_wrapper_should_not_deliver_error() throws Exception {
        CountDownLatch releaseServer = startHalfOpenSseServer();

        CompletableFuture<ServerSentEvent> firstEvent = new CompletableFuture<>();
        CompletableFuture<Void> closed = new CompletableFuture<>();
        AtomicReference<Throwable> unexpectedError = new AtomicReference<>();

        try {
            newClient(NON_TIMEOUT_READ_TIMEOUT)
                    .execute(request("/sse"), new DefaultServerSentEventParser(), new ServerSentEventListener() {
                        @Override
                        public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
                            context.parsingHandle().cancel();
                            firstEvent.complete(event);
                        }

                        @Override
                        public void onError(Throwable throwable) {
                            unexpectedError.set(throwable);
                            firstEvent.completeExceptionally(throwable);
                            closed.completeExceptionally(throwable);
                        }

                        @Override
                        public void onClose() {
                            closed.complete(null);
                        }
                    });

            assertThat(firstEvent)
                    .succeedsWithin(AWAIT_SECONDS, SECONDS)
                    .extracting(ServerSentEvent::data)
                    .isEqualTo("first");
            assertThat(closed).succeedsWithin(AWAIT_SECONDS, SECONDS);
            assertThat(unexpectedError.get()).isNull();
        } finally {
            releaseServer.countDown();
        }
    }

    @Test
    void executeAsync_abrupt_socket_close_mid_body_should_not_wrap_as_TimeoutException() throws Exception {
        CountDownLatch closeServer = startPartialBodyServer();
        CompletableFuture<Integer> responseHeadersStatus = new CompletableFuture<>();

        try {
            CompletableFuture<SuccessfulHttpResponse> future = newClient(
                            NON_TIMEOUT_READ_TIMEOUT,
                            new okhttp3.OkHttpClient.Builder().eventListener(new EventListener() {
                                @Override
                                public void responseHeadersEnd(Call call, Response response) {
                                    responseHeadersStatus.complete(response.code());
                                }

                                @Override
                                public void callFailed(Call call, IOException ioe) {
                                    responseHeadersStatus.completeExceptionally(ioe);
                                }
                            }))
                    .executeAsync(request("/truncated-body"));

            // Wait until OkHttp has received the 200 headers so the abrupt close happens deterministically mid-body
            assertThat(responseHeadersStatus)
                    .succeedsWithin(AWAIT_SECONDS, SECONDS)
                    .isEqualTo(200);
            closeServer.countDown();

            Throwable thrown = catchThrowable(() -> future.get(AWAIT_SECONDS, SECONDS));
            assertThat(thrown)
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOf(IOException.class)
                    .isNotInstanceOf(TimeoutException.class)
                    .isNotInstanceOf(SocketTimeoutException.class);
        } finally {
            closeServer.countDown();
        }
    }

    @Test
    void execute_sse_abrupt_socket_close_mid_stream_should_not_wrap_as_TimeoutException() throws Exception {
        CountDownLatch closeServer = startHalfOpenSseServer();

        CompletableFuture<ServerSentEvent> firstEvent = new CompletableFuture<>();
        CompletableFuture<Throwable> error = new CompletableFuture<>();

        try {
            newClient(NON_TIMEOUT_READ_TIMEOUT)
                    .execute(request("/sse"), new DefaultServerSentEventParser(), new ServerSentEventListener() {
                        @Override
                        public void onEvent(ServerSentEvent event) {
                            firstEvent.complete(event);
                        }

                        @Override
                        public void onError(Throwable throwable) {
                            firstEvent.completeExceptionally(throwable);
                            error.complete(throwable);
                        }
                    });

            assertThat(firstEvent)
                    .succeedsWithin(AWAIT_SECONDS, SECONDS)
                    .extracting(ServerSentEvent::data)
                    .isEqualTo("first");

            // Close server socket without sending terminating chunk
            closeServer.countDown();

            Throwable thrown = error.get(AWAIT_SECONDS, SECONDS);
            assertThat(thrown)
                    .isInstanceOf(IOException.class)
                    .isNotInstanceOf(TimeoutException.class)
                    .isNotInstanceOf(SocketTimeoutException.class);
        } finally {
            closeServer.countDown();
        }
    }

    @Test
    void stream_abrupt_socket_close_mid_stream_should_not_wrap_as_TimeoutException() throws Exception {
        CountDownLatch closeServer = startHalfOpenSseServer();

        CompletableFuture<ServerSentEvent> firstEvent = new CompletableFuture<>();
        CompletableFuture<Throwable> error = new CompletableFuture<>();
        AtomicInteger onErrorCount = new AtomicInteger();
        AtomicInteger onCompleteCount = new AtomicInteger();
        CountDownLatch dispatcherIdle = new CountDownLatch(1);
        Dispatcher dispatcher = new Dispatcher();
        dispatcher.setIdleCallback(dispatcherIdle::countDown);

        try {
            newClient(NON_TIMEOUT_READ_TIMEOUT, dispatcher).stream(request("/sse"))
                    .subscribe(new Flow.Subscriber<>() {
                        @Override
                        public void onSubscribe(Flow.Subscription subscription) {
                            subscription.request(Long.MAX_VALUE);
                        }

                        @Override
                        public void onNext(HttpStreamingEvent item) {
                            if (item instanceof ServerSentEvent sse) {
                                firstEvent.complete(sse);
                            }
                        }

                        @Override
                        public void onError(Throwable throwable) {
                            onErrorCount.incrementAndGet();
                            firstEvent.completeExceptionally(throwable);
                            error.complete(throwable);
                        }

                        @Override
                        public void onComplete() {
                            onCompleteCount.incrementAndGet();
                            AssertionError unexpected = new AssertionError("expected IOException, got onComplete");
                            firstEvent.completeExceptionally(unexpected);
                            error.completeExceptionally(unexpected);
                        }
                    });

            assertThat(firstEvent)
                    .succeedsWithin(AWAIT_SECONDS, SECONDS)
                    .extracting(ServerSentEvent::data)
                    .isEqualTo("first");

            // Close server socket without sending terminating chunk
            closeServer.countDown();

            Throwable thrown = error.get(AWAIT_SECONDS, SECONDS);
            assertThat(thrown)
                    .isInstanceOf(IOException.class)
                    .isNotInstanceOf(TimeoutException.class)
                    .isNotInstanceOf(SocketTimeoutException.class);
            assertThat(dispatcherIdle.await(AWAIT_SECONDS, SECONDS)).isTrue();
            assertThat(onErrorCount).hasValue(1);
            assertThat(onCompleteCount).hasValue(0);
        } finally {
            closeServer.countDown();
        }
    }

    private OkHttpClient newClient(Duration readTimeout) {
        return newClient(readTimeout, new okhttp3.OkHttpClient.Builder(), new Dispatcher());
    }

    private OkHttpClient newClient(Duration readTimeout, okhttp3.OkHttpClient.Builder okBuilder) {
        return newClient(readTimeout, okBuilder, new Dispatcher());
    }

    private OkHttpClient newClient(Duration readTimeout, Dispatcher dispatcher) {
        return newClient(readTimeout, new okhttp3.OkHttpClient.Builder(), dispatcher);
    }

    private OkHttpClient newClient(
            Duration readTimeout, okhttp3.OkHttpClient.Builder okBuilder, Dispatcher dispatcher) {
        ConnectionPool connectionPool = new ConnectionPool();
        dispatchers.add(dispatcher);
        connectionPools.add(connectionPool);
        return OkHttpClient.builder()
                .okHttpClientBuilder(
                        okBuilder.proxy(Proxy.NO_PROXY).dispatcher(dispatcher).connectionPool(connectionPool))
                .readTimeout(readTimeout)
                .build();
    }

    private HttpRequest request(String path) {
        InetAddress address = serverSocket.getInetAddress();
        String host = address instanceof Inet6Address ? "[" + address.getHostAddress() + "]" : address.getHostAddress();
        return HttpRequest.builder()
                .method(GET)
                .url("http://" + host + ":" + serverSocket.getLocalPort() + path)
                .build();
    }

    private CountDownLatch startPartialBodyServer() throws IOException, InterruptedException {
        serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        serverSocket.setSoTimeout(SERVER_SO_TIMEOUT_MS);
        serverExecutor = Executors.newSingleThreadExecutor();
        CountDownLatch serverReady = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);
        serverExecutor.submit(() -> {
            serverReady.countDown();
            try (Socket socket = serverSocket.accept()) {
                socket.setSoTimeout(SERVER_SO_TIMEOUT_MS);
                acceptedSocket.set(socket);
                readHttpRequestHead(socket.getInputStream());
                OutputStream out = socket.getOutputStream();
                out.write(("HTTP/1.1 200 OK\r\n"
                                + "Content-Type: application/json\r\n"
                                + "Content-Length: 100\r\n"
                                + "\r\n"
                                + "{\"partial\":")
                        .getBytes(UTF_8));
                out.flush();
                releaseServer.await(30, SECONDS);
            } catch (Exception ignored) {
            }
        });
        assertThat(serverReady.await(AWAIT_SECONDS, SECONDS)).isTrue();
        return releaseServer;
    }

    private CountDownLatch startHalfOpenSseServer() throws IOException, InterruptedException {
        serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        serverSocket.setSoTimeout(SERVER_SO_TIMEOUT_MS);
        serverExecutor = Executors.newSingleThreadExecutor();
        CountDownLatch serverReady = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);
        serverExecutor.submit(() -> {
            serverReady.countDown();
            try (Socket socket = serverSocket.accept()) {
                socket.setSoTimeout(SERVER_SO_TIMEOUT_MS);
                acceptedSocket.set(socket);
                readHttpRequestHead(socket.getInputStream());
                OutputStream out = socket.getOutputStream();
                out.write(("HTTP/1.1 200 OK\r\n"
                                + "Content-Type: text/event-stream\r\n"
                                + "Transfer-Encoding: chunked\r\n"
                                + "\r\n")
                        .getBytes(UTF_8));
                byte[] chunk1 = "data: first\n\n".getBytes(UTF_8);
                out.write((Integer.toHexString(chunk1.length) + "\r\n").getBytes(UTF_8));
                out.write(chunk1);
                out.write("\r\n".getBytes(UTF_8));
                out.flush();
                releaseServer.await(30, SECONDS);
            } catch (Exception ignored) {
            }
        });
        assertThat(serverReady.await(AWAIT_SECONDS, SECONDS)).isTrue();
        return releaseServer;
    }

    private static void readHttpRequestHead(InputStream in) throws IOException {
        StringBuilder head = new StringBuilder();
        int b;
        while ((b = in.read()) != -1) {
            head.append((char) b);
            if (head.length() >= 4 && "\r\n\r\n".contentEquals(head.subSequence(head.length() - 4, head.length()))) {
                return;
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneakyThrow(Throwable e) throws E {
        throw (E) e;
    }
}
