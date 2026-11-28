package dev.langchain4j.model.vertexai.anthropic;

import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.model.ModelProvider.*;

import com.google.auth.oauth2.GoogleCredentials;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.DefaultChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.model.vertexai.anthropic.internal.Constants;
import dev.langchain4j.model.vertexai.anthropic.internal.ValidationUtils;
import dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicOutputConfig;
import dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicRequest;
import dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicResponse;
import dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicThinking;
import dev.langchain4j.model.vertexai.anthropic.internal.client.StreamingResponseHandler;
import dev.langchain4j.model.vertexai.anthropic.internal.client.VertexAiAnthropicClient;
import dev.langchain4j.model.vertexai.anthropic.internal.client.VertexAiAnthropicJsonUtils;
import dev.langchain4j.model.vertexai.anthropic.internal.mapper.AnthropicRequestMapper;
import dev.langchain4j.model.vertexai.anthropic.internal.mapper.AnthropicResponseMapper;
import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Represents a Google Vertex AI Anthropic language model with a streaming chat completion interface.
 * Supports Claude models through Vertex AI's Model Garden.
 */
public class VertexAiAnthropicStreamingChatModel implements StreamingChatModel, Closeable {

    private static final Logger logger = LoggerFactory.getLogger(VertexAiAnthropicStreamingChatModel.class);

    private final VertexAiAnthropicClient client;
    private final ChatRequestParameters defaultRequestParameters;
    private final Boolean logRequests;
    private final Boolean logResponses;
    private final Boolean enablePromptCaching;
    private final AnthropicThinking thinking;
    private final AnthropicOutputConfig outputConfig;
    private final boolean returnThinking;
    private final boolean sendThinking;
    private final List<ChatModelListener> listeners;

    public VertexAiAnthropicStreamingChatModel(VertexAiAnthropicStreamingChatModelBuilder builder) {
        ChatRequestParameters commonParameters = builder.defaultRequestParameters != null
                ? builder.defaultRequestParameters
                : DefaultChatRequestParameters.EMPTY;

        String modelName = ensureNotBlank(getOrDefault(builder.modelName, commonParameters.modelName()), "modelName");

        this.client = new VertexAiAnthropicClient(
                ensureNotBlank(builder.project, "project"),
                ensureNotBlank(builder.location, "location"),
                modelName,
                builder.credentials);
        this.defaultRequestParameters = DefaultChatRequestParameters.builder()
                .modelName(modelName)
                .maxOutputTokens(ValidationUtils.validateMaxTokens(
                        getOrDefault(builder.maxTokens, commonParameters.maxOutputTokens())))
                .temperature(ValidationUtils.validateTemperature(
                        getOrDefault(builder.temperature, commonParameters.temperature())))
                .topP(ValidationUtils.validateTopP(getOrDefault(builder.topP, commonParameters.topP())))
                .topK(ValidationUtils.validateTopK(getOrDefault(builder.topK, commonParameters.topK())))
                .stopSequences(getOrDefault(builder.stopSequences, commonParameters.stopSequences()))
                .toolSpecifications(commonParameters.toolSpecifications())
                .toolChoice(commonParameters.toolChoice())
                .responseFormat(commonParameters.responseFormat())
                .build();
        this.logRequests = getOrDefault(builder.logRequests, false);
        this.logResponses = getOrDefault(builder.logResponses, false);
        this.enablePromptCaching = getOrDefault(builder.enablePromptCaching, false);
        this.thinking = AnthropicRequestMapper.toThinking(
                builder.thinkingType, builder.thinkingBudgetTokens, builder.thinkingDisplay);
        this.outputConfig = AnthropicRequestMapper.toOutputConfig(builder.effort);
        this.returnThinking = getOrDefault(builder.returnThinking, false);
        this.sendThinking = getOrDefault(builder.sendThinking, true);
        this.listeners = builder.listeners != null ? List.copyOf(builder.listeners) : List.of();
    }

    @Override
    public ChatRequestParameters defaultRequestParameters() {
        return defaultRequestParameters;
    }

    @Override
    public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
        // Validate that JSON response format is not used (not supported)
        ChatRequestParameters parameters = chatRequest.parameters();
        if (parameters.responseFormat() != null) {
            try {
                handler.onError(new dev.langchain4j.exception.UnsupportedFeatureException(
                        "JSON response format is not supported by Vertex AI Anthropic"));
            } catch (Exception userException) {
                logger.warn("User's onError handler threw an exception, ignoring", userException);
            }
            return;
        }

        try {
            String requestModelName = determineRequestModelName(chatRequest.parameters());
            AnthropicRequest anthropicRequest = buildAnthropicRequest(chatRequest, requestModelName);

            logRequestIfEnabled(requestModelName, chatRequest.parameters().modelName(), anthropicRequest);

            client.generateContentStreaming(
                    anthropicRequest, requestModelName, createStreamingResponseHandler(handler));

        } catch (Exception e) {
            try {
                handler.onError(VertexAiAnthropicExceptionMapper.INSTANCE.mapException(e));
            } catch (Exception userException) {
                logger.warn("User's onError handler threw an exception, ignoring", userException);
            }
        }
    }

    private String determineRequestModelName(ChatRequestParameters parameters) {
        return parameters.modelName();
    }

    private AnthropicRequest buildAnthropicRequest(ChatRequest chatRequest, String requestModelName) {
        ChatRequestParameters parameters = chatRequest.parameters();
        List<ChatMessage> messages = chatRequest.messages();
        List<ToolSpecification> toolSpecifications = parameters.toolSpecifications();

        return AnthropicRequestMapper.toRequest(
                requestModelName,
                messages,
                toolSpecifications,
                parameters.toolChoice(),
                parameters.maxOutputTokens(),
                parameters.temperature(),
                parameters.topP(),
                parameters.topK(),
                parameters.stopSequences(),
                enablePromptCaching,
                thinking,
                outputConfig,
                sendThinking);
    }

    private void logRequestIfEnabled(
            String requestModelName, String parameterModelName, AnthropicRequest anthropicRequest) {
        if (logRequests) {
            logger.debug("Using model name: {}", requestModelName);
            logger.debug("Anthropic streaming request: {}", anthropicRequest);
        }
    }

    private StreamingResponseHandler createStreamingResponseHandler(StreamingChatResponseHandler handler) {
        return new StreamingResponseHandler() {
            private final StringBuilder currentText = new StringBuilder();
            private final List<dev.langchain4j.agent.tool.ToolExecutionRequest> toolCalls = new ArrayList<>();
            private AnthropicResponse fullResponse;

            @Override
            public void onResponse(AnthropicResponse response) {
                this.fullResponse = response;
                streamThinkingIfEnabled(response);
                extractToolCallsFromResponse(response);
            }

            private void streamThinkingIfEnabled(AnthropicResponse response) {
                if (!returnThinking || response.content == null) {
                    return;
                }
                // The client simulates streaming from a complete response, so the thinking text is
                // passed on as one partial thinking per thinking block, before any text is streamed.
                for (dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicContent content :
                        response.content) {
                    if (content != null
                            && Constants.THINKING_CONTENT_TYPE.equals(content.type)
                            && content.thinking != null
                            && !content.thinking.isEmpty()) {
                        try {
                            handler.onPartialThinking(
                                    new dev.langchain4j.model.chat.response.PartialThinking(content.thinking));
                        } catch (Exception userException) {
                            try {
                                handler.onError(userException);
                            } catch (Exception onErrorException) {
                                logger.warn("User's onError handler threw an exception, ignoring", onErrorException);
                            }
                        }
                    }
                }
            }

            @Override
            public void onChunk(String jsonChunk) {
                try {
                    if (logResponses) {
                        logger.debug("Anthropic streaming chunk: {}", jsonChunk);
                    }

                    processStreamingChunk(jsonChunk, handler);
                } catch (Exception e) {
                    logger.error("Error processing streaming chunk", e);
                    try {
                        handler.onError(e);
                    } catch (Exception userException) {
                        logger.warn("User's onError handler threw an exception, ignoring", userException);
                    }
                }
            }

            @Override
            public void onComplete() {
                try {
                    sendCompleteToolCalls(handler);
                    sendCompleteResponse(handler);
                } catch (Exception e) {
                    try {
                        handler.onError(e);
                    } catch (Exception userException) {
                        logger.warn("User's onError handler threw an exception, ignoring", userException);
                    }
                }
            }

            @Override
            public void onError(Throwable error) {
                try {
                    handler.onError(VertexAiAnthropicExceptionMapper.INSTANCE.mapException(error));
                } catch (Exception userException) {
                    logger.warn("User's onError handler threw an exception, ignoring", userException);
                }
            }

            private void extractToolCallsFromResponse(AnthropicResponse response) {
                if (response.content != null) {
                    logger.debug("Processing {} content blocks from response", response.content.size());
                    for (dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicContent content :
                            response.content) {
                        logger.debug("Content block: type={}, name={}, id={}", content.type, content.name, content.id);
                        if (isToolUseContent(content)) {
                            processToolContent(content);
                        }
                    }
                    logger.debug("Total tool calls extracted: {}", toolCalls.size());
                }
            }

            private boolean isToolUseContent(
                    dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicContent content) {
                return Constants.TOOL_USE_CONTENT_TYPE.equals(content.type) && content.name != null;
            }

            private void processToolContent(
                    dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicContent content) {
                try {
                    String arguments = serializeToolArguments(content.input);
                    dev.langchain4j.agent.tool.ToolExecutionRequest toolRequest =
                            dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                                    .id(content.id)
                                    .name(content.name)
                                    .arguments(arguments)
                                    .build();
                    toolCalls.add(toolRequest);
                    logger.debug("Added tool call: {}", toolRequest);
                } catch (Exception e) {
                    logger.warn("Failed to serialize tool arguments for {}: {}", content.name, e.getMessage());
                }
            }

            private String serializeToolArguments(Object input) {
                if (input == null) {
                    return "{}";
                }
                return VertexAiAnthropicJsonUtils.toJson(input);
            }

            private void processStreamingChunk(String jsonChunk, StreamingChatResponseHandler handler) {
                if (jsonChunk.contains("\"type\":\"content_block_delta\"")) {
                    handleTextDelta(jsonChunk, handler);
                } else if (jsonChunk.contains("\"type\":\"content_block_start\"")) {
                    handleToolCallStart(jsonChunk);
                } else if (jsonChunk.contains("\"type\":\"content_block_stop\"")) {
                    handleContentBlockStop(jsonChunk);
                }
            }

            private void handleTextDelta(String jsonChunk, StreamingChatResponseHandler handler) {
                String textDelta = extractTextDelta(jsonChunk);
                if (textDelta != null && !textDelta.isEmpty()) {
                    currentText.append(textDelta);
                    try {
                        handler.onPartialResponse(textDelta);
                    } catch (Exception userException) {
                        handler.onError(userException);
                    }
                }
            }

            private String extractTextDelta(String jsonChunk) {
                try {
                    Map<String, Object> rootNode = VertexAiAnthropicJsonUtils.fromJson(jsonChunk, Map.class);

                    if (rootNode.get("delta") instanceof Map<?, ?> deltaNode
                            && deltaNode.get("text") instanceof String text) {
                        return text;
                    }
                } catch (Exception e) {
                    logger.warn("Failed to extract text delta from chunk: {}", jsonChunk, e);
                }
                return null;
            }

            private void handleToolCallStart(String jsonChunk) {
                if (Boolean.TRUE.equals(logResponses)) {
                    logger.debug("Tool call started in chunk: {}", jsonChunk);
                }
            }

            private void handleContentBlockStop(String jsonChunk) {
                if (Boolean.TRUE.equals(logResponses)) {
                    logger.debug("Content block stopped in chunk: {}", jsonChunk);
                }
            }

            private void sendCompleteToolCalls(StreamingChatResponseHandler handler) {
                if (!toolCalls.isEmpty()) {
                    for (int i = 0; i < toolCalls.size(); i++) {
                        dev.langchain4j.agent.tool.ToolExecutionRequest toolRequest = toolCalls.get(i);
                        dev.langchain4j.model.chat.response.CompleteToolCall completeToolCall =
                                new dev.langchain4j.model.chat.response.CompleteToolCall(i, toolRequest);
                        logger.debug("Calling onCompleteToolCall for index {}: {}", i, toolRequest);
                        handler.onCompleteToolCall(completeToolCall);
                    }
                }
            }

            private void sendCompleteResponse(StreamingChatResponseHandler handler) {
                if (fullResponse != null) {
                    sendMappedResponse(handler);
                } else {
                    sendFallbackResponse(handler);
                }
            }

            private void sendMappedResponse(StreamingChatResponseHandler handler) {
                ChatResponse chatResponse = AnthropicResponseMapper.toChatResponse(fullResponse, returnThinking);
                logger.debug(
                        "ChatResponse from mapper: toolExecutionRequests.size()={}",
                        chatResponse.aiMessage().toolExecutionRequests().size());
                logger.debug(
                        "About to call onCompleteResponse with: {}",
                        chatResponse.aiMessage().toolExecutionRequests());
                handler.onCompleteResponse(chatResponse);
            }

            private void sendFallbackResponse(StreamingChatResponseHandler handler) {
                AiMessage.Builder aiMessageBuilder = AiMessage.builder().text(currentText.toString());
                if (!toolCalls.isEmpty()) {
                    aiMessageBuilder.toolExecutionRequests(toolCalls);
                }

                ChatResponse fallbackResponse = ChatResponse.builder()
                        .aiMessage(aiMessageBuilder.build())
                        .tokenUsage(new TokenUsage(currentText.length() / 4, currentText.length() / 4))
                        .finishReason(dev.langchain4j.model.output.FinishReason.STOP)
                        .build();

                handler.onCompleteResponse(fallbackResponse);
            }
        };
    }

    @Override
    public List<ChatModelListener> listeners() {
        return listeners;
    }

    @Override
    public ModelProvider provider() {
        return GOOGLE_VERTEX_AI_ANTHROPIC;
    }

    @Override
    public void close() throws IOException {
        if (client != null) {
            client.close();
        }
    }

    public static VertexAiAnthropicStreamingChatModelBuilder builder() {
        return new VertexAiAnthropicStreamingChatModelBuilder();
    }

    public static class VertexAiAnthropicStreamingChatModelBuilder {
        private String project;
        private String location;
        private ChatRequestParameters defaultRequestParameters;
        private String modelName;
        private Integer maxTokens;
        private Double temperature;
        private Double topP;
        private Integer topK;
        private List<String> stopSequences;
        private Boolean logRequests;
        private Boolean logResponses;
        private Boolean enablePromptCaching;
        private String thinkingType;
        private Integer thinkingBudgetTokens;
        private String thinkingDisplay;
        private String effort;
        private Boolean returnThinking;
        private Boolean sendThinking;
        private List<ChatModelListener> listeners;
        private GoogleCredentials credentials;

        public VertexAiAnthropicStreamingChatModelBuilder project(String project) {
            this.project = project;
            return this;
        }

        public VertexAiAnthropicStreamingChatModelBuilder location(String location) {
            this.location = location;
            return this;
        }

        /**
         * Sets default common {@link ChatRequestParameters}.
         * <br>
         * When a parameter is set via both an individual builder method (e.g., {@link #modelName(String)})
         * and {@link ChatRequestParameters}, the individual builder method takes precedence.
         *
         * @param parameters default common {@link ChatRequestParameters}
         * @return this builder
         */
        public VertexAiAnthropicStreamingChatModelBuilder defaultRequestParameters(ChatRequestParameters parameters) {
            this.defaultRequestParameters = parameters;
            return this;
        }

        public VertexAiAnthropicStreamingChatModelBuilder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }

        public VertexAiAnthropicStreamingChatModelBuilder maxTokens(Integer maxTokens) {
            this.maxTokens = maxTokens;
            return this;
        }

        public VertexAiAnthropicStreamingChatModelBuilder temperature(Double temperature) {
            this.temperature = temperature;
            return this;
        }

        public VertexAiAnthropicStreamingChatModelBuilder topP(Double topP) {
            this.topP = topP;
            return this;
        }

        public VertexAiAnthropicStreamingChatModelBuilder topK(Integer topK) {
            this.topK = topK;
            return this;
        }

        public VertexAiAnthropicStreamingChatModelBuilder stopSequences(List<String> stopSequences) {
            this.stopSequences = stopSequences;
            return this;
        }

        public VertexAiAnthropicStreamingChatModelBuilder logRequests(Boolean logRequests) {
            this.logRequests = logRequests;
            return this;
        }

        public VertexAiAnthropicStreamingChatModelBuilder logResponses(Boolean logResponses) {
            this.logResponses = logResponses;
            return this;
        }

        public VertexAiAnthropicStreamingChatModelBuilder listeners(List<ChatModelListener> listeners) {
            this.listeners = listeners;
            return this;
        }

        /**
         * Enables prompt caching for Claude models. When enabled, the model will automatically
         * cache prompts to reduce latency and costs for repeated similar requests.
         * Only supported by Claude models that support prompt caching.
         *
         * @param enablePromptCaching whether to enable prompt caching
         * @return this builder
         */
        public VertexAiAnthropicStreamingChatModelBuilder enablePromptCaching(Boolean enablePromptCaching) {
            this.enablePromptCaching = enablePromptCaching;
            return this;
        }

        /**
         * Sets the {@code type} of the <a href="https://platform.claude.com/docs/en/build-with-claude/extended-thinking">thinking</a>
         * request parameter, for example {@code "adaptive"}, {@code "disabled"} or {@code "enabled"}.
         * <p>
         * When neither this nor {@link #thinkingBudgetTokens(Integer)} is set, no {@code thinking} parameter is sent
         * and the model uses its default. The value is sent as is; which types are accepted depends on the model.
         *
         * @see #thinkingBudgetTokens(Integer)
         * @see #thinkingDisplay(String)
         * @see #effort(String)
         */
        public VertexAiAnthropicStreamingChatModelBuilder thinkingType(String thinkingType) {
            this.thinkingType = thinkingType;
            return this;
        }

        /**
         * Sets the {@code budget_tokens} of the thinking request parameter. Used with thinking type {@code "enabled"},
         * which only older models accept; current models use {@code "adaptive"} thinking together with
         * {@link #effort(String)} instead.
         *
         * @see #thinkingType(String)
         */
        public VertexAiAnthropicStreamingChatModelBuilder thinkingBudgetTokens(Integer thinkingBudgetTokens) {
            this.thinkingBudgetTokens = thinkingBudgetTokens;
            return this;
        }

        /**
         * Controls whether the API returns readable thinking text next to the thinking signature.
         * <p>
         * Valid values:
         * <ul>
         *     <li>{@code "summarized"}: thinking blocks contain a readable summary of the reasoning.</li>
         *     <li>{@code "omitted"}: thinking blocks contain an empty thinking text,
         *     only the encrypted signature is returned.</li>
         * </ul>
         * When this is not set, the API picks a default that depends on the model:
         * recent Claude models default to {@code "omitted"}, older ones to {@code "summarized"}.
         * Set it to {@code "summarized"} whenever the thinking text itself is needed,
         * for example in order to show it to the end user.
         * Only sent together with {@link #thinkingType(String)} or {@link #thinkingBudgetTokens(Integer)}.
         * <p>
         * The model thinks and is billed the same way in both cases;
         * only the visibility of the thinking text changes.
         *
         * @see #thinkingType(String)
         * @see #returnThinking(Boolean)
         */
        public VertexAiAnthropicStreamingChatModelBuilder thinkingDisplay(String thinkingDisplay) {
            this.thinkingDisplay = thinkingDisplay;
            return this;
        }

        /**
         * Sets the <a href="https://platform.claude.com/docs/en/build-with-claude/effort">effort</a>
         * ({@code output_config.effort}), for example {@code "low"}, {@code "medium"}, {@code "high"},
         * {@code "xhigh"} or {@code "max"}. When not set, the model uses its default.
         * The value is sent as is; which levels are accepted depends on the model.
         *
         * @see #thinkingType(String)
         */
        public VertexAiAnthropicStreamingChatModelBuilder effort(String effort) {
            this.effort = effort;
            return this;
        }

        /**
         * Controls whether to return thinking/reasoning text (if available) inside {@link dev.langchain4j.data.message.AiMessage#thinking()}.
         * Please note that this does not enable thinking/reasoning for the LLM;
         * it only controls whether to parse the {@code thinking} field from the API response
         * and return it inside the {@link dev.langchain4j.data.message.AiMessage}.
         * <p>
         * Disabled by default.
         * If enabled, the thinking text will be stored within the {@code AiMessage} and may be persisted.
         * If enabled, thinking signatures will also be stored and returned inside the
         * {@link dev.langchain4j.data.message.AiMessage#attributes()}.
         * <p>
         * For the streaming model, the thinking text is also passed to
         * {@link dev.langchain4j.model.chat.response.StreamingChatResponseHandler#onPartialThinking}.
         * <p>
         * Please note that {@code AiMessage#thinking()} stays empty when the API returns no thinking text,
         * which is the default for recent Claude models. See {@link #thinkingDisplay(String)}.
         * <p>
         * When thinking is used together with tools, enable this, so that the thinking blocks can be sent back
         * in the follow-up requests (see {@link #sendThinking(Boolean)}), as the API requires.
         *
         * @see #thinkingType(String)
         * @see #thinkingBudgetTokens(Integer)
         * @see #thinkingDisplay(String)
         * @see #sendThinking(Boolean)
         */
        public VertexAiAnthropicStreamingChatModelBuilder returnThinking(Boolean returnThinking) {
            this.returnThinking = returnThinking;
            return this;
        }

        /**
         * Controls whether to send thinking/reasoning text to the LLM in follow-up requests.
         * <p>
         * Enabled by default.
         * If enabled, the contents of {@link dev.langchain4j.data.message.AiMessage#thinking()} will be sent in the API request.
         * If enabled, thinking signatures (inside the {@link dev.langchain4j.data.message.AiMessage#attributes()}) will also be sent.
         *
         * @see #thinkingType(String)
         * @see #thinkingBudgetTokens(Integer)
         * @see #returnThinking(Boolean)
         */
        public VertexAiAnthropicStreamingChatModelBuilder sendThinking(Boolean sendThinking) {
            this.sendThinking = sendThinking;
            return this;
        }

        /**
         * Sets the Google credentials to use for authentication.
         * If not provided, the client will use Application Default Credentials.
         *
         * @param credentials the Google credentials to use
         * @return this builder
         */
        public VertexAiAnthropicStreamingChatModelBuilder credentials(GoogleCredentials credentials) {
            this.credentials = credentials;
            return this;
        }

        public VertexAiAnthropicStreamingChatModel build() {
            return new VertexAiAnthropicStreamingChatModel(this);
        }
    }
}
