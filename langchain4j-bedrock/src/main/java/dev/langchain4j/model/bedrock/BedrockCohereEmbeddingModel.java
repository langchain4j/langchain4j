package dev.langchain4j.model.bedrock;

import static dev.langchain4j.internal.RetryUtils.withRetryMappingExceptions;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.model.bedrock.Json.fromJson;
import static dev.langchain4j.model.bedrock.Json.toJson;
import static java.util.Arrays.stream;
import static java.util.stream.Collectors.toList;
import static software.amazon.awssdk.regions.Region.US_EAST_1;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.embedding.DimensionAwareEmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import java.net.URI;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelRequest;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelResponse;

/**
 * Bedrock Cohere embedding model with support for both versions:
 * {@code cohere.embed-english-v3} and {@code cohere.embed-multilingual-v3}
 * <br>
 * See more details <a href="https://docs.cohere.com/v2/docs/amazon-bedrock">here</a> and
 * <a href="https://docs.aws.amazon.com/bedrock/latest/userguide/model-parameters-embed.html">here</a>.
 */
public class BedrockCohereEmbeddingModel extends DimensionAwareEmbeddingModel {

    private static final int DEFAULT_MAX_SEGMENTS_PER_BATCH = 96;
    private static final String INPUT_TOKEN_COUNT_HEADER = "x-amzn-bedrock-input-token-count";

    private final BedrockRuntimeClient client;
    private final String model;
    private final String inputType;
    private final String truncate;
    private final int maxRetries;
    private final int maxSegmentsPerBatch;

    public BedrockCohereEmbeddingModel(Builder builder) {
        this.client = getOrDefault(builder.client, () -> initClient(builder));
        this.model = ensureNotBlank(builder.model, "model");
        this.inputType = ensureNotBlank(builder.inputType, "inputType");
        this.truncate = builder.truncate;
        this.maxRetries = getOrDefault(builder.maxRetries, 2);
        this.maxSegmentsPerBatch = ensureGreaterThanZero(
                getOrDefault(builder.maxSegmentsPerBatch, DEFAULT_MAX_SEGMENTS_PER_BATCH), "maxSegmentsPerBatch");
    }

    private BedrockRuntimeClient initClient(Builder builder) {
        return BedrockRuntimeClient.builder()
                .region(getOrDefault(builder.region, US_EAST_1))
                .endpointOverride(builder.baseUrl == null ? null : URI.create(builder.baseUrl))
                .credentialsProvider(getOrDefault(
                        builder.credentialsProvider,
                        () -> DefaultCredentialsProvider.builder().build()))
                .build();
    }

    @Override
    public Response<List<Embedding>> embedAll(List<TextSegment> textSegments) {
        List<Embedding> embeddings = new ArrayList<>();
        Integer inputTokenCount = null;

        for (int i = 0; i < textSegments.size(); i += maxSegmentsPerBatch) {
            List<TextSegment> batch = textSegments.subList(i, Math.min(textSegments.size(), i + maxSegmentsPerBatch));
            Map<String, Object> requestParameters = toRequestParameters(batch);
            String requestJson = toJson(requestParameters);

            InvokeModelResponse invokeModelResponse =
                    withRetryMappingExceptions(() -> invoke(requestJson), maxRetries, BedrockExceptionMapper.INSTANCE);

            String responseJson = invokeModelResponse.body().asUtf8String();
            BedrockCohereEmbeddingResponse embeddingResponse =
                    fromJson(responseJson, BedrockCohereEmbeddingResponse.class);

            embeddings.addAll(stream(embeddingResponse.getEmbeddings().getFloatEmbeddings())
                    .map(Embedding::from)
                    .toList());
            inputTokenCount = sum(
                    inputTokenCount,
                    inputTokenCountFrom(invokeModelResponse).orElse(embeddingResponse.getInputTextTokenCount()));
        }

        return Response.from(embeddings, tokenUsageFrom(inputTokenCount));
    }

    @Override
    public ModelProvider provider() {
        return ModelProvider.AMAZON_BEDROCK;
    }

    @Override
    public String modelName() {
        return model;
    }

    private Optional<Integer> inputTokenCountFrom(InvokeModelResponse response) {
        return response.sdkHttpResponse()
                .firstMatchingHeader(INPUT_TOKEN_COUNT_HEADER)
                .map(Integer::parseInt);
    }

    private TokenUsage tokenUsageFrom(Integer inputTokenCount) {
        return inputTokenCount == null ? null : new TokenUsage(inputTokenCount);
    }

    private Integer sum(Integer first, Integer second) {
        if (first == null) {
            return second;
        }
        if (second == null) {
            return first;
        }
        return first + second;
    }

    private Map<String, Object> toRequestParameters(List<TextSegment> textSegments) {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("texts", textSegments.stream().map(TextSegment::text).collect(toList()));
        parameters.put("input_type", inputType);
        parameters.put("truncate", truncate);
        parameters.put("embedding_types", List.of("float"));
        return parameters;
    }

    private InvokeModelResponse invoke(String body) {
        InvokeModelRequest invokeModelRequest = InvokeModelRequest.builder()
                .modelId(model)
                .body(SdkBytes.fromString(body, Charset.defaultCharset()))
                .build();
        return client.invokeModel(invokeModelRequest);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private String model;
        private String inputType;
        private String truncate;
        private BedrockRuntimeClient client;
        private Region region;
        private String baseUrl;
        private AwsCredentialsProvider credentialsProvider;
        private Integer maxRetries;
        private Integer maxSegmentsPerBatch;

        public Builder model(Model model) {
            return model(model.getValue());
        }

        public Builder model(String model) {
            this.model = model;
            return this;
        }

        public Builder inputType(InputType inputType) {
            return inputType(inputType.getValue());
        }

        public Builder inputType(String inputType) {
            this.inputType = inputType;
            return this;
        }

        public Builder truncate(Truncate truncate) {
            return truncate(truncate.getValue());
        }

        public Builder truncate(String truncate) {
            this.truncate = truncate;
            return this;
        }

        public Builder client(BedrockRuntimeClient client) {
            this.client = client;
            return this;
        }

        /**
         * Overrides the Bedrock endpoint URL, for example a VPC interface endpoint used with AWS PrivateLink.
         * If not set, the default regional endpoint is used.
         */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        public Builder region(Region region) {
            this.region = region;
            return this;
        }

        public Builder credentialsProvider(AwsCredentialsProvider credentialsProvider) {
            this.credentialsProvider = credentialsProvider;
            return this;
        }

        public Builder maxRetries(Integer maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public Builder maxSegmentsPerBatch(Integer maxSegmentsPerBatch) {
            this.maxSegmentsPerBatch = maxSegmentsPerBatch;
            return this;
        }

        public BedrockCohereEmbeddingModel build() {
            return new BedrockCohereEmbeddingModel(this);
        }
    }

    public enum Model {
        COHERE_EMBED_ENGLISH_V3("cohere.embed-english-v3"),
        COHERE_EMBED_MULTILINGUAL_V3("cohere.embed-multilingual-v3");

        private final String value;

        Model(String value) {
            this.value = value;
        }

        public String getValue() {
            return value;
        }
    }

    public enum InputType {
        SEARCH_DOCUMENT("search_document"),
        SEARCH_QUERY("search_query"),
        CLASSIFICATION("classification"),
        CLUSTERING("clustering");

        private final String value;

        InputType(String value) {
            this.value = value;
        }

        public String getValue() {
            return value;
        }
    }

    public enum Truncate {
        NONE("NONE"),
        START("START"),
        END("END");

        private final String value;

        Truncate(String value) {
            this.value = value;
        }

        public String getValue() {
            return value;
        }
    }
}
