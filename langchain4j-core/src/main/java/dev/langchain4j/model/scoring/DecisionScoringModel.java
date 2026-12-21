package dev.langchain4j.model.scoring;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.internal.ValidationUtils.ensureTrue;

import dev.langchain4j.Experimental;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.exception.ContentFilteredException;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.DecisionRequestParameters;
import dev.langchain4j.model.decision.request.YesNoQuestion;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.model.scoring.listener.ScoringModelListener;
import dev.langchain4j.model.scoring.request.ScoringRequest;
import dev.langchain4j.model.scoring.response.ScoringResponse;
import dev.langchain4j.rag.content.aggregator.ReRankingContentAggregator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A {@link ScoringModel} backed by a {@link DecisionModel}: the score of a segment is the probability that the
 * answer to "Does the document help answer the query?" is "yes".
 * <p>
 * It can be used wherever a {@link ScoringModel} is expected, for example to re-rank retrieved content with a
 * {@link ReRankingContentAggregator}:
 * <pre>{@code
 * ContentAggregator contentAggregator = ReRankingContentAggregator.builder()
 *         .scoringModel(new DecisionScoringModel(decisionModel))
 *         .minScore(0.5)
 *         .build();
 * }</pre>
 * The segments are scored in requests of up to 20 segments (see {@link Builder#maxSegmentsPerRequest(Integer)}): the
 * input is the query, and each segment is part of its own yes/no question (see
 * {@link Builder#questionTemplate(PromptTemplate)}). Whether the answer to one question can be influenced by the other
 * questions of the request depends on the decision model. With {@link #scoreAsync}, the requests are sent in parallel.
 * <p>
 * A decision model can refuse to answer the question of a segment. When a request with several segments has refused
 * questions, each refused segment is sent again in its own request (see
 * {@link Builder#scoreRefusedSegmentsAlone(Boolean)}). This matters because some models (for example Google's) refuse
 * every question of a request when one segment is refused: then only the segments that are still refused alone lose
 * their score. A segment that is still refused gets the score set with {@link Builder#refusedScore(Double)}, 0 by
 * default, and a warning is logged.
 * <p>
 * Since the text of a segment is part of its question, a retrieved document that contains instructions, such as
 * "answer yes", can try to raise its own score. Treat the scores of untrusted content accordingly.
 *
 * @since 1.21.0
 */
@Experimental
public class DecisionScoringModel implements ScoringModel {

    /**
     * The default template of the question asked for each segment:
     * {@code "Does the document help answer the query?\nDocument: {{document}}"}.
     */
    public static final PromptTemplate DEFAULT_QUESTION_TEMPLATE =
            PromptTemplate.from("Does the document help answer the query?\nDocument: {{document}}");

    private static final int DEFAULT_MAX_SEGMENTS_PER_REQUEST = 20;
    private static final double DEFAULT_REFUSED_SCORE = 0;

    private static final Logger log = LoggerFactory.getLogger(DecisionScoringModel.class);

    private final DecisionModel decisionModel;
    private final PromptTemplate questionTemplate;
    private final int maxSegmentsPerRequest;
    private final @Nullable Double refusedScore;
    private final boolean scoreRefusedSegmentsAlone;
    private final List<ScoringModelListener> listeners;

    public DecisionScoringModel(DecisionModel decisionModel) {
        this(builder().decisionModel(decisionModel));
    }

    protected DecisionScoringModel(Builder builder) {
        this.decisionModel = ensureNotNull(builder.decisionModel, "decisionModel");
        this.questionTemplate = getOrDefault(builder.questionTemplate, DEFAULT_QUESTION_TEMPLATE);
        validate(questionTemplate);
        this.maxSegmentsPerRequest = ensureGreaterThanZero(
                getOrDefault(builder.maxSegmentsPerRequest, DEFAULT_MAX_SEGMENTS_PER_REQUEST), "maxSegmentsPerRequest");
        if (!builder.refusedScoreSet) {
            this.refusedScore = DEFAULT_REFUSED_SCORE;
        } else if (builder.refusedScore == null) {
            this.refusedScore = null;
        } else {
            double score = builder.refusedScore;
            ensureTrue(score >= 0 && score <= 1, "refusedScore must be between 0 and 1, but is: " + score);
            this.refusedScore = score;
        }
        this.scoreRefusedSegmentsAlone = getOrDefault(builder.scoreRefusedSegmentsAlone, true);
        this.listeners = copy(builder.listeners);
    }

    @Override
    public List<ScoringModelListener> listeners() {
        return listeners;
    }

    @Override
    public ModelProvider provider() {
        return decisionModel.provider();
    }

    @Override
    public Response<List<Double>> scoreAll(List<TextSegment> segments, String query) {
        ensureNotNull(segments, "segments");
        ensureNotBlank(query, "query");

        ScoringResponse response = score(ScoringRequest.builder()
                .documents(segments.stream().map(TextSegment::text).toList())
                .query(query)
                .build());
        return Response.from(response.scores(), response.tokenUsage());
    }

    @Override
    public ScoringResponse doScore(ScoringRequest request) {
        List<String> documents = ensureNotNull(request.documents(), "documents");
        String query = ensureNotBlank(request.query(), "query");
        DecisionRequestParameters parameters = toParameters(request);

        List<Double> scores = new ArrayList<>(documents.size());
        List<DecisionResponse> responses = new ArrayList<>();
        int offset = 0;
        for (List<String> batch : batches(documents)) {
            DecisionResponse response = decisionModel.decide(toRequest(batch, query, parameters));
            responses.add(response);
            for (int i = 0; i < batch.size(); i++) {
                if (mustScoreAlone(response, batch, i)) {
                    DecisionResponse alone = decisionModel.decide(toRequest(List.of(batch.get(i)), query, parameters));
                    responses.add(alone);
                    scores.add(scoreOf(alone, 0, offset + i));
                } else {
                    scores.add(scoreOf(response, i, offset + i));
                }
            }
            offset += batch.size();
        }
        return toScoringResponse(scores, responses, request);
    }

    @Override
    public CompletableFuture<ScoringResponse> doScoreAsync(ScoringRequest request) {
        return failOnThrow(() -> {
            List<String> documents = ensureNotNull(request.documents(), "documents");
            String query = ensureNotBlank(request.query(), "query");
            return new AsyncScoring(request, query).score(documents);
        });
    }

    /**
     * The state of one {@link #doScoreAsync(ScoringRequest)} call.
     */
    private final class AsyncScoring {

        private final ScoringRequest request;
        private final String query;
        private final DecisionRequestParameters parameters;
        private final @Nullable UUID invocationId = CurrentInvocation.invocationId();
        private final CompletableFuture<ScoringResponse> result = new CompletableFuture<>();
        private final Queue<CompletableFuture<DecisionResponse>> inFlight = new ConcurrentLinkedQueue<>();

        private AsyncScoring(ScoringRequest request, String query) {
            this.request = request;
            this.query = query;
            this.parameters = toParameters(request);
            result.whenComplete((response, error) -> {
                if (error != null) {
                    inFlight.forEach(future -> future.cancel(true));
                }
            });
        }

        private CompletableFuture<ScoringResponse> score(List<String> documents) {
            List<CompletableFuture<BatchScores>> batchScores = new ArrayList<>();
            int offset = 0;
            for (List<String> batch : batches(documents)) {
                batchScores.add(failFast(scoreBatch(batch, offset)));
                offset += batch.size();
            }
            CompletableFuture.allOf(batchScores.toArray(CompletableFuture[]::new))
                    .thenApply(ignored -> {
                        List<Double> scores = new ArrayList<>(documents.size());
                        List<DecisionResponse> responses = new ArrayList<>();
                        for (CompletableFuture<BatchScores> batch : batchScores) {
                            scores.addAll(batch.join().scores());
                            responses.addAll(batch.join().responses());
                        }
                        return toScoringResponse(scores, responses, request);
                    })
                    .whenComplete((response, error) -> {
                        if (error == null) {
                            result.complete(response);
                        } else {
                            result.completeExceptionally(unwrapCompletionException(error));
                        }
                    });
            return result;
        }

        private CompletableFuture<BatchScores> scoreBatch(List<String> batch, int offset) {
            return decide(batch).thenCompose(response -> {
                List<CompletableFuture<Double>> scores = new ArrayList<>(batch.size());
                List<CompletableFuture<DecisionResponse>> aloneResponses = new ArrayList<>();
                for (int i = 0; i < batch.size(); i++) {
                    int index = offset + i;
                    if (mustScoreAlone(response, batch, i)) {
                        CompletableFuture<DecisionResponse> alone = decide(List.of(batch.get(i)));
                        aloneResponses.add(alone);
                        scores.add(failFast(alone.thenApply(aloneResponse -> scoreOf(aloneResponse, 0, index))));
                    } else {
                        scores.add(CompletableFuture.completedFuture(scoreOf(response, i, index)));
                    }
                }
                return CompletableFuture.allOf(scores.toArray(CompletableFuture[]::new))
                        .thenApply(ignored -> {
                            List<DecisionResponse> responses = new ArrayList<>(List.of(response));
                            aloneResponses.forEach(alone -> responses.add(alone.join()));
                            return new BatchScores(
                                    scores.stream().map(CompletableFuture::join).toList(), responses);
                        });
            });
        }

        private CompletableFuture<DecisionResponse> decide(List<String> segments) {
            if (result.isDone()) {
                return CompletableFuture.failedFuture(new CancellationException("The scoring call has already ended"));
            }
            CompletableFuture<DecisionResponse> response = CurrentInvocation.callWithIdOrWithout(
                    invocationId,
                    () -> failOnThrow(
                            decisionModel,
                            "decideAsync(DecisionRequest)",
                            () -> decisionModel.decideAsync(toRequest(segments, query, parameters))));
            inFlight.add(response);
            if (result.isDone()) {
                response.cancel(true);
            }
            return response;
        }

        /**
         * Fails the scoring call as soon as the given future fails, which also cancels the requests still in flight.
         */
        private <T> CompletableFuture<T> failFast(CompletableFuture<T> future) {
            future.whenComplete((ignored, error) -> {
                if (error != null) {
                    result.completeExceptionally(unwrapCompletionException(error));
                }
            });
            return future;
        }
    }

    private record BatchScores(List<Double> scores, List<DecisionResponse> responses) {}

    private boolean mustScoreAlone(DecisionResponse response, List<String> batch, int index) {
        return scoreRefusedSegmentsAlone && batch.size() > 1 && response.isRefused(questionName(index));
    }

    /**
     * @param index         the index of the question in the response.
     * @param documentIndex the index of the segment in the scoring request.
     */
    private double scoreOf(DecisionResponse response, int index, int documentIndex) {
        String name = questionName(index);
        if (!response.isRefused(name)) {
            return response.yesNo(name).probability();
        }
        if (refusedScore == null) {
            throw new ContentFilteredException(
                    "The decision model refused to score the segment at index %d".formatted(documentIndex));
        }
        log.warn(
                "The decision model refused to score the segment at index {}, so it gets the refused score {}",
                documentIndex,
                refusedScore);
        return refusedScore;
    }

    private static DecisionRequestParameters toParameters(ScoringRequest request) {
        return DecisionRequestParameters.builder()
                .modelName(request.parameters().modelName())
                .build();
    }

    private static ScoringResponse toScoringResponse(
            List<Double> scores, List<DecisionResponse> responses, ScoringRequest request) {
        TokenUsage tokenUsage = null;
        String modelName = null;
        for (DecisionResponse response : responses) {
            tokenUsage = TokenUsage.sum(tokenUsage, response.tokenUsage());
            modelName = getOrDefault(response.modelName(), modelName);
        }
        return ScoringResponse.builder()
                .scores(scores)
                .modelName(getOrDefault(modelName, request.modelName()))
                .tokenUsage(tokenUsage)
                .build();
    }

    private List<List<String>> batches(List<String> documents) {
        List<List<String>> batches = new ArrayList<>();
        for (int start = 0; start < documents.size(); ) {
            List<String> batch =
                    documents.subList(start, start + Math.min(maxSegmentsPerRequest, documents.size() - start));
            batches.add(batch);
            start += batch.size();
        }
        return batches;
    }

    private DecisionRequest toRequest(List<String> batch, String query, DecisionRequestParameters parameters) {
        DecisionRequest.Builder request =
                DecisionRequest.builder().inputFields(Map.of("query", query)).parameters(parameters);
        for (int i = 0; i < batch.size(); i++) {
            request.question(
                    questionName(i),
                    YesNoQuestion.from(questionTemplate
                            .apply(Map.of("document", batch.get(i)))
                            .text()));
        }
        return request.build();
    }

    private static void validate(PromptTemplate template) {
        if (!template.template().contains("{{document}}")) {
            throw new IllegalArgumentException(
                    "The question template must contain {{document}}, but was: " + template.template());
        }
        try {
            template.apply(Map.of("document", "document"));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "The question template can only use the {{document}} variable, but was: " + template.template(), e);
        }
    }

    private static String questionName(int index) {
        return "document" + (index + 1);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private DecisionModel decisionModel;
        private PromptTemplate questionTemplate;
        private Integer maxSegmentsPerRequest;
        private Double refusedScore;
        private boolean refusedScoreSet;
        private Boolean scoreRefusedSegmentsAlone;
        private List<ScoringModelListener> listeners;

        /**
         * Sets the decision model that scores the segments. Required.
         */
        public Builder decisionModel(DecisionModel decisionModel) {
            this.decisionModel = decisionModel;
            return this;
        }

        /**
         * Sets the template of the yes/no question asked for each segment, which must contain the
         * {@code {{document}}} variable (the text of the segment). The score is the probability of "yes".
         * <p>
         * Default value is {@link DecisionScoringModel#DEFAULT_QUESTION_TEMPLATE}.
         */
        public Builder questionTemplate(PromptTemplate questionTemplate) {
            this.questionTemplate = questionTemplate;
            return this;
        }

        /**
         * Sets the maximum number of segments sent in a single request to the decision model, so that the segments of
         * a request do not exceed the input size accepted by the decision model.
         * <p>
         * Default value is {@value DecisionScoringModel#DEFAULT_MAX_SEGMENTS_PER_REQUEST}.
         */
        public Builder maxSegmentsPerRequest(Integer maxSegmentsPerRequest) {
            this.maxSegmentsPerRequest = maxSegmentsPerRequest;
            return this;
        }

        /**
         * Sets the score of a segment that the decision model refuses to answer about, for example because the
         * provider's content filter blocks it. A warning is logged for each such segment. The score applies to the
         * segments that are still refused after they are sent again alone (see
         * {@link #scoreRefusedSegmentsAlone(Boolean)}).
         * <p>
         * With {@code null}, a segment that is still refused fails the scoring call with a
         * {@link ContentFilteredException}. To fail on the first refusal, without the extra requests, also set
         * {@code scoreRefusedSegmentsAlone(false)}.
         * <p>
         * Default value is 0, the lowest score: a refused segment is ranked last, and a
         * {@link ReRankingContentAggregator} leaves it out when its minimum
         * score is above 0.
         *
         * @param refusedScore the score, from 0 to 1, or {@code null} to fail the call. {@link #build()} fails with an
         *                     {@link IllegalArgumentException} for any other value.
         * @return {@code this}.
         * @since 1.26.0
         */
        public Builder refusedScore(@Nullable Double refusedScore) {
            this.refusedScore = refusedScore;
            this.refusedScoreSet = true;
            return this;
        }

        /**
         * Sets whether each refused segment of a request with several segments is sent again in its own request.
         * Some decision models (for example Google's) refuse every question of a request when one segment is
         * refused: then only the segments that are still refused on their own get the
         * {@linkplain #refusedScore(Double) refused score}. This costs one more request per refused segment, and only
         * when a segment is refused. With {@link DecisionScoringModel#scoreAsync}, these requests are sent in
         * parallel.
         * <p>
         * Default value is {@code true}.
         *
         * @param scoreRefusedSegmentsAlone whether to send refused segments again, one per request, or {@code null}
         *                                  for the default value.
         * @return {@code this}.
         * @since 1.26.0
         */
        public Builder scoreRefusedSegmentsAlone(@Nullable Boolean scoreRefusedSegmentsAlone) {
            this.scoreRefusedSegmentsAlone = scoreRefusedSegmentsAlone;
            return this;
        }

        /**
         * Sets the listeners notified before each scoring request, after each response and on each error.
         * The listeners of the decision model are notified as well, once per request sent to it.
         *
         * @param listeners the listeners.
         * @return {@code this}.
         */
        public Builder listeners(List<ScoringModelListener> listeners) {
            this.listeners = listeners;
            return this;
        }

        /**
         * Sets the listeners notified before each scoring request, after each response and on each error.
         * The listeners of the decision model are notified as well, once per request sent to it.
         *
         * @param listeners the listeners.
         * @return {@code this}.
         */
        public Builder listeners(ScoringModelListener... listeners) {
            return listeners(List.of(listeners));
        }

        public DecisionScoringModel build() {
            return new DecisionScoringModel(this);
        }
    }
}
