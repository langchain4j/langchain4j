package dev.langchain4j.http.client.okhttp;

import static dev.langchain4j.http.client.sse.ServerSentEventListenerUtils.ignoringExceptions;
import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Exceptions.restoreInterruptIfInterrupted;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;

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
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import mutiny.zero.BackpressureStrategy;
import mutiny.zero.TubeConfiguration;
import mutiny.zero.ZeroPublisher;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public class OkHttpClient implements HttpClient {

    static final int DEFAULT_STREAMING_BUFFER_SIZE = 16384;

    private final okhttp3.OkHttpClient client;
    private final int streamingBufferSize;

    public OkHttpClient(OkHttpClientBuilder builder) {
        okhttp3.OkHttpClient.Builder okBuilder =
                getOrDefault(builder.okHttpClientBuilder(), okhttp3.OkHttpClient.Builder::new);

        if (builder.connectTimeout() != null) {
            okBuilder.connectTimeout(builder.connectTimeout().toMillis(), TimeUnit.MILLISECONDS);
        }
        if (builder.readTimeout() != null) {
            okBuilder.readTimeout(builder.readTimeout().toMillis(), TimeUnit.MILLISECONDS);
        }
        Boolean followRedirects = builder.okHttpClientBuilder() == null
                ? getOrDefault(builder.followRedirects(), false)
                : builder.followRedirects();
        if (followRedirects != null) {
            okBuilder.followRedirects(followRedirects);
            okBuilder.followSslRedirects(followRedirects);
        }

        this.client = okBuilder.build();
        this.streamingBufferSize = ensureGreaterThanZero(
                getOrDefault(builder.streamingBufferSize(), DEFAULT_STREAMING_BUFFER_SIZE), "streamingBufferSize");
    }

    public static OkHttpClientBuilder builder() {
        return new OkHttpClientBuilder();
    }

    @Override
    public SuccessfulHttpResponse execute(HttpRequest request) throws HttpException {
        Request okRequest = toOkHttpRequest(request);
        try (Response response = client.newCall(okRequest).execute()) {
            if (!response.isSuccessful()) {
                throw new HttpException(response.code(), readBody(response));
            }
            return fromOkHttpResponse(response);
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
        Request okRequest = toOkHttpRequest(request);
        CompletableFuture<SuccessfulHttpResponse> future = new CompletableFuture<>();
        Call call = client.newCall(okRequest);
        call.enqueue(new Callback() {
            @Override
            public void onResponse(Call call, Response response) {
                try (response) {
                    if (!response.isSuccessful()) {
                        future.completeExceptionally(new HttpException(response.code(), readBody(response)));
                    } else {
                        future.complete(fromOkHttpResponse(response));
                    }
                } catch (Exception e) {
                    future.completeExceptionally(mapTimeoutException(e));
                }
            }

            @Override
            public void onFailure(Call call, IOException e) {
                future.completeExceptionally(mapTimeoutException(e));
            }
        });

        future.whenComplete((response, error) -> {
            if (future.isCancelled()) {
                call.cancel();
            }
        });
        return future;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Events are delivered incrementally as they arrive. Note that OkHttp exposes the response body only as a
     * blocking source, so — unlike the JDK client, which consumes the body reactively and pins no thread — this
     * publisher reads and parses it on an OkHttp dispatcher thread for the lifetime of the stream. On any terminal
     * signal (a downstream cancel, an error, or a buffer overflow) the underlying call is cancelled, which closes
     * the stream, aborts the connection, and frees that thread.
     */
    @Override
    public Flow.Publisher<HttpStreamingEvent> stream(HttpRequest request, ServerSentEventParser parser) {
        TubeConfiguration config = new TubeConfiguration()
                .withBackpressureStrategy(BackpressureStrategy.BUFFER)
                .withBufferSize(streamingBufferSize);
        return ZeroPublisher.create(config, tube -> {
            Call call;
            try {
                call = enqueueServerSentEvents(
                        request,
                        parser,
                        new ServerSentEventListener() {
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
                            public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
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
                        },
                        (statusCode, headers) -> {
                            if (!tube.cancelled() && tube.outstandingRequests() > 0) {
                                tube.send(new HttpErrorResponseReceived(statusCode, headers));
                            }
                        });
            } catch (Throwable error) {
                restoreInterruptIfInterrupted(error);
                tube.fail(error);
                return;
            }
            // Cancel the underlying HTTP call on any terminal signal (downstream cancel, failure incl. buffer
            // overflow, or completion). Using the Call - not the SSE parsing handle, which only exists after the
            // first event - also aborts a cancel that arrives before the first event.
            tube.whenTerminates(call::cancel);
            // Tube does not replay termination to an action registered after it.
            if (tube.cancelled()) {
                call.cancel();
            }
        });
    }

    @Override
    public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
        try {
            enqueueServerSentEvents(request, parser, listener, (statusCode, headers) -> {});
        } catch (Throwable error) {
            restoreInterruptIfInterrupted(error);
            listener.onError(error); // not ignoringExceptions: what onError throws on the calling thread propagates
        }
    }

    private Call enqueueServerSentEvents(
            HttpRequest request,
            ServerSentEventParser parser,
            ServerSentEventListener listener,
            BiConsumer<Integer, Map<String, List<String>>> onErrorResponseHead) {
        Request okRequest = toOkHttpRequest(request);
        Call call = client.newCall(okRequest);
        call.enqueue(new Callback() {
            @Override
            public void onResponse(Call call, Response response) {
                try (response) {
                    if (!response.isSuccessful()) {
                        ignoringExceptions(() -> onErrorResponseHead.accept(
                                response.code(), response.headers().toMultimap()));
                        HttpException exception = new HttpException(response.code(), readBody(response));
                        ignoringExceptions(() -> listener.onError(exception));
                        return;
                    }

                    SuccessfulHttpResponse successResponse = fromOkHttpResponse(response, null);
                    ignoringExceptions(() -> listener.onOpen(successResponse));

                    try (InputStream inputStream = getInputStream(response)) {
                        parser.parse(inputStream, wrapTimeoutMappingListener(listener));
                        ignoringExceptions(listener::onClose);
                    } catch (Exception e) {
                        ignoringExceptions(() -> listener.onError(mapTimeoutException(e)));
                    }
                } catch (Exception e) {
                    ignoringExceptions(() -> listener.onError(mapTimeoutException(e)));
                }
            }

            @Override
            public void onFailure(Call call, IOException e) {
                ignoringExceptions(() -> listener.onError(mapTimeoutException(e)));
            }
        });
        return call;
    }

    private static ServerSentEventListener wrapTimeoutMappingListener(ServerSentEventListener delegate) {
        return new ServerSentEventListener() {
            @Override
            public void onOpen(SuccessfulHttpResponse response) {
                delegate.onOpen(response);
            }

            @Override
            public void onEvent(ServerSentEvent event) {
                delegate.onEvent(event);
            }

            @Override
            public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
                delegate.onEvent(event, context);
            }

            @Override
            public void onError(Throwable throwable) {
                delegate.onError(mapTimeoutException(throwable));
            }

            @Override
            public void onClose() {
                delegate.onClose();
            }
        };
    }

    private static Throwable mapTimeoutException(Throwable throwable) {
        if (throwable instanceof SocketTimeoutException) {
            return new TimeoutException(throwable);
        }
        if (throwable instanceof UncheckedIOException && throwable.getCause() instanceof SocketTimeoutException) {
            return new TimeoutException(throwable.getCause());
        }
        return throwable;
    }

    private InputStream getInputStream(Response response) {
        return response.body().byteStream();
    }

    private SuccessfulHttpResponse fromOkHttpResponse(Response response) throws IOException {
        String contentType = response.header("content-type");
        byte[] body;
        if (contentType != null && contentType.contains("text/event-stream")) {
            body = null;
        } else {
            body = response.body().bytes();
        }

        return fromOkHttpResponse(response, body);
    }

    /**
     * Converts an OkHttp response into a {@link SuccessfulHttpResponse} without touching the response body.
     * The streaming path passes {@code null} here, so that the body is left for the SSE parser to read.
     */
    private SuccessfulHttpResponse fromOkHttpResponse(Response response, byte[] body) {
        Map<String, List<String>> headers = new HashMap<>();
        for (String name : response.headers().names()) {
            headers.put(name, response.headers().values(name));
        }

        return SuccessfulHttpResponse.builder()
                .statusCode(response.code())
                .headers(headers)
                .body(body)
                .build();
    }

    private String readBody(Response response) {
        try {
            return response.body().string();
        } catch (Exception e) {
            return "Cannot read error response body: " + e.getMessage();
        }
    }

    private Request toOkHttpRequest(HttpRequest request) {
        Request.Builder builder = new Request.Builder().url(request.url());

        request.headers().forEach((name, values) -> {
            if (values != null) {
                for (String value : values) {
                    builder.addHeader(name, value);
                }
            }
        });

        RequestBody body = buildRequestBody(request);

        switch (request.method()) {
            case GET -> builder.get();
            case POST -> builder.post(body != null ? body : RequestBody.create(new byte[0]));
            case DELETE -> {
                if (body != null) {
                    builder.delete(body);
                } else {
                    builder.delete();
                }
            }
        }

        return builder.build();
    }

    private RequestBody buildRequestBody(HttpRequest request) {
        if (!request.formDataFields().isEmpty() || !request.formDataFiles().isEmpty()) {
            MultipartBody.Builder multipartBuilder = new MultipartBody.Builder().setType(MultipartBody.FORM);

            for (Map.Entry<String, String> entry : request.formDataFields().entrySet()) {
                multipartBuilder.addFormDataPart(entry.getKey(), entry.getValue());
            }

            for (Map.Entry<String, FormDataFile> entry : request.formDataFiles().entrySet()) {
                FormDataFile file = entry.getValue();
                RequestBody fileBody = RequestBody.create(file.content(), MediaType.parse(file.contentType()));
                multipartBuilder.addFormDataPart(entry.getKey(), file.fileName(), fileBody);
            }

            return multipartBuilder.build();
        }

        if (request.body() != null) {
            return RequestBody.create(request.body(), MediaType.parse("application/json"));
        }

        return null;
    }
}
