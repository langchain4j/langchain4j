package dev.langchain4j.model.vertexai.anthropic;

import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.model.ModelProvider.GOOGLE_VERTEX_AI_ANTHROPIC;

import com.google.auth.oauth2.GoogleCredentials;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.vertexai.anthropic.internal.ValidationUtils;
import dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicOutputConfig;
import dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicRequest;
import dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicResponse;
import dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicThinking;
import dev.langchain4j.model.vertexai.anthropic.internal.client.VertexAiAnthropicClient;
import dev.langchain4j.model.vertexai.anthropic.internal.mapper.AnthropicRequestMapper;
import dev.langchain4j.model.vertexai.anthropic.internal.mapper.AnthropicResponseMapper;
import java.io.Closeable;
import java.io.IOException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Represents a Google Vertex AI Anthropic language model with a chat completion interface.
 * Supports Claude models through Vertex AI's Model Garden.
 * <br>
 * Please follow these steps before using this model:
 * <br>
 * 1. <a href="https://github.com/googleapis/google-cloud-java?tab=readme-ov-file#local-developmenttesting">Authentication</a>
 * <br>
 * When developing locally, you can use one of:
 * <br>
 * a) <a href="https://github.com/googleapis/google-cloud-java?tab=readme-ov-file#local-developmenttesting">Google Cloud SDK</a>
 * <br>
 * b) <a href="https://github.com/googleapis/google-cloud-java?tab=readme-ov-file#using-a-service-account-recommended">Service account</a>
 * When using service account, ensure that <code>GOOGLE_APPLICATION_CREDENTIALS</code> environment variable points to your JSON service account key.
 * <br>
 * 2. <a href="https://cloud.google.com/vertex-ai/docs/model-garden/explore-models">Enable Vertex AI Model Garden</a>
 * <br>
 * 3. Request access to Claude models in Vertex AI Model Garden
 * <br>
 * 4. Model names must include version suffixes. Try one of these formats:
 * <br>
 * - "claude-3-5-sonnet-v2@20241022" (Claude 3.5 Sonnet v2)
 * - "claude-3-5-haiku@20241022" (Claude 3.5 Haiku)
 * - "claude-3-5-sonnet@20240620" (Claude 3.5 Sonnet)
 * - "claude-3-opus@20240229" (Claude 3 Opus)
 * <br>
 * Note: Model availability depends on your Google Cloud project's access to Anthropic models in Vertex AI Model Garden.
 */
public class VertexAiAnthropicChatModel implements ChatModel, Closeable {

    private static final Logger logger = LoggerFactory.getLogger(VertexAiAnthropicChatModel.class);

    private final VertexAiAnthropicClient client;
    private final String modelName;
    private final Integer maxTokens;
    private final Double temperature;
    private final Double topP;
    private final Integer topK;
    private final List<String> stopSequences;
    private final Boolean logRequests;
    private final Boolean logResponses;
    private final Boolean enablePromptCaching;
    private final AnthropicThinking thinking;
    private final AnthropicOutputConfig outputConfig;
    private final boolean returnThinking;
    private final boolean sendThinking;
    private final List<ChatModelListener> listeners;
    private final String location;

    public VertexAiAnthropicChatModel(VertexAiAnthropicChatModelBuilder builder) {
        this.client = new VertexAiAnthropicClient(
                ensureNotBlank(builder.project, "project"),
                ensureNotBlank(builder.location, "location"),
                ensureNotBlank(builder.modelName, "modelName"),
                builder.credentials);
        this.modelName = builder.modelName;
        this.maxTokens = ValidationUtils.validateMaxTokens(builder.maxTokens);
        this.temperature = ValidationUtils.validateTemperature(builder.temperature);
        this.topP = ValidationUtils.validateTopP(builder.topP);
        this.topK = ValidationUtils.validateTopK(builder.topK);
        this.stopSequences = builder.stopSequences;
        this.logRequests = getOrDefault(builder.logRequests, false);
        this.logResponses = getOrDefault(builder.logResponses, false);
        this.enablePromptCaching = getOrDefault(builder.enablePromptCaching, false);
        this.thinking = AnthropicRequestMapper.toThinking(
                builder.thinkingType, builder.thinkingBudgetTokens, builder.thinkingDisplay);
        this.outputConfig = AnthropicRequestMapper.toOutputConfig(builder.effort);
        this.returnThinking = getOrDefault(builder.returnThinking, false);
        this.sendThinking = getOrDefault(builder.sendThinking, true);
        this.listeners = builder.listeners != null ? List.copyOf(builder.listeners) : List.of();
        this.location = ensureNotBlank(builder.location, "location");
    }

    @Override
    public ChatResponse doChat(ChatRequest chatRequest) {
        ChatRequestParameters parameters = chatRequest.parameters();

        List<ChatMessage> messages = chatRequest.messages();
        List<ToolSpecification> toolSpecifications = parameters.toolSpecifications();

        // Validate that JSON response format with schema is not used (not yet supported)
        if (parameters.responseFormat() != null && parameters.responseFormat().jsonSchema() != null) {
            throw new UnsupportedFeatureException("JSON response format is not supported yet");
        }

        try {
            String requestModelName = getOrDefault(parameters.modelName(), modelName);

            if (logRequests) {
                logger.debug("Base URL: {}", VertexAiAnthropicClient.resolveEndpoint(location));
                logger.debug(
                        "Using model name: {} (from parameters: {}, default: {})",
                        requestModelName,
                        parameters.modelName(),
                        modelName);
            }

            AnthropicRequest anthropicRequest = AnthropicRequestMapper.toRequest(
                    requestModelName,
                    messages,
                    toolSpecifications,
                    parameters.toolChoice(),
                    parameters.maxOutputTokens() != null ? parameters.maxOutputTokens() : maxTokens,
                    temperature,
                    topP,
                    topK,
                    parameters.stopSequences() != null
                                    && !parameters.stopSequences().isEmpty()
                            ? parameters.stopSequences()
                            : stopSequences,
                    enablePromptCaching,
                    thinking,
                    outputConfig,
                    sendThinking);

            if (logRequests) {
                logger.debug("Anthropic request: {}", anthropicRequest);
            }

            AnthropicResponse anthropicResponse = client.generateContent(anthropicRequest, requestModelName);

            if (logResponses) {
                logger.debug("Anthropic response: {}", anthropicResponse);
            }

            return AnthropicResponseMapper.toChatResponse(anthropicResponse, returnThinking);
        } catch (IOException e) {
            throw VertexAiAnthropicExceptionMapper.INSTANCE.mapException(e);
        }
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

    public static VertexAiAnthropicChatModelBuilder builder() {
        return new VertexAiAnthropicChatModelBuilder();
    }

    public static class VertexAiAnthropicChatModelBuilder {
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

        public VertexAiAnthropicChatModelBuilder project(String project) {
            this.project = project;
            return this;
        }

        public VertexAiAnthropicChatModelBuilder location(String location) {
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
        public VertexAiAnthropicChatModelBuilder defaultRequestParameters(ChatRequestParameters parameters) {
            this.defaultRequestParameters = parameters;
            return this;
        }

        public VertexAiAnthropicChatModelBuilder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }

        public VertexAiAnthropicChatModelBuilder maxTokens(Integer maxTokens) {
            this.maxTokens = maxTokens;
            return this;
        }

        public VertexAiAnthropicChatModelBuilder temperature(Double temperature) {
            this.temperature = temperature;
            return this;
        }

        public VertexAiAnthropicChatModelBuilder topP(Double topP) {
            this.topP = topP;
            return this;
        }

        public VertexAiAnthropicChatModelBuilder topK(Integer topK) {
            this.topK = topK;
            return this;
        }

        public VertexAiAnthropicChatModelBuilder stopSequences(List<String> stopSequences) {
            this.stopSequences = stopSequences;
            return this;
        }

        public VertexAiAnthropicChatModelBuilder logRequests(Boolean logRequests) {
            this.logRequests = logRequests;
            return this;
        }

        public VertexAiAnthropicChatModelBuilder logResponses(Boolean logResponses) {
            this.logResponses = logResponses;
            return this;
        }

        public VertexAiAnthropicChatModelBuilder listeners(List<ChatModelListener> listeners) {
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
        public VertexAiAnthropicChatModelBuilder enablePromptCaching(Boolean enablePromptCaching) {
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
        public VertexAiAnthropicChatModelBuilder thinkingType(String thinkingType) {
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
        public VertexAiAnthropicChatModelBuilder thinkingBudgetTokens(Integer thinkingBudgetTokens) {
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
        public VertexAiAnthropicChatModelBuilder thinkingDisplay(String thinkingDisplay) {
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
        public VertexAiAnthropicChatModelBuilder effort(String effort) {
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
        public VertexAiAnthropicChatModelBuilder returnThinking(Boolean returnThinking) {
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
        public VertexAiAnthropicChatModelBuilder sendThinking(Boolean sendThinking) {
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
        public VertexAiAnthropicChatModelBuilder credentials(GoogleCredentials credentials) {
            this.credentials = credentials;
            return this;
        }

        public VertexAiAnthropicChatModel build() {
            return new VertexAiAnthropicChatModel(this);
        }
    }
}
