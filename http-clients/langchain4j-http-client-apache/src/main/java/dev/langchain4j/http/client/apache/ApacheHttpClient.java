package dev.langchain4j.http.client.apache;

import static dev.langchain4j.http.client.sse.ServerSentEventListenerUtils.ignoringExceptions;
import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Exceptions.restoreInterruptIfInterrupted;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;

import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.HttpErrorResponseReceived;
import dev.langchain4j.http.client.sse.HttpResponseReceived;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import dev.langchain4j.internal.DefaultExecutorProvider;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import mutiny.zero.BackpressureStrategy;
import mutiny.zero.TubeConfiguration;
import mutiny.zero.ZeroPublisher;
import org.apache.hc.client5.http.async.methods.SimpleHttpRequest;
import org.apache.hc.client5.http.async.methods.SimpleHttpResponse;
import org.apache.hc.client5.http.async.methods.SimpleRequestBuilder;
import org.apache.hc.client5.http.async.methods.SimpleRequestProducer;
import org.apache.hc.client5.http.classic.methods.HttpDelete;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.EntityDetails;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpEntityContainer;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.http.nio.AsyncResponseConsumer;
import org.apache.hc.core5.http.nio.CapacityChannel;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.util.Timeout;

public class ApacheHttpClient implements HttpClient {

    static final int DEFAULT_STREAMING_BUFFER_SIZE = 16384;

    private final CloseableHttpClient syncClient;

    private final org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder asyncHttpClientBuilder;
    private volatile CloseableHttpAsyncClient asyncClient;
    private final Object asyncClientLock = new Object();

    private final int streamingBufferSize;

    public ApacheHttpClient(ApacheHttpClientBuilder builder) {
        boolean syncBuilderProvidedByUser = builder.httpClientBuilder() != null;
        boolean asyncBuilderProvidedByUser = builder.httpAsyncClientBuilder() != null;
        org.apache.hc.client5.http.impl.classic.HttpClientBuilder syncHttpClientBuilder =
                getOrDefault(builder.httpClientBuilder(), HttpClients::custom);
        org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder asyncHttpClientBuilder =
                getOrDefault(builder.httpAsyncClientBuilder(), HttpAsyncClients::custom);

        RequestConfig.Builder requestConfigBuilder = RequestConfig.custom();

        if (builder.connectTimeout() != null) {
            setConnectTimeout(requestConfigBuilder, builder.connectTimeout());
        }
        if (builder.readTimeout() != null) {
            requestConfigBuilder.setResponseTimeout(
                    Timeout.ofMilliseconds(builder.readTimeout().toMillis()));
        }
        if (builder.followRedirects() != null) {
            requestConfigBuilder.setRedirectsEnabled(builder.followRedirects());
            if (!builder.followRedirects()) {
                syncHttpClientBuilder.disableRedirectHandling();
                asyncHttpClientBuilder.disableRedirectHandling();
            }
        } else {
            if (!syncBuilderProvidedByUser) {
                syncHttpClientBuilder.disableRedirectHandling();
            }
            if (!asyncBuilderProvidedByUser) {
                asyncHttpClientBuilder.disableRedirectHandling();
            }
        }

        RequestConfig requestConfig = requestConfigBuilder.build();
        asyncHttpClientBuilder.setDefaultRequestConfig(requestConfig);
        syncHttpClientBuilder.setDefaultRequestConfig(requestConfig);

        if (!syncBuilderProvidedByUser) {
            syncHttpClientBuilder.disableAutomaticRetries();
        }
        if (!asyncBuilderProvidedByUser) {
            asyncHttpClientBuilder.disableAutomaticRetries();
        }

        this.syncClient = syncHttpClientBuilder.build();
        this.asyncHttpClientBuilder = asyncHttpClientBuilder;
        this.streamingBufferSize = ensureGreaterThanZero(
                getOrDefault(builder.streamingBufferSize(), DEFAULT_STREAMING_BUFFER_SIZE), "streamingBufferSize");
    }

    /**
     * Returns the async client, building and starting it on first use (double-checked locking). This defers the I/O
     * reactor threads and second connection pool until the first {@code executeAsync} / {@code stream} call.
     */
    private CloseableHttpAsyncClient asyncClient() {
        CloseableHttpAsyncClient client = asyncClient;
        if (client == null) {
            synchronized (asyncClientLock) {
                client = asyncClient;
                if (client == null) {
                    client = asyncHttpClientBuilder.build();
                    client.start();
                    asyncClient = client;
                }
            }
        }
        return client;
    }

    /**
     * {@code RequestConfig.Builder.setConnectTimeout} is deprecated in favour of
     * {@code ConnectionConfig.Builder.setConnectTimeout}, but the latter can only be applied through a
     * connection manager, which would override the one a user may have configured on the supplied client builders.
     * The connect timeout from {@code RequestConfig} takes precedence over {@code ConnectionConfig} when set,
     * and is read by both the sync and the async execution runtimes.
     */
    @SuppressWarnings("deprecation")
    private static void setConnectTimeout(RequestConfig.Builder requestConfigBuilder, Duration connectTimeout) {
        requestConfigBuilder.setConnectTimeout(Timeout.ofMilliseconds(connectTimeout.toMillis()));
    }

    public static ApacheHttpClientBuilder builder() {
        return new ApacheHttpClientBuilder();
    }

    @Override
    public SuccessfulHttpResponse execute(HttpRequest request) throws HttpException {
        try {
            ClassicHttpRequest apacheRequest = toApacheRequest(request);
            return syncClient.execute(apacheRequest, classicHttpResponse -> {
                if (!isSuccessful(classicHttpResponse)) {
                    throw new HttpException(classicHttpResponse.getCode(), readBody(classicHttpResponse));
                }
                return fromApacheResponse(classicHttpResponse);
            });
        } catch (SocketTimeoutException e) {
            throw new TimeoutException(e);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public CompletableFuture<SuccessfulHttpResponse> executeAsync(HttpRequest request) {
        return failOnThrow(() -> doExecuteAsync(request));
    }

    private CompletableFuture<SuccessfulHttpResponse> doExecuteAsync(HttpRequest request) {
        SimpleHttpRequest apacheRequest = toSimpleApacheRequest(request);
        CompletableFuture<SuccessfulHttpResponse> future = new CompletableFuture<>();
        Future<SimpleHttpResponse> apacheFuture = asyncClient()
                .execute(apacheRequest, new FutureCallback<>() {
                    @Override
                    public void completed(SimpleHttpResponse apacheResponse) {
                        if (!isSuccessful(apacheResponse)) {
                            future.completeExceptionally(
                                    new HttpException(apacheResponse.getCode(), apacheResponse.getBodyText()));
                        } else {
                            future.complete(fromApacheResponse(apacheResponse));
                        }
                    }

                    @Override
                    public void failed(Exception ex) {
                        future.completeExceptionally(
                                ex instanceof SocketTimeoutException ? new TimeoutException(ex) : ex);
                    }

                    @Override
                    public void cancelled() {
                        future.cancel(true);
                    }
                });

        future.whenComplete((response, error) -> {
            if (future.isCancelled()) {
                apacheFuture.cancel(true);
            }
        });
        return future;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Incrementally streaming, like the JDK client: the response body is consumed off the socket by an
     * {@link AsyncResponseConsumer} as it arrives, bytes are pushed through the parser's
     * {@link ServerSentEventParser#incremental() incremental} mode, and each completed event is delivered
     * immediately — nothing is buffered to end-of-response, and no thread is pinned for the lifetime of the
     * stream. On any terminal signal (a downstream cancel, an error, or a buffer overflow) no further events are
     * delivered and cancellation of the in-flight request is requested; note that Apache's async client does not
     * always close the underlying connection promptly on cancellation (see {@code cancelAbortsConnection} in the
     * client's cancellation contract test), whereas event delivery stops immediately.
     */
    @Override
    public Flow.Publisher<HttpStreamingEvent> stream(HttpRequest request, ServerSentEventParser parser) {
        TubeConfiguration config = new TubeConfiguration()
                .withBackpressureStrategy(BackpressureStrategy.BUFFER)
                .withBufferSize(streamingBufferSize);
        return ZeroPublisher.create(config, tube -> {
            ServerSentEventListener listener = new ServerSentEventListener() {
                @Override
                public void onOpen(SuccessfulHttpResponse response) {
                    if (!tube.cancelled()) {
                        tube.send(new HttpResponseReceived(response));
                    }
                }

                @Override
                public void onEvent(ServerSentEvent event) {
                    if (!tube.cancelled()) {
                        tube.send(event);
                    }
                }

                @Override
                public void onError(Throwable throwable) {
                    if (!tube.cancelled()) {
                        tube.fail(throwable);
                    }
                }

                @Override
                public void onClose() {
                    if (!tube.cancelled()) {
                        tube.complete();
                    }
                }
            };
            Future<Void> future;
            try {
                future = asyncClient()
                        .execute(
                                SimpleRequestProducer.create(toSimpleApacheRequest(request)),
                                new SseResponseConsumer(parser, listener, (statusCode, headers) -> {
                                    if (!tube.cancelled() && tube.outstandingRequests() > 0) {
                                        tube.send(new HttpErrorResponseReceived(statusCode, headers));
                                    }
                                }),
                                null);
            } catch (Throwable error) {
                restoreInterruptIfInterrupted(error);
                tube.fail(error);
                return;
            }
            tube.whenTerminates(() -> future.cancel(true));
            // Tube does not replay termination to an action registered after it.
            if (tube.cancelled()) {
                future.cancel(true);
            }
        });
    }

    /**
     * Streaming {@link AsyncResponseConsumer} that drives a {@link ServerSentEventListener} incrementally: the
     * reactor pushes body bytes as they arrive off the socket, they are fed to the parser's
     * {@link ServerSentEventParser.Incremental incremental} mode, and each completed event is delivered right
     * away. A non-2xx response body is buffered (it is small) so it can be reported through {@link HttpException}.
     */
    private static final class SseResponseConsumer implements AsyncResponseConsumer<Void> {

        private final ServerSentEventParser parser;
        private final ServerSentEventListener listener;
        private final BiConsumer<Integer, Map<String, List<String>>> onErrorResponseHead;

        private ServerSentEventParser.Incremental incremental;
        private FutureCallback<Void> resultCallback;
        private int errorStatus;
        private ByteArrayOutputStream errorBody;

        SseResponseConsumer(
                ServerSentEventParser parser,
                ServerSentEventListener listener,
                BiConsumer<Integer, Map<String, List<String>>> onErrorResponseHead) {
            this.parser = parser;
            this.listener = listener;
            this.onErrorResponseHead = onErrorResponseHead;
        }

        @Override
        public void consumeResponse(
                HttpResponse response,
                EntityDetails entityDetails,
                HttpContext context,
                FutureCallback<Void> resultCallback) {
            this.resultCallback = resultCallback;
            int status = response.getCode();
            if (status >= 200 && status < 300) {
                incremental = parser.incremental();
                // The SSE body is delivered incrementally as events, not as a buffered byte[].
                SuccessfulHttpResponse open = successfulResponseFrom(response, null);
                ignoringExceptions(() -> listener.onOpen(open));
                if (entityDetails == null) {
                    finishOk();
                }
            } else {
                errorStatus = status;
                errorBody = new ByteArrayOutputStream();
                ignoringExceptions(() -> onErrorResponseHead.accept(status, headersFrom(response)));
                if (entityDetails == null) {
                    finishError();
                }
            }
        }

        @Override
        public void informationResponse(HttpResponse response, HttpContext context) {}

        @Override
        public void updateCapacity(CapacityChannel capacityChannel) throws IOException {
            capacityChannel.update(Integer.MAX_VALUE);
        }

        @Override
        public void consume(ByteBuffer src) {
            if (incremental != null) {
                for (ServerSentEvent event : incremental.feed(src)) {
                    ignoringExceptions(() -> listener.onEvent(event));
                }
            } else if (errorBody != null) {
                byte[] chunk = new byte[src.remaining()];
                src.get(chunk);
                errorBody.writeBytes(chunk);
            }
        }

        @Override
        public void streamEnd(List<? extends Header> trailers) {
            if (incremental != null) {
                for (ServerSentEvent event : incremental.flush()) {
                    ignoringExceptions(() -> listener.onEvent(event));
                }
                finishOk();
            } else if (errorBody != null) {
                finishError();
            }
        }

        @Override
        public void failed(Exception cause) {
            Throwable mapped = cause instanceof SocketTimeoutException ? new TimeoutException(cause) : cause;
            ignoringExceptions(() -> listener.onError(mapped));
        }

        @Override
        public void releaseResources() {}

        private void finishOk() {
            ignoringExceptions(listener::onClose);
            if (resultCallback != null) {
                resultCallback.completed(null);
            }
        }

        private void finishError() {
            HttpException ex = new HttpException(errorStatus, errorBody.toString(StandardCharsets.UTF_8));
            ignoringExceptions(() -> listener.onError(ex));
            if (resultCallback != null) {
                resultCallback.failed(ex);
            }
        }
    }

    private static SuccessfulHttpResponse successfulResponseFrom(HttpResponse response, byte[] body) {
        return SuccessfulHttpResponse.builder()
                .statusCode(response.getCode())
                .headers(headersFrom(response))
                .body(body)
                .build();
    }

    private static Map<String, List<String>> headersFrom(HttpResponse response) {
        Map<String, List<String>> headers = new HashMap<>();
        for (Header header : response.getHeaders()) {
            headers.computeIfAbsent(header.getName(), k -> new ArrayList<>()).add(header.getValue());
        }
        return headers;
    }

    @Override
    public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
        try {
            executeServerSentEvents(request, parser, listener);
        } catch (Throwable error) {
            restoreInterruptIfInterrupted(error);
            listener.onError(error); // not ignoringExceptions: what onError throws on the calling thread propagates
        }
    }

    private void executeServerSentEvents(
            HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
        ListenerResponseConsumer consumer = new ListenerResponseConsumer(parser, listener);
        Future<Void> future = asyncClient()
                .execute(
                        SimpleRequestProducer.create(toSimpleApacheRequest(request)), consumer, new FutureCallback<>() {
                            @Override
                            public void completed(Void result) {}

                            @Override
                            public void failed(Exception ex) {
                                consumer.failed(ex); // the consumer is not notified if the exchange did not start
                            }

                            @Override
                            public void cancelled() {}
                        });
        consumer.body.exchange.complete(future);
    }

    /**
     * Passes the response body to a {@link ServerSentEventParser} while it arrives. The parser and the listener run
     * on the default executor, so that a slow listener does not block the I/O thread.
     */
    private static final class ListenerResponseConsumer implements AsyncResponseConsumer<Void> {

        private final ServerSentEventParser parser;
        private final ServerSentEventListener listener;
        private final ResponseBody body = new ResponseBody();
        private final AtomicBoolean started = new AtomicBoolean();
        private FutureCallback<Void> resultCallback;

        ListenerResponseConsumer(ServerSentEventParser parser, ServerSentEventListener listener) {
            this.parser = parser;
            this.listener = listener;
        }

        @Override
        public void consumeResponse(
                HttpResponse response,
                EntityDetails entityDetails,
                HttpContext context,
                FutureCallback<Void> resultCallback)
                throws IOException {
            if (!started.compareAndSet(false, true)) {
                // a retry strategy repeated the request, its events would be duplicates
                throw new IOException("The connection was lost after the response had started");
            }
            this.resultCallback = resultCallback;
            try {
                DefaultExecutorProvider.getDefaultExecutor().execute(() -> deliver(response));
            } catch (RuntimeException e) {
                ignoringExceptions(() -> listener.onError(e)); // the executor did not accept the task
                throw e;
            }
            if (entityDetails == null) {
                streamEnd(null);
            }
        }

        private void deliver(HttpResponse response) {
            try (body) {
                int status = response.getCode();
                if (status < 200 || status >= 300) {
                    throw new HttpException(status, new String(body.readAllBytes(), StandardCharsets.UTF_8));
                }
                SuccessfulHttpResponse open = successfulResponseFrom(response, null);
                ignoringExceptions(() -> listener.onOpen(open));
                try {
                    parser.parse(body, listener);
                } catch (TimeoutException e) {
                    ignoringExceptions(() -> listener.onError(e)); // parsers only report an IOException themselves
                }
                ignoringExceptions(listener::onClose);
            } catch (Exception e) {
                ignoringExceptions(() -> listener.onError(e));
            }
        }

        @Override
        public void informationResponse(HttpResponse response, HttpContext context) {}

        @Override
        public void updateCapacity(CapacityChannel capacityChannel) throws IOException {
            capacityChannel.update(Integer.MAX_VALUE);
        }

        @Override
        public void consume(ByteBuffer src) {
            byte[] chunk = new byte[src.remaining()];
            src.get(chunk);
            body.chunks.add(chunk);
        }

        @Override
        public void streamEnd(List<? extends Header> trailers) {
            resultCallback.completed(null);
            body.chunks.add(ResponseBody.END);
        }

        @Override
        public void failed(Exception cause) {
            if (started.compareAndSet(false, true)) {
                Exception mapped = cause instanceof SocketTimeoutException ? new TimeoutException(cause) : cause;
                ignoringExceptions(() -> listener.onError(mapped));
            } else {
                body.fail(cause);
            }
        }

        @Override
        public void releaseResources() {}
    }

    /**
     * The response body as a blocking stream. Closing it before its end aborts the request.
     */
    private static final class ResponseBody extends InputStream {

        private static final byte[] END = new byte[0];

        private final BlockingQueue<byte[]> chunks = new LinkedBlockingQueue<>();
        private final CompletableFuture<Future<Void>> exchange = new CompletableFuture<>();
        private volatile Exception failure;
        private volatile boolean closed;
        private ByteArrayInputStream chunk = new ByteArrayInputStream(END);
        private boolean ended;

        void fail(Exception cause) {
            if (failure == null && !closed) {
                failure = cause;
                chunks.add(END);
            }
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            return read(single, 0, 1) == -1 ? -1 : single[0] & 0xFF;
        }

        @Override
        public int read(byte[] target, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            while (!closed && !ended && chunk.available() == 0) {
                byte[] next;
                try {
                    next = chunks.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                }
                ended = next == END;
                chunk = new ByteArrayInputStream(next);
            }
            if (closed) {
                throw new IOException("closed");
            }
            if (ended && failure instanceof SocketTimeoutException) {
                throw new TimeoutException(failure);
            }
            if (ended && failure != null) {
                throw failure instanceof IOException ioException ? ioException : new IOException(failure);
            }
            return chunk.read(target, offset, length);
        }

        @Override
        public void close() {
            closed = true;
            chunks.add(END);
            exchange.thenAccept(future -> future.cancel(true)); // has no effect once the response has ended
        }
    }

    private SuccessfulHttpResponse fromApacheResponse(ClassicHttpResponse httpResponse) throws IOException {
        Map<String, List<String>> headers = new HashMap<>();
        org.apache.hc.core5.http.Header[] allHeaders = httpResponse.getHeaders();
        for (org.apache.hc.core5.http.Header header : allHeaders) {
            headers.computeIfAbsent(header.getName(), k -> new ArrayList<>()).add(header.getValue());
        }
        return SuccessfulHttpResponse.builder()
                .statusCode(httpResponse.getCode())
                .headers(headers)
                .body(readBodyBytes(httpResponse))
                .build();
    }

    private byte[] readBodyBytes(HttpEntityContainer httpEntityContainer) throws IOException {
        HttpEntity entity = httpEntityContainer.getEntity();
        if (entity == null) {
            return new byte[0];
        }
        return EntityUtils.toByteArray(entity);
    }

    private String readBody(HttpEntityContainer httpEntityContainer) {
        try {
            HttpEntity entity = httpEntityContainer.getEntity();
            if (entity == null) {
                return "";
            }
            try (InputStream inputStream = entity.getContent()) {
                return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            return "Cannot read error response body: " + e.getMessage();
        }
    }

    private boolean isSuccessful(HttpResponse httpResponse) {
        int statusCode = httpResponse.getCode();
        return statusCode >= 200 && statusCode < 300;
    }

    private ClassicHttpRequest toApacheRequest(HttpRequest request) {
        ClassicHttpRequest apacheRequest =
                switch (request.method()) {
                    case GET -> new HttpGet(request.url());
                    case DELETE -> new HttpDelete(request.url());
                    case POST -> new HttpPost(request.url());
                };

        if (request.formDataFields().isEmpty() && request.formDataFiles().isEmpty()) {
            if (request.body() != null) {
                apacheRequest.setEntity(new StringEntity(request.body(), ContentType.APPLICATION_JSON));
            }
        } else {
            HttpEntity entity =
                    MultipartBodyPublisher.buildMultipartEntity(request.formDataFields(), request.formDataFiles());
            apacheRequest.setEntity(entity);
        }

        request.headers().forEach((name, values) -> {
            if (values != null) {
                for (String value : values) {
                    apacheRequest.addHeader(name, value);
                }
            }
        });

        return apacheRequest;
    }

    private SimpleHttpRequest toSimpleApacheRequest(HttpRequest request) {
        SimpleRequestBuilder builder;
        String uri = request.url();

        if (request.formDataFields().isEmpty() && request.formDataFiles().isEmpty()) {
            builder = switch (request.method()) {
                case GET -> SimpleRequestBuilder.get(uri);
                case DELETE -> SimpleRequestBuilder.delete(uri);
                case POST -> SimpleRequestBuilder.post(uri);
            };

            if (request.body() != null) {
                builder.setBody(request.body(), ContentType.APPLICATION_JSON);
            }
        } else {
            builder = SimpleRequestBuilder.post(uri);
            HttpEntity entity =
                    MultipartBodyPublisher.buildMultipartEntity(request.formDataFields(), request.formDataFiles());
            try {
                byte[] bytes = EntityUtils.toByteArray(entity);
                String contentTypeStr = entity.getContentType();
                ContentType contentType =
                        contentTypeStr != null ? ContentType.parse(contentTypeStr) : ContentType.MULTIPART_FORM_DATA;
                builder.setBody(bytes, contentType);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        request.headers().forEach((name, values) -> {
            if (values != null) {
                for (String value : values) {
                    builder.addHeader(name, value);
                }
            }
        });

        return builder.build();
    }

    private SuccessfulHttpResponse fromApacheResponse(SimpleHttpResponse apacheResponse) {
        Map<String, List<String>> headers = new HashMap<>();
        org.apache.hc.core5.http.Header[] allHeaders = apacheResponse.getHeaders();
        for (org.apache.hc.core5.http.Header header : allHeaders) {
            headers.computeIfAbsent(header.getName(), k -> new ArrayList<>()).add(header.getValue());
        }

        String contentType = null;
        for (org.apache.hc.core5.http.Header header : allHeaders) {
            if ("content-type".equalsIgnoreCase(header.getName())) {
                contentType = header.getValue();
                break;
            }
        }

        byte[] body;
        if (contentType != null && contentType.contains("text/event-stream")) {
            body = null;
        } else {
            body = apacheResponse.getBodyBytes();
        }

        return SuccessfulHttpResponse.builder()
                .statusCode(apacheResponse.getCode())
                .headers(headers)
                .body(body)
                .build();
    }
}
