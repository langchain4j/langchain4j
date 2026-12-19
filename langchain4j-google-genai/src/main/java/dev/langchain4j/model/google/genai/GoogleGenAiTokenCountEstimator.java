package dev.langchain4j.model.google.genai;

import static dev.langchain4j.internal.RetryUtils.withRetryMappingExceptions;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.model.google.genai.GoogleGenAiClientFactory.DEFAULT_TIMEOUT;
import static dev.langchain4j.model.google.genai.GoogleGenAiClientFactory.NO_SDK_RETRIES;
import static java.util.Collections.singletonList;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.genai.Client;
import com.google.genai.types.Content;
import com.google.genai.types.CountTokensConfig;
import com.google.genai.types.CountTokensResponse;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.TokenCountEstimator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

public class GoogleGenAiTokenCountEstimator implements TokenCountEstimator {

    private final Client client;
    private final String modelName;
    private final Integer maxRetries;

    private GoogleGenAiTokenCountEstimator(Builder builder) {
        this.client = builder.client != null
                ? builder.client
                : GoogleGenAiClientFactory.createClient(
                        builder.apiKey,
                        builder.googleCredentials,
                        builder.projectId,
                        builder.location,
                        getOrDefault(builder.timeout, DEFAULT_TIMEOUT),
                        builder.customHeaders,
                        builder.apiEndpoint,
                        builder.apiVersion,
                        NO_SDK_RETRIES);
        this.modelName = ensureNotBlank(builder.modelName, "modelName");
        this.maxRetries = getOrDefault(builder.maxRetries, 3);
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public int estimateTokenCountInText(String text) {
        return estimateTokenCountInMessages(singletonList(UserMessage.from(text)));
    }

    @Override
    public int estimateTokenCountInMessage(ChatMessage message) {
        return estimateTokenCountInMessages(singletonList(message));
    }

    @Override
    public int estimateTokenCountInMessages(Iterable<ChatMessage> messages) {
        List<ChatMessage> allMessages = new LinkedList<>();
        messages.forEach(allMessages::add);

        List<Content> contents = GoogleGenAiContentMapper.toContents(allMessages);
        Content systemInstruction = GoogleGenAiContentMapper.toSystemInstruction(allMessages);

        if (systemInstruction != null) {
            // The Java SDK currently throws an exception if `systemInstruction` is passed to CountTokensConfig.
            // As a workaround, we simply append the system instruction as a standard Content block to approximate
            // tokens.
            List<Content> merged = new ArrayList<>();
            merged.add(systemInstruction);
            merged.addAll(contents);
            contents = merged;
        }

        if (contents.isEmpty()) {
            return 0;
        }

        return estimateTokenCount(contents, null);
    }

    public int estimateTokenCountInToolExecutionRequests(Iterable<ToolExecutionRequest> toolExecutionRequests) {
        List<ToolExecutionRequest> allToolRequests = new LinkedList<>();
        toolExecutionRequests.forEach(allToolRequests::add);

        return estimateTokenCountInMessage(AiMessage.from(allToolRequests));
    }

    public int estimateTokenCountInToolSpecifications(Iterable<ToolSpecification> toolSpecifications) {
        List<FunctionDeclaration> functionDeclarations = new ArrayList<>();
        for (ToolSpecification toolSpec : toolSpecifications) {
            functionDeclarations.add(GoogleGenAiToolMapper.convertToGoogleFunction(toolSpec));
        }

        Tool tool = Tool.builder().functionDeclarations(functionDeclarations).build();

        // The Java SDK currently throws an exception if `tools` are passed to CountTokensConfig.
        // As a workaround, we serialize the tool declarations to a string and count the text tokens.
        String toolJson = tool.toJson();
        return estimateTokenCountInText(toolJson);
    }

    private int estimateTokenCount(List<Content> contents, CountTokensConfig config) {
        CountTokensResponse response = withRetryMappingExceptions(
                () -> client.models.countTokens(modelName, contents, config),
                maxRetries,
                GoogleGenAiExceptionMapper.INSTANCE);
        return response.totalTokens().orElse(0);
    }

    public static class Builder {
        private Client client;
        private String apiKey;
        private GoogleCredentials googleCredentials;
        private String projectId;
        private String location;
        private Duration timeout;
        private String modelName;
        private Integer maxRetries;
        private Boolean logRequests;
        private Boolean logResponses;
        private String apiEndpoint;
        private @Nullable String apiVersion;
        private Map<String, String> customHeaders;

        /**
         * Uses the supplied client as configured, including its SDK retry policy.
         * SDK retries can run in addition to {@link #maxRetries(Integer)}. Disable retries in the
         * client's {@code HttpRetryOptions}, or set {@code maxRetries(0)} here, to use only one retry policy.
         */
        public Builder client(Client client) {
            this.client = client;
            return this;
        }

        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public Builder googleCredentials(GoogleCredentials googleCredentials) {
            this.googleCredentials = googleCredentials;
            return this;
        }

        public Builder projectId(String projectId) {
            this.projectId = projectId;
            return this;
        }

        public Builder location(String location) {
            this.location = location;
            return this;
        }

        /**
         * Sets the timeout of each HTTP request to the Google GenAI API.
         * It limits the whole request: connecting, waiting for the server and receiving the response.
         * A request that times out is retried (see {@link #maxRetries(Integer)}), and each retry gets the full timeout.
         * Defaults to 20 minutes.
         * Ignored when {@link #client(Client)} is set.
         *
         * @param timeout the timeout
         * @return {@code this}
         */
        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public Builder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }

        /**
         * Sets the maximum number of retries of an SDK operation on transient errors.
         * The default is {@code 3}; {@code 0} disables framework retries.
         * SDK retries are disabled on clients created by this builder, so an operation is attempted
         * at most {@code maxRetries + 1} times. A client supplied via {@link #client(Client)} retains
         * its own retry policy, which can add attempts.
         */
        public Builder maxRetries(Integer maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public Builder logRequests(Boolean logRequests) {
            this.logRequests = logRequests;
            return this;
        }

        public Builder logResponses(Boolean logResponses) {
            this.logResponses = logResponses;
            return this;
        }

        public Builder apiEndpoint(String apiEndpoint) {
            this.apiEndpoint = apiEndpoint;
            return this;
        }

        /**
         * The version of the API to call, for example {@code v1beta} or {@code v1}. When not set ({@code null}), the
         * version set in the {@code GOOGLE_GENAI_API_VERSION} environment variable is used, otherwise {@code v1beta}
         * on the Gemini Developer API and the default of the Google GenAI SDK on Vertex AI. Ignored when a client is
         * set with {@code client(...)}.
         */
        public Builder apiVersion(@Nullable String apiVersion) {
            this.apiVersion = apiVersion;
            return this;
        }

        public Builder customHeaders(Map<String, String> customHeaders) {
            this.customHeaders = customHeaders;
            return this;
        }

        public GoogleGenAiTokenCountEstimator build() {
            return new GoogleGenAiTokenCountEstimator(this);
        }
    }
}
