package dev.langchain4j.model.elasticsearch;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNullOrBlank;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.TransportOptions;
import co.elastic.clients.transport.endpoints.BinaryResponse;
import dev.langchain4j.Experimental;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.VideoContent;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.listener.DecisionModelListener;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.DecisionRequestParameters;
import dev.langchain4j.model.decision.request.YesNoQuestion;
import dev.langchain4j.model.decision.response.DecisionResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * A {@link DecisionModel} backed by the
 * <a href="https://www.elastic.co/docs/api/doc/elasticsearch/operation/operation-inference-decision">decision task of
 * the Elasticsearch inference API</a> ({@code POST _inference/decision/{inference_id}}), sent through the official
 * Elasticsearch Java client. It answers yes/no, choice and scale questions about one input in a single call, with a
 * probability for each answer. The cluster must run Elasticsearch 9.6 or later, for example with the
 * {@code jina-decision-v1} model on the Elastic Inference Service; any 9.x version of the Java client works.
 * <p>
 * The model is chosen when the inference endpoint is created in Elasticsearch, so this class takes the id of that
 * endpoint, not a model name:
 * <pre>{@code
 * ElasticsearchClient client = ElasticsearchClient.of(b -> b
 *         .host(System.getenv("ELASTICSEARCH_URL"))
 *         .apiKey(System.getenv("ELASTICSEARCH_API_KEY")));
 *
 * DecisionModel model = ElasticsearchDecisionModel.builder()
 *         .client(client)
 *         .inferenceId("my-decision-endpoint")
 *         .build();
 * }</pre>
 * The input can be:
 * <ul>
 *     <li>text,</li>
 *     <li>named fields, sent as text: one line per field, with the name of the field and its value as JSON,</li>
 *     <li>exactly one {@link TextContent}, {@link ImageContent}, {@link AudioContent}, {@link VideoContent} or
 *     {@link PdfFileContent}, given as base64 data or as a URL,</li>
 *     <li>a conversation (a list of {@link ChatMessage}s) with text only, sent as a JSON transcript.</li>
 * </ul>
 * Elasticsearch takes a single input per call: a list of several contents, and contents other than text in named
 * fields or in a conversation, fail with an {@link UnsupportedFeatureException} before anything is sent.
 * <p>
 * The decision task does not report token usage.
 * <p>
 * Requests are not retried by this class. To retry failed requests, configure retries on the Elasticsearch client.
 *
 * @since 1.26.0
 */
@Experimental
public class ElasticsearchDecisionModel implements DecisionModel {

    private final ElasticsearchClient client;
    private final ElasticsearchDecisionMapper mapper;
    private final Supplier<Map<String, String>> customHeadersSupplier;
    private final ElasticsearchDecisionRequestParameters defaultRequestParameters;
    private final List<DecisionModelListener> listeners;

    public ElasticsearchDecisionModel(Builder builder) {
        if (builder.client == null) {
            throw new IllegalArgumentException("The Elasticsearch client must be set with "
                    + "ElasticsearchDecisionModel.builder().client(...)");
        }
        if (isNullOrBlank(builder.inferenceId)) {
            throw new IllegalArgumentException("The inference id must be set with "
                    + "ElasticsearchDecisionModel.builder().inferenceId(...): the id of an Elasticsearch inference "
                    + "endpoint with the task type 'decision'");
        }
        this.client = builder.client;
        this.mapper = new ElasticsearchDecisionMapper(
                builder.inferenceId,
                builder.timeout,
                getOrDefault(builder.yesNoInstructions, ElasticsearchDecisionMapper::defaultYesNoInstructions));
        this.customHeadersSupplier = builder.customHeadersSupplier != null ? builder.customHeadersSupplier : Map::of;
        this.defaultRequestParameters = ElasticsearchDecisionRequestParameters.builder()
                .overrideWith(builder.defaultRequestParameters)
                .overrideWith(ElasticsearchDecisionRequestParameters.builder()
                        .customParameters(builder.customParameters)
                        .build())
                .build();
        if (defaultRequestParameters.modelName() != null) {
            throw new IllegalArgumentException(ElasticsearchDecisionMapper.MODEL_NAME_NOT_SUPPORTED);
        }
        this.listeners = copy(builder.listeners);
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public DecisionResponse doDecide(DecisionRequest request) {
        ElasticsearchDecisionCall call = mapper.toCall(request);
        ElasticsearchClient clientWithHeaders = withCustomHeaders();
        return ElasticsearchDecisionExceptionMapper.INSTANCE.withExceptionMapper(() -> {
            BinaryResponse response = clientWithHeaders
                    ._transport()
                    .performRequest(call, ElasticsearchDecisionCall.ENDPOINT, clientWithHeaders._transportOptions());
            return mapper.toDecisionResponse(ElasticsearchDecisionCall.bodyOf(response), request);
        });
    }

    @Override
    public CompletableFuture<DecisionResponse> doDecideAsync(DecisionRequest request) {
        CompletableFuture<BinaryResponse> responseFuture = failOnThrow(() -> {
            ElasticsearchDecisionCall call = mapper.toCall(request);
            ElasticsearchClient clientWithHeaders = withCustomHeaders();
            return clientWithHeaders
                    ._transport()
                    .performRequestAsync(
                            call, ElasticsearchDecisionCall.ENDPOINT, clientWithHeaders._transportOptions());
        });
        CompletableFuture<DecisionResponse> result = responseFuture
                .thenApply(response -> mapper.toDecisionResponse(ElasticsearchDecisionCall.bodyOf(response), request))
                .exceptionallyCompose(error -> CompletableFuture.failedFuture(
                        ElasticsearchDecisionExceptionMapper.INSTANCE.mapException(unwrapCompletionException(error))));
        propagateCancellation(result, responseFuture);
        return result;
    }

    private ElasticsearchClient withCustomHeaders() {
        Map<String, String> customHeaders = customHeadersSupplier.get();
        if (customHeaders == null || customHeaders.isEmpty()) {
            return client;
        }
        return client.withTransportOptions((TransportOptions.Builder options) -> {
            customHeaders.forEach(options::setHeader);
            return options;
        });
    }

    @Override
    public ElasticsearchDecisionRequestParameters defaultRequestParameters() {
        return defaultRequestParameters;
    }

    @Override
    public List<DecisionModelListener> listeners() {
        return listeners;
    }

    @Override
    public ModelProvider provider() {
        return ModelProvider.ELASTIC;
    }

    public static class Builder {

        private @Nullable ElasticsearchClient client;
        private @Nullable String inferenceId;
        private @Nullable Duration timeout;
        private @Nullable Supplier<Map<String, String>> customHeadersSupplier;
        private @Nullable Function<YesNoQuestion, String> yesNoInstructions;
        private @Nullable Map<String, Object> customParameters;
        private @Nullable DecisionRequestParameters defaultRequestParameters;
        private @Nullable List<DecisionModelListener> listeners;

        /**
         * The Elasticsearch client that sends the requests, with the address of the cluster and the credentials.
         * Its settings, such as its retries and its own logging, apply to every request. Mandatory.
         */
        public Builder client(ElasticsearchClient client) {
            this.client = client;
            return this;
        }

        /**
         * The id of the Elasticsearch inference endpoint to call, created with the task type {@code decision}, for
         * example with {@code PUT _inference/decision/my-decision-endpoint}. The endpoint defines the model.
         * Mandatory.
         */
        public Builder inferenceId(String inferenceId) {
            this.inferenceId = inferenceId;
            return this;
        }

        /**
         * How long Elasticsearch waits for the inference to complete, sent as the {@code timeout} parameter of the
         * request. When not set ({@code null}), the default of Elasticsearch applies (30 seconds).
         */
        public Builder timeout(@Nullable Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        /**
         * HTTP headers added to every request. The map is copied: later changes to it have no effect. When not set
         * ({@code null}), no custom headers are added.
         */
        public Builder customHeaders(@Nullable Map<String, String> customHeaders) {
            Map<String, String> headers = customHeaders == null ? null : copy(customHeaders);
            this.customHeadersSupplier = headers == null ? null : () -> headers;
            return this;
        }

        /**
         * HTTP headers added to every request, read for each request, for example for a token that changes. When
         * not set ({@code null}), no custom headers are added.
         */
        public Builder customHeaders(@Nullable Supplier<Map<String, String>> customHeadersSupplier) {
            this.customHeadersSupplier = customHeadersSupplier;
            return this;
        }

        /**
         * Custom parameters added at the top level of the JSON body of every request, for example to use a feature of
         * the decision task that this class does not support yet. A custom parameter with the same name as a
         * parameter set by this class ({@code input} or {@code task_settings}) replaces it. They can be replaced for a
         * single request with {@link ElasticsearchDecisionRequestParameters.Builder#customParameters(Map)}. When not
         * set ({@code null}), no custom parameters are added.
         */
        public Builder customParameters(@Nullable Map<String, Object> customParameters) {
            this.customParameters = customParameters;
            return this;
        }

        /**
         * Builds the instructions sent for a {@link YesNoQuestion}. The decision task has no separate fields for
         * {@link YesNoQuestion#yesWhen()} and {@link YesNoQuestion#noWhen()}, so by default they are added to the text
         * of the question as {@code "Answer yes when: ..."} and {@code "Answer no when: ..."} lines. A function that
         * returns {@link YesNoQuestion#text()} sends the text of the question only. When not set ({@code null}),
         * the default applies. The instructions of the request, if any, are added before the result.
         */
        public Builder yesNoInstructions(@Nullable Function<YesNoQuestion, String> yesNoInstructions) {
            this.yesNoInstructions = yesNoInstructions;
            return this;
        }

        /**
         * The parameters applied to every request, unless the request sets its own: either
         * {@link ElasticsearchDecisionRequestParameters} or {@code DecisionRequestParameters.builder()}. Parameters
         * made for another decision model fail with an {@link IllegalArgumentException}. Do not set a model name: the
         * model is defined by the {@link #inferenceId(String) inference endpoint}, and {@link #build()} fails with an
         * {@link IllegalArgumentException} if a model name is set. {@link #customParameters(Map)}, if not empty,
         * replaces the custom parameters set here. When not set ({@code null}), there are no default parameters.
         */
        public Builder defaultRequestParameters(@Nullable DecisionRequestParameters defaultRequestParameters) {
            this.defaultRequestParameters = defaultRequestParameters;
            return this;
        }

        /**
         * The listeners notified of every request, response and error, for example for observability. When not set
         * ({@code null}), there are none.
         */
        public Builder listeners(@Nullable List<DecisionModelListener> listeners) {
            this.listeners = listeners;
            return this;
        }

        public Builder listeners(DecisionModelListener... listeners) {
            return listeners(List.of(listeners));
        }

        public ElasticsearchDecisionModel build() {
            return new ElasticsearchDecisionModel(this);
        }
    }
}
