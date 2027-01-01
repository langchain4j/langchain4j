package dev.langchain4j.model.openai;

import static dev.langchain4j.http.client.sse.ServerSentEventParsingHandleUtils.toStreamingHandle;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.*;
import static dev.langchain4j.internal.JsonSchemaElementUtils.toMap;
import static dev.langchain4j.internal.ToolSpecificationUtils.isEffectivelyStrict;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpClientBuilderLoader;
import dev.langchain4j.http.client.HttpMethod;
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
import dev.langchain4j.internal.ExceptionMapper;
import dev.langchain4j.internal.Json;
import dev.langchain4j.internal.MappingTrackingStreamingChatResponseHandler;
import dev.langchain4j.internal.ProviderJson;
import dev.langchain4j.internal.ProviderJsonSpec;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.ResponseFormatType;
import dev.langchain4j.model.chat.request.ToolChoice;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonRawSchema;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import dev.langchain4j.model.chat.response.ChatModelStreamingEvent;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.model.openai.internal.OpenAiClient;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.reactive.streaming.HttpStreamingChatPublisher;
import dev.langchain4j.reactive.streaming.TubeBackedStreamingChatResponseHandler;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow.Publisher;
import java.util.function.Supplier;
import mutiny.zero.Tube;

class OpenAiResponsesClient {

    /**
     * Serialization goes through the pluggable wire codec, so the JSON library can be swapped.
     * Pretty-printing is kept because that is what this client has always sent.
     */
    private static final Json.JsonCodec CODEC =
            ProviderJson.codec(ProviderJsonSpec.builder().prettyPrint(true).build());

    private static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
    private static final String OPENAI_ORGANIZATION_HEADER = "OpenAI-Organization";
    private static final String STREAM_DONE_MARKER = "[DONE]";

    private static final String EVENT_OUTPUT_TEXT_DELTA = "response.output_text.delta";
    private static final String EVENT_OUTPUT_ITEM_ADDED = "response.output_item.added";
    private static final String EVENT_FUNCTION_CALL_ARGUMENTS_DELTA = "response.function_call_arguments.delta";
    private static final String EVENT_FUNCTION_CALL_ARGUMENTS_DONE = "response.function_call_arguments.done";
    private static final String EVENT_OUTPUT_ITEM_DONE = "response.output_item.done";
    private static final String EVENT_REASONING_TEXT_DELTA = "response.reasoning_text.delta";
    private static final String EVENT_REASONING_SUMMARY_TEXT_DELTA = "response.reasoning_summary_text.delta";
    private static final String EVENT_RESPONSE_COMPLETED = "response.completed";
    private static final String EVENT_RESPONSE_INCOMPLETE = "response.incomplete";
    private static final String EVENT_RESPONSE_FAILED = "response.failed";
    private static final String EVENT_RESPONSE_ERROR = "response.error";

    private static final String FIELD_TYPE = "type";
    private static final String FIELD_ROLE = "role";
    private static final String FIELD_CONTENT = "content";
    private static final String FIELD_NAME = "name";
    private static final String FIELD_DESCRIPTION = "description";
    private static final String FIELD_PARAMETERS = "parameters";
    private static final String FIELD_PROPERTIES = "properties";
    private static final String FIELD_REQUIRED = "required";
    private static final String FIELD_ARGUMENTS = "arguments";
    private static final String FIELD_DELTA = "delta";
    private static final String FIELD_TEXT = "text";
    private static final String FIELD_IMAGE_URL = "image_url";
    private static final String FIELD_FILE_URL = "file_url";
    private static final String FIELD_FILE_DATA = "file_data";
    private static final String FIELD_FILENAME = "filename";
    private static final String FIELD_DETAIL = "detail";
    private static final String FIELD_ITEM = "item";
    private static final String FIELD_ID = "id";
    private static final String FIELD_CALL_ID = "call_id";
    private static final String FIELD_ITEM_ID = "item_id";
    private static final String FIELD_RESPONSE = "response";
    private static final String FIELD_ERROR = "error";
    private static final String FIELD_MESSAGE = "message";
    private static final String FIELD_OUTPUT = "output";
    private static final String FIELD_USAGE = "usage";
    private static final String FIELD_INPUT_TOKENS = "input_tokens";
    private static final String FIELD_OUTPUT_TOKENS = "output_tokens";
    private static final String FIELD_TOTAL_TOKENS = "total_tokens";
    private static final String FIELD_INPUT_TOKENS_DETAILS = "input_tokens_details";
    private static final String FIELD_CACHED_TOKENS = "cached_tokens";
    private static final String FIELD_CACHE_WRITE_TOKENS = "cache_write_tokens";
    private static final String FIELD_OUTPUT_TOKENS_DETAILS = "output_tokens_details";
    private static final String FIELD_REASONING_TOKENS = "reasoning_tokens";
    private static final String FIELD_MODEL = "model";
    private static final String FIELD_INPUT = "input";
    private static final String FIELD_STREAM = "stream";
    private static final String FIELD_STORE = "store";
    private static final String FIELD_TEMPERATURE = "temperature";
    private static final String FIELD_TOP_P = "top_p";
    private static final String FIELD_MAX_OUTPUT_TOKENS = "max_output_tokens";
    private static final String FIELD_MAX_TOOL_CALLS = "max_tool_calls";
    private static final String FIELD_PARALLEL_TOOL_CALLS = "parallel_tool_calls";
    private static final String FIELD_PREVIOUS_RESPONSE_ID = "previous_response_id";
    private static final String FIELD_TOP_LOGPROBS = "top_logprobs";
    private static final String FIELD_TOOLS = "tools";
    private static final String FIELD_TOOL_CHOICE = "tool_choice";
    private static final String FIELD_TRUNCATION = "truncation";
    private static final String FIELD_INCLUDE = "include";
    private static final String FIELD_SERVICE_TIER = "service_tier";
    private static final String FIELD_SAFETY_IDENTIFIER = "safety_identifier";
    private static final String FIELD_PROMPT_CACHE_KEY = "prompt_cache_key";
    private static final String FIELD_PROMPT_CACHE_RETENTION = "prompt_cache_retention";
    private static final String FIELD_PROMPT_CACHE_OPTIONS = "prompt_cache_options";
    private static final String FIELD_MODE = "mode";
    private static final String FIELD_TTL = "ttl";
    private static final String FIELD_PROMPT_CACHE_BREAKPOINT = "prompt_cache_breakpoint";
    private static final String FIELD_REASONING = "reasoning";
    private static final String FIELD_EFFORT = "effort";
    private static final String FIELD_SUMMARY = "summary";
    private static final String FIELD_SUMMARY_TEXT = "summary_text";
    private static final String FIELD_ENCRYPTED_CONTENT = "encrypted_content";
    private static final String FIELD_STRICT = "strict";
    private static final String FIELD_STREAM_OPTIONS = "stream_options";
    private static final String FIELD_INCLUDE_OBFUSCATION = "include_obfuscation";
    private static final String FIELD_TEXT_VERBOSITY = "verbosity";
    private static final String FIELD_FORMAT = "format";
    private static final String FIELD_SCHEMA = "schema";
    private static final String FIELD_ADDITIONAL_PROPERTIES = "additionalProperties";
    private static final String FIELD_STATUS = "status";
    private static final String FIELD_INCOMPLETE_DETAILS = "incomplete_details";
    private static final String FIELD_REASON = "reason";
    private static final String FIELD_CREATED_AT = "created_at";
    private static final String FIELD_COMPLETED_AT = "completed_at";
    private static final String DEFAULT_IMAGE_MIME_TYPE = "image/jpeg";
    private static final String DEFAULT_PDF_FILENAME = "pdf_file";

    private static final String ROLE_SYSTEM = "system";
    private static final String ROLE_USER = "user";
    private static final String ROLE_ASSISTANT = "assistant";

    static final String ENCRYPTED_REASONING_KEY =
            "encrypted_reasoning"; // do not change, will break backward compatibility!

    /**
     * Ordered Responses output items (reasoning, message and function-call items) as a JSON string,
     * kept on the {@link AiMessage} so a stateless ({@code store(false)}) conversation can be
     * persisted and replayed in the original order, including interleaved encrypted reasoning.
     */
    static final String RESPONSES_OUTPUT_ITEMS_KEY = "openai_responses_output_items";

    private static final String TYPE_FUNCTION = "function";
    private static final String TYPE_FUNCTION_CALL = "function_call";
    private static final String TYPE_MESSAGE = "message";
    private static final String TYPE_REASONING = "reasoning";
    private static final String TYPE_OUTPUT_TEXT = "output_text";
    private static final String TYPE_OBJECT = "object";
    private static final String TYPE_INPUT_TEXT = "input_text";
    private static final String TYPE_INPUT_IMAGE = "input_image";
    private static final String TYPE_INPUT_FILE = "input_file";
    private static final String TYPE_FUNCTION_CALL_OUTPUT = "function_call_output";
    private static final String TYPE_JSON_OBJECT = "json_object";
    private static final String TYPE_JSON_SCHEMA = "json_schema";

    private final HttpClient httpClient;
    private final String baseUrl;
    private final String apiKey;
    private final String organizationId;
    private final int streamingBufferSize;
    private final Supplier<Map<String, String>> customHeadersSupplier;

    OpenAiResponsesClient(Builder builder) {
        HttpClientBuilder httpClientBuilder =
                getOrDefault(builder.httpClientBuilder, HttpClientBuilderLoader::loadHttpClientBuilder);
        HttpClient httpClient = httpClientBuilder.build();
        if (builder.logRequests || builder.logResponses) {
            this.httpClient = new LoggingHttpClient(httpClient, builder.logRequests, builder.logResponses);
        } else {
            this.httpClient = httpClient;
        }
        this.baseUrl = getOrDefault(builder.baseUrl, DEFAULT_BASE_URL);
        this.apiKey = builder.apiKey;
        this.organizationId = builder.organizationId;
        this.streamingBufferSize = ensureGreaterThanZero(
                getOrDefault(builder.streamingBufferSize, OpenAiClient.DEFAULT_STREAMING_BUFFER_SIZE),
                "streamingBufferSize");
        this.customHeadersSupplier = getOrDefault(builder.customHeadersSupplier, () -> Map::of);
    }

    static Builder builder() {
        return new Builder();
    }

    ChatResponse chat(ChatRequest chatRequest, OpenAiResponsesChatRequestParameters parameters) {
        try {
            Map<String, Object> payload = buildRequestPayload(chatRequest, parameters, false);
            HttpRequest request = buildHttpRequest(payload, false);
            SuccessfulHttpResponse rawHttpResponse = httpClient.execute(request);
            return parseChatResponse(rawHttpResponse);
        } catch (Exception e) {
            throw ExceptionMapper.DEFAULT.mapException(e);
        }
    }

    /**
     * Non-blocking counterpart of {@link #chat(ChatRequest, OpenAiResponsesChatRequestParameters)}. Like the
     * blocking one it does not retry - the Responses models expose no {@code maxRetries} - so the only difference
     * is that no thread waits for the response.
     */
    CompletableFuture<ChatResponse> chatAsync(
            ChatRequest chatRequest, OpenAiResponsesChatRequestParameters parameters) {

        CompletableFuture<SuccessfulHttpResponse> httpFuture;
        try {
            Map<String, Object> payload = buildRequestPayload(chatRequest, parameters, false);
            httpFuture = httpClient.executeAsync(buildHttpRequest(payload, false));
        } catch (Exception e) {
            return CompletableFuture.failedFuture(ExceptionMapper.DEFAULT.mapException(e));
        }

        CompletableFuture<ChatResponse> result = httpFuture.thenApply(rawHttpResponse -> {
            try {
                return parseChatResponse(rawHttpResponse);
            } catch (Exception e) {
                throw ExceptionMapper.DEFAULT.mapException(e);
            }
        });
        propagateCancellation(result, httpFuture);
        return result;
    }

    void streamingChat(
            ChatRequest chatRequest,
            OpenAiResponsesChatRequestParameters parameters,
            StreamingChatResponseHandler handler) {
        try {
            Map<String, Object> payload = buildRequestPayload(chatRequest, parameters, true);
            HttpRequest request = buildHttpRequest(payload, true);

            httpClient.execute(request, new DefaultServerSentEventParser(), new ResponsesApiEventListener(handler));

        } catch (Exception e) {
            withLoggingExceptions(() -> handler.onError(ExceptionMapper.DEFAULT.mapException(e)));
        }
    }

    Publisher<ChatModelStreamingEvent> streamingChatPublisher(
            ChatRequest chatRequest, OpenAiResponsesChatRequestParameters parameters) {

        return HttpStreamingChatPublisher.create(
                streamingBufferSize,
                () -> {
                    try {
                        Map<String, Object> payload = buildRequestPayload(chatRequest, parameters, true);
                        return httpClient.stream(buildHttpRequest(payload, true));
                    } catch (Exception e) {
                        throw ExceptionMapper.DEFAULT.mapException(e);
                    }
                },
                ResponsesEventSink::new);
    }

    private static final class ResponsesEventSink implements HttpStreamingChatPublisher.Sink {

        private final Tube<ChatModelStreamingEvent> tube;
        private final ResponsesApiEventListener listener;

        ResponsesEventSink(Tube<ChatModelStreamingEvent> tube) {
            this.tube = tube;
            this.listener = new ResponsesApiEventListener(new TubeBackedStreamingChatResponseHandler(tube));
        }

        @Override
        public void onEvent(HttpStreamingEvent item) {
            if (tube.cancelled()) {
                return;
            }
            try {
                if (item instanceof HttpResponseReceived responseReceived) {
                    listener.onOpen(responseReceived.response());
                } else if (item instanceof ServerSentEvent sse) {
                    listener.onEvent(sse);
                }
            } catch (Exception e) {
                if (!tube.cancelled()) {
                    tube.fail(e);
                }
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!tube.cancelled()) {
                listener.onError(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!tube.cancelled()) {
                tube.complete();
            }
        }
    }

    private Map<String, Object> buildRequestPayload(
            ChatRequest chatRequest, OpenAiResponsesChatRequestParameters parameters, boolean stream) {
        List<Map<String, Object>> input = new ArrayList<>();
        for (ChatMessage message : chatRequest.messages()) {
            input.addAll(toResponsesMessages(message));
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(FIELD_MODEL, parameters.modelName());
        payload.put(FIELD_INPUT, input);
        payload.put(FIELD_STREAM, stream);
        payload.put(FIELD_STORE, parameters.store());

        if (parameters.temperature() != null) {
            payload.put(FIELD_TEMPERATURE, parameters.temperature());
        }

        if (parameters.topP() != null) {
            payload.put(FIELD_TOP_P, parameters.topP());
        }

        if (parameters.maxOutputTokens() != null) {
            payload.put(FIELD_MAX_OUTPUT_TOKENS, parameters.maxOutputTokens());
        }

        if (parameters.maxToolCalls() != null) {
            payload.put(FIELD_MAX_TOOL_CALLS, parameters.maxToolCalls());
        }

        if (parameters.parallelToolCalls() != null) {
            payload.put(FIELD_PARALLEL_TOOL_CALLS, parameters.parallelToolCalls());
        }

        if (parameters.previousResponseId() != null) {
            payload.put(FIELD_PREVIOUS_RESPONSE_ID, parameters.previousResponseId());
        }

        if (parameters.topLogprobs() != null) {
            payload.put(FIELD_TOP_LOGPROBS, parameters.topLogprobs());
        }

        if (parameters.truncation() != null && !parameters.truncation().isEmpty()) {
            payload.put(FIELD_TRUNCATION, parameters.truncation());
        }

        if (parameters.include() != null && !parameters.include().isEmpty()) {
            payload.put(FIELD_INCLUDE, parameters.include());
        }

        if (parameters.serviceTier() != null) {
            payload.put(FIELD_SERVICE_TIER, parameters.serviceTier());
        }

        if (parameters.safetyIdentifier() != null) {
            payload.put(FIELD_SAFETY_IDENTIFIER, parameters.safetyIdentifier());
        }

        if (parameters.promptCacheKey() != null) {
            payload.put(FIELD_PROMPT_CACHE_KEY, parameters.promptCacheKey());
        }

        if (parameters.promptCacheRetention() != null) {
            payload.put(FIELD_PROMPT_CACHE_RETENTION, parameters.promptCacheRetention());
        }

        OpenAiPromptCacheOptions promptCacheOptions = parameters.promptCacheOptions();
        if (promptCacheOptions != null) {
            Map<String, Object> promptCacheOptionsPayload = new LinkedHashMap<>();
            if (promptCacheOptions.mode() != null) {
                promptCacheOptionsPayload.put(FIELD_MODE, promptCacheOptions.mode());
            }
            if (promptCacheOptions.ttl() != null) {
                promptCacheOptionsPayload.put(FIELD_TTL, promptCacheOptions.ttl());
            }
            if (!promptCacheOptionsPayload.isEmpty()) {
                payload.put(FIELD_PROMPT_CACHE_OPTIONS, promptCacheOptionsPayload);
            }
        }

        if (parameters.reasoningEffort() != null || parameters.reasoningSummary() != null) {
            Map<String, Object> reasoning = new LinkedHashMap<>();
            if (parameters.reasoningEffort() != null) {
                reasoning.put(FIELD_EFFORT, parameters.reasoningEffort());
            }
            if (parameters.reasoningSummary() != null) {
                reasoning.put(FIELD_SUMMARY, parameters.reasoningSummary());
            }
            payload.put(FIELD_REASONING, reasoning);
        }

        if (stream && parameters.streamIncludeObfuscation() != null) {
            Map<String, Object> streamOptions = new LinkedHashMap<>();
            streamOptions.put(FIELD_INCLUDE_OBFUSCATION, parameters.streamIncludeObfuscation());
            payload.put(FIELD_STREAM_OPTIONS, streamOptions);
        }

        boolean strictTools = Boolean.TRUE.equals(parameters.strictTools());
        List<Map<String, Object>> tools = new ArrayList<>();
        List<ToolSpecification> toolSpecifications = parameters.toolSpecifications();
        if (toolSpecifications != null && !toolSpecifications.isEmpty()) {
            for (ToolSpecification toolSpec : toolSpecifications) {
                boolean effectiveStrict = isEffectivelyStrict(toolSpec, strictTools);

                Map<String, Object> tool = new LinkedHashMap<>();
                tool.put(FIELD_TYPE, TYPE_FUNCTION);
                tool.put(FIELD_NAME, toolSpec.name());
                if (toolSpec.description() != null) {
                    tool.put(FIELD_DESCRIPTION, toolSpec.description());
                }

                Map<String, Object> functionParameters;
                if (toolSpec.parameters() != null) {
                    functionParameters = toMap(toolSpec.parameters(), effectiveStrict);
                } else {
                    functionParameters = new LinkedHashMap<>();
                    functionParameters.put(FIELD_TYPE, TYPE_OBJECT);
                    functionParameters.put(FIELD_PROPERTIES, Map.of());
                    functionParameters.put(FIELD_REQUIRED, List.of());
                    if (effectiveStrict) {
                        functionParameters.put(FIELD_ADDITIONAL_PROPERTIES, false);
                    }
                }

                tool.put(FIELD_PARAMETERS, functionParameters);
                // "strict" must be sent explicitly: unlike Chat Completions, the Responses API defaults it to true
                tool.put(FIELD_STRICT, effectiveStrict);

                tools.add(tool);
            }
        }
        if (parameters.serverTools() != null) {
            tools.addAll(parameters.serverTools());
        }
        if (!tools.isEmpty()) {
            payload.put(FIELD_TOOLS, tools);

            if (parameters.toolChoice() != null) {
                payload.put(FIELD_TOOL_CHOICE, toToolChoiceString(parameters.toolChoice()));
            }
        }

        boolean strictJsonSchema = Boolean.TRUE.equals(parameters.strictJsonSchema());
        Map<String, Object> textConfig = toResponseTextConfig(parameters.responseFormat(), strictJsonSchema);
        if (parameters.textVerbosity() != null) {
            if (textConfig == null) {
                textConfig = new LinkedHashMap<>();
            }
            textConfig.put(FIELD_TEXT_VERBOSITY, parameters.textVerbosity());
        }
        if (textConfig != null) {
            payload.put(FIELD_TEXT, textConfig);
        }

        return payload;
    }

    private HttpRequest buildHttpRequest(Map<String, Object> payload, boolean stream) throws Exception {
        String requestBody = CODEC.toJson(payload);

        HttpRequest.Builder requestBuilder = HttpRequest.builder()
                .url(baseUrl + "/responses")
                .method(HttpMethod.POST)
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", stream ? "text/event-stream" : "application/json");

        if (apiKey != null && !apiKey.isBlank()) {
            requestBuilder.addHeader("Authorization", "Bearer " + apiKey);
        }

        if (organizationId != null) {
            requestBuilder.addHeader(OPENAI_ORGANIZATION_HEADER, organizationId);
        }

        requestBuilder.addHeaders(customHeadersSupplier.get());

        return requestBuilder.body(requestBody).build();
    }

    // --- JSON accessors over the plain JDK values (Map/List/String/Number/Boolean) a parsed response is made of ---

    /** Mirrors {@code node.path(field)}: an absent field yields null rather than an exception. */
    private static Object at(Object node, String field) {
        return node instanceof Map<?, ?> map ? map.get(field) : null;
    }

    /** Mirrors {@code node.path(field)} for an object-valued field. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> obj(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : Map.of();
    }

    /** Mirrors {@code isArray()} plus iteration: anything that is not an array yields nothing. */
    @SuppressWarnings("unchecked")
    private static List<Object> arr(Object value) {
        return value instanceof List ? (List<Object>) value : List.of();
    }

    /** Mirrors {@code asText()}: "" for an absent value, a null, or a container. */
    private static String str(Object value) {
        return str(value, "");
    }

    /** Mirrors {@code asText(defaultValue)}, which also returns the default for a container. */
    private static String str(Object value, String defaultValue) {
        if (value == null || value instanceof Map || value instanceof List) {
            return defaultValue;
        }
        return String.valueOf(value);
    }

    /** Mirrors {@code asInt()}, which coerces a numeric string and yields 0 otherwise. */
    private static int intOf(Object value) {
        return (int) longOf(value);
    }

    /** Mirrors {@code asLong()}, which coerces a numeric string and yields 0 otherwise. */
    private static long longOf(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text) {
            try {
                return (long) Double.parseDouble(text.trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    /** Mirrors {@code hasNonNull(field)}. */
    private static boolean hasNonNull(Object node, String field) {
        return at(node, field) != null;
    }

    private static String extractText(Object output) {
        StringBuilder textBuilder = new StringBuilder();
        for (Object item : arr(output)) {
            if (TYPE_MESSAGE.equals(str(at(item, FIELD_TYPE)))) {
                for (Object c : arr(at(item, FIELD_CONTENT))) {
                    if (TYPE_OUTPUT_TEXT.equals(str(at(c, FIELD_TYPE)))) {
                        textBuilder.append(str(at(c, FIELD_TEXT)));
                    }
                }
            }
        }
        return textBuilder.isEmpty() ? null : textBuilder.toString();
    }

    private static String extractReasoningSummary(Object output) {
        StringBuilder summaryBuilder = new StringBuilder();
        for (Object item : arr(output)) {
            if (TYPE_REASONING.equals(str(at(item, FIELD_TYPE)))) {
                for (Object summaryItem : arr(at(item, FIELD_SUMMARY))) {
                    if (FIELD_SUMMARY_TEXT.equals(str(at(summaryItem, FIELD_TYPE)))) {
                        summaryBuilder.append(str(at(summaryItem, FIELD_TEXT)));
                    }
                }
            }
        }
        return summaryBuilder.isEmpty() ? null : summaryBuilder.toString();
    }

    private static String extractReasoningEncryptedContent(Object output) {
        for (Object item : arr(output)) {
            if (TYPE_REASONING.equals(str(at(item, FIELD_TYPE)))) {
                Object encryptedContent = at(item, FIELD_ENCRYPTED_CONTENT);
                if (encryptedContent != null) {
                    return str(encryptedContent);
                }
            }
        }
        return null;
    }

    /**
     * Attributes for the returned message: the first encrypted reasoning content under the
     * long-standing key, plus every replayable output item in order. The ordered items are only
     * kept when encrypted reasoning is present, which is when stateless replay needs them.
     */
    private static Map<String, Object> aiMessageAttributes(Object output) {
        String encryptedContent = extractReasoningEncryptedContent(output);
        if (encryptedContent == null) {
            return Map.of();
        }
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put(ENCRYPTED_REASONING_KEY, encryptedContent);
        attributes.put(RESPONSES_OUTPUT_ITEMS_KEY, CODEC.toJson(extractReplayItems(output)));
        return attributes;
    }

    private static List<Map<String, Object>> extractReplayItems(Object output) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object item : arr(output)) {
            String type = str(at(item, FIELD_TYPE));
            if (TYPE_REASONING.equals(type)) {
                var reasoningItem = new LinkedHashMap<String, Object>();
                reasoningItem.put(FIELD_TYPE, TYPE_REASONING);
                putIfPresent(reasoningItem, FIELD_ID, at(item, FIELD_ID));
                reasoningItem.put(FIELD_SUMMARY, copySummary(at(item, FIELD_SUMMARY)));
                putIfPresent(reasoningItem, FIELD_ENCRYPTED_CONTENT, at(item, FIELD_ENCRYPTED_CONTENT));
                items.add(reasoningItem);
            } else if (TYPE_FUNCTION_CALL.equals(type)) {
                var functionCall = new LinkedHashMap<String, Object>();
                functionCall.put(FIELD_TYPE, TYPE_FUNCTION_CALL);
                putIfPresent(functionCall, FIELD_ID, at(item, FIELD_ID));
                functionCall.put(FIELD_CALL_ID, str(at(item, FIELD_CALL_ID), str(at(item, FIELD_ID), null)));
                functionCall.put(FIELD_NAME, str(at(item, FIELD_NAME)));
                functionCall.put(FIELD_ARGUMENTS, str(at(item, FIELD_ARGUMENTS), "{}"));
                items.add(functionCall);
            } else if (TYPE_MESSAGE.equals(type)) {
                String text = extractText(List.of(item));
                if (text != null && !text.isEmpty()) {
                    items.add(createMessageEntry(ROLE_ASSISTANT, List.of(createOutputTextContent(text))));
                }
            }
        }
        return items;
    }

    private static List<Map<String, Object>> copySummary(Object summary) {
        List<Map<String, Object>> summaryItems = new ArrayList<>();
        for (Object summaryItem : arr(summary)) {
            var copy = new LinkedHashMap<String, Object>();
            copy.put(FIELD_TYPE, str(at(summaryItem, FIELD_TYPE), FIELD_SUMMARY_TEXT));
            copy.put(FIELD_TEXT, str(at(summaryItem, FIELD_TEXT)));
            summaryItems.add(copy);
        }
        return summaryItems;
    }

    private static void putIfPresent(Map<String, Object> item, String field, Object value) {
        if (value != null) {
            item.put(field, value);
        }
    }

    /**
     * Parses the ordered output items kept by {@link #aiMessageAttributes(Object)} back into input
     * items, or returns {@code null} when the message carries none (for example a message persisted
     * before ordered replay existed), so the caller can fall back to the single-item path.
     */
    private static List<Map<String, Object>> replayItems(AiMessage aiMessage) {
        String json = aiMessage.attribute(RESPONSES_OUTPUT_ITEMS_KEY, String.class);
        if (json == null || json.isBlank()) {
            return null;
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object item : arr(CODEC.fromJson(json, List.class))) {
            String type = str(at(item, FIELD_TYPE));
            if (TYPE_REASONING.equals(type)) {
                var reasoningItem = new LinkedHashMap<String, Object>();
                reasoningItem.put(FIELD_TYPE, TYPE_REASONING);
                putIfPresent(reasoningItem, FIELD_ID, at(item, FIELD_ID));
                reasoningItem.put(FIELD_SUMMARY, copySummary(at(item, FIELD_SUMMARY)));
                putIfPresent(reasoningItem, FIELD_ENCRYPTED_CONTENT, at(item, FIELD_ENCRYPTED_CONTENT));
                items.add(reasoningItem);
            } else if (TYPE_FUNCTION_CALL.equals(type)) {
                var functionCall = new LinkedHashMap<String, Object>();
                functionCall.put(FIELD_TYPE, TYPE_FUNCTION_CALL);
                putIfPresent(functionCall, FIELD_ID, at(item, FIELD_ID));
                functionCall.put(FIELD_CALL_ID, requireNonBlank(str(at(item, FIELD_CALL_ID), null), "call_id"));
                functionCall.put(FIELD_NAME, requireNonBlank(str(at(item, FIELD_NAME), null), "name"));
                functionCall.put(FIELD_ARGUMENTS, requireNonBlank(str(at(item, FIELD_ARGUMENTS), null), "arguments"));
                items.add(functionCall);
            } else if (TYPE_MESSAGE.equals(type)) {
                String text = extractText(List.of(item));
                if (text != null && !text.isEmpty()) {
                    items.add(createMessageEntry(ROLE_ASSISTANT, List.of(createOutputTextContent(text))));
                }
            }
        }
        return items.isEmpty() ? null : items;
    }

    private static List<ToolExecutionRequest> extractToolExecutionRequests(Object output) {
        List<ToolExecutionRequest> toolExecutionRequests = new ArrayList<>();
        for (Object item : arr(output)) {
            if (!TYPE_FUNCTION_CALL.equals(str(at(item, FIELD_TYPE)))) {
                continue;
            }

            String id = str(at(item, FIELD_CALL_ID), null);
            if (id == null || id.isBlank()) {
                id = str(at(item, FIELD_ID), null);
            }

            ToolExecutionRequest toolExecutionRequest = ToolExecutionRequest.builder()
                    .id(id)
                    .name(str(at(item, FIELD_NAME)))
                    .arguments(str(at(item, FIELD_ARGUMENTS), "{}"))
                    .build();
            toolExecutionRequests.add(toolExecutionRequest);
        }
        return toolExecutionRequests;
    }

    private static OpenAiTokenUsage parseTokenUsage(Object usageNode) {
        if (usageNode == null) {
            return null;
        }

        OpenAiTokenUsage.Builder usageBuilder = OpenAiTokenUsage.builder()
                .inputTokenCount(intOf(at(usageNode, FIELD_INPUT_TOKENS)))
                .outputTokenCount(intOf(at(usageNode, FIELD_OUTPUT_TOKENS)))
                .totalTokenCount(intOf(at(usageNode, FIELD_TOTAL_TOKENS)));

        Object inputDetailsNode = at(usageNode, FIELD_INPUT_TOKENS_DETAILS);
        if (inputDetailsNode != null) {
            OpenAiTokenUsage.InputTokensDetails.Builder inputTokensDetailsBuilder =
                    OpenAiTokenUsage.InputTokensDetails.builder()
                            .cachedTokens(intOf(at(inputDetailsNode, FIELD_CACHED_TOKENS)));

            // Keep cache_write_tokens null when it is not reported.
            Object cacheWriteTokens = at(inputDetailsNode, FIELD_CACHE_WRITE_TOKENS);
            if (cacheWriteTokens != null) {
                inputTokensDetailsBuilder.cacheWriteTokens(intOf(cacheWriteTokens));
            }

            usageBuilder.inputTokensDetails(inputTokensDetailsBuilder.build());
        }

        Object outputDetailsNode = at(usageNode, FIELD_OUTPUT_TOKENS_DETAILS);
        if (outputDetailsNode != null) {
            usageBuilder.outputTokensDetails(OpenAiTokenUsage.OutputTokensDetails.builder()
                    .reasoningTokens(intOf(at(outputDetailsNode, FIELD_REASONING_TOKENS)))
                    .build());
        }

        return usageBuilder.build();
    }

    private static FinishReason finishReasonFromStatus(String status, String incompleteReason, boolean hasToolCalls) {
        if (status == null || status.isBlank()) {
            return null;
        }
        return switch (status) {
            case "completed" -> hasToolCalls ? FinishReason.TOOL_EXECUTION : FinishReason.STOP;
            case "incomplete" ->
                "content_filter".equals(incompleteReason) ? FinishReason.CONTENT_FILTER : FinishReason.LENGTH;
            case "failed" -> FinishReason.OTHER;
            default -> FinishReason.OTHER;
        };
    }

    private static String incompleteReasonFrom(Object responseNode) {
        return str(at(at(responseNode, FIELD_INCOMPLETE_DETAILS), FIELD_REASON), null);
    }

    private ChatResponse parseChatResponse(SuccessfulHttpResponse rawHttpResponse) throws Exception {
        Map<String, Object> responseNode = CODEC.fromJson(rawHttpResponse.body(), Map.class);

        Object outputNode = at(responseNode, FIELD_OUTPUT);
        String text = extractText(outputNode);
        String thinking = extractReasoningSummary(outputNode);
        List<ToolExecutionRequest> toolExecutionRequests = extractToolExecutionRequests(outputNode);

        AiMessage.Builder aiMessageBuilder = AiMessage.builder()
                .text(text)
                .thinking(thinking)
                .toolExecutionRequests(toolExecutionRequests)
                .attributes(aiMessageAttributes(outputNode));
        AiMessage aiMessage = aiMessageBuilder.build();

        OpenAiResponsesChatResponseMetadata.Builder metadataBuilder = OpenAiResponsesChatResponseMetadata.builder()
                .id(str(at(responseNode, FIELD_ID), null))
                .modelName(str(at(responseNode, FIELD_MODEL), null));

        OpenAiTokenUsage tokenUsage = parseTokenUsage(at(responseNode, FIELD_USAGE));
        if (tokenUsage != null) {
            metadataBuilder.tokenUsage(tokenUsage);
        }

        FinishReason finishReason = finishReasonFromStatus(
                str(at(responseNode, FIELD_STATUS), null),
                incompleteReasonFrom(responseNode),
                !toolExecutionRequests.isEmpty());
        if (finishReason != null) {
            metadataBuilder.finishReason(finishReason);
        }

        if (hasNonNull(responseNode, FIELD_CREATED_AT)) {
            metadataBuilder.createdAt(longOf(at(responseNode, FIELD_CREATED_AT)));
        }

        if (hasNonNull(responseNode, FIELD_COMPLETED_AT)) {
            metadataBuilder.completedAt(longOf(at(responseNode, FIELD_COMPLETED_AT)));
        }

        if (hasNonNull(responseNode, FIELD_SERVICE_TIER)) {
            metadataBuilder.serviceTier(str(at(responseNode, FIELD_SERVICE_TIER)));
        }

        metadataBuilder.rawHttpResponse(rawHttpResponse);

        return ChatResponse.builder()
                .aiMessage(aiMessage)
                .metadata(metadataBuilder.build())
                .build();
    }

    private static List<Map<String, Object>> toResponsesMessages(ChatMessage msg) {
        if (msg instanceof SystemMessage systemMessage) {
            Map<String, Object> content = createInputTextContent(systemMessage.text());
            if (OpenAiPromptCacheBreakpoint.isMarked(systemMessage.attributes())) {
                addPromptCacheBreakpoint(content);
            }
            return List.of(createMessageEntry(ROLE_SYSTEM, List.of(content)));
        } else if (msg instanceof UserMessage userMessage) {
            List<Map<String, Object>> contentEntries = new ArrayList<>();
            for (Content content : userMessage.contents()) {
                if (content instanceof TextContent textContent) {
                    contentEntries.add(createInputTextContent(textContent.text()));
                } else if (content instanceof ImageContent imageContent) {
                    contentEntries.add(createInputImageContent(imageContent.image(), imageContent.detailLevel()));
                } else if (content instanceof PdfFileContent pdfFileContent) {
                    contentEntries.add(createInputPdfContent(pdfFileContent));
                } else {
                    throw new UnsupportedFeatureException("Unsupported content type: "
                            + content.getClass().getName()
                            + ". Only TextContent, ImageContent, and PdfFileContent are supported.");
                }
            }
            if (OpenAiPromptCacheBreakpoint.isMarked(userMessage.attributes())) {
                addPromptCacheBreakpointToLast(contentEntries);
            }
            return List.of(createMessageEntry(ROLE_USER, contentEntries));
        } else if (msg instanceof AiMessage aiMessage) {
            if (OpenAiPromptCacheBreakpoint.isMarked(aiMessage.attributes())) {
                throw new UnsupportedFeatureException("OpenAI does not support a \""
                        + OpenAiPromptCacheBreakpoint.ATTRIBUTE_KEY
                        + "\" on an AiMessage. Mark a SystemMessage, a UserMessage "
                        + "or a ToolExecutionResultMessage instead.");
            }

            List<Map<String, Object>> replayItems = replayItems(aiMessage);
            if (replayItems != null) {
                return replayItems;
            }

            List<Map<String, Object>> items = new ArrayList<>();

            String encryptedContent = aiMessage.attribute(ENCRYPTED_REASONING_KEY, String.class);
            if (encryptedContent != null) {
                var reasoningItem = new LinkedHashMap<String, Object>();
                reasoningItem.put(FIELD_TYPE, TYPE_REASONING);
                reasoningItem.put(FIELD_ENCRYPTED_CONTENT, encryptedContent);
                List<Map<String, Object>> summaryItems = new ArrayList<>();
                if (aiMessage.thinking() != null && !aiMessage.thinking().isEmpty()) {
                    var summaryTextItem = new LinkedHashMap<String, Object>();
                    summaryTextItem.put(FIELD_TYPE, FIELD_SUMMARY_TEXT);
                    summaryTextItem.put(FIELD_TEXT, aiMessage.thinking());
                    summaryItems.add(summaryTextItem);
                }
                reasoningItem.put(FIELD_SUMMARY, summaryItems);
                items.add(reasoningItem);
            }

            var text = aiMessage.text();
            if (text != null && !text.isEmpty()) {
                items.add(createMessageEntry(ROLE_ASSISTANT, List.of(createOutputTextContent(text))));
            }

            if (aiMessage.hasToolExecutionRequests()) {
                for (ToolExecutionRequest toolRequest : aiMessage.toolExecutionRequests()) {
                    String callId = requireNonBlank(toolRequest.id(), "ToolExecutionRequest.id");
                    String name = requireNonBlank(toolRequest.name(), "ToolExecutionRequest.name");
                    String arguments = requireNonBlank(toolRequest.arguments(), "ToolExecutionRequest.arguments");
                    var functionCall = new LinkedHashMap<String, Object>();
                    functionCall.put(FIELD_TYPE, TYPE_FUNCTION_CALL);
                    functionCall.put(FIELD_CALL_ID, callId);
                    functionCall.put(FIELD_NAME, name);
                    functionCall.put(FIELD_ARGUMENTS, arguments);
                    items.add(functionCall);
                }
            }

            return items;
        } else if (msg instanceof ToolExecutionResultMessage toolExecutionResultMessage) {
            var outputEntry = new LinkedHashMap<String, Object>();
            outputEntry.put(FIELD_TYPE, TYPE_FUNCTION_CALL_OUTPUT);
            outputEntry.put(FIELD_CALL_ID, toolExecutionResultMessage.id());

            boolean promptCacheBreakpoint =
                    OpenAiPromptCacheBreakpoint.isMarked(toolExecutionResultMessage.attributes());

            if (toolExecutionResultMessage.hasSingleText() && !promptCacheBreakpoint) {
                outputEntry.put(FIELD_OUTPUT, toolExecutionResultMessage.text());
            } else {
                List<Map<String, Object>> outputContents = new ArrayList<>();
                for (Content content : toolExecutionResultMessage.contents()) {
                    if (content instanceof TextContent textContent) {
                        outputContents.add(createInputTextContent(textContent.text()));
                    } else if (content instanceof ImageContent imageContent) {
                        outputContents.add(createInputImageContent(imageContent.image(), imageContent.detailLevel()));
                    } else {
                        throw new UnsupportedFeatureException("Unsupported content type in tool result: "
                                + content.getClass().getName()
                                + ". Only TextContent and ImageContent are supported.");
                    }
                }
                if (promptCacheBreakpoint) {
                    // the string form of "output" cannot carry a "prompt_cache_breakpoint",
                    // so the block form is used
                    addPromptCacheBreakpointToLast(outputContents);
                }
                outputEntry.put(FIELD_OUTPUT, outputContents);
            }

            return List.of(outputEntry);
        } else {
            throw new UnsupportedFeatureException(
                    "Unsupported message type: " + msg.getClass().getName()
                            + ". Only SystemMessage, UserMessage, AiMessage, and ToolExecutionResultMessage are"
                            + " supported.");
        }
    }

    private static Map<String, Object> createMessageEntry(String role, List<Map<String, Object>> contentEntries) {
        var entry = new LinkedHashMap<String, Object>();
        entry.put(FIELD_TYPE, TYPE_MESSAGE);
        entry.put(FIELD_ROLE, role);
        entry.put(FIELD_CONTENT, contentEntries);
        return entry;
    }

    /**
     * Content block types that OpenAI accepts a {@code prompt_cache_breakpoint} on
     * in the Responses API.
     */
    private static final Set<String> PROMPT_CACHE_BREAKPOINT_TYPES =
            Set.of(TYPE_INPUT_TEXT, TYPE_INPUT_IMAGE, TYPE_INPUT_FILE);

    private static void addPromptCacheBreakpoint(Map<String, Object> content) {
        Object type = content.get(FIELD_TYPE);
        if (!PROMPT_CACHE_BREAKPOINT_TYPES.contains(type)) {
            throw new UnsupportedFeatureException("OpenAI does not support a \""
                    + OpenAiPromptCacheBreakpoint.ATTRIBUTE_KEY + "\" on a \"" + type
                    + "\" content block. Supported content blocks: " + PROMPT_CACHE_BREAKPOINT_TYPES + ".");
        }
        content.put(FIELD_PROMPT_CACHE_BREAKPOINT, Map.of(FIELD_MODE, OpenAiPromptCacheBreakpoint.MODE_EXPLICIT));
    }

    /**
     * Prompt caching is prefix-based, so the breakpoint goes on the last content block of the marked
     * message: that makes the whole message part of the cached prefix.
     */
    private static void addPromptCacheBreakpointToLast(List<Map<String, Object>> contents) {
        addPromptCacheBreakpoint(contents.get(contents.size() - 1));
    }

    private static Map<String, Object> createInputTextContent(String text) {
        var content = new LinkedHashMap<String, Object>();
        content.put(FIELD_TYPE, TYPE_INPUT_TEXT);
        content.put(FIELD_TEXT, text);
        return content;
    }

    private static Map<String, Object> createOutputTextContent(String text) {
        var content = new LinkedHashMap<String, Object>();
        content.put(FIELD_TYPE, TYPE_OUTPUT_TEXT);
        content.put(FIELD_TEXT, text);
        return content;
    }

    private static Map<String, Object> createInputImageContent(Image image, ImageContent.DetailLevel detailLevel) {
        var content = new LinkedHashMap<String, Object>();
        content.put(FIELD_TYPE, TYPE_INPUT_IMAGE);
        content.put(FIELD_IMAGE_URL, buildImageUrl(image));
        content.put(FIELD_DETAIL, toDetailString(detailLevel));
        return content;
    }

    private static Map<String, Object> createInputPdfContent(PdfFileContent pdfFileContent) {
        var content = new LinkedHashMap<String, Object>();
        content.put(FIELD_TYPE, TYPE_INPUT_FILE);
        if (pdfFileContent.pdfFile().url() != null) {
            content.put(FIELD_FILE_URL, pdfFileContent.pdfFile().url().toString());
        } else if (pdfFileContent.pdfFile().base64Data() != null) {
            content.put(FIELD_FILE_DATA, buildPdfFileData(pdfFileContent));
            content.put(FIELD_FILENAME, DEFAULT_PDF_FILENAME);
        } else {
            throw new IllegalArgumentException("PDF must have either url or base64Data");
        }
        return content;
    }

    private static String toDetailString(ImageContent.DetailLevel detailLevel) {
        return switch (detailLevel) {
            case LOW -> "low";
            case HIGH -> "high";
            case AUTO -> "auto";
            default ->
                throw new UnsupportedFeatureException("DetailLevel " + detailLevel
                        + " is not supported by OpenAI Responses API. Supported values: LOW, HIGH, AUTO");
        };
    }

    private static String buildImageUrl(Image image) {
        if (image.url() != null) {
            return image.url().toString();
        } else if (image.base64Data() != null) {
            String mimeType = image.mimeType() != null ? image.mimeType() : DEFAULT_IMAGE_MIME_TYPE;
            return "data:" + mimeType + ";base64," + image.base64Data();
        } else {
            throw new IllegalArgumentException("Image must have either url or base64Data");
        }
    }

    private static String buildPdfFileData(PdfFileContent pdfFileContent) {
        if (pdfFileContent.pdfFile().base64Data() != null) {
            return "data:" + pdfFileContent.pdfFile().mimeType() + ";base64,"
                    + pdfFileContent.pdfFile().base64Data();
        } else {
            throw new IllegalArgumentException("PDF must have base64Data");
        }
    }

    private static String toToolChoiceString(ToolChoice toolChoice) {
        if (toolChoice == null) {
            return null;
        }
        return switch (toolChoice) {
            case AUTO -> "auto";
            case REQUIRED -> "required";
            case NONE -> "none";
        };
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must be provided");
        }
        return value;
    }

    private static Map<String, Object> toResponseTextConfig(ResponseFormat responseFormat, boolean strict) {
        if (responseFormat == null || responseFormat.type() == ResponseFormatType.TEXT) {
            return null;
        }

        var textConfig = new LinkedHashMap<String, Object>();
        JsonSchema jsonSchema = responseFormat.jsonSchema();

        if (jsonSchema == null) {
            var format = new LinkedHashMap<String, Object>();
            format.put(FIELD_TYPE, TYPE_JSON_OBJECT);
            textConfig.put(FIELD_FORMAT, format);
        } else {
            if (!(jsonSchema.rootElement() instanceof JsonObjectSchema
                    || jsonSchema.rootElement() instanceof JsonRawSchema)) {
                throw new IllegalArgumentException(
                        "For OpenAI, the root element of the JSON Schema must be either a JsonObjectSchema or a"
                                + " JsonRawSchema, but it was: "
                                + jsonSchema.rootElement().getClass());
            }

            var format = new LinkedHashMap<String, Object>();
            format.put(FIELD_TYPE, TYPE_JSON_SCHEMA);
            format.put(FIELD_STRICT, strict);
            if (jsonSchema.name() != null) {
                format.put(FIELD_NAME, jsonSchema.name());
            }
            format.put(FIELD_SCHEMA, toMap(jsonSchema.rootElement(), strict));

            textConfig.put(FIELD_FORMAT, format);
        }

        return textConfig;
    }

    static class Builder {

        private HttpClientBuilder httpClientBuilder;
        private String baseUrl;
        private String apiKey;
        private String organizationId;
        private boolean logRequests;
        private boolean logResponses;
        private Integer streamingBufferSize;
        private Supplier<Map<String, String>> customHeadersSupplier;

        Builder httpClientBuilder(HttpClientBuilder httpClientBuilder) {
            this.httpClientBuilder = httpClientBuilder;
            return this;
        }

        Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        Builder organizationId(String organizationId) {
            this.organizationId = organizationId;
            return this;
        }

        Builder logRequests(Boolean logRequests) {
            if (logRequests != null) {
                this.logRequests = logRequests;
            }
            return this;
        }

        Builder logResponses(Boolean logResponses) {
            if (logResponses != null) {
                this.logResponses = logResponses;
            }
            return this;
        }

        Builder streamingBufferSize(Integer streamingBufferSize) {
            this.streamingBufferSize = streamingBufferSize;
            return this;
        }

        Builder customHeaders(Supplier<Map<String, String>> customHeadersSupplier) {
            this.customHeadersSupplier = customHeadersSupplier;
            return this;
        }

        OpenAiResponsesClient build() {
            return new OpenAiResponsesClient(this);
        }
    }

    private static class ResponsesApiEventListener implements ServerSentEventListener {

        private final MappingTrackingStreamingChatResponseHandler handler;
        private volatile StreamingHandle streamingHandle;
        private final Map<String, ToolExecutionRequest.Builder> toolCallBuilders = new LinkedHashMap<>();
        private final Map<String, Integer> toolCallIndices = new LinkedHashMap<>();
        private final Map<Integer, ToolExecutionRequest> completedToolCalls = new TreeMap<>();
        private final List<ServerSentEvent> rawServerSentEvents = new ArrayList<>();
        private SuccessfulHttpResponse rawHttpResponse;

        ResponsesApiEventListener(StreamingChatResponseHandler handler) {
            this.handler = new MappingTrackingStreamingChatResponseHandler(handler);
        }

        private boolean isCancelled() {
            return streamingHandle != null && streamingHandle.isCancelled();
        }

        private void assignIndexIfAbsent(String itemId) {
            // the position among the tool calls of the response, not the output index, which also counts the other
            // output items, such as reasoning and messages
            if (!toolCallIndices.containsKey(itemId)) {
                toolCallIndices.put(itemId, toolCallIndices.size());
            }
        }

        @Override
        public void onOpen(SuccessfulHttpResponse response) {
            this.rawHttpResponse = response;
        }

        @Override
        public void onEvent(ServerSentEvent event) {
            onEvent(event, new ServerSentEventContext(new CancellationUnsupportedHandle()));
        }

        @Override
        public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
            if (streamingHandle == null) {
                streamingHandle = toStreamingHandle(context.parsingHandle());
            }

            if (isCancelled()) {
                return;
            }

            rawServerSentEvents.add(event);

            String data = event.data();

            if (data == null || data.isEmpty()) {
                return;
            }

            if (STREAM_DONE_MARKER.equals(data)) {
                return;
            }

            handler.resetMappingTracking();
            handleDelta(data);
            if (!handler.wasMapped()) {
                onUnmappedRawEvent(handler, event);
            }
        }

        @Override
        public void onError(Throwable error) {
            withLoggingExceptions(() -> handler.onError(ExceptionMapper.DEFAULT.mapException(error)));
        }

        private void handleDelta(String data) {
            if (data == null || (!data.trim().startsWith("{") && !data.trim().startsWith("["))) {
                return;
            }

            try {
                Map<String, Object> node = CODEC.fromJson(data, Map.class);
                var type = str(at(node, FIELD_TYPE));

                if (EVENT_OUTPUT_TEXT_DELTA.equals(type)) {
                    var text = str(at(node, FIELD_DELTA));
                    if (!text.isEmpty()) {
                        onPartialResponse(handler, text, streamingHandle);
                    }
                } else if (EVENT_REASONING_TEXT_DELTA.equals(type) || EVENT_REASONING_SUMMARY_TEXT_DELTA.equals(type)) {
                    var thinking = str(at(node, FIELD_DELTA));
                    if (!thinking.isEmpty()) {
                        onPartialThinking(handler, thinking, streamingHandle);
                    }
                } else if (EVENT_OUTPUT_ITEM_ADDED.equals(type)) {
                    var item = at(node, FIELD_ITEM);
                    if (TYPE_FUNCTION_CALL.equals(str(at(item, FIELD_TYPE)))) {
                        var itemId = str(at(item, FIELD_ID));
                        toolCallBuilders.put(
                                itemId,
                                ToolExecutionRequest.builder()
                                        .id(str(at(item, FIELD_CALL_ID)))
                                        .name(str(at(item, FIELD_NAME)))
                                        .arguments(""));
                        assignIndexIfAbsent(itemId);
                    }
                } else if (EVENT_FUNCTION_CALL_ARGUMENTS_DELTA.equals(type)) {
                    var itemId = str(at(node, FIELD_ITEM_ID));
                    var builder = toolCallBuilders.get(itemId);
                    if (builder != null) {
                        var currentArgs = builder.build().arguments();
                        String delta = str(at(node, FIELD_DELTA));
                        builder.arguments(currentArgs + delta);
                        Integer index = toolCallIndices.get(itemId);
                        if (index != null && !delta.isEmpty()) {
                            PartialToolCall partialToolCall = PartialToolCall.builder()
                                    .index(index)
                                    .id(builder.build().id())
                                    .name(builder.build().name())
                                    .partialArguments(delta)
                                    .build();
                            onPartialToolCall(handler, partialToolCall, streamingHandle);
                        }
                    }
                } else if (EVENT_FUNCTION_CALL_ARGUMENTS_DONE.equals(type)) {
                    var itemId = str(at(node, FIELD_ITEM_ID));
                    var builder = toolCallBuilders.get(itemId);
                    if (builder != null) {
                        builder.arguments(str(at(node, FIELD_ARGUMENTS)));
                        completeToolCall(itemId, builder);
                    }
                } else if (EVENT_OUTPUT_ITEM_DONE.equals(type)) {
                    handleOutputItemDone(node);
                } else if (EVENT_RESPONSE_COMPLETED.equals(type) || EVENT_RESPONSE_INCOMPLETE.equals(type)) {
                    handleResponseCompleted(node);
                } else if (EVENT_RESPONSE_FAILED.equals(type) || EVENT_RESPONSE_ERROR.equals(type)) {
                    handleResponseFailure(node);
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        private boolean handleOutputItemDone(Object node) {
            var item = at(node, FIELD_ITEM);
            if (!TYPE_FUNCTION_CALL.equals(str(at(item, FIELD_TYPE)))) {
                return false;
            }
            var itemId = str(at(item, FIELD_ID));
            var builder = toolCallBuilders.computeIfAbsent(itemId, ignored -> ToolExecutionRequest.builder());
            assignIndexIfAbsent(itemId);

            var callIdNode = at(item, FIELD_CALL_ID);
            if (callIdNode != null) {
                builder.id(str(callIdNode));
            }
            var nameNode = at(item, FIELD_NAME);
            if (nameNode != null) {
                builder.name(str(nameNode));
            }
            var argumentsNode = at(item, FIELD_ARGUMENTS);
            if (argumentsNode != null) {
                builder.arguments(str(argumentsNode));
            }

            return completeToolCall(itemId, builder);
        }

        private void handleResponseCompleted(Object node) {
            var responseNode = at(node, FIELD_RESPONSE);

            Object outputNode = at(responseNode, FIELD_OUTPUT);
            String text = extractText(outputNode);
            String thinking = extractReasoningSummary(outputNode);
            AiMessage.Builder aiMessageBuilder = AiMessage.builder()
                    .text(text)
                    .thinking(thinking)
                    .toolExecutionRequests(List.copyOf(completedToolCalls.values()))
                    .attributes(aiMessageAttributes(outputNode));
            var aiMessage = aiMessageBuilder.build();

            OpenAiResponsesChatResponseMetadata.Builder metadataBuilder = OpenAiResponsesChatResponseMetadata.builder()
                    .id(str(at(responseNode, FIELD_ID), null))
                    .modelName(str(at(responseNode, FIELD_MODEL), null));

            OpenAiTokenUsage tokenUsage = parseTokenUsage(at(responseNode, FIELD_USAGE));
            if (tokenUsage != null) {
                metadataBuilder.tokenUsage(tokenUsage);
            }

            FinishReason finishReason = finishReasonFromStatus(
                    str(at(responseNode, FIELD_STATUS), null),
                    incompleteReasonFrom(responseNode),
                    !completedToolCalls.isEmpty());
            if (finishReason != null) {
                metadataBuilder.finishReason(finishReason);
            }

            if (hasNonNull(responseNode, FIELD_CREATED_AT)) {
                metadataBuilder.createdAt(longOf(at(responseNode, FIELD_CREATED_AT)));
            }
            if (hasNonNull(responseNode, FIELD_COMPLETED_AT)) {
                metadataBuilder.completedAt(longOf(at(responseNode, FIELD_COMPLETED_AT)));
            }
            if (hasNonNull(responseNode, FIELD_SERVICE_TIER)) {
                metadataBuilder.serviceTier(str(at(responseNode, FIELD_SERVICE_TIER)));
            }
            if (rawHttpResponse != null) {
                metadataBuilder.rawHttpResponse(rawHttpResponse);
            }
            if (!rawServerSentEvents.isEmpty()) {
                metadataBuilder.rawServerSentEvents(new ArrayList<>(rawServerSentEvents));
            }

            var responseBuilder = ChatResponse.builder().aiMessage(aiMessage).metadata(metadataBuilder.build());

            if (!isCancelled()) {
                try {
                    handler.onCompleteResponse(responseBuilder.build());
                } catch (Exception e) {
                    withLoggingExceptions(() -> handler.onError(e));
                }
            }
        }

        private void handleResponseFailure(Object node) {
            Object errorNode = at(node, FIELD_ERROR);
            if (errorNode == null) {
                errorNode = at(at(node, FIELD_RESPONSE), FIELD_ERROR);
            }
            String message = extractErrorMessage(errorNode);
            withLoggingExceptions(() -> handler.onError(new RuntimeException(message)));
        }

        private String extractErrorMessage(Object errorNode) {
            if (errorNode == null) {
                return "Response failed";
            }
            String message = str(at(errorNode, FIELD_MESSAGE), null);
            if (message == null || message.isBlank()) {
                message = CODEC.toJson(errorNode);
            }
            return "Response failed: " + message;
        }

        /** @return whether a {@code CompleteToolCall} typed event was emitted. */
        private boolean completeToolCall(String itemId, ToolExecutionRequest.Builder builder) {
            int index = toolCallIndices.get(itemId);
            toolCallBuilders.remove(itemId);
            if (completedToolCalls.containsKey(index)) {
                return false;
            }
            var toolExecutionRequest = builder.build();
            completedToolCalls.put(index, toolExecutionRequest);
            if (isCancelled()) {
                return false;
            }
            onCompleteToolCall(handler, new CompleteToolCall(index, toolExecutionRequest));
            return true;
        }
    }
}
