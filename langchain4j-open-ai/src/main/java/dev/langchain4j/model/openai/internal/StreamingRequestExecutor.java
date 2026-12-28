package dev.langchain4j.model.openai.internal;

import static dev.langchain4j.http.client.sse.ServerSentEventParsingHandleUtils.toStreamingHandle;
import static dev.langchain4j.model.openai.internal.OpenAiUtils.NO_CHOICES_ERROR_MESSAGE;

import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.CancellationUnsupportedHandle;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.model.chat.response.StreamingHandle;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class StreamingRequestExecutor<Response> {

    private static final Logger log = LoggerFactory.getLogger(StreamingRequestExecutor.class);

    private final HttpClient httpClient;
    private final HttpRequest streamingHttpRequest;
    private final Class<Response> responseClass;

    StreamingRequestExecutor(HttpClient httpClient, HttpRequest streamingHttpRequest, Class<Response> responseClass) {
        this.httpClient = httpClient;
        this.streamingHttpRequest = streamingHttpRequest;
        this.responseClass = responseClass;
    }

    StreamingResponseHandling onPartialResponse(Consumer<ParsedAndRawResponse<Response>> partialResponseHandler) {

        return new StreamingResponseHandling() {

            @Override
            public StreamingCompletionHandling onComplete(Runnable streamingCompletionCallback) {
                return new StreamingCompletionHandling() {

                    @Override
                    public ErrorHandling onError(Consumer<Throwable> errorHandler) {
                        return new ErrorHandling() {

                            @Override
                            public ResponseHandle execute() {
                                return stream(partialResponseHandler, streamingCompletionCallback, errorHandler);
                            }
                        };
                    }

                    @Override
                    public ErrorHandling ignoreErrors() {
                        return new ErrorHandling() {

                            @Override
                            public ResponseHandle execute() {
                                return stream(partialResponseHandler, streamingCompletionCallback, (e) -> {
                                    // intentionally ignoring because user called ignoreErrors()
                                });
                            }
                        };
                    }
                };
            }

            @Override
            public ErrorHandling onError(Consumer<Throwable> errorHandler) {
                return new ErrorHandling() {

                    @Override
                    public ResponseHandle execute() {
                        return stream(
                                partialResponseHandler,
                                () -> {
                                    // intentionally ignoring because user did not provide callback
                                },
                                errorHandler);
                    }
                };
            }

            @Override
            public ErrorHandling ignoreErrors() {
                return new ErrorHandling() {

                    @Override
                    public ResponseHandle execute() {
                        return stream(
                                partialResponseHandler,
                                () -> {
                                    // intentionally ignoring because user did not provide callback
                                },
                                (e) -> {
                                    // intentionally ignoring because user called ignoreErrors()
                                });
                    }
                };
            }
        };
    }

    private ResponseHandle stream(
            Consumer<ParsedAndRawResponse<Response>> partialResponseHandler,
            Runnable streamingCompletionCallback,
            Consumer<Throwable> errorHandler) {

        ServerSentEventListener listener = new ServerSentEventListener() {

            volatile SuccessfulHttpResponse response;
            volatile StreamingHandle streamingHandle;
            volatile boolean eventReceived;
            volatile boolean doneReceived;
            final AtomicBoolean failed = new AtomicBoolean();

            @Override
            public void onOpen(SuccessfulHttpResponse response) {
                this.response = response;
            }

            @Override
            public void onEvent(ServerSentEvent event) {
                onEvent(event, new ServerSentEventContext(new CancellationUnsupportedHandle()));
            }

            @Override
            public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
                if (failed.get()) {
                    return;
                }
                if (streamingHandle == null) {
                    streamingHandle = toStreamingHandle(context.parsingHandle());
                }
                eventReceived = true;

                if ("[DONE]".equals(event.data())) {
                    doneReceived = true;
                    return;
                }
                if ("error".equals(event.event())) {
                    fail(new RuntimeException(event.data()));
                    return;
                }

                Response parsedResponse;
                try {
                    parsedResponse = Json.fromJson(event.data(), responseClass);
                } catch (Exception e) {
                    fail(e);
                    return;
                }
                if (parsedResponse != null) {
                    ParsedAndRawResponse parsedAndRawResponse = ParsedAndRawResponse.builder()
                            .parsedResponse(parsedResponse)
                            .rawHttpResponse(response)
                            .rawServerSentEvent(event)
                            .streamingHandle(streamingHandle)
                            .build();
                    try {
                        partialResponseHandler.accept(parsedAndRawResponse);
                    } catch (Exception e) {
                        errorHandler.accept(e); // an exception thrown by a user callback does not end the stream
                    }
                }
            }

            @Override
            public void onClose() {
                if (failed.get()) {
                    return; // onError() was already called, e.g. for a lost connection: the response is incomplete
                }
                if (!eventReceived) {
                    errorHandler.accept(new InternalServerException(NO_CHOICES_ERROR_MESSAGE));
                } else if (streamingHandle == null || !streamingHandle.isCancelled()) {
                    streamingCompletionCallback.run();
                }
            }

            @Override
            public void onError(Throwable t) {
                if (doneReceived) {
                    log.warn("Ignoring an error after the end of the stream ([DONE]) was received", t);
                    return;
                }
                fail(t);
            }

            private void fail(Throwable t) {
                if (failed.compareAndSet(false, true)) {
                    errorHandler.accept(t);
                }
            }
        };

        httpClient.execute(streamingHttpRequest, listener);

        return new ResponseHandle();
    }
}
