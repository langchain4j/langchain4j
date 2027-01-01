package dev.langchain4j.model.azure;

import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onCompleteResponse;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onCompleteToolCall;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onPartialResponse;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onPartialToolCall;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.withLoggingExceptions;
import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.copyIfNotNull;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNotNullOrBlank;
import static dev.langchain4j.internal.Utils.isNotNullOrEmpty;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.model.ModelProvider.AZURE_OPEN_AI;
import static dev.langchain4j.model.azure.InternalAzureOpenAiHelper.setupAsyncClient;
import static dev.langchain4j.model.azure.InternalAzureOpenAiHelper.toAzureOpenAiResponseFormat;
import static dev.langchain4j.model.azure.InternalAzureOpenAiHelper.toOpenAiMessages;
import static dev.langchain4j.model.azure.InternalAzureOpenAiHelper.toToolChoice;
import static dev.langchain4j.model.azure.InternalAzureOpenAiHelper.toToolDefinitions;
import static dev.langchain4j.model.azure.InternalAzureOpenAiHelper.validate;
import static dev.langchain4j.spi.ServiceHelper.loadFactories;
import static java.util.Arrays.asList;

import com.azure.ai.openai.OpenAIAsyncClient;
import com.azure.ai.openai.implementation.accesshelpers.ChatCompletionsOptionsAccessHelper;
import com.azure.ai.openai.models.AzureChatEnhancementConfiguration;
import com.azure.ai.openai.models.AzureChatExtensionConfiguration;
import com.azure.ai.openai.models.ChatChoice;
import com.azure.ai.openai.models.ChatCompletionStreamOptions;
import com.azure.ai.openai.models.ChatCompletions;
import com.azure.ai.openai.models.ChatCompletionsFunctionToolCall;
import com.azure.ai.openai.models.ChatCompletionsOptions;
import com.azure.ai.openai.models.ChatCompletionsToolCall;
import com.azure.ai.openai.models.ChatResponseMessage;
import com.azure.ai.openai.models.ReasoningEffortValue;
import com.azure.core.credential.KeyCredential;
import com.azure.core.credential.TokenCredential;
import com.azure.core.http.HttpClientProvider;
import com.azure.core.http.ProxyOptions;
import com.azure.core.http.policy.RetryOptions;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.internal.ToolCallBuilder;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.azure.spi.AzureOpenAiStreamingChatModelBuilderFactory;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.DefaultChatRequestParameters;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.model.output.Response;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;

/**
 * Represents an OpenAI language model, hosted on Azure, that has a chat completion interface, such as gpt-3.5-turbo.
 * The model's response is streamed token by token and should be handled with {@link StreamingResponseHandler}.
 * <p>
 * Mandatory parameters for initialization are: endpoint and apikey (or an alternate authentication method, see below for more information).
 * Optionally you can set serviceVersion (if not, the latest version is used) and deploymentName (if not, a default name is used).
 * You can also provide your own {@link OpenAIAsyncClient} instance, if you need more flexibility.
 * <p>
 * There are 3 authentication methods:
 * <p>
 * 1. Azure OpenAI API Key Authentication: this is the most common method, using an Azure OpenAI API key.
 * You need to provide the OpenAI API Key as a parameter, using the apiKey() method in the Builder, or the apiKey parameter in the constructor:
 * For example, you would use `builder.apiKey("{key}")`.
 * <p>
 * 2. non-Azure OpenAI API Key Authentication: this method allows you to use the OpenAI service, instead of Azure OpenAI.
 * You can use the nonAzureApiKey() method in the Builder, which will also automatically set the endpoint to "https://api.openai.com/v1".
 * For example, you would use `builder.nonAzureApiKey("{key}")`.
 * The constructor requires a KeyCredential instance, which can be created using `new AzureKeyCredential("{key}")`, and doesn't set up the endpoint.
 * <p>
 * 3. Azure OpenAI client with Microsoft Entra ID (formerly Azure Active Directory) credentials.
 * - This requires to add the `com.azure:azure-identity` dependency to your project.
 * - You need to provide a TokenCredential instance, using the tokenCredential() method in the Builder, or the tokenCredential parameter in the constructor.
 * As an example, DefaultAzureCredential can be used to authenticate the client: Set the values of the client ID, tenant ID, and
 * client secret of the AAD application as environment variables: AZURE_CLIENT_ID, AZURE_TENANT_ID, AZURE_CLIENT_SECRET.
 * Then, provide the DefaultAzureCredential instance to the builder: `builder.tokenCredential(new DefaultAzureCredentialBuilder().build())`.
 */
public class AzureOpenAiStreamingChatModel implements StreamingChatModel {

    private final OpenAIAsyncClient client;
    private final ChatRequestParameters defaultRequestParameters;

    private final Map<String, Integer> logitBias;
    private final String user;
    private final List<AzureChatExtensionConfiguration> dataSources;
    private final AzureChatEnhancementConfiguration enhancements;
    private final Long seed;
    private final boolean strictJsonSchema;
    private final Integer maxCompletionTokens;
    private final ReasoningEffortValue reasoningEffort;

    private final List<ChatModelListener> listeners;
    private final Set<Capability> supportedCapabilities;

    public AzureOpenAiStreamingChatModel(Builder builder) {
        if (builder.openAIAsyncClient == null) {
            if (builder.tokenCredential != null) {
                this.client = setupAsyncClient(
                        builder.endpoint,
                        builder.serviceVersion,
                        builder.tokenCredential,
                        builder.timeout,
                        builder.maxRetries,
                        builder.retryOptions,
                        builder.httpClientProvider,
                        builder.proxyOptions,
                        builder.logRequestsAndResponses,
                        builder.userAgentSuffix,
                        builder.customHeaders);
            } else if (builder.keyCredential != null) {
                this.client = setupAsyncClient(
                        builder.endpoint,
                        builder.serviceVersion,
                        builder.keyCredential,
                        builder.timeout,
                        builder.maxRetries,
                        builder.retryOptions,
                        builder.httpClientProvider,
                        builder.proxyOptions,
                        builder.logRequestsAndResponses,
                        builder.userAgentSuffix,
                        builder.customHeaders);
            } else {
                this.client = setupAsyncClient(
                        builder.endpoint,
                        builder.serviceVersion,
                        builder.apiKey,
                        builder.timeout,
                        builder.maxRetries,
                        builder.retryOptions,
                        builder.httpClientProvider,
                        builder.proxyOptions,
                        builder.logRequestsAndResponses,
                        builder.userAgentSuffix,
                        builder.customHeaders);
            }
        } else {
            this.client = ensureNotNull(builder.openAIAsyncClient, "openAIAsyncClient");
        }

        ChatRequestParameters parameters;
        if (builder.defaultRequestParameters != null) {
            validate(builder.defaultRequestParameters);
            parameters = builder.defaultRequestParameters;
        } else {
            parameters = DefaultChatRequestParameters.EMPTY;
        }

        this.defaultRequestParameters = ChatRequestParameters.builder()
                .modelName(getOrDefault(builder.deploymentName, parameters.modelName()))
                .temperature(getOrDefault(builder.temperature, parameters.temperature()))
                .topP(getOrDefault(builder.topP, parameters.topP()))
                .frequencyPenalty(getOrDefault(builder.frequencyPenalty, parameters.frequencyPenalty()))
                .presencePenalty(getOrDefault(builder.presencePenalty, parameters.presencePenalty()))
                .maxOutputTokens(getOrDefault(builder.maxTokens, parameters.maxOutputTokens()))
                .stopSequences(getOrDefault(builder.stop, parameters.stopSequences()))
                .toolSpecifications(parameters.toolSpecifications())
                .toolChoice(parameters.toolChoice())
                .responseFormat(getOrDefault(builder.responseFormat, parameters.responseFormat()))
                .build();

        this.logitBias = copy(builder.logitBias);
        this.user = builder.user;
        this.dataSources = copyIfNotNull(builder.dataSources);
        this.enhancements = builder.enhancements;
        this.seed = builder.seed;
        this.strictJsonSchema = getOrDefault(builder.strictJsonSchema, false);
        this.maxCompletionTokens = builder.maxCompletionTokens;
        this.reasoningEffort = builder.reasoningEffort;

        this.listeners = copy(builder.listeners);
        this.supportedCapabilities = copy(builder.supportedCapabilities);
    }

    @Override
    public ChatRequestParameters defaultRequestParameters() {
        return defaultRequestParameters;
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return supportedCapabilities;
    }

    @Override
    public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
        ChatRequestParameters parameters = request.parameters();
        validate(parameters);

        ChatCompletionsOptions options = new ChatCompletionsOptions(toOpenAiMessages(request.messages()))
                .setModel(parameters.modelName())
                .setTemperature(parameters.temperature())
                .setTopP(parameters.topP())
                .setFrequencyPenalty(parameters.frequencyPenalty())
                .setPresencePenalty(parameters.presencePenalty())
                .setMaxTokens(parameters.maxOutputTokens())
                .setMaxCompletionTokens(maxCompletionTokens)
                .setStop(parameters.stopSequences().isEmpty() ? null : parameters.stopSequences())
                .setResponseFormat(toAzureOpenAiResponseFormat(parameters.responseFormat(), this.strictJsonSchema))
                .setLogitBias(logitBias.isEmpty() ? null : logitBias)
                .setUser(user)
                .setDataSources(dataSources)
                .setEnhancements(enhancements)
                .setSeed(seed)
                .setReasoningEffort(reasoningEffort);

        ChatCompletionStreamOptions streamOptions = new ChatCompletionStreamOptions().setIncludeUsage(true);
        ChatCompletionsOptionsAccessHelper.setStreamOptions(options, streamOptions);

        if (!parameters.toolSpecifications().isEmpty()) {
            options.setTools(toToolDefinitions(parameters.toolSpecifications()));
        }
        if (parameters.toolChoice() != null) {
            options.setToolChoice(toToolChoice(parameters.toolChoice()));
        }

        ToolCallBuilder toolCallBuilder = new ToolCallBuilder(-1);
        AzureOpenAiStreamingResponseBuilder responseBuilder = new AzureOpenAiStreamingResponseBuilder(toolCallBuilder);

        Flux<ChatCompletions> chatCompletionsStream = client.getChatCompletionsStream(parameters.modelName(), options);

        AtomicReference<String> responseId = new AtomicReference<>();
        AtomicReference<String> responseModelName = new AtomicReference<>();

        chatCompletionsStream.subscribe(new BaseSubscriber<>() {

            private final StreamingHandle streamingHandle = new AzureOpenAiStreamingHandle(this);

            @Override
            protected void hookOnNext(ChatCompletions chatCompletion) {
                responseBuilder.append(chatCompletion);
                handle(chatCompletion, toolCallBuilder, handler, streamingHandle);

                if (isNotNullOrBlank(chatCompletion.getId())) {
                    responseId.set(chatCompletion.getId());
                }
                if (isNotNullOrBlank(chatCompletion.getModel())) {
                    responseModelName.set(chatCompletion.getModel());
                }
            }

            @Override
            protected void hookOnError(Throwable error) {
                RuntimeException mappedError = AzureOpenAiExceptionMapper.INSTANCE.mapException(error);
                withLoggingExceptions(() -> handler.onError(mappedError));
            }

            @Override
            protected void hookOnComplete() {
                if (toolCallBuilder.hasRequests()) {
                    onCompleteToolCall(handler, toolCallBuilder.buildAndReset());
                }

                Response<AiMessage> response = responseBuilder.build();

                ChatResponse chatResponse = ChatResponse.builder()
                        .aiMessage(response.content())
                        .metadata(ChatResponseMetadata.builder()
                                .id(responseId.get())
                                .modelName(responseModelName.get())
                                .tokenUsage(response.tokenUsage())
                                .finishReason(response.finishReason())
                                .build())
                        .build();

                onCompleteResponse(handler, chatResponse);
            }
        });
    }

    private static void handle(
            ChatCompletions chatCompletions,
            ToolCallBuilder toolCallBuilder,
            StreamingChatResponseHandler handler,
            StreamingHandle streamingHandle) {
        List<ChatChoice> choices = chatCompletions.getChoices();
        if (isNullOrEmpty(choices)) {
            return;
        }

        ChatResponseMessage delta = choices.get(0).getDelta();
        if (delta == null) {
            return;
        }

        String content = delta.getContent();
        if (!isNullOrEmpty(content)) {
            onPartialResponse(handler, content, streamingHandle);
        }

        List<ChatCompletionsToolCall> toolCalls = delta.getToolCalls();
        if (toolCalls != null) {
            for (ChatCompletionsToolCall toolCall : toolCalls) {
                if (toolCall instanceof ChatCompletionsFunctionToolCall functionToolCall) {

                    int index = toolCallBuilder.index();
                    if (startOfNewToolCall(toolCall)) {
                        if (index > -1) {
                            onCompleteToolCall(handler, toolCallBuilder.buildAndReset());
                        }
                        index++;
                        toolCallBuilder.updateIndex(index);
                    }

                    String id = toolCallBuilder.updateId(toolCall.getId());
                    String name = toolCallBuilder.updateName(
                            functionToolCall.getFunction().getName());

                    String partialArguments = functionToolCall.getFunction().getArguments();
                    if (isNotNullOrEmpty(partialArguments)) {
                        toolCallBuilder.appendArguments(partialArguments);

                        PartialToolCall partialToolRequest = PartialToolCall.builder()
                                .index(index)
                                .id(id)
                                .name(name)
                                .partialArguments(partialArguments)
                                .build();
                        onPartialToolCall(handler, partialToolRequest, streamingHandle);
                    }
                }
            }
        }
    }

    private static boolean startOfNewToolCall(ChatCompletionsToolCall toolCall) {
        return toolCall.getId() != null; // Azure OpenAI includes ID only at the start of a tool call
    }

    @Override
    public List<ChatModelListener> listeners() {
        return listeners;
    }

    @Override
    public ModelProvider provider() {
        return AZURE_OPEN_AI;
    }

    public static Builder builder() {
        for (AzureOpenAiStreamingChatModelBuilderFactory factory :
                loadFactories(AzureOpenAiStreamingChatModelBuilderFactory.class)) {
            return factory.get();
        }
        return new Builder();
    }

    public static class Builder {

        private ChatRequestParameters defaultRequestParameters;

        private String endpoint;
        private String serviceVersion;
        private String apiKey;
        private KeyCredential keyCredential;
        private TokenCredential tokenCredential;
        private HttpClientProvider httpClientProvider;
        private String deploymentName;
        private Integer maxTokens;
        private Integer maxCompletionTokens;
        private Double temperature;
        private Double topP;
        private Map<String, Integer> logitBias;
        private String user;
        private List<String> stop;
        private Double presencePenalty;
        private Double frequencyPenalty;
        private Duration timeout;
        private List<AzureChatExtensionConfiguration> dataSources;
        private AzureChatEnhancementConfiguration enhancements;
        private Long seed;
        private ResponseFormat responseFormat;
        private Boolean strictJsonSchema;
        private Integer maxRetries;
        private RetryOptions retryOptions;
        private ProxyOptions proxyOptions;
        private boolean logRequestsAndResponses;
        private OpenAIAsyncClient openAIAsyncClient;
        private String userAgentSuffix;
        private List<ChatModelListener> listeners;
        private Map<String, String> customHeaders;
        private Set<Capability> supportedCapabilities;
        private ReasoningEffortValue reasoningEffort;

        /**
         * Sets default {@link ChatRequestParameters} that are merged into every request.
         * Individual request parameters take precedence over these defaults.
         *
         * @param parameters the default request parameters
         * @return {@code this}
         */
        public Builder defaultRequestParameters(ChatRequestParameters parameters) {
            this.defaultRequestParameters = parameters;
            return this;
        }

        /**
         * Sets the Azure OpenAI endpoint. This is a mandatory parameter.
         *
         * @param endpoint The Azure OpenAI endpoint in the format: https://{resource}.openai.azure.com/
         * @return builder
         */
        public Builder endpoint(String endpoint) {
            this.endpoint = endpoint;
            return this;
        }

        /**
         * Sets the Azure OpenAI API service version. This is a mandatory parameter.
         *
         * @param serviceVersion The Azure OpenAI API service version in the format: 2023-05-15
         * @return builder
         */
        public Builder serviceVersion(String serviceVersion) {
            this.serviceVersion = serviceVersion;
            return this;
        }

        /**
         * Sets the Azure OpenAI API key.
         *
         * @param apiKey The Azure OpenAI API key.
         * @return builder
         */
        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /**
         * Used to authenticate with the OpenAI service, instead of Azure OpenAI.
         * This automatically sets the endpoint to https://api.openai.com/v1.
         *
         * @param nonAzureApiKey The non-Azure OpenAI API key
         * @return builder
         */
        public Builder nonAzureApiKey(String nonAzureApiKey) {
            this.keyCredential = new KeyCredential(nonAzureApiKey);
            this.endpoint = "https://api.openai.com/v1";
            return this;
        }

        /**
         * Used to authenticate to Azure OpenAI with Azure Active Directory credentials.
         *
         * @param tokenCredential the credentials to authenticate with Azure Active Directory
         * @return builder
         */
        public Builder tokenCredential(TokenCredential tokenCredential) {
            this.tokenCredential = tokenCredential;
            return this;
        }

        /**
         * Sets the {@code HttpClientProvider} to use for creating the HTTP client to communicate with the OpenAI api.
         *
         * @param httpClientProvider The {@code HttpClientProvider} to use
         * @return builder
         */
        public Builder httpClientProvider(HttpClientProvider httpClientProvider) {
            this.httpClientProvider = httpClientProvider;
            return this;
        }

        /**
         * Sets the deployment name in Azure OpenAI. This is a mandatory parameter.
         *
         * @param deploymentName The Deployment name.
         * @return builder
         */
        public Builder deploymentName(String deploymentName) {
            this.deploymentName = deploymentName;
            return this;
        }

        /**
         * Sets the maximum number of tokens to generate in the response.
         * <p>
         * Prefer {@link #maxCompletionTokens(Integer)} for newer models (o-series and later).
         *
         * @param maxTokens the maximum number of output tokens
         * @return {@code this}
         */
        public Builder maxTokens(Integer maxTokens) {
            this.maxTokens = maxTokens;
            return this;
        }

        /**
         * Sets the maximum number of tokens that can be generated for a completion, including visible
         * output tokens and reasoning tokens.
         * <p>
         * Use this instead of {@link #maxTokens(Integer)} for o-series reasoning models.
         *
         * @param maxCompletionTokens the maximum number of completion tokens
         * @return {@code this}
         */
        public Builder maxCompletionTokens(Integer maxCompletionTokens) {
            this.maxCompletionTokens = maxCompletionTokens;
            return this;
        }

        /**
         * Sets the sampling temperature in the range {@code [0.0, 2.0]}.
         * Higher values produce more random output; lower values produce more deterministic output.
         *
         * @param temperature the sampling temperature
         * @return {@code this}
         */
        public Builder temperature(Double temperature) {
            this.temperature = temperature;
            return this;
        }

        /**
         * Sets the nucleus sampling probability (top-p).
         * Only the tokens whose cumulative probability exceeds this threshold are considered.
         *
         * @param topP the nucleus sampling threshold
         * @return {@code this}
         */
        public Builder topP(Double topP) {
            this.topP = topP;
            return this;
        }

        /**
         * Sets the logit bias to adjust the likelihood of specified tokens appearing in the response.
         * Map token IDs (as strings) to bias values in the range {@code [-100, 100]}.
         *
         * @param logitBias a map of token ID to bias value
         * @return {@code this}
         */
        public Builder logitBias(Map<String, Integer> logitBias) {
            this.logitBias = logitBias;
            return this;
        }

        /**
         * Sets a unique identifier representing the end-user, used by OpenAI to monitor and detect abuse.
         *
         * @param user the end-user identifier
         * @return {@code this}
         */
        public Builder user(String user) {
            this.user = user;
            return this;
        }

        /**
         * Sets sequences that, when generated, will cause the model to stop generating further tokens.
         *
         * @param stop the list of stop sequences
         * @return {@code this}
         */
        public Builder stop(List<String> stop) {
            this.stop = stop;
            return this;
        }

        /**
         * Sets the presence penalty in the range {@code [-2.0, 2.0]}.
         * Positive values penalize tokens that have already appeared, increasing the model's
         * likelihood to talk about new topics.
         *
         * @param presencePenalty the presence penalty
         * @return {@code this}
         */
        public Builder presencePenalty(Double presencePenalty) {
            this.presencePenalty = presencePenalty;
            return this;
        }

        /**
         * Sets the frequency penalty in the range {@code [-2.0, 2.0]}.
         * Positive values penalize tokens based on their frequency in the text so far, reducing
         * the model's likelihood to repeat the same words verbatim.
         *
         * @param frequencyPenalty the frequency penalty
         * @return {@code this}
         */
        public Builder frequencyPenalty(Double frequencyPenalty) {
            this.frequencyPenalty = frequencyPenalty;
            return this;
        }

        /**
         * Sets Azure-specific data sources for retrieval-augmented generation (RAG) scenarios,
         * such as Azure Cognitive Search.
         *
         * @param dataSources the list of Azure chat extension configurations
         * @return {@code this}
         */
        public Builder dataSources(List<AzureChatExtensionConfiguration> dataSources) {
            this.dataSources = dataSources;
            return this;
        }

        /**
         * Sets Azure-specific enhancement configuration, such as grounding or OCR options.
         *
         * @param enhancements the Azure chat enhancement configuration
         * @return {@code this}
         */
        public Builder enhancements(AzureChatEnhancementConfiguration enhancements) {
            this.enhancements = enhancements;
            return this;
        }

        /**
         * Sets the random seed for deterministic sampling.
         * Requests with the same seed and parameters should return the same result.
         *
         * @param seed the random seed
         * @return {@code this}
         */
        public Builder seed(Long seed) {
            this.seed = seed;
            return this;
        }

        /**
         * Sets the response format, enabling structured output such as JSON mode or JSON Schema.
         *
         * @param responseFormat the desired response format
         * @return {@code this}
         */
        public Builder responseFormat(ResponseFormat responseFormat) {
            this.responseFormat = responseFormat;
            return this;
        }

        /**
         * Enables strict JSON schema validation for structured outputs.
         * When {@code true}, the model strictly follows the JSON schema defined in the response format.
         *
         * @param strictJsonSchema whether to enable strict JSON schema validation
         * @return {@code this}
         */
        public Builder strictJsonSchema(Boolean strictJsonSchema) {
            this.strictJsonSchema = strictJsonSchema;
            return this;
        }

        /**
         * Sets the HTTP request timeout for calls to the Azure OpenAI API.
         *
         * @param timeout the request timeout
         * @return {@code this}
         */
        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        /**
         * Sets the number of times to retry a request on transient errors.
         * <p>
         * Mutually exclusive with {@link #retryOptions(RetryOptions)}.
         *
         * @param maxRetries the maximum number of retry attempts
         * @return {@code this}
         */
        public Builder maxRetries(Integer maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        /**
         * Sets Azure SDK {@link RetryOptions} for fine-grained retry control.
         * <p>
         * Mutually exclusive with {@link #maxRetries(Integer)}.
         *
         * @param retryOptions the Azure retry options
         * @return {@code this}
         */
        public Builder retryOptions(RetryOptions retryOptions) {
            this.retryOptions = retryOptions;
            return this;
        }

        /**
         * Sets the {@link ProxyOptions} for routing requests through an HTTP proxy.
         *
         * @param proxyOptions the proxy configuration
         * @return {@code this}
         */
        public Builder proxyOptions(ProxyOptions proxyOptions) {
            this.proxyOptions = proxyOptions;
            return this;
        }

        /**
         * Enables logging of HTTP requests and responses.
         *
         * @param logRequestsAndResponses whether to log requests and responses
         * @return {@code this}
         */
        public Builder logRequestsAndResponses(boolean logRequestsAndResponses) {
            this.logRequestsAndResponses = logRequestsAndResponses;
            return this;
        }

        /**
         * Sets the Azure OpenAI client. This is an optional parameter, if you need more flexibility than using the endpoint, serviceVersion, apiKey, deploymentName parameters.
         *
         * @param openAIAsyncClient The Azure OpenAI client.
         * @return builder
         */
        public Builder openAIAsyncClient(OpenAIAsyncClient openAIAsyncClient) {
            this.openAIAsyncClient = openAIAsyncClient;
            return this;
        }

        /**
         * Sets a suffix to append to the default user-agent string sent in HTTP requests.
         *
         * @param userAgentSuffix the user-agent suffix
         * @return {@code this}
         */
        public Builder userAgentSuffix(String userAgentSuffix) {
            this.userAgentSuffix = userAgentSuffix;
            return this;
        }

        /**
         * Sets the list of {@link ChatModelListener}s to be notified on each request and response.
         * Useful for logging, metrics, and observability integrations.
         *
         * @param listeners the chat model listeners
         * @return {@code this}
         */
        public Builder listeners(List<ChatModelListener> listeners) {
            this.listeners = listeners;
            return this;
        }

        /**
         * Sets extra HTTP headers to include in every request to the Azure OpenAI API.
         *
         * @param customHeaders a map of header names to values
         * @return {@code this}
         */
        public Builder customHeaders(Map<String, String> customHeaders) {
            this.customHeaders = customHeaders;
            return this;
        }

        /**
         * Declares the capabilities supported by the model.
         * This influences how LangChain4j generates requests for this model.
         *
         * @param supportedCapabilities the set of capabilities to declare
         * @return {@code this}
         */
        public Builder supportedCapabilities(Set<Capability> supportedCapabilities) {
            this.supportedCapabilities = supportedCapabilities;
            return this;
        }

        /**
         * Declares the capabilities supported by the model.
         *
         * @param supportedCapabilities the capabilities to declare
         * @return {@code this}
         */
        public Builder supportedCapabilities(Capability... supportedCapabilities) {
            return supportedCapabilities(new HashSet<>(asList(supportedCapabilities)));
        }

        /**
         * Sets the reasoning effort for o-series models.
         * Higher effort produces more thorough reasoning at the cost of more tokens and latency.
         * See the <a href="https://learn.microsoft.com/en-us/azure/ai-services/openai/how-to/reasoning">Azure reasoning docs</a>.
         *
         * @param reasoningEffort the reasoning effort value
         * @return {@code this}
         */
        public Builder reasoningEffort(ReasoningEffortValue reasoningEffort) {
            this.reasoningEffort = reasoningEffort;
            return this;
        }

        public AzureOpenAiStreamingChatModel build() {
            return new AzureOpenAiStreamingChatModel(this);
        }
    }
}
