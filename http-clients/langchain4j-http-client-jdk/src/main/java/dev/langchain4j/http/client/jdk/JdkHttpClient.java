package dev.langchain4j.http.client.jdk;

import static dev.langchain4j.http.client.sse.ServerSentEventListenerUtils.ignoringExceptions;
import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Exceptions.restoreInterruptIfInterrupted;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.internal.InternalFlowUtils.failPublisherOnThrow;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.http.client.FormDataFile;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.HttpErrorResponseReceived;
import dev.langchain4j.http.client.sse.HttpResponseReceived;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow.Publisher;
import java.util.concurrent.Flow.Subscriber;
import java.util.concurrent.Flow.Subscription;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import mutiny.zero.BackpressureStrategy;
import mutiny.zero.TubeConfiguration;
import mutiny.zero.ZeroPublisher;

public class JdkHttpClient implements HttpClient, AutoCloseable {

    static final int DEFAULT_STREAMING_BUFFER_SIZE = 16384;

    private final java.net.http.HttpClient delegate;
    private final boolean useHttp1ForPlainHttp;
    private final Duration readTimeout;
    private final int streamingBufferSize;
    private final boolean streamingBackpressure;
    private final Duration streamingIdleTimeout;

    public JdkHttpClient(JdkHttpClientBuilder builder) {
        java.net.http.HttpClient.Builder httpClientBuilder =
                getOrDefault(builder.httpClientBuilder(), java.net.http.HttpClient::newBuilder);
        if (builder.connectTimeout() != null) {
            httpClientBuilder.connectTimeout(builder.connectTimeout());
        }
        this.delegate = httpClientBuilder.build();
        this.useHttp1ForPlainHttp = builder.httpClientBuilder() == null;
        this.readTimeout = builder.readTimeout();
        this.streamingBufferSize = ensureGreaterThanZero(
                getOrDefault(builder.streamingBufferSize(), DEFAULT_STREAMING_BUFFER_SIZE), "streamingBufferSize");
        this.streamingBackpressure = builder.streamingBackpressure();
        if (streamingBackpressure && builder.streamingBufferSize() != null) {
            throw new IllegalArgumentException(
                    "streamingBufferSize cannot be combined with streamingBackpressure(true), which does not buffer events");
        }
        Duration idleTimeout = builder.streamingIdleTimeout();
        if (idleTimeout != null && idleTimeout.isNegative()) {
            throw new IllegalArgumentException("streamingIdleTimeout cannot be negative");
        }
        this.streamingIdleTimeout = idleTimeout == null || idleTimeout.isZero() ? null : idleTimeout;
    }

    public static JdkHttpClientBuilder builder() {
        return new JdkHttpClientBuilder();
    }

    /**
     * Closes the underlying JDK HTTP client on Java 21 and later. On earlier Java versions,
     * which do not support explicitly closing HTTP clients, this method does nothing.
     * <p>
     * The caller owns this client and should close it when it is no longer needed. Complete
     * or cancel outstanding requests, including streaming subscriptions, before closing it,
     * as closing the JDK HTTP client waits for outstanding requests to finish.
     *
     * @throws IOException if the underlying client cannot be closed
     */
    @Override
    public void close() throws IOException {
        if (delegate instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while closing HTTP client", e);
            } catch (Exception e) {
                throw new IOException("Failed to close HTTP client", e);
            }
        }
    }

    @Override
    public SuccessfulHttpResponse execute(HttpRequest request) throws HttpException {
        try {
            java.net.http.HttpRequest jdkRequest = toJdkRequest(request);

            java.net.http.HttpResponse<byte[]> jdkResponse = delegate.send(jdkRequest, BodyHandlers.ofByteArray());

            if (!isSuccessful(jdkResponse)) {
                throw new HttpException(
                        jdkResponse.statusCode(), new String(jdkResponse.body(), StandardCharsets.UTF_8));
            }

            return fromJdkResponse(jdkResponse, jdkResponse.body());
        } catch (HttpTimeoutException e) {
            throw new TimeoutException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public CompletableFuture<SuccessfulHttpResponse> executeAsync(HttpRequest request) {
        return failOnThrow(() -> doExecuteAsync(request));
    }

    private CompletableFuture<SuccessfulHttpResponse> doExecuteAsync(HttpRequest request) {
        java.net.http.HttpRequest jdkRequest = toJdkRequest(request);

        CompletableFuture<HttpResponse<byte[]>> sendFuture = delegate.sendAsync(jdkRequest, BodyHandlers.ofByteArray());

        CompletableFuture<SuccessfulHttpResponse> result = new CompletableFuture<>();
        sendFuture.whenComplete((jdkResponse, throwable) -> {
            if (throwable != null) {
                Throwable cause = unwrapCompletionException(throwable);
                if (cause instanceof HttpTimeoutException) {
                    result.completeExceptionally(new TimeoutException(cause));
                } else {
                    result.completeExceptionally(cause);
                }
            } else if (!isSuccessful(jdkResponse)) {
                result.completeExceptionally(new HttpException(
                        jdkResponse.statusCode(), new String(jdkResponse.body(), StandardCharsets.UTF_8)));
            } else {
                result.complete(fromJdkResponse(jdkResponse, jdkResponse.body()));
            }
        });

        propagateCancellation(result, sendFuture);
        return result;
    }

    @Override
    public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
        CompletableFuture<HttpResponse<InputStream>> responseFuture;
        try {
            java.net.http.HttpRequest jdkRequest = toJdkRequest(request);
            responseFuture = delegate.sendAsync(jdkRequest, BodyHandlers.ofInputStream());
        } catch (Throwable error) {
            restoreInterruptIfInterrupted(error);
            listener.onError(error); // not ignoringExceptions: what onError throws on the calling thread propagates
            return;
        }

        responseFuture
                .thenAccept(jdkResponse -> {
                    if (!isSuccessful(jdkResponse)) {
                        HttpException exception = new HttpException(jdkResponse.statusCode(), readBody(jdkResponse));
                        ignoringExceptions(() -> listener.onError(exception));
                        return;
                    }

                    SuccessfulHttpResponse response = fromJdkResponse(jdkResponse, null);
                    ignoringExceptions(() -> listener.onOpen(response));

                    InputStream body = jdkResponse.body();
                    ServerSentEventListener parserListener = listener;
                    if (streamingIdleTimeout != null) {
                        body = new IdleTimeoutInputStream(body, streamingIdleTimeout);
                        parserListener = new TimeoutMappingListener(listener);
                    }
                    try (InputStream inputStream = body) {
                        parser.parse(inputStream, parserListener);
                        ignoringExceptions(listener::onClose);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                })
                .exceptionally(throwable -> {
                    if (throwable.getCause() instanceof HttpTimeoutException) {
                        ignoringExceptions(() -> listener.onError(new TimeoutException(throwable)));
                    } else {
                        ignoringExceptions(() -> listener.onError(throwable));
                    }
                    return null;
                });
    }

    @Override
    public Publisher<HttpStreamingEvent> stream(HttpRequest request, ServerSentEventParser parser) {
        return failPublisherOnThrow(() -> {
            java.net.http.HttpRequest jdkRequest = toJdkRequest(request);
            if (streamingBackpressure) {
                return new BackpressuredHttpStreamingEventPublisher(delegate, jdkRequest, parser, streamingIdleTimeout);
            }
            return new HttpStreamingEventPublisher(
                    delegate, jdkRequest, parser, streamingBufferSize, streamingIdleTimeout);
        });
    }

    java.net.http.HttpRequest toJdkRequest(HttpRequest request) {
        URI uri = URI.create(request.url());
        java.net.http.HttpRequest.Builder builder =
                java.net.http.HttpRequest.newBuilder().uri(uri);

        if (useHttp1ForPlainHttp && "http".equalsIgnoreCase(uri.getScheme())) {
            // HTTP/2 over plain HTTP means an "Upgrade: h2c" request, which many servers mishandle (e.g. drop the body)
            builder.version(java.net.http.HttpClient.Version.HTTP_1_1);
        }

        request.headers().forEach((name, values) -> {
            if (values != null) {
                values.forEach(value -> builder.header(name, value));
            }
        });

        BodyPublisher bodyPublisher;
        if (request.formDataFields().isEmpty() && request.formDataFiles().isEmpty()) {
            if (request.body() != null) {
                bodyPublisher = BodyPublishers.ofString(request.body());
            } else {
                bodyPublisher = BodyPublishers.noBody();
            }
        } else {
            bodyPublisher = ofMultipartData(request.formDataFields(), request.formDataFiles());
            builder.setHeader("Content-Type", MultipartBodyPublisher.contentType());
        }
        builder.method(request.method().name(), bodyPublisher);

        if (readTimeout != null && !readTimeout.isZero()) {
            builder.timeout(readTimeout);
        }

        return builder.build();
    }

    private static BodyPublisher ofMultipartData(Map<String, String> fields, Map<String, FormDataFile> files) {
        MultipartBodyPublisher publisher = new MultipartBodyPublisher();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            publisher.addField(entry.getKey(), entry.getValue());
        }
        for (Map.Entry<String, FormDataFile> entry : files.entrySet()) {
            publisher.addFile(entry.getKey(), entry.getValue());
        }
        return publisher.build();
    }

    private static SuccessfulHttpResponse fromJdkResponse(java.net.http.HttpResponse<?> response, byte[] body) {
        return SuccessfulHttpResponse.builder()
                .statusCode(response.statusCode())
                .headers(response.headers().map())
                .body(body)
                .build();
    }

    private static boolean isSuccessful(java.net.http.HttpResponse<?> response) {
        int statusCode = response.statusCode();
        return statusCode >= 200 && statusCode < 300;
    }

    private static void closeQuietly(InputStream inputStream) {
        try {
            inputStream.close();
        } catch (IOException ignored) {
        }
    }

    private static String readBody(java.net.http.HttpResponse<InputStream> response) {
        try (InputStream inputStream = response.body()) {
            return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "Cannot read error response body: " + e.getMessage();
        }
    }

    /**
     * Response body whose pending read fails with an {@link HttpTimeoutException} when the server sends nothing
     * within the idle timeout.
     */
    private static final class IdleTimeoutInputStream extends FilterInputStream {

        private final StreamingIdleWatch idleWatch;

        private IdleTimeoutInputStream(InputStream body, Duration idleTimeout) {
            super(body);
            // a read blocked on the response body cannot be interrupted, only closing the body ends it
            this.idleWatch = new StreamingIdleWatch(idleTimeout, timeout -> closeQuietly(body));
            idleWatch.start();
        }

        @Override
        public int read() throws IOException {
            int read;
            idleWatch.readStarted();
            try {
                read = in.read();
            } catch (IOException e) {
                throw idleWatch.timedOut() ? timeoutException(e) : e;
            } finally {
                idleWatch.readCompleted();
            }
            return checkNotEndedByTimeout(read);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read;
            idleWatch.readStarted();
            try {
                read = in.read(buffer, offset, length);
            } catch (IOException e) {
                throw idleWatch.timedOut() ? timeoutException(e) : e;
            } finally {
                idleWatch.readCompleted();
            }
            return checkNotEndedByTimeout(read);
        }

        @Override
        public void close() throws IOException {
            idleWatch.stop();
            super.close();
        }

        // the closed body may report the end of the stream instead of failing the read
        private int checkNotEndedByTimeout(int read) throws HttpTimeoutException {
            if (read == -1 && idleWatch.timedOut()) {
                throw idleWatch.timeoutException();
            }
            return read;
        }

        private IOException timeoutException(IOException cause) {
            HttpTimeoutException timeout = idleWatch.timeoutException();
            timeout.initCause(cause);
            return timeout;
        }
    }

    /**
     * Passes the {@link HttpTimeoutException} with which an {@link IdleTimeoutInputStream} fails a read on to the
     * listener as a {@link TimeoutException}, like the other timeouts of this client.
     */
    private static final class TimeoutMappingListener implements ServerSentEventListener {

        private final ServerSentEventListener delegate;

        private TimeoutMappingListener(ServerSentEventListener delegate) {
            this.delegate = delegate;
        }

        @Override
        public void onOpen(SuccessfulHttpResponse response) {
            delegate.onOpen(response);
        }

        @Override
        public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
            delegate.onEvent(event, context);
        }

        @Override
        public void onEvent(ServerSentEvent event) {
            delegate.onEvent(event);
        }

        @Override
        public void onError(Throwable throwable) {
            delegate.onError(throwable instanceof HttpTimeoutException ? new TimeoutException(throwable) : throwable);
        }

        @Override
        public void onClose() {
            delegate.onClose();
        }
    }

    /**
     * Cold {@link Publisher} that drives the JDK {@code HttpClient} on each subscribe and delivers
     * parsed {@link HttpStreamingEvent}s through a Mutiny Zero {@code Tube}. Fully non-blocking:
     * the response body arrives as a {@link Publisher}{@code <List<ByteBuffer>>} from the JDK
     * (via {@code BodyHandlers.ofPublisher()}), bytes are pushed through the supplied
     * {@link ServerSentEventParser}'s incremental mode, and complete events are forwarded to the
     * downstream subscriber. No thread is pinned for the lifetime of the stream.
     */
    static class HttpStreamingEventPublisher implements Publisher<HttpStreamingEvent> {

        private final java.net.http.HttpClient client;
        private final java.net.http.HttpRequest request;
        private final ServerSentEventParser parser;
        private final int bufferSize;
        private final Duration idleTimeout;

        HttpStreamingEventPublisher(
                java.net.http.HttpClient client,
                java.net.http.HttpRequest request,
                ServerSentEventParser parser,
                int bufferSize,
                Duration idleTimeout) {
            this.client = ensureNotNull(client, "client");
            this.request = ensureNotNull(request, "request");
            this.parser = ensureNotNull(parser, "parser");
            this.bufferSize = bufferSize;
            this.idleTimeout = idleTimeout;
        }

        @Override
        public void subscribe(Subscriber<? super HttpStreamingEvent> subscriber) {
            if (subscriber == null) {
                throw new NullPointerException("subscriber");
            }

            TubeConfiguration config = new TubeConfiguration()
                    .withBackpressureStrategy(BackpressureStrategy.BUFFER)
                    .withBufferSize(bufferSize);

            Publisher<HttpStreamingEvent> publisher = ZeroPublisher.create(config, tube -> {
                if (tube.cancelled()) {
                    return;
                }
                CompletableFuture<HttpResponse<Publisher<List<ByteBuffer>>>> future =
                        client.sendAsync(request, BodyHandlers.ofPublisher());

                // Any terminal signal must release the HTTP call: the future (if still pending headers) and the
                // body subscription (if we're already streaming). Using whenTerminates rather than whenCancelled
                // covers not only a downstream cancel but also a buffer overflow (which fails the tube internally) -
                // so a slow consumer that overflows the buffer aborts the socket read instead of draining it to EOF.
                // On a normal completion the future/subscription are already done, so the cancels are no-ops.
                AtomicReference<Subscription> bodySubRef = new AtomicReference<>();
                AtomicReference<Publisher<List<ByteBuffer>>> bodyPublisherRef = new AtomicReference<>();
                AtomicBoolean bodySubscribed = new AtomicBoolean();
                StreamingIdleWatch idleWatch = new StreamingIdleWatch(idleTimeout, timeout -> {
                    if (!tube.cancelled()) {
                        tube.fail(new TimeoutException(timeout));
                    }
                });
                Runnable cancelBody = () -> {
                    Subscription bodySub = bodySubRef.get();
                    if (bodySub != null) {
                        bodySub.cancel();
                    } else {
                        Publisher<List<ByteBuffer>> body = bodyPublisherRef.get();
                        if (body != null && bodySubscribed.compareAndSet(false, true)) {
                            subscribeAndCancel(body, bodySubRef);
                        }
                    }
                };
                tube.whenTerminates(() -> {
                    idleWatch.stop();
                    future.cancel(true);
                    cancelBody.run();
                });
                // Cancellation may have won after sendAsync started but before the termination
                // action was registered. Tube does not replay termination to late listeners.
                if (tube.cancelled()) {
                    idleWatch.stop();
                    future.cancel(true);
                    cancelBody.run();
                }

                future.thenAccept(jdkResponse -> {
                            Publisher<List<ByteBuffer>> body = jdkResponse.body();
                            bodyPublisherRef.set(body);
                            if (tube.cancelled()) {
                                cancelBody.run();
                                return;
                            }
                            if (!isSuccessful(jdkResponse)) {
                                if (tube.outstandingRequests() > 0) {
                                    tube.send(new HttpErrorResponseReceived(
                                            jdkResponse.statusCode(),
                                            jdkResponse.headers().map()));
                                }
                                if (!bodySubscribed.compareAndSet(false, true)) {
                                    return;
                                }
                                readErrorBodyAsync(body, bodySubRef, tube::cancelled)
                                        .whenComplete((bodyText, err) -> {
                                            if (err != null) {
                                                tube.fail(err);
                                            } else {
                                                tube.fail(new HttpException(jdkResponse.statusCode(), bodyText));
                                            }
                                        });
                                return;
                            }
                            tube.send(new HttpResponseReceived(fromJdkResponse(jdkResponse, null)));

                            ServerSentEventParser.Incremental incremental = parser.incremental();
                            if (!bodySubscribed.compareAndSet(false, true)) {
                                return;
                            }
                            body.subscribe(new Subscriber<>() {

                                @Override
                                public void onSubscribe(Subscription subscription) {
                                    bodySubRef.set(subscription);
                                    if (tube.cancelled()) {
                                        subscription.cancel();
                                        return;
                                    }
                                    idleWatch.readStarted();
                                    idleWatch.start();
                                    // Unbounded demand on purpose. The JDK client's demand maps to TCP / HTTP-2 flow
                                    // control, so we *could* throttle the socket — but it is pointless here: it cannot
                                    // slow token generation (already produced and billed server-side), and stalling the
                                    // read risks an idle-timeout reset mid-stream. Heap is bounded by the Tube buffer
                                    // downstream: on overflow the tube fails, and the whenTerminates hook above then
                                    // cancels this body subscription and aborts the socket read.
                                    subscription.request(Long.MAX_VALUE);
                                }

                                @Override
                                public void onNext(List<ByteBuffer> buffers) {
                                    if (tube.cancelled()) {
                                        return;
                                    }
                                    // The subscriber may receive the events on this thread, and the next batch
                                    // cannot arrive before this method returns, so only then does the wait begin.
                                    idleWatch.readCompleted();
                                    try {
                                        for (ByteBuffer buf : buffers) {
                                            for (ServerSentEvent event : incremental.feed(buf)) {
                                                tube.send(event);
                                            }
                                        }
                                    } catch (Exception e) {
                                        Subscription bodySub = bodySubRef.get();
                                        if (bodySub != null) bodySub.cancel();
                                        if (!tube.cancelled()) tube.fail(e);
                                    }
                                    idleWatch.readStarted();
                                }

                                @Override
                                public void onError(Throwable throwable) {
                                    if (!tube.cancelled()) {
                                        tube.fail(throwable);
                                    }
                                }

                                @Override
                                public void onComplete() {
                                    // the tube terminates only once the subscriber has taken all buffered events
                                    idleWatch.stop();
                                    if (tube.cancelled()) {
                                        return;
                                    }
                                    try {
                                        for (ServerSentEvent event : incremental.flush()) {
                                            tube.send(event);
                                        }
                                        tube.complete();
                                    } catch (Exception e) {
                                        if (!tube.cancelled()) tube.fail(e);
                                    }
                                }
                            });
                        })
                        .exceptionally(throwable -> {
                            if (!tube.cancelled()) {
                                Throwable cause = unwrapCompletionException(throwable);
                                if (cause instanceof HttpTimeoutException) {
                                    tube.fail(new TimeoutException(cause));
                                } else {
                                    tube.fail(cause);
                                }
                            }
                            return null;
                        });
            });

            publisher.subscribe(subscriber);
        }

        private static void subscribeAndCancel(
                Publisher<List<ByteBuffer>> body, AtomicReference<Subscription> bodySubRef) {
            body.subscribe(new Subscriber<>() {
                @Override
                public void onSubscribe(Subscription subscription) {
                    bodySubRef.set(subscription);
                    subscription.cancel();
                }

                @Override
                public void onNext(List<ByteBuffer> ignored) {}

                @Override
                public void onError(Throwable ignored) {}

                @Override
                public void onComplete() {}
            });
        }

        private static CompletableFuture<String> readErrorBodyAsync(
                Publisher<List<ByteBuffer>> body, AtomicReference<Subscription> bodySubRef, BooleanSupplier cancelled) {
            CompletableFuture<String> future = new CompletableFuture<>();
            body.subscribe(new Subscriber<>() {
                private final ByteArrayOutputStream out = new ByteArrayOutputStream();

                @Override
                public void onSubscribe(Subscription subscription) {
                    bodySubRef.set(subscription);
                    if (cancelled.getAsBoolean()) {
                        subscription.cancel();
                    } else {
                        subscription.request(Long.MAX_VALUE);
                    }
                }

                @Override
                public void onNext(List<ByteBuffer> buffers) {
                    for (ByteBuffer buf : buffers) {
                        byte[] bytes = new byte[buf.remaining()];
                        buf.get(bytes);
                        out.write(bytes, 0, bytes.length);
                    }
                }

                @Override
                public void onError(Throwable throwable) {
                    future.complete("Cannot read error response body: " + throwable.getMessage());
                }

                @Override
                public void onComplete() {
                    future.complete(out.toString(StandardCharsets.UTF_8));
                }
            });
            return future;
        }
    }
}
