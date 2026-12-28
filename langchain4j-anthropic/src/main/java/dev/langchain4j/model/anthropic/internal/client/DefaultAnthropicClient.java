package dev.langchain4j.model.anthropic.internal.client;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.InternalFlowUtils.failPublisherOnThrow;
import static dev.langchain4j.internal.CustomHeadersUtils.perRequestHeaders;
import static dev.langchain4j.internal.CustomHeadersUtils.customHeadersOf;
import static dev.langchain4j.http.client.HttpMethod.GET;
import static dev.langchain4j.http.client.HttpMethod.POST;
import static dev.langchain4j.http.client.sse.ServerSentEventParsingHandleUtils.toStreamingHandle;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onCompleteResponse;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onCompleteToolCall;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onPartialResponse;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onPartialThinking;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onPartialToolCall;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onUnmappedRawEvent;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.withLoggingExceptions;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNotNullOrBlank;
import static dev.langchain4j.internal.Utils.isNotNullOrEmpty;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.model.anthropic.internal.client.Json.fromJson;
import static dev.langchain4j.model.anthropic.internal.client.Json.toJson;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.SERVER_TOOL_RESULTS_KEY;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.toText;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.toThinking;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.toThinkingAttributes;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.toCacheDiagnostics;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.toFinishReason;
import static java.util.Collections.synchronizedList;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.exception.RetriableException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpClientBuilderLoader;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.log.LoggingHttpClient;
import dev.langchain4j.http.client.sse.CancellationUnsupportedHandle;
import dev.langchain4j.http.client.sse.DefaultServerSentEventParser;
import dev.langchain4j.http.client.sse.HttpResponseReceived;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParsingHandle;
import dev.langchain4j.internal.ExceptionMapper;
import dev.langchain4j.internal.MappingTrackingStreamingChatResponseHandler;
import dev.langchain4j.internal.ToolCallBuilder;
import dev.langchain4j.model.anthropic.AnthropicChatResponseMetadata;
import dev.langchain4j.model.anthropic.AnthropicServerToolResult;
import dev.langchain4j.model.anthropic.AnthropicTokenUsage;
import dev.langchain4j.model.anthropic.internal.api.AnthropicBatch;
import dev.langchain4j.model.anthropic.internal.api.AnthropicBatchResult;
import dev.langchain4j.model.anthropic.internal.api.AnthropicContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCountTokensRequest;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCreateBatchRequest;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCreateMessageRequest;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCreateMessageResponse;
import dev.langchain4j.model.anthropic.internal.api.AnthropicDelta;
import dev.langchain4j.model.anthropic.internal.api.AnthropicDiagnostics;
import dev.langchain4j.model.anthropic.internal.api.AnthropicListBatchesResponse;
import dev.langchain4j.model.anthropic.internal.api.AnthropicModelsListResponse;
import dev.langchain4j.model.anthropic.internal.api.AnthropicResponseMessage;
import dev.langchain4j.model.anthropic.internal.api.AnthropicStreamingData;
import dev.langchain4j.model.anthropic.internal.api.AnthropicStreamingException;
import dev.langchain4j.model.anthropic.internal.api.AnthropicUsage;
import dev.langchain4j.model.anthropic.internal.api.MessageTokenCountResponse;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.ChatModelStreamingEvent;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.reactive.streaming.TubeBackedStreamingChatResponseHandler;
import dev.langchain4j.reactive.streaming.HttpStreamingChatPublisher;
import dev.langchain4j.model.output.FinishReason;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.Flow.Publisher;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import dev.langchain4j.http.HttpParameters;
import org.jspecify.annotations.Nullable;

/**
 * Default implementation of {@link AnthropicClient} that provides methods to interact with the
 * Anthropic API for creating messages, counting tokens, and listing models.
 *
 * <p>This client handles both synchronous and streaming responses, managing HTTP requests efficiently
 * and processing server-sent events (SSE) for streaming data. It supports detailed logging of requests
 * and responses for debugging purposes.</p>
 *
 * <h2>HTTP Client Configuration</h2>
 * <p>Uses {@link HttpClientBuilderLoader} for flexible HTTP client construction with configurable timeouts:</p>
 * <ul>
 *   <li>Connection timeout: defaults to 15 seconds</li>
 *   <li>Read timeout: defaults to 60 seconds</li>
 * </ul>
 * <p>Request/response logging can be enabled via {@link LoggingHttpClient} using builder flags.</p>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * DefaultAnthropicClient client = DefaultAnthropicClient.builder()
 *     .baseUrl("https://api.anthropic.com/v1")
 *     .apiKey("your-api-key")
 *     .version("2023-06-01")
 *     .timeout(Duration.ofSeconds(30))
 *     .logRequests(true)
 *     .logResponses(true)
 *     .build();
 *
 * // Synchronous message creation
 * AnthropicCreateMessageResponse response = client.createMessage(request);
 *
 * // Streaming message creation
 * client.createMessage(request, options, new StreamingChatResponseHandler() {
 *     @Override
 *     public void onPartialResponse(String partialResponse, StreamingHandle handle) {
 *         System.out.print(partialResponse);
 *     }
 *
 *     @Override
 *     public void onCompleteResponse(ChatResponse completeResponse) {
 *         System.out.println("\nComplete: " + completeResponse.aiMessage().text());
 *     }
 *
 *     @Override
 *     public void onError(Throwable error) {
 *         error.printStackTrace();
 *     }
 * });
 * }</pre>
 */
@Internal
public class DefaultAnthropicClient extends AnthropicClient {
    private static final String CONTENT_BLOCK_TEXT = "text";
    private static final String CONTENT_BLOCK_THINKING = "thinking";
    private static final String CONTENT_BLOCK_REDACTED_THINKING = "redacted_thinking";
    private static final String CONTENT_BLOCK_TOOL_USE = "tool_use";

    private final HttpClient httpClient;
    private final String baseUrl;
    private final String apiKey;
    private final String version;
    private final String beta;
    private final Supplier<Map<String, String>> customHeadersSupplier;

    private static final ServerSentEventParsingHandle NO_OP_PARSING_HANDLE = new ServerSentEventParsingHandle() {
        @Override
        public void cancel() {
            // reactive path cancels via Flow.Subscription
        }

        @Override
        public boolean isCancelled() {
            return false;
        }
    };

    /**
     * Creates a new builder for constructing a {@link DefaultAnthropicClient} instance.
     *
     * @return a new {@link Builder} instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder for constructing {@link DefaultAnthropicClient} instances.
     */
    public static class Builder extends AnthropicClient.Builder<DefaultAnthropicClient, Builder> {

        /**
         * Builds a new {@link DefaultAnthropicClient} instance with the configured settings.
         *
         * @return a new {@link DefaultAnthropicClient} instance
         * @throws IllegalArgumentException if required parameters ({@code baseUrl}, {@code apiKey}, {@code version}) are blank
         */
        public DefaultAnthropicClient build() {
            return new DefaultAnthropicClient(this);
        }
    }

    /**
     * Constructs a new {@link DefaultAnthropicClient} using the provided builder configuration.
     *
     * <p>Initializes the HTTP client with configured timeouts (defaulting to 15s connect, 60s read)
     * and optionally wraps it with {@link LoggingHttpClient} if request/response logging is enabled.</p>
     *
     * @param builder the builder containing configuration parameters
     * @throws IllegalArgumentException if {@code baseUrl}, {@code apiKey}, or {@code version} are blank
     */
    DefaultAnthropicClient(Builder builder) {

        HttpClientBuilder httpClientBuilder =
                getOrDefault(builder.httpClientBuilder, HttpClientBuilderLoader::loadHttpClientBuilder);

        HttpClient httpClient = httpClientBuilder
                .connectTimeout(getOrDefault(
                        getOrDefault(builder.timeout, httpClientBuilder.connectTimeout()), Duration.ofSeconds(15)))
                .readTimeout(getOrDefault(
                        getOrDefault(builder.timeout, httpClientBuilder.readTimeout()), Duration.ofSeconds(60)))
                .build();

        if (builder.logRequests != null && builder.logRequests
                || builder.logResponses != null && builder.logResponses) {
            this.httpClient =
                    new LoggingHttpClient(httpClient, builder.logRequests, builder.logResponses, builder.logger);
        } else {
            this.httpClient = httpClient;
        }

        this.baseUrl = ensureNotBlank(builder.baseUrl, "baseUrl");
        this.apiKey = ensureNotBlank(builder.apiKey, "apiKey");
        this.version = ensureNotBlank(builder.version, "version");
        this.beta = builder.beta;
        this.customHeadersSupplier =
                builder.customHeadersSupplier != null ? builder.customHeadersSupplier : Collections::emptyMap;
    }

    /**
     * Creates a message synchronously using the Anthropic API.
     *
     * <p>Sends a request to the {@code /messages} endpoint and blocks until the response is received.</p>
     *
     * @param request the message creation request containing the model, messages, and other parameters
     * @return the parsed response from the Anthropic API
     * @throws RuntimeException if the HTTP request fails or the response cannot be parsed
     * @see #createMessageWithRawResponse(AnthropicCreateMessageRequest)
     */
    @Override
    public AnthropicCreateMessageResponse createMessage(AnthropicCreateMessageRequest request) {
        return createMessageWithRawResponse(request).parsedResponse();
    }

    /**
     * Creates a message synchronously and returns both the parsed response and the raw HTTP response.
     *
     * <p>Useful when access to raw HTTP response details (headers, status code) is needed alongside
     * the parsed API response.</p>
     *
     * @param request the message creation request containing the model, messages, and other parameters
     * @return a {@link ParsedAndRawResponse} containing both the parsed {@link AnthropicCreateMessageResponse}
     *         and the raw {@link SuccessfulHttpResponse}
     * @throws RuntimeException if the HTTP request fails or the response cannot be parsed
     */
    @Override
    public ParsedAndRawResponse createMessageWithRawResponse(AnthropicCreateMessageRequest request) {
        return createMessageWithRawResponse(request, (HttpParameters) null);
    }

    @Override
    public ParsedAndRawResponse createMessageWithRawResponse(
            AnthropicCreateMessageRequest request, @Nullable HttpParameters httpParameters) {
        HttpRequest httpRequest = toHttpRequest(toJson(request), "messages", customHeadersOf(httpParameters));
        SuccessfulHttpResponse rawResponse = httpClient.execute(httpRequest);
        AnthropicCreateMessageResponse parsedResponse =
                fromJson(rawResponse.body(), AnthropicCreateMessageResponse.class);
        return new ParsedAndRawResponse(parsedResponse, rawResponse);
    }

    /**
     * Non-blocking counterpart of {@link #createMessageWithRawResponse(AnthropicCreateMessageRequest)}: issues the
     * request via {@link dev.langchain4j.http.client.HttpClient#executeAsync} and parses the body once it arrives,
     * without ever parking a thread.
     */
    @Override
    public CompletableFuture<ParsedAndRawResponse> createMessageWithRawResponseAsync(AnthropicCreateMessageRequest request) {
        return createMessageWithRawResponseAsync(request, (HttpParameters) null);
    }

    @Override
    public CompletableFuture<ParsedAndRawResponse> createMessageWithRawResponseAsync(
            AnthropicCreateMessageRequest request, @Nullable HttpParameters httpParameters) {
        return failOnThrow(httpClient, "executeAsync(HttpRequest)", () -> {
            HttpRequest httpRequest = toHttpRequest(toJson(request), "messages", customHeadersOf(httpParameters));
            return httpClient.executeAsync(httpRequest);
        })
                .thenApply(rawResponse -> {
                    AnthropicCreateMessageResponse parsedResponse =
                            fromJson(rawResponse.body(), AnthropicCreateMessageResponse.class);
                    return new ParsedAndRawResponse(parsedResponse, rawResponse);
                });
    }

    /**
     * Creates a message with streaming response handling.
     *
     * <p>Sends a request to the {@code /messages} endpoint and processes the response as a stream
     * of server-sent events (SSE). The handler receives callbacks for:</p>
     * <ul>
     *   <li>Partial text responses as they arrive</li>
     *   <li>Partial thinking outputs (if {@code options.returnThinking()} is true)</li>
     *   <li>Partial and complete tool calls</li>
     *   <li>The complete response when streaming finishes</li>
     *   <li>Errors if they occur</li>
     * </ul>
     *
     * Supported SSE Event Types
     * <ul>
     *   <li>{@code message_start}: Initial message metadata including usage and model info</li>
     *   <li>{@code content_block_start}: Start of a content block (text, thinking, tool_use, server tool results)</li>
     *   <li>{@code content_block_delta}: Incremental content updates</li>
     *   <li>{@code content_block_stop}: End of a content block</li>
     *   <li>{@code message_delta}: Message-level updates including stop reason and final usage</li>
     *   <li>{@code message_stop}: End of message, triggers complete response callback</li>
     *   <li>{@code error}: Error event from the API</li>
     * </ul>
     *
     * <p>Exactly one terminal callback is delivered to the handler: {@code onCompleteResponse} when
     * {@code message_stop} is received, or {@code onError} when an {@code error} event or a transport failure is
     * received, or when the stream ends before {@code message_stop} (reported as a {@link RetriableException}).
     * No terminal callback is delivered when the caller cancels the stream through its {@link StreamingHandle}.</p>
     *
     * @param request the message creation request (should have {@code stream: true})
     * @param options options controlling what data to return (e.g., thinking outputs, server tool results)
     * @param handler the callback handler for streaming events
     * @see AnthropicCreateMessageOptions
     * @see StreamingChatResponseHandler
     */
    @Override
    public void createMessage(
            AnthropicCreateMessageRequest request,
            AnthropicCreateMessageOptions options,
            StreamingChatResponseHandler handler) {
        createMessage(request, options, (HttpParameters) null, handler);
    }

    @Override
    public void createMessage(
            AnthropicCreateMessageRequest request,
            AnthropicCreateMessageOptions options,
            @Nullable HttpParameters httpParameters,
            StreamingChatResponseHandler handler) {
        HttpRequest httpRequest = toHttpRequest(toJson(request), "messages", customHeadersOf(httpParameters));
        httpClient.execute(httpRequest, buildStreamingEventListener(handler, options));
    }

    private static final class ContentBlockBuilder {

        private final AnthropicContent start;
        private final String type;
        private final StringBuffer text = new StringBuffer();
        private final StringBuffer thinking = new StringBuffer();
        private final StringBuffer signature = new StringBuffer();
        private final StringBuffer data = new StringBuffer();
        private final StringBuffer partialJson = new StringBuffer();
        private final List<Map<String, Object>> citations = synchronizedList(new ArrayList<>());
        private volatile Object content;
        private volatile String id;
        private volatile boolean hasToolArgumentDeltas;

        private ContentBlockBuilder(AnthropicContent start) {
            this.start = start;
            this.type = start.type;
        }

        /**
         * Completes the block received in "content_block_start" with its deltas,
         * so that it is the same as the block of a non-streaming response.
         */
        private AnthropicContent build() {
            AnthropicContent content = start;
            if (CONTENT_BLOCK_TEXT.equals(type)) {
                content.text = text.toString();
            } else if (CONTENT_BLOCK_THINKING.equals(type)) {
                content.thinking = thinking.toString();
                content.signature = signature.isEmpty() ? null : signature.toString();
            } else if (CONTENT_BLOCK_REDACTED_THINKING.equals(type)) {
                content.data = data.toString();
            }
            if (!partialJson.isEmpty()) {
                content.input = parseInput(partialJson.toString());
            }
            if (this.content != null) {
                content.content = this.content;
            }
            if (id != null) {
                content.id = id;
            }
            if (!citations.isEmpty()) {
                List<Object> allCitations = new ArrayList<>();
                if (content.additionalProperties().get("citations") instanceof List<?> startCitations) {
                    allCitations.addAll(startCitations);
                }
                allCitations.addAll(citations);
                content.additionalProperty("citations", allCitations);
            }
            return content;
        }
    }

    /**
     * Returns {@code null} for incomplete JSON (for example, when the response was cut off by "max_tokens").
     * The stored block then differs from the tool call, so the message is sent back without its thinking.
     */
    private static Map<String, Object> parseInput(String json) {
        try {
            return fromJson(json, Map.class);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void appendIfNotEmpty(StringBuffer buffer, String value) {
        if (isNotNullOrEmpty(value)) {
            buffer.append(value);
        }
    }

    /**
     * Builds the {@link ServerSentEventListener} that interprets Anthropic's streaming SSE events and drives the given
     * {@link StreamingChatResponseHandler}. Shared by the blocking handler path ({@link #createMessage} via
     * {@code execute(listener)}) and the non-blocking reactive publisher path ({@link #createMessagePublisher} via
     * {@code httpClient.stream(...)}), so the event-interpretation logic is not duplicated.
     */
    private ServerSentEventListener buildStreamingEventListener(
            StreamingChatResponseHandler handler, AnthropicCreateMessageOptions options) {

        StreamingChatResponseHandler targetHandler = handler;

        return new ServerSentEventListener() {

            final MappingTrackingStreamingChatResponseHandler handler =
                    new MappingTrackingStreamingChatResponseHandler(targetHandler);

            final ConcurrentHashMap<Integer, ContentBlockBuilder> openContentBlocks = new ConcurrentHashMap<>();
            final ConcurrentSkipListMap<Integer, AnthropicContent> completedContentBlocks =
                    new ConcurrentSkipListMap<>();

            final ConcurrentHashMap<Integer, ToolCallBuilder> toolCallBuilders = new ConcurrentHashMap<>();
            final AtomicInteger toolCallIndex = new AtomicInteger(-1);
            final ConcurrentSkipListMap<Integer, ToolExecutionRequest> completedToolExecutionRequests =
                    new ConcurrentSkipListMap<>();
            final List<AnthropicServerToolResult> serverToolResults = synchronizedList(new ArrayList<>());

            final AtomicInteger inputTokenCount = new AtomicInteger();
            final AtomicInteger outputTokenCount = new AtomicInteger();

            final AtomicInteger cacheCreationInputTokens = new AtomicInteger();
            final AtomicInteger cacheReadInputTokens = new AtomicInteger();

            final AtomicReference<String> responseId = new AtomicReference<>();
            final AtomicReference<String> responseModel = new AtomicReference<>();
            final AtomicReference<AnthropicDiagnostics> responseDiagnostics = new AtomicReference<>();

            volatile String stopReason;
            volatile StreamingHandle streamingHandle;

            final AtomicReference<SuccessfulHttpResponse> rawHttpResponse = new AtomicReference<>();
            final Queue<ServerSentEvent> rawServerSentEvents = new ConcurrentLinkedQueue<>();

            final AtomicBoolean terminated = new AtomicBoolean();

            @Override
            public void onOpen(SuccessfulHttpResponse response) {
                rawHttpResponse.set(response);
            }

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

                String eventName = event.event();
                String eventData = event.data();

                // OpenAI-compatible gateways in front of Claude may emit a trailing
                // "data: [DONE]" sentinel or frames with an unknown/missing event name.
                // Skip them gracefully instead of attempting to deserialize as
                // AnthropicStreamingData, which would throw MismatchedInputException.
                if (isSkippableSseFrame(eventName, eventData)) {
                    rawServerSentEvents.add(event);
                    return;
                }

                AnthropicStreamingData data = fromJson(eventData, AnthropicStreamingData.class);

                if ("message_start".equals(eventName)) {
                    handleMessageStart(data);
                } else if ("content_block_start".equals(eventName)) {
                    handleContentBlockStart(data, streamingHandle);
                } else if ("content_block_delta".equals(eventName)) {
                    handleContentBlockDelta(data, streamingHandle);
                } else if ("content_block_stop".equals(eventName)) {
                    handleContentBlockStop(data, streamingHandle);
                } else if ("message_delta".equals(eventName)) {
                    handleMessageDelta(data);
                } else if ("message_stop".equals(eventName)) {
                    handleMessageStop();
                } else if ("error".equals(eventName)) {
                    handleError(data);
                }

                rawServerSentEvents.add(event);

                if (!handler.wasMapped()) {
                    onUnmappedRawEvent(handler, event);
                }
            }

            private static boolean isSkippableSseFrame(String eventName, String eventData) {
                if (eventName == null) {
                    return true;
                }
                if (eventData == null) {
                    return true;
                }
                String trimmed = eventData.trim();
                if (trimmed.isEmpty() || "[DONE]".equals(trimmed)) {
                    return true;
                }
                // Anthropic SSE payloads are JSON objects; anything else (arrays, scalars)
                // cannot be deserialized into AnthropicStreamingData.
                return !trimmed.startsWith("{");
            }

            private void handleMessageStart(AnthropicStreamingData data) {
                AnthropicResponseMessage message = data.message;
                if (message != null) {
                    if (message.usage != null) {
                        handleUsage(message.usage);
                    }
                    if (message.id != null) {
                        responseId.set(message.id);
                    }
                    if (message.model != null) {
                        responseModel.set(message.model);
                    }
                    if (message.diagnostics != null) {
                        responseDiagnostics.set(message.diagnostics);
                    }
                }
            }

            private void handleUsage(AnthropicUsage usage) {
                if (usage.inputTokens != null) {
                    this.inputTokenCount.set(usage.inputTokens);
                }
                if (usage.outputTokens != null) {
                    this.outputTokenCount.set(usage.outputTokens);
                }
                if (usage.cacheCreationInputTokens != null) {
                    this.cacheCreationInputTokens.set(usage.cacheCreationInputTokens);
                }
                if (usage.cacheReadInputTokens != null) {
                    this.cacheReadInputTokens.set(usage.cacheReadInputTokens);
                }
            }

            private void handleContentBlockStart(AnthropicStreamingData data, StreamingHandle streamingHandle) {
                if (data.contentBlock == null) {
                    return;
                }

                String blockType = data.contentBlock.type;
                ContentBlockBuilder contentBlock = new ContentBlockBuilder(data.contentBlock);
                openContentBlocks.put(data.index, contentBlock);

                if (CONTENT_BLOCK_TEXT.equals(blockType)) {
                    appendText(contentBlock, data.contentBlock.text, streamingHandle);
                } else if (CONTENT_BLOCK_THINKING.equals(blockType) && options.returnThinking()) {
                    appendThinking(
                            contentBlock, data.contentBlock.thinking, data.contentBlock.signature, streamingHandle);
                } else if (CONTENT_BLOCK_REDACTED_THINKING.equals(blockType) && options.returnThinking()) {
                    appendIfNotEmpty(contentBlock.data, data.contentBlock.data);
                } else if (CONTENT_BLOCK_TOOL_USE.equals(blockType)) {
                    ToolCallBuilder toolCallBuilder = new ToolCallBuilder(toolCallIndex.incrementAndGet());
                    toolCallBuilder.updateId(data.contentBlock.id);
                    toolCallBuilder.updateName(data.contentBlock.name);
                    toolCallBuilders.put(data.index, toolCallBuilder);
                } else if (isServerToolResultType(blockType) && options.returnServerToolResults()) {
                    AnthropicServerToolResult result = AnthropicServerToolResult.builder()
                            .type(data.contentBlock.type)
                            .toolUseId(data.contentBlock.toolUseId)
                            .content(data.contentBlock.content)
                            .build();
                    serverToolResults.add(result);
                }
            }

            private boolean isServerToolResultType(String type) {
                return type != null && type.endsWith("_tool_result");
            }

            private void handleContentBlockDelta(AnthropicStreamingData data, StreamingHandle streamingHandle) {
                if (data.delta == null) {
                    return;
                }

                ContentBlockBuilder contentBlock = openContentBlocks.get(data.index);
                if (contentBlock == null) {
                    return;
                }
                String blockType = contentBlock.type;

                if (options.returnThinking()) {
                    // only needed for the "content_blocks" attribute, see AnthropicMapper.toThinkingAttributes()
                    appendIfNotEmpty(contentBlock.partialJson, data.delta.partialJson);
                    if (data.delta.citation != null) {
                        contentBlock.citations.add(data.delta.citation);
                    }
                    if (data.delta.content != null) {
                        contentBlock.content = data.delta.content;
                    }
                }

                if (CONTENT_BLOCK_TEXT.equals(blockType)) {
                    appendText(contentBlock, data.delta.text, streamingHandle);
                } else if (CONTENT_BLOCK_THINKING.equals(blockType) && options.returnThinking()) {
                    appendThinking(contentBlock, data.delta.thinking, data.delta.signature, streamingHandle);
                } else if (CONTENT_BLOCK_REDACTED_THINKING.equals(blockType) && options.returnThinking()) {
                    appendIfNotEmpty(contentBlock.data, data.delta.data);
                } else if (CONTENT_BLOCK_TOOL_USE.equals(blockType)) {
                    String partialJson = data.delta.partialJson;
                    if (isNotNullOrEmpty(partialJson)) {
                        contentBlock.hasToolArgumentDeltas = true;
                        ToolCallBuilder toolCallBuilder = toolCallBuilders.get(data.index);
                        toolCallBuilder.appendArguments(partialJson);

                        PartialToolCall partialToolRequest = PartialToolCall.builder()
                                .index(toolCallBuilder.index())
                                .id(toolCallBuilder.id())
                                .name(toolCallBuilder.name())
                                .partialArguments(partialJson)
                                .build();
                        onPartialToolCall(handler, partialToolRequest, streamingHandle);
                    }
                }
            }

            private void appendText(ContentBlockBuilder contentBlock, String text, StreamingHandle streamingHandle) {
                if (isNotNullOrEmpty(text)) {
                    contentBlock.text.append(text);
                    onPartialResponse(handler, text, streamingHandle);
                }
            }

            private void appendThinking(
                    ContentBlockBuilder contentBlock,
                    String thinking,
                    String signature,
                    StreamingHandle streamingHandle) {
                if (isNotNullOrEmpty(thinking)) {
                    contentBlock.thinking.append(thinking);
                    onPartialThinking(handler, thinking, streamingHandle);
                }
                appendIfNotEmpty(contentBlock.signature, signature);
            }

            private void handleContentBlockStop(AnthropicStreamingData data, StreamingHandle streamingHandle) {
                ContentBlockBuilder contentBlock = openContentBlocks.remove(data.index);
                if (contentBlock == null) {
                    return;
                }

                if (CONTENT_BLOCK_TOOL_USE.equals(contentBlock.type)) {
                    ToolCallBuilder toolCallBuilder = toolCallBuilders.remove(data.index);
                    Map<String, Object> startInput = contentBlock.start.input;
                    boolean argumentsFromStart = !contentBlock.hasToolArgumentDeltas && !isNullOrEmpty(startInput);
                    if (argumentsFromStart) {
                        // the API can send the complete arguments in "content_block_start", without deltas
                        toolCallBuilder.appendArguments(toJson(startInput));
                    }
                    CompleteToolCall completeToolCall = toolCallBuilder.buildAndReset();
                    completedToolExecutionRequests.put(data.index, completeToolCall.toolExecutionRequest());
                    contentBlock.id = completeToolCall.toolExecutionRequest().id();

                    if (argumentsFromStart
                            || completeToolCall.toolExecutionRequest().arguments().equals("{}")) {
                        PartialToolCall partialToolRequest = PartialToolCall.builder()
                                .index(completeToolCall.index())
                                .id(completeToolCall.toolExecutionRequest().id())
                                .name(completeToolCall.toolExecutionRequest().name())
                                .partialArguments(
                                        completeToolCall.toolExecutionRequest().arguments())
                                .build();
                        onPartialToolCall(handler, partialToolRequest, streamingHandle);
                    }

                    onCompleteToolCall(handler, completeToolCall);
                }

                completedContentBlocks.put(data.index, contentBlock.build());
            }

            private void handleMessageDelta(AnthropicStreamingData data) {
                if (data.delta != null) {
                    AnthropicDelta delta = data.delta;
                    if (delta.stopReason != null) {
                        this.stopReason = delta.stopReason;
                    }
                }
                if (data.usage != null) {
                    handleUsage(data.usage);
                }
            }

            private void handleMessageStop() {
                ChatResponse completeResponse;
                try {
                    completeResponse = build();
                } catch (Exception e) {
                    // the SSE parser only logs exceptions thrown from onEvent()
                    failOnce(e);
                    return;
                }
                if (terminated.compareAndSet(false, true)) {
                    onCompleteResponse(handler, completeResponse);
                }
            }

            private ChatResponse build() {

                List<AnthropicContent> contents = new ArrayList<>(completedContentBlocks.values());

                String text = toText(contents);

                String thinking = null;
                Map<String, Object> attributes = new HashMap<>();
                if (options.returnThinking()) {
                    thinking = toThinking(contents);
                    attributes.putAll(toThinkingAttributes(contents));
                }
                if (options.returnServerToolResults() && !serverToolResults.isEmpty()) {
                    attributes.put(SERVER_TOOL_RESULTS_KEY, serverToolResults);
                }

                List<ToolExecutionRequest> toolExecutionRequests =
                        new ArrayList<>(completedToolExecutionRequests.values());

                AnthropicTokenUsage tokenUsage = AnthropicTokenUsage.builder()
                        .inputTokenCount(inputTokenCount.get())
                        .outputTokenCount(outputTokenCount.get())
                        .cacheCreationInputTokens(cacheCreationInputTokens.get())
                        .cacheReadInputTokens(cacheReadInputTokens.get())
                        .build();

                FinishReason finishReason = toFinishReason(stopReason);

                ChatResponseMetadata chatResponseMetadata = createMetadata(tokenUsage, finishReason);

                AiMessage aiMessage = AiMessage.builder()
                        .text(isNullOrEmpty(text) ? null : text)
                        .thinking(isNullOrEmpty(thinking) ? null : thinking)
                        .toolExecutionRequests(toolExecutionRequests)
                        .attributes(attributes)
                        .build();

                return ChatResponse.builder()
                        .aiMessage(aiMessage)
                        .metadata(chatResponseMetadata)
                        .build();
            }

            private ChatResponseMetadata createMetadata(AnthropicTokenUsage tokenUsage, FinishReason finishReason) {
                var metadataBuilder = AnthropicChatResponseMetadata.builder();
                if (responseId.get() != null) {
                    metadataBuilder.id(responseId.get());
                }
                if (responseModel.get() != null) {
                    metadataBuilder.modelName(responseModel.get());
                }
                if (tokenUsage != null) {
                    metadataBuilder.tokenUsage(tokenUsage);
                }
                if (finishReason != null) {
                    metadataBuilder.finishReason(finishReason);
                }
                if (rawHttpResponse.get() != null) {
                    metadataBuilder.rawHttpResponse(rawHttpResponse.get());
                }
                if (!rawServerSentEvents.isEmpty()) {
                    metadataBuilder.rawServerSentEvents(new ArrayList<>(rawServerSentEvents));
                }
                if (responseDiagnostics.get() != null) {
                    metadataBuilder.cacheDiagnostics(toCacheDiagnostics(responseDiagnostics.get()));
                }
                return metadataBuilder.build();
            }

            private void handleError(AnthropicStreamingData data) {
                failOnce(new AnthropicStreamingException(data.error.message, data.error.type));
            }

            @Override
            public void onError(Throwable error) {
                failOnce(ExceptionMapper.DEFAULT.mapException(error));
            }

            @Override
            public void onClose() {
                if (terminated.get()) {
                    return;
                }
                if (streamingHandle != null && streamingHandle.isCancelled()) {
                    return;
                }
                String message = "Anthropic stream ended before the message_stop event";
                if (stopReason != null) {
                    message += " (stop_reason '" + stopReason + "' was received)";
                }
                failOnce(new RetriableException(message));
            }

            private void failOnce(Throwable error) {
                if (terminated.compareAndSet(false, true)) {
                    withLoggingExceptions(() -> handler.onError(error));
                }
            }
        };
    }

    /**
     * Non-blocking reactive counterpart of {@link #createMessage(AnthropicCreateMessageRequest,
     * AnthropicCreateMessageOptions, StreamingChatResponseHandler)}: drives the same SSE listener from the reactive
     * {@code httpClient.stream(...)} publisher (nothing parked on socket reads), bridging events into a bounded
     * {@code Tube} of {@link ChatModelStreamingEvent}s. Cancelling the returned publisher's subscription aborts the HTTP request
     * - the subscriber cancels the upstream {@code Flow.Subscription} on any terminal signal (downstream cancel, error,
     * or buffer overflow).
     */
    public Publisher<ChatModelStreamingEvent> createMessagePublisher(
            AnthropicCreateMessageRequest request, AnthropicCreateMessageOptions options, int bufferSize) {
        return createMessagePublisher(request, options, bufferSize, (HttpParameters) null);
    }

    @Override
    public Publisher<ChatModelStreamingEvent> createMessagePublisher(
            AnthropicCreateMessageRequest request,
            AnthropicCreateMessageOptions options,
            int bufferSize,
            @Nullable HttpParameters httpParameters) {
        return failPublisherOnThrow(() -> createMessagePublisherOrThrow(request, options, bufferSize, httpParameters));
    }

    private Publisher<ChatModelStreamingEvent> createMessagePublisherOrThrow(
            AnthropicCreateMessageRequest request,
            AnthropicCreateMessageOptions options,
            int bufferSize,
            @Nullable HttpParameters httpParameters) {
        HttpRequest httpRequest = toHttpRequest(toJson(request), "messages", customHeadersOf(httpParameters));
        return HttpStreamingChatPublisher.create(
                bufferSize,
                () -> httpClient.stream(httpRequest, new DefaultServerSentEventParser()),
                tube -> {
                    ServerSentEventListener eventListener =
                            buildStreamingEventListener(new TubeBackedStreamingChatResponseHandler(tube), options);
                    return new HttpStreamingChatPublisher.Sink() {
                        @Override
                        public void onEvent(HttpStreamingEvent item) {
                            if (item instanceof HttpResponseReceived responseReceived) {
                                eventListener.onOpen(responseReceived.response());
                            } else if (item instanceof ServerSentEvent serverSentEvent) {
                                try {
                                    eventListener.onEvent(
                                            serverSentEvent, new ServerSentEventContext(NO_OP_PARSING_HANDLE));
                                } catch (Exception e) {
                                    eventListener.onError(e);
                                }
                            }
                        }

                        @Override
                        public void onError(Throwable throwable) {
                            eventListener.onError(throwable);
                        }

                        @Override
                        public void onComplete() {
                            eventListener.onClose();
                        }
                    };
                });
    }

    /**
     * Counts the number of tokens in a message request.
     *
     * <p>Sends a request to the {@code /messages/count_tokens} endpoint to estimate
     * token usage before making an actual message creation request.</p>
     *
     * @param request the token counting request containing the messages and model
     * @return the response containing the token count
     * @throws RuntimeException if the HTTP request fails or the response cannot be parsed
     */
    @Override
    public MessageTokenCountResponse countTokens(AnthropicCountTokensRequest request) {
        HttpRequest httpRequest = toHttpRequest(toJson(request), "messages/count_tokens");
        SuccessfulHttpResponse successfulHttpResponse = httpClient.execute(httpRequest);
        return fromJson(successfulHttpResponse.body(), MessageTokenCountResponse.class);
    }

    /**
     * Lists available models from the Anthropic API.
     *
     * <p>Sends a GET request to the {@code /models} endpoint to retrieve
     * information about available Claude models.</p>
     *
     * @return the response containing the list of available models
     * @throws RuntimeException if the HTTP request fails or the response cannot be parsed
     */
    @Override
    public AnthropicModelsListResponse listModels() {
        HttpRequest httpRequest = HttpRequest.builder()
                .method(GET)
                .url(baseUrl, "models")
                .addHeader("x-api-key", apiKey)
                .addHeader("anthropic-version", version)
                .addHeaders(customHeadersSupplier.get())
                .build();
        SuccessfulHttpResponse successfulHttpResponse = httpClient.execute(httpRequest);
        return fromJson(successfulHttpResponse.body(), AnthropicModelsListResponse.class);
    }

    @Override
    public AnthropicBatch createBatch(AnthropicCreateBatchRequest request) {
        HttpRequest httpRequest = toHttpRequest(toJson(request), "messages/batches");
        SuccessfulHttpResponse rawResponse = httpClient.execute(httpRequest);
        return fromJson(rawResponse.body(), AnthropicBatch.class);
    }

    @Override
    public AnthropicBatch retrieveBatch(String batchId) {
        SuccessfulHttpResponse rawResponse = httpClient.execute(toBatchGetRequest("messages/batches/" + batchId));
        return fromJson(rawResponse.body(), AnthropicBatch.class);
    }

    @Override
    public List<AnthropicBatchResult> retrieveBatchResults(String batchId) {
        SuccessfulHttpResponse rawResponse =
                httpClient.execute(toBatchGetRequest("messages/batches/" + batchId + "/results"));
        String body = rawResponse.body();
        List<AnthropicBatchResult> results = new ArrayList<>();
        if (body != null) {
            body.lines()
                    .map(String::trim)
                    .filter(line -> !line.isEmpty())
                    .forEach(line -> results.add(fromJson(line, AnthropicBatchResult.class)));
        }
        return results;
    }

    @Override
    public AnthropicBatch cancelBatch(String batchId) {
        HttpRequest httpRequest = HttpRequest.builder()
                .method(POST)
                .url(baseUrl, "messages/batches/" + batchId + "/cancel")
                .addHeader("x-api-key", apiKey)
                .addHeader("anthropic-version", version)
                .addHeaders(customHeadersSupplier.get())
                .build();
        SuccessfulHttpResponse rawResponse = httpClient.execute(httpRequest);
        return fromJson(rawResponse.body(), AnthropicBatch.class);
    }

    @Override
    public AnthropicListBatchesResponse listBatches(Integer limit, String afterId) {
        StringBuilder path = new StringBuilder("messages/batches");
        List<String> queryParams = new ArrayList<>();
        if (limit != null) {
            queryParams.add("limit=" + limit);
        }
        if (isNotNullOrBlank(afterId)) {
            queryParams.add("after_id=" + afterId);
        }
        if (!queryParams.isEmpty()) {
            path.append('?').append(String.join("&", queryParams));
        }
        SuccessfulHttpResponse rawResponse = httpClient.execute(toBatchGetRequest(path.toString()));
        return fromJson(rawResponse.body(), AnthropicListBatchesResponse.class);
    }

    private HttpRequest toBatchGetRequest(String path) {
        return HttpRequest.builder()
                .method(GET)
                .url(baseUrl, path)
                .addHeader("x-api-key", apiKey)
                .addHeader("anthropic-version", version)
                .addHeaders(customHeadersSupplier.get())
                .build();
    }

    /**
     * Creates a message with streaming response handling using default options.
     *
     * <p>Convenience method that calls {@link #createMessage(AnthropicCreateMessageRequest, AnthropicCreateMessageOptions, StreamingChatResponseHandler)}
     * with default options (thinking outputs and server tool results disabled).</p>
     *
     * @param request the message creation request (should have {@code stream: true})
     * @param handler the callback handler for streaming events
     * @see #createMessage(AnthropicCreateMessageRequest, AnthropicCreateMessageOptions, StreamingChatResponseHandler)
     */
    public void createMessage(AnthropicCreateMessageRequest request, StreamingChatResponseHandler handler) {
        createMessage(request, new AnthropicCreateMessageOptions(false), handler);
    }

    /**
     * Converts a JSON request body and path into an HTTP request with required headers.
     *
     * <p>Constructs a POST request with the following headers:</p>
     * <ul>
     *   <li>{@code Content-Type: application/json}</li>
     *   <li>{@code x-api-key}: The configured API key</li>
     *   <li>{@code anthropic-version}: The configured API version</li>
     *   <li>{@code anthropic-beta}: The configured beta features (if set)</li>
     * </ul>
     *
     * @param jsonRequest the JSON-serialized request body
     * @param path the API endpoint path (e.g., "messages", "messages/count_tokens")
     * @return the constructed {@link HttpRequest}
     */
    private HttpRequest toHttpRequest(String jsonRequest, String path) {
        return toHttpRequest(jsonRequest, path, Map.of());
    }

    private HttpRequest toHttpRequest(String jsonRequest, String path, Map<String, String> customHeaders) {
        Map<String, String> builderHeaders = getOrDefault(customHeadersSupplier.get(), Map.of());
        HttpRequest.Builder builder = HttpRequest.builder()
                .method(POST)
                .url(baseUrl, path)
                .addHeader("Content-Type", "application/json")
                .addHeader("x-api-key", apiKey)
                .addHeader("anthropic-version", version)
                .addHeaders(builderHeaders)
                .body(jsonRequest);

        if (this.beta != null) {
            builder.addHeader("anthropic-beta", beta);
        }

        builder.addHeaders(perRequestHeaders(builderHeaders, customHeaders));

        return builder.build();
    }
}
