package dev.langchain4j.model.watsonx;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;

import com.ibm.watsonx.ai.rerank.RerankParameters;
import com.ibm.watsonx.ai.rerank.RerankResponse;
import com.ibm.watsonx.ai.rerank.RerankResponse.RerankResult;
import com.ibm.watsonx.ai.rerank.RerankService;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.model.scoring.ScoringModel;
import dev.langchain4j.model.scoring.listener.ScoringModelListener;
import dev.langchain4j.model.scoring.request.ScoringRequest;
import dev.langchain4j.model.scoring.request.ScoringRequestParameters;
import dev.langchain4j.model.scoring.response.ScoringResponse;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * A {@link ScoringModel} implementation that integrates IBM watsonx.ai with LangChain4j.
 * <p>
 * <b>Example usage:</b>
 *
 * <pre>{@code
 * ScoringModel scoringModel = new WatsonxScoringModel.builder()
 *     .baseUrl("https://...") // or use CloudRegion
 *     .apiKey("...")
 *     .projectId("...")
 *     .modelId("cross-encoder/ms-marco-minilm-l-12-v2")
 *     .build();
 * }</pre>
 *
 */
public class WatsonxScoringModel implements ScoringModel {

    private final RerankService rerankService;
    private final String modelName;
    private final ScoringRequestParameters defaultRequestParameters;
    private final List<ScoringModelListener> listeners;

    private WatsonxScoringModel(Builder builder) {

        var rerankServiceBuilder = nonNull(builder.authenticator)
                ? RerankService.builder().authenticator(builder.authenticator)
                : RerankService.builder().apiKey(builder.apiKey);

        rerankService = rerankServiceBuilder
                .baseUrl(builder.baseUrl)
                .modelId(builder.modelName)
                .version(builder.version)
                .projectId(builder.projectId)
                .spaceId(builder.spaceId)
                .timeout(builder.timeout)
                .logRequests(builder.logRequests)
                .logResponses(builder.logResponses)
                .httpClient(builder.httpClient)
                .verifySsl(builder.verifySsl)
                .build();
        modelName = builder.modelName;
        defaultRequestParameters =
                ScoringRequestParameters.builder().modelName(modelName).build();
        listeners = copy(builder.listeners);
    }

    @Override
    public ScoringRequestParameters defaultRequestParameters() {
        return defaultRequestParameters;
    }

    @Override
    public List<ScoringModelListener> listeners() {
        return listeners;
    }

    @Override
    public ModelProvider provider() {
        return ModelProvider.WATSONX;
    }

    @Override
    public Response<List<Double>> scoreAll(List<TextSegment> segments, String query) {
        ScoringResponse response = score(ScoringRequest.builder()
                .documents(
                        isNull(segments)
                                ? List.of()
                                : segments.stream().map(TextSegment::text).toList())
                .query(getOrDefault(query, ""))
                .build());
        return Response.from(response.scores(), response.tokenUsage());
    }

    @Override
    public ScoringResponse doScore(ScoringRequest scoringRequest) {
        String requestModelName = getOrDefault(scoringRequest.modelName(), modelName);
        if (scoringRequest.documents().isEmpty() || scoringRequest.query().isBlank()) {
            return ScoringResponse.builder()
                    .scores(List.of())
                    .modelName(requestModelName)
                    .build();
        }
        RerankParameters parameters = Objects.equals(requestModelName, modelName)
                ? null
                : RerankParameters.builder().modelId(requestModelName).build();
        RerankResponse response = rerank(scoringRequest.documents(), scoringRequest.query(), parameters);
        return ScoringResponse.builder()
                .scores(scores(response, scoringRequest.documents().size()))
                .modelName(getOrDefault(response.modelId(), requestModelName))
                .tokenUsage(new TokenUsage(response.inputTokenCount()))
                .build();
    }

    /**
     * Scores all provided {@link TextSegment}s against a given query using the given {@link RerankParameters}.
     * <p>
     * Unlike {@link #scoreAll(List, String)}, this method does not notify the {@link #listeners() listeners}.
     *
     * @param segments The list of {@link TextSegment}s to score.
     * @param query The query against which to score the segments.
     * @param parameters the rerank parameters to use.
     * @return the list of scores. The order of scores corresponds to the order of {@link TextSegment}s.
     *         When {@code parameters} set {@code topN}, the segments outside the top N have a {@code null} score.
     */
    public Response<List<Double>> scoreAll(List<TextSegment> segments, String query, RerankParameters parameters) {

        if (isNull(segments) || segments.isEmpty()) return Response.from(List.of());

        if (isNull(query) || query.isBlank()) return Response.from(List.of());

        RerankResponse response =
                rerank(segments.stream().map(TextSegment::text).toList(), query, parameters);
        return Response.from(scores(response, segments.size()), new TokenUsage(response.inputTokenCount()));
    }

    private RerankResponse rerank(List<String> inputs, String query, RerankParameters parameters) {
        return WatsonxExceptionMapper.INSTANCE.withExceptionMapper(
                () -> rerankService.rerank(query, inputs, parameters));
    }

    private static List<Double> scores(RerankResponse response, int numberOfSegments) {
        var content = new Double[numberOfSegments];
        for (RerankResult rerankResult : response.results()) content[rerankResult.index()] = rerankResult.score();
        return Arrays.asList(content);
    }

    /**
     * Returns a new {@link Builder} instance.
     * <p>
     * <b>Example usage:</b>
     *
     * <pre>{@code
     * ScoringModel scoringModel = new WatsonxScoringModel.builder()
     *     .baseUrl("https://...") // or use CloudRegion
     *     .apiKey("...")
     *     .projectId("...")
     *     .modelId("cross-encoder/ms-marco-minilm-l-12-v2")
     *     .build();
     * }</pre>
     *
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder class for constructing {@link WatsonxScoringModel} instances with configurable parameters.
     */
    public static class Builder extends WatsonxBuilder<Builder> {
        private String modelName;
        private List<ScoringModelListener> listeners;

        private Builder() {}

        /**
         * Sets the watsonx.ai reranking model ID, e.g. {@code "ibm/slate-125m-english-rtrvr-v2"}.
         *
         * @param modelName the model ID
         * @return {@code this}
         */
        public Builder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }

        /**
         * Sets the {@link ScoringModelListener}s notified before each scoring request, after each response and on
         * each error.
         *
         * @param listeners the listeners
         * @return {@code this}
         */
        public Builder listeners(List<ScoringModelListener> listeners) {
            this.listeners = listeners;
            return this;
        }

        /**
         * Sets the {@link ScoringModelListener}s notified before each scoring request, after each response and on
         * each error.
         *
         * @param listeners the listeners
         * @return {@code this}
         */
        public Builder listeners(ScoringModelListener... listeners) {
            return listeners(List.of(listeners));
        }

        public WatsonxScoringModel build() {
            return new WatsonxScoringModel(this);
        }
    }
}
