package dev.langchain4j.rag.content.aggregator;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Exceptions.illegalArgument;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.rag.content.ContentMetadata.RERANKED_SCORE;
import static java.util.Collections.emptyList;

import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.scoring.ScoringModel;
import dev.langchain4j.model.scoring.request.ScoringRequest;
import dev.langchain4j.model.scoring.response.ScoringResponse;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.ContentMetadata;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.rag.query.transformer.ExpandingQueryTransformer;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * A {@link ContentAggregator} that performs re-ranking using a {@link ScoringModel}, such as Cohere.
 * <br>
 * The {@link ScoringModel} scores {@link Content}s against a (single) {@link Query}.
 * If multiple {@link Query}s are input to this aggregator
 * (for example, when using {@link ExpandingQueryTransformer}),
 * a {@link #querySelector} must be provided to select a {@link Query} for ranking all {@link Content}s.
 * Alternatively, a custom implementation can be created to score {@link Content}s against the {@link Query}s
 * that were used for their retrieval (instead of a single {@link Query}), and then re-rank based on those scores.
 * Although potentially more costly, this method may yield better results
 * when the {@link Query}s are significantly different.
 * <br>
 * <br>
 * Before the use of a {@link ScoringModel}, all {@link Content}s are fused in the same way
 * as by the {@link DefaultContentAggregator}. For detailed information, please refer to its Javadoc.
 * <br>
 * <br>
 * Configurable parameters (optional):
 * <br>
 * - {@link #minScore}: the minimum score for {@link Content}s to be returned.
 * {@link Content}s scoring below this threshold (as determined by the {@link ScoringModel})
 * are excluded from the results.
 * <br>
 * - {@link #maxResults}: the maximum number of {@link Content}s to return.
 * <br>
 * - {@link #rrfK}: the Reciprocal Rank Fusion constant {@code k} used when fusing {@link Content}s
 * before re-ranking (see {@link ReciprocalRankFuser#fuse(Collection, int)}). Defaults to 60.
 *
 * @see DefaultContentAggregator
 */
public class ReRankingContentAggregator implements ContentAggregator {

    public static final Function<Map<Query, Collection<List<Content>>>, Query> DEFAULT_QUERY_SELECTOR =
            (queryToContents) -> {
                if (queryToContents.size() > 1) {
                    throw illegalArgument(
                            "The 'queryToContents' contains %s queries, making the re-ranking ambiguous. "
                                    + "Because there are multiple queries, it is unclear which one should be "
                                    + "used for re-ranking. Please provide a 'querySelector' in the constructor/builder.",
                            queryToContents.size());
                }
                return queryToContents.keySet().iterator().next();
            };

    private static final int DEFAULT_RRF_K = 60;

    private final ScoringModel scoringModel;
    private final Function<Map<Query, Collection<List<Content>>>, Query> querySelector;
    private final Double minScore;
    private final Integer maxResults;
    private final int rrfK;

    public ReRankingContentAggregator(ScoringModel scoringModel) {
        this(scoringModel, DEFAULT_QUERY_SELECTOR, null);
    }

    public ReRankingContentAggregator(
            ScoringModel scoringModel,
            Function<Map<Query, Collection<List<Content>>>, Query> querySelector,
            Double minScore) {
        this(scoringModel, querySelector, minScore, null);
    }

    public ReRankingContentAggregator(
            ScoringModel scoringModel,
            Function<Map<Query, Collection<List<Content>>>, Query> querySelector,
            Double minScore,
            Integer maxResults) {
        this(scoringModel, querySelector, minScore, maxResults, null);
    }

    /**
     * @param rrfK the Reciprocal Rank Fusion ranking constant used to fuse {@link Content}s before re-ranking.
     *             Must be greater than zero. Defaults to 60 when {@code null}.
     *             See {@link ReciprocalRankFuser#fuse(Collection, int)}.
     */
    public ReRankingContentAggregator(
            ScoringModel scoringModel,
            Function<Map<Query, Collection<List<Content>>>, Query> querySelector,
            Double minScore,
            Integer maxResults,
            Integer rrfK) {
        this.scoringModel = ensureNotNull(scoringModel, "scoringModel");
        this.querySelector = getOrDefault(querySelector, DEFAULT_QUERY_SELECTOR);
        this.minScore = minScore;
        this.maxResults = getOrDefault(maxResults, Integer.MAX_VALUE);
        this.rrfK = ensureGreaterThanZero(getOrDefault(rrfK, DEFAULT_RRF_K), "rrfK");
    }

    public static ReRankingContentAggregatorBuilder builder() {
        return new ReRankingContentAggregatorBuilder();
    }

    @Override
    public List<Content> aggregate(Map<Query, Collection<List<Content>>> queryToContents) {

        if (queryToContents.isEmpty()) {
            return emptyList();
        }

        // Select a query against which all contents will be re-ranked
        Query query = querySelector.apply(queryToContents);

        // For each query, fuse all contents retrieved from different sources using that query
        Map<Query, List<Content>> queryToFusedContents = fuse(queryToContents);

        // Fuse all contents retrieved using all queries
        List<Content> fusedContents = ReciprocalRankFuser.fuse(queryToFusedContents.values(), rrfK);

        if (fusedContents.isEmpty()) {
            return fusedContents;
        }

        // Re-rank all the fused contents against the query selected by the query selector
        return reRankAndFilter(fusedContents, query);
    }

    @Override
    public CompletableFuture<List<Content>> aggregateAsync(Map<Query, Collection<List<Content>>> queryToContents) {
        return failOnThrow(() -> {
            if (queryToContents.isEmpty()) {
                return CompletableFuture.completedFuture(emptyList());
            }

            // Select a query against which all contents will be re-ranked
            Query query = querySelector.apply(queryToContents);

            // For each query, fuse all contents retrieved from different sources using that query
            Map<Query, List<Content>> queryToFusedContents = fuse(queryToContents);

            // Fuse all contents retrieved using all queries
            List<Content> fusedContents = ReciprocalRankFuser.fuse(queryToFusedContents.values(), rrfK);

            if (fusedContents.isEmpty()) {
                return CompletableFuture.completedFuture(fusedContents);
            }

            // Re-rank all the fused contents against the query selected by the query selector.
            // Only the scoring call is genuine I/O; the fusion above is CPU-bound and stays synchronous.
            List<TextSegment> segments =
                    fusedContents.stream().map(Content::textSegment).collect(Collectors.toList());

            ScoringRequest scoringRequest = ScoringRequest.builder()
                    .documents(segments.stream().map(TextSegment::text).collect(Collectors.toList()))
                    .query(query.text())
                    .build();
            CompletableFuture<ScoringResponse> scoreFuture = failOnThrow(
                    scoringModel, "scoreAsync(ScoringRequest)", () -> scoringModel.scoreAsync(scoringRequest));
            CompletableFuture<List<Content>> result =
                    scoreFuture.thenApply(response -> toReRankedContents(fusedContents, response.scores()));
            // Link the caller-facing derived stage back to the raw scoring call so cancellation reaches the in-flight
            // I/O.
            propagateCancellation(result, scoreFuture);
            return result;
        });
    }

    protected Map<Query, List<Content>> fuse(Map<Query, Collection<List<Content>>> queryToContents) {
        Map<Query, List<Content>> fused = new LinkedHashMap<>();
        for (Query query : queryToContents.keySet()) {
            Collection<List<Content>> contents = queryToContents.get(query);
            fused.put(query, ReciprocalRankFuser.fuse(contents, rrfK));
        }
        return fused;
    }

    protected List<Content> reRankAndFilter(List<Content> contents, Query query) {

        List<TextSegment> segments = contents.stream().map(Content::textSegment).collect(Collectors.toList());

        List<Double> scores = scoringModel.scoreAll(segments, query.text()).content();

        return toReRankedContents(contents, scores);
    }

    private List<Content> toReRankedContents(List<Content> contents, List<Double> scores) {

        Map<Content, Double> contentToScore = new LinkedHashMap<>();
        for (int i = 0; i < contents.size(); i++) {
            contentToScore.put(contents.get(i), scores.get(i));
        }

        return contentToScore.entrySet().stream()
                .filter(entry -> minScore == null || entry.getValue() >= minScore)
                .sorted(Map.Entry.<Content, Double>comparingByValue().reversed())
                .map(entry -> withReRankedScore(entry.getKey(), entry.getValue()))
                .limit(maxResults)
                .collect(Collectors.toList());
    }

    private static Content withReRankedScore(Content content, Double score) {
        Map<ContentMetadata, Object> metadata = new LinkedHashMap<>(content.metadata());
        metadata.put(RERANKED_SCORE, score);
        return Content.from(content.textSegment(), metadata);
    }

    public static class ReRankingContentAggregatorBuilder {
        private ScoringModel scoringModel;
        private Function<Map<Query, Collection<List<Content>>>, Query> querySelector;
        private Double minScore;
        private Integer maxResults;
        private Integer rrfK;

        ReRankingContentAggregatorBuilder() {}

        public ReRankingContentAggregatorBuilder scoringModel(ScoringModel scoringModel) {
            this.scoringModel = scoringModel;
            return this;
        }

        public ReRankingContentAggregatorBuilder querySelector(
                Function<Map<Query, Collection<List<Content>>>, Query> querySelector) {
            this.querySelector = querySelector;
            return this;
        }

        public ReRankingContentAggregatorBuilder minScore(Double minScore) {
            this.minScore = minScore;
            return this;
        }

        public ReRankingContentAggregatorBuilder maxResults(Integer maxResults) {
            this.maxResults = maxResults;
            return this;
        }

        /**
         * @param rrfK the Reciprocal Rank Fusion ranking constant used to fuse {@link Content}s before re-ranking.
         *             Must be greater than zero. Defaults to 60.
         *             See {@link ReciprocalRankFuser#fuse(Collection, int)}.
         * @return builder
         */
        public ReRankingContentAggregatorBuilder rrfK(Integer rrfK) {
            this.rrfK = rrfK;
            return this;
        }

        public ReRankingContentAggregator build() {
            return new ReRankingContentAggregator(
                    this.scoringModel, this.querySelector, this.minScore, this.maxResults, this.rrfK);
        }
    }
}
