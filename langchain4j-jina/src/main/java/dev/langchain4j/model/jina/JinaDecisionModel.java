package dev.langchain4j.model.jina;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.RetryUtils.withRetryMappingExceptions;
import static dev.langchain4j.internal.RetryUtils.withRetryMappingExceptionsAsync;
import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.SecretMasking.withoutCredentials;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static java.time.Duration.ofSeconds;

import dev.langchain4j.Experimental;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.listener.DecisionModelListener;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.DecisionRequestParameters;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.model.jina.internal.api.JinaDecisionRequest;
import dev.langchain4j.model.jina.internal.client.JinaClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * A {@link DecisionModel} that uses the <a href="https://jina.ai/decision/">Jina Decisions API</a>
 * ({@code POST /v1/decisions}), which serves decision models such as {@code jina-decision-v1}.
 * <pre>{@code
 * DecisionModel decisionModel = JinaDecisionModel.builder()
 *         .apiKey(System.getenv("JINA_API_KEY"))
 *         .modelName("jina-decision-v1")
 *         .build();
 * }</pre>
 * The input can be text, named fields (sent as a JSON object), a list of text contents, or a conversation (sent as a
 * JSON transcript, {@code {"messages": [...]}}). The Jina Decisions API reads text only: an input that contains an
 * image or another kind of content throws an {@link UnsupportedFeatureException} before
 * anything is sent.
 *
 * @since 1.26.0
 */
@Experimental
public class JinaDecisionModel implements DecisionModel {

    private static final String DEFAULT_BASE_URL = "https://api.jina.ai/v1/";

    private final JinaClient client;
    private final Integer maxRetries;
    private final JinaDecisionRequestParameters defaultRequestParameters;
    private final List<DecisionModelListener> listeners;

    public JinaDecisionModel(JinaDecisionModelBuilder builder) {
        this.client = JinaClient.builder()
                .httpClientBuilder(builder.httpClientBuilder)
                .baseUrl(ensureNotBlank(getOrDefault(builder.baseUrl, DEFAULT_BASE_URL), "baseUrl"))
                .apiKey(ensureNotBlank(builder.apiKey, "apiKey"))
                .timeout(getOrDefault(builder.timeout, ofSeconds(60)))
                .logRequests(getOrDefault(builder.logRequests, false))
                .logResponses(getOrDefault(builder.logResponses, false))
                .logger(builder.logger)
                .customHeaders(builder.customHeadersSupplier)
                .build();
        this.maxRetries = getOrDefault(builder.maxRetries, 2);
        this.defaultRequestParameters = JinaDecisionRequestParameters.builder()
                .overrideWith(builder.defaultRequestParameters)
                .overrideWith(JinaDecisionRequestParameters.builder()
                        .modelName(builder.modelName)
                        .customParameters(builder.customParameters)
                        .build())
                .build();
        if (isNullOrBlank(defaultRequestParameters.modelName())) {
            throw new IllegalArgumentException("The model name must be set with "
                    + "JinaDecisionModel.builder().modelName(...), or in the "
                    + "JinaDecisionModel.builder().defaultRequestParameters(...)");
        }
        this.listeners = copy(builder.listeners);
    }

    public static JinaDecisionModelBuilder builder() {
        return new JinaDecisionModelBuilder();
    }

    @Override
    public DecisionResponse doDecide(DecisionRequest request) {
        JinaDecisionRequest jinaRequest = JinaDecisionMapper.toJinaRequest(request);
        SuccessfulHttpResponse httpResponse =
                withRetryMappingExceptions(() -> client.decide(jinaRequest), maxRetries);
        return JinaDecisionMapper.toDecisionResponse(httpResponse, request);
    }

    @Override
    public CompletableFuture<DecisionResponse> doDecideAsync(DecisionRequest request) {
        return failOnThrow(() -> {
            JinaDecisionRequest jinaRequest = JinaDecisionMapper.toJinaRequest(request);
            CompletableFuture<SuccessfulHttpResponse> httpFuture =
                    withRetryMappingExceptionsAsync(() -> client.decideAsync(jinaRequest), maxRetries);
            CompletableFuture<DecisionResponse> result =
                    httpFuture.thenApply(httpResponse -> JinaDecisionMapper.toDecisionResponse(httpResponse, request));
            propagateCancellation(result, httpFuture);
            return result;
        });
    }

    @Override
    public JinaDecisionRequestParameters defaultRequestParameters() {
        return defaultRequestParameters;
    }

    @Override
    public List<DecisionModelListener> listeners() {
        return listeners;
    }

    @Override
    public ModelProvider provider() {
        return ModelProvider.JINA;
    }

    public static class JinaDecisionModelBuilder {

        private @Nullable String baseUrl;
        private @Nullable String apiKey;
        private @Nullable String modelName;
        private @Nullable Duration timeout;
        private @Nullable Integer maxRetries;
        private @Nullable Boolean logRequests;
        private @Nullable Boolean logResponses;
        private @Nullable Logger logger;
        private @Nullable HttpClientBuilder httpClientBuilder;
        private @Nullable Supplier<Map<String, String>> customHeadersSupplier;
        private @Nullable Map<String, Object> customParameters;
        private @Nullable DecisionRequestParameters defaultRequestParameters;
        private @Nullable List<DecisionModelListener> listeners;

        JinaDecisionModelBuilder() {}

        /**
         * The base URL of the Jina API. Requests are sent to the base URL followed by {@code decisions}. When not set
         * ({@code null}), {@code https://api.jina.ai/v1/} is used.
         */
        public JinaDecisionModelBuilder baseUrl(@Nullable String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /**
         * The Jina API key, created in the <a href="https://jina.ai/api-dashboard/">Jina dashboard</a>. Mandatory.
         */
        public JinaDecisionModelBuilder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /**
         * The model to use, for example {@code jina-decision-v1}. Mandatory, unless it is set in the
         * {@link #defaultRequestParameters(DecisionRequestParameters) default request parameters}. A request can use
         * another model with {@code DecisionRequestParameters.builder().modelName(...)}.
         */
        public JinaDecisionModelBuilder modelName(@Nullable String modelName) {
            this.modelName = modelName;
            return this;
        }

        /**
         * The connect and read timeout of each HTTP call. When not set ({@code null}), 60 seconds.
         */
        public JinaDecisionModelBuilder timeout(@Nullable Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        /**
         * The number of retries after the first attempt, for transient errors such as timeouts, rate limits and
         * server errors. When not set ({@code null}), 2.
         */
        public JinaDecisionModelBuilder maxRetries(@Nullable Integer maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        /**
         * Whether to log the requests. The logged requests contain the input and the questions, which can be
         * personal data; the API key is masked. When not set ({@code null}), {@code false}.
         */
        public JinaDecisionModelBuilder logRequests(@Nullable Boolean logRequests) {
            this.logRequests = logRequests;
            return this;
        }

        /**
         * Whether to log the responses. The logged responses contain the answers, which can be personal data. When
         * not set ({@code null}), {@code false}.
         */
        public JinaDecisionModelBuilder logResponses(@Nullable Boolean logResponses) {
            this.logResponses = logResponses;
            return this;
        }

        /**
         * The {@link Logger} for the requests and responses, instead of the default one. When not set
         * ({@code null}), the default one is used.
         */
        public JinaDecisionModelBuilder logger(@Nullable Logger logger) {
            this.logger = logger;
            return this;
        }

        /**
         * A custom HTTP client builder, for example to set a proxy. When not set ({@code null}), the HTTP client found
         * on the classpath is used.
         */
        public JinaDecisionModelBuilder httpClientBuilder(@Nullable HttpClientBuilder httpClientBuilder) {
            this.httpClientBuilder = httpClientBuilder;
            return this;
        }

        /**
         * HTTP headers added to every request. The map is copied: later changes to it have no effect. When not set
         * ({@code null}), no custom headers are added.
         */
        public JinaDecisionModelBuilder customHeaders(@Nullable Map<String, String> customHeaders) {
            Map<String, String> headers = copy(customHeaders);
            return customHeaders(() -> headers);
        }

        /**
         * HTTP headers added to every request, read for each request, for example for a token that changes. When
         * not set ({@code null}), no custom headers are added.
         */
        public JinaDecisionModelBuilder customHeaders(@Nullable Supplier<Map<String, String>> customHeadersSupplier) {
            this.customHeadersSupplier = customHeadersSupplier;
            return this;
        }

        /**
         * Custom parameters added at the top level of the JSON body of every request, for example to use a feature of
         * the Jina Decisions API that this class does not support yet. A custom parameter with the same name as a
         * parameter set by this class ({@code model}, {@code state} or {@code questions}) replaces it. They can be
         * replaced for a single request with {@link JinaDecisionRequestParameters.Builder#customParameters(Map)}.
         * When not set ({@code null}) or empty, the custom parameters of the
         * {@link #defaultRequestParameters(DecisionRequestParameters) default request parameters} are used, if any.
         */
        public JinaDecisionModelBuilder customParameters(@Nullable Map<String, Object> customParameters) {
            this.customParameters = customParameters;
            return this;
        }

        /**
         * The parameters applied to every request, unless the request sets its own: either
         * {@link JinaDecisionRequestParameters} or {@code DecisionRequestParameters.builder()}. Parameters made for
         * another decision model fail with an {@link IllegalArgumentException}. {@link #modelName(String)}, if set, and
         * {@link #customParameters(Map)}, if not empty, replace the ones set here. When not set ({@code null}), there are
         * no default parameters.
         */
        public JinaDecisionModelBuilder defaultRequestParameters(
                @Nullable DecisionRequestParameters defaultRequestParameters) {
            this.defaultRequestParameters = defaultRequestParameters;
            return this;
        }

        /**
         * The listeners notified of every request, response and error, for example for observability. When not set
         * ({@code null}), there are none.
         */
        public JinaDecisionModelBuilder listeners(@Nullable List<DecisionModelListener> listeners) {
            this.listeners = listeners;
            return this;
        }

        public JinaDecisionModelBuilder listeners(DecisionModelListener... listeners) {
            return listeners(List.of(listeners));
        }

        public JinaDecisionModel build() {
            return new JinaDecisionModel(this);
        }

        @Override
        public String toString() {
            return "JinaDecisionModel.JinaDecisionModelBuilder(baseUrl=" + withoutCredentials(baseUrl) + ", apiKey="
                    + (apiKey == null ? null : "********") + ", modelName=" + modelName + ", timeout=" + timeout
                    + ", maxRetries=" + maxRetries + ", logRequests=" + logRequests + ", logResponses=" + logResponses
                    + ")";
        }
    }
}
