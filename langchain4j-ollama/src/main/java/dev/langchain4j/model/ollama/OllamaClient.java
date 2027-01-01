package dev.langchain4j.model.ollama;

import static dev.langchain4j.http.client.HttpMethod.DELETE;
import static dev.langchain4j.http.client.HttpMethod.GET;
import static dev.langchain4j.http.client.HttpMethod.POST;
import static dev.langchain4j.http.client.sse.ServerSentEventParsingHandleUtils.toStreamingHandle;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onCompleteResponse;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onCompleteToolCall;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onPartialResponse;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onPartialThinking;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onUnmappedRawEvent;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.withLoggingExceptions;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.model.ollama.InternalOllamaHelper.toOllamaChatRequest;
import static dev.langchain4j.model.ollama.OllamaJsonUtils.fromJson;
import static dev.langchain4j.model.ollama.OllamaJsonUtils.toJson;
import static dev.langchain4j.model.ollama.OllamaJsonUtils.toJsonWithoutIdent;
import static java.lang.Boolean.TRUE;
import static java.time.Duration.ofSeconds;

import dev.langchain4j.exception.RetriableException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpClientBuilderLoader;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.log.LoggingHttpClient;
import dev.langchain4j.http.client.sse.CancellationUnsupportedHandle;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.internal.ExceptionMapper;
import dev.langchain4j.internal.MappingTrackingStreamingChatResponseHandler;
import dev.langchain4j.internal.ToolCallBuilder;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;

class OllamaClient {

    private static final String STREAM_ENDED_EARLY = "Ollama stream ended before a chunk with \"done\": true";

    private final HttpClient httpClient;
    private final String baseUrl;
    private final Supplier<Map<String, String>> customHeadersSupplier;

    OllamaClient(Builder builder) {

        HttpClientBuilder httpClientBuilder =
                getOrDefault(builder.httpClientBuilder, HttpClientBuilderLoader::loadHttpClientBuilder);

        HttpClient httpClient = httpClientBuilder
                .connectTimeout(
                        getOrDefault(getOrDefault(builder.timeout, httpClientBuilder.connectTimeout()), ofSeconds(15)))
                .readTimeout(
                        getOrDefault(getOrDefault(builder.timeout, httpClientBuilder.readTimeout()), ofSeconds(60)))
                .build();

        if (builder.logRequests || builder.logResponses) {
            this.httpClient =
                    new LoggingHttpClient(httpClient, builder.logRequests, builder.logResponses, builder.logger);
        } else {
            this.httpClient = httpClient;
        }

        this.baseUrl = ensureNotBlank(builder.baseUrl, "baseUrl");
        this.customHeadersSupplier = getOrDefault(builder.customHeadersSupplier, () -> Map::of);
    }

    private Map<String, String> buildRequestHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "LangChain4j");
        Map<String, String> dynamicHeaders = customHeadersSupplier.get();
        if (!isNullOrEmpty(dynamicHeaders)) {
            headers.putAll(dynamicHeaders);
        }
        return headers;
    }

    static Builder builder() {
        return new Builder();
    }

    CompletionResponse completion(CompletionRequest request) {

        HttpRequest httpRequest = HttpRequest.builder()
                .method(POST)
                .url(baseUrl, "api/generate")
                .addHeader("Content-Type", "application/json")
                .addHeaders(buildRequestHeaders())
                .body(toJson(request))
                .build();

        SuccessfulHttpResponse successfulHttpResponse = httpClient.execute(httpRequest);

        return fromJson(successfulHttpResponse.body(), CompletionResponse.class);
    }

    OllamaChatResponse chat(OllamaChatRequest request) {

        HttpRequest httpRequest = HttpRequest.builder()
                .method(POST)
                .url(baseUrl, "api/chat")
                .addHeader("Content-Type", "application/json")
                .addHeaders(buildRequestHeaders())
                .body(toJson(request))
                .build();

        SuccessfulHttpResponse successfulHttpResponse = httpClient.execute(httpRequest);

        return fromJson(successfulHttpResponse.body(), OllamaChatResponse.class);
    }

    OllamaDecisionResponse decide(OllamaDecisionRequest request) {
        SuccessfulHttpResponse successfulHttpResponse = httpClient.execute(toDecisionHttpRequest(request));
        return fromJson(successfulHttpResponse.body(), OllamaDecisionResponse.class);
    }

    CompletableFuture<OllamaDecisionResponse> decideAsync(OllamaDecisionRequest request) {
        CompletableFuture<SuccessfulHttpResponse> httpFuture = httpClient.executeAsync(toDecisionHttpRequest(request));
        CompletableFuture<OllamaDecisionResponse> result =
                httpFuture.thenApply(response -> fromJson(response.body(), OllamaDecisionResponse.class));
        propagateCancellation(result, httpFuture);
        return result;
    }

    private HttpRequest toDecisionHttpRequest(OllamaDecisionRequest request) {
        return HttpRequest.builder()
                .method(POST)
                .url(baseUrl, "v1/systemone")
                .addHeader("Content-Type", "application/json")
                .addHeaders(buildRequestHeaders())
                .body(toJson(request))
                .build();
    }

    void streamingCompletion(CompletionRequest request, StreamingResponseHandler<String> handler) {

        HttpRequest httpRequest = HttpRequest.builder()
                .method(POST)
                .url(baseUrl, "api/generate")
                .addHeader("Content-Type", "application/json")
                .addHeaders(buildRequestHeaders())
                .body(toJson(request))
                .build();

        httpClient.execute(httpRequest, new OllamaServerSentEventParser(), new ServerSentEventListener() {

            final StringBuilder contentBuilder = new StringBuilder();
            final AtomicBoolean terminated = new AtomicBoolean();

            @Override
            public void onEvent(ServerSentEvent event) {
                if (terminated.get()) {
                    return;
                }

                CompletionResponse completionResponse = fromJson(event.data(), CompletionResponse.class);

                String error = completionResponse.getError();
                if (!isNullOrBlank(error)) {
                    onError(new OllamaStreamingException(error));
                    return;
                }

                contentBuilder.append(completionResponse.getResponse());
                handler.onNext(completionResponse.getResponse());

                if (TRUE.equals(completionResponse.getDone())) {
                    Response<String> response = Response.from(
                            contentBuilder.toString(),
                            new TokenUsage(completionResponse.getPromptEvalCount(), completionResponse.getEvalCount()));
                    if (terminated.compareAndSet(false, true)) {
                        handler.onComplete(response);
                    }
                }
            }

            @Override
            public void onError(Throwable throwable) {
                if (terminated.compareAndSet(false, true)) {
                    handler.onError(ExceptionMapper.DEFAULT.mapException(throwable));
                }
            }

            @Override
            public void onClose() {
                if (terminated.get()) {
                    return;
                }
                onError(new RetriableException(STREAM_ENDED_EARLY));
            }
        });
    }

    void streamingChat(ChatRequest request, boolean returnThinking, StreamingChatResponseHandler handler) {
        ensureNotEmpty(request.messages(), "messages");

        OllamaChatRequest ollamaChatRequest = toOllamaChatRequest(request, true);

        HttpRequest httpRequest = HttpRequest.builder()
                .method(POST)
                .url(baseUrl, "api/chat")
                .addHeader("Content-Type", "application/json")
                .addHeaders(buildRequestHeaders())
                .body(toJson(ollamaChatRequest))
                .build();

        StreamingChatResponseHandler targetHandler = handler;

        httpClient.execute(httpRequest, new OllamaServerSentEventParser(), new ServerSentEventListener() {

            final MappingTrackingStreamingChatResponseHandler handler =
                    new MappingTrackingStreamingChatResponseHandler(targetHandler);
            final ToolCallBuilder toolCallBuilder = new ToolCallBuilder(-1);
            final OllamaStreamingResponseBuilder responseBuilder =
                    new OllamaStreamingResponseBuilder(toolCallBuilder, returnThinking);
            final AtomicBoolean terminated = new AtomicBoolean();
            volatile StreamingHandle streamingHandle;

            @Override
            public void onEvent(ServerSentEvent event) {
                onEvent(event, new ServerSentEventContext(new CancellationUnsupportedHandle()));
            }

            @Override
            public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
                if (terminated.get()) {
                    return;
                }

                if (streamingHandle == null) {
                    streamingHandle = toStreamingHandle(context.parsingHandle());
                }

                handler.resetMappingTracking();

                OllamaChatResponse ollamaChatResponse = fromJson(event.data(), OllamaChatResponse.class);

                String error = ollamaChatResponse.getError();
                if (!isNullOrBlank(error)) {
                    onError(new OllamaStreamingException(error));
                    return;
                }

                responseBuilder.append(ollamaChatResponse);

                Message message = ollamaChatResponse.getMessage();
                if (message != null) {
                    String content = message.getContent();
                    if (!isNullOrEmpty(content)) {
                        onPartialResponse(handler, content, streamingHandle);
                        if (streamingHandle.isCancelled()) {
                            return;
                        }
                    }

                    String thinking = message.getThinking();
                    if (returnThinking && !isNullOrEmpty(thinking)) {
                        onPartialThinking(handler, thinking, streamingHandle);
                        if (streamingHandle.isCancelled()) {
                            return;
                        }
                    }

                    List<ToolCall> toolCalls = message.getToolCalls();
                    if (toolCalls != null) {
                        for (ToolCall toolCall : toolCalls) {
                            // Ollama never streams tool calls token by token: "arguments" is always
                            // a complete JSON object, so every element is a complete tool call
                            toolCallBuilder.updateIndex(toolCallBuilder.index() + 1);
                            toolCallBuilder.updateId(toolCall.getId());
                            toolCallBuilder.updateName(toolCall.getFunction().getName());
                            toolCallBuilder.appendArguments(
                                    toJsonWithoutIdent(toolCall.getFunction().getArguments()));

                            onCompleteToolCall(handler, toolCallBuilder.buildAndReset());
                        }
                    }
                }

                if (TRUE.equals(ollamaChatResponse.getDone())) {
                    ChatResponse completeResponse = responseBuilder.build(ollamaChatResponse);
                    if (terminated.compareAndSet(false, true)) {
                        onCompleteResponse(handler, completeResponse);
                    }
                }

                if (!handler.wasMapped()) {
                    onUnmappedRawEvent(handler, event);
                }
            }

            @Override
            public void onError(Throwable throwable) {
                if (terminated.compareAndSet(false, true)) {
                    RuntimeException mappedException = ExceptionMapper.DEFAULT.mapException(throwable);
                    withLoggingExceptions(() -> handler.onError(mappedException));
                }
            }

            @Override
            public void onClose() {
                if (terminated.get()) {
                    return;
                }
                if (streamingHandle != null && streamingHandle.isCancelled()) {
                    return;
                }
                onError(new RetriableException(STREAM_ENDED_EARLY));
            }
        });
    }

    EmbeddingResponse embed(EmbeddingRequest request) {

        HttpRequest httpRequest = HttpRequest.builder()
                .method(POST)
                .url(baseUrl, "api/embed")
                .addHeader("Content-Type", "application/json")
                .addHeaders(buildRequestHeaders())
                .body(toJson(request))
                .build();

        SuccessfulHttpResponse successfulHttpResponse = httpClient.execute(httpRequest);

        return fromJson(successfulHttpResponse.body(), EmbeddingResponse.class);
    }

    ModelsListResponse listModels() {

        HttpRequest httpRequest = HttpRequest.builder()
                .method(GET)
                .url(baseUrl, "api/tags")
                .addHeader("Content-Type", "application/json")
                .addHeaders(buildRequestHeaders())
                .build();

        SuccessfulHttpResponse successfulHttpResponse = httpClient.execute(httpRequest);

        return fromJson(successfulHttpResponse.body(), ModelsListResponse.class);
    }

    OllamaModelCard showInformation(ShowModelInformationRequest showInformationRequest) {

        HttpRequest httpRequest = HttpRequest.builder()
                .method(POST)
                .url(baseUrl, "api/show")
                .addHeader("Content-Type", "application/json")
                .addHeaders(buildRequestHeaders())
                .body(toJson(showInformationRequest))
                .build();

        SuccessfulHttpResponse successfulHttpResponse = httpClient.execute(httpRequest);

        return fromJson(successfulHttpResponse.body(), OllamaModelCard.class);
    }

    RunningModelsListResponse listRunningModels() {

        HttpRequest httpRequest = HttpRequest.builder()
                .method(GET)
                .url(baseUrl, "api/ps")
                .addHeader("Content-Type", "application/json")
                .addHeaders(buildRequestHeaders())
                .build();

        SuccessfulHttpResponse successfulHttpResponse = httpClient.execute(httpRequest);

        return fromJson(successfulHttpResponse.body(), RunningModelsListResponse.class);
    }

    Void deleteModel(DeleteModelRequest deleteModelRequest) {

        HttpRequest httpRequest = HttpRequest.builder()
                .method(DELETE)
                .url(baseUrl, "api/delete")
                .addHeader("Content-Type", "application/json")
                .addHeaders(buildRequestHeaders())
                .body(toJson(deleteModelRequest))
                .build();

        httpClient.execute(httpRequest);

        return null;
    }

    static class Builder {

        private HttpClientBuilder httpClientBuilder;
        private String baseUrl;
        private Duration timeout;
        private boolean logRequests;
        private boolean logResponses;
        private Logger logger;
        private Supplier<Map<String, String>> customHeadersSupplier;

        /**
         * Sets the {@link HttpClientBuilder} that will be used to create the {@link HttpClient}
         * that will be used to communicate with Ollama.
         * <p>
         * NOTE: {@link #timeout(Duration)} overrides timeouts set on the {@link HttpClientBuilder}.
         */
        Builder httpClientBuilder(HttpClientBuilder httpClientBuilder) {
            this.httpClientBuilder = httpClientBuilder;
            return this;
        }

        Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        Builder logRequests(Boolean logRequests) {
            if (logRequests == null) {
                logRequests = false;
            }
            this.logRequests = logRequests;
            return this;
        }

        Builder logResponses(Boolean logResponses) {
            if (logResponses == null) {
                logResponses = false;
            }
            this.logResponses = logResponses;
            return this;
        }

        /**
         * @param logger an alternate {@link Logger} to be used instead of the default one provided by Langchain4J for logging requests and responses.
         * @return {@code this}.
         */
        Builder logger(Logger logger) {
            this.logger = logger;
            return this;
        }

        Builder customHeaders(Map<String, String> customHeaders) {
            this.customHeadersSupplier = () -> customHeaders;
            return this;
        }

        Builder customHeaders(Supplier<Map<String, String>> customHeadersSupplier) {
            this.customHeadersSupplier = customHeadersSupplier;
            return this;
        }

        OllamaClient build() {
            return new OllamaClient(this);
        }
    }
}
