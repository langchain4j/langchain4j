package dev.langchain4j.model.scoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import dev.langchain4j.exception.ContentFilteredException;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.FieldsInput;
import dev.langchain4j.model.decision.response.DecisionAnswer;
import dev.langchain4j.model.decision.response.RefusalAnswer;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.exception.InvalidDecisionResponseException;
import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.listener.DecisionModelListener;
import dev.langchain4j.model.decision.listener.DecisionModelRequestContext;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.test.mock.MockDecisionModel;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.model.decision.response.YesNoAnswer;
import dev.langchain4j.model.decision.request.YesNoQuestion;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.scoring.listener.ScoringModelListener;
import dev.langchain4j.model.scoring.listener.ScoringModelResponseContext;
import dev.langchain4j.model.scoring.request.DefaultScoringRequestParameters;
import dev.langchain4j.model.scoring.request.ScoringRequest;
import dev.langchain4j.model.scoring.response.ScoringResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

class DecisionScoringModelTest {

    // answers "yes" with a probability derived from the document text: "relevant" -> 0.9, otherwise 0.1
    final MockDecisionModel decisionModel = MockDecisionModel.thatAnswersYesNoQuestions(question -> question.text()
                    .replace("Does the document help answer the query?", "")
                    .contains("relevant")
            ? 0.9
            : 0.1)
            .thenRepeats();

    @Test
    void should_score_segments_with_the_probability_of_yes() {

        ScoringModel scoringModel = new DecisionScoringModel(decisionModel);

        Response<List<Double>> response = scoringModel.scoreAll(
                List.of(TextSegment.from("a relevant document"), TextSegment.from("something else")), "the query");

        assertThat(response.content()).containsExactly(0.9, 0.1);
        assertThat(decisionModel.request().input()).isEqualTo(FieldsInput.from(Map.of("query", "the query")));
        assertThat(decisionModel.request().questions())
                .containsEntry(
                        "document1",
                        YesNoQuestion.from("Does the document help answer the query?\nDocument: a relevant document"))
                .containsEntry(
                        "document2",
                        YesNoQuestion.from("Does the document help answer the query?\nDocument: something else"));
    }

    @Test
    void should_notify_listeners_once_per_scoring_call() {

        List<ScoringModelResponseContext> responses = new ArrayList<>();
        ScoringModelListener listener = new ScoringModelListener() {
            @Override
            public void onResponse(ScoringModelResponseContext responseContext) {
                responses.add(responseContext);
            }
        };
        ScoringModel scoringModel = DecisionScoringModel.builder()
                .decisionModel(reporting(decisionModel, new TokenUsage(3), null, ModelProvider.OPEN_AI))
                .maxSegmentsPerRequest(1)
                .listeners(listener)
                .build();

        scoringModel.scoreAll(List.of(TextSegment.from("a relevant document"), TextSegment.from("other")), "q");

        assertThat(responses).hasSize(1);
        assertThat(responses.get(0).scoringRequest().documents()).containsExactly("a relevant document", "other");
        assertThat(responses.get(0).scoringResponse().scores()).containsExactly(0.9, 0.1);
        assertThat(responses.get(0).scoringResponse().tokenUsage()).isEqualTo(new TokenUsage(6));
        assertThat(responses.get(0).modelProvider()).isEqualTo(ModelProvider.OPEN_AI);
    }

    @Test
    void should_report_the_model_name_of_the_decision_model() {

        ScoringModel scoringModel = new DecisionScoringModel(reporting(decisionModel, null, "decision-model-v2", null));
        ScoringRequest request = ScoringRequest.builder()
                .documents(List.of("a relevant document"))
                .query("the query")
                .build();

        assertThat(scoringModel.score(request).modelName()).isEqualTo("decision-model-v2");
        assertThat(scoringModel.scoreAsync(request).join().modelName()).isEqualTo("decision-model-v2");
    }

    @Test
    void should_report_the_requested_model_name_when_the_decision_model_reports_none() {

        ScoringModel scoringModel = new DecisionScoringModel(decisionModel);
        ScoringRequest request = ScoringRequest.builder()
                .documents(List.of("a relevant document"))
                .query("the query")
                .parameters(DefaultScoringRequestParameters.builder().modelName("per-call-model").build())
                .build();

        assertThat(scoringModel.score(request).modelName()).isEqualTo("per-call-model");
        assertThat(scoringModel.scoreAsync(request).join().modelName()).isEqualTo("per-call-model");
    }

    @Test
    void should_fail_async_scoring_with_blank_query_without_throwing() {

        CompletableFuture<ScoringResponse> future = new DecisionScoringModel(decisionModel)
                .scoreAsync(ScoringRequest.builder()
                        .documents(List.of("relevant"))
                        .query(" ")
                        .build());

        assertThat(future)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(decisionModel.requests()).isEmpty();
    }

    @Test
    void doScoreAsync_should_return_failed_future_for_blank_query() {

        CompletableFuture<ScoringResponse> future = new DecisionScoringModel(decisionModel)
                .doScoreAsync(ScoringRequest.builder()
                        .documents(List.of("relevant"))
                        .query(" ")
                        .build());

        assertThat(future)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(IllegalArgumentException.class);
        assertThat(decisionModel.requests()).isEmpty();
    }

    @Test
    void score_should_pass_the_per_call_model_name_to_the_decision_model() {

        ScoringModel scoringModel = new DecisionScoringModel(decisionModel);

        ScoringResponse response = scoringModel.score(ScoringRequest.builder()
                .documents(List.of("a relevant document"))
                .query("the query")
                .parameters(DefaultScoringRequestParameters.builder().modelName("per-call-model").build())
                .build());

        assertThat(response.scores()).containsExactly(0.9);
        assertThat(decisionModel.request().parameters().modelName()).isEqualTo("per-call-model");
    }

    @Test
    void should_give_a_refused_segment_a_score_of_0() {

        ScoringModel scoringModel =
                new DecisionScoringModel(MockDecisionModel.thatAnswersQuestions(question -> RefusalAnswer.of()));

        Response<List<Double>> response = scoringModel.scoreAll(List.of(TextSegment.from("a document")), "the query");

        assertThat(response.content()).containsExactly(0.0);
    }

    @Test
    void should_score_the_segments_of_a_refused_request_alone() {

        MockDecisionModel decisionModel = refusingRequestsWith("blocked");

        Response<List<Double>> response = new DecisionScoringModel(decisionModel)
                .scoreAll(
                        List.of(
                                TextSegment.from("relevant"),
                                TextSegment.from("blocked"),
                                TextSegment.from("other")),
                        "query");

        assertThat(response.content()).containsExactly(0.9, 0.0, 0.1);
        assertThat(decisionModel.requests())
                .extracting(request -> request.questions().size())
                .containsExactly(3, 1, 1, 1);
    }

    @Test
    void should_score_the_segments_of_a_refused_request_alone_asynchronously() {

        MockDecisionModel decisionModel = refusingRequestsWith("blocked");
        ScoringModel scoringModel = DecisionScoringModel.builder()
                .decisionModel(reporting(decisionModel, new TokenUsage(10, 1), null, null))
                .maxSegmentsPerRequest(2)
                .build();

        ScoringResponse response = scoringModel
                .scoreAsync(ScoringRequest.builder()
                        .documents(List.of("relevant", "blocked", "other"))
                        .query("query")
                        .build())
                .join();

        assertThat(response.scores()).containsExactly(0.9, 0.0, 0.1);
        assertThat(response.tokenUsage()).isEqualTo(new TokenUsage(40, 4)); // 2 batches + 2 segments scored alone
        assertThat(decisionModel.requests()).hasSize(4);
    }

    @Test
    void should_not_score_refused_segments_alone_when_disabled() {

        MockDecisionModel decisionModel = refusingRequestsWith("blocked");
        ScoringModel scoringModel = DecisionScoringModel.builder()
                .decisionModel(decisionModel)
                .scoreRefusedSegmentsAlone(false)
                .refusedScore(0.2)
                .build();

        Response<List<Double>> response =
                scoringModel.scoreAll(List.of(TextSegment.from("relevant"), TextSegment.from("blocked")), "query");

        assertThat(response.content()).containsExactly(0.2, 0.2);
        assertThat(decisionModel.requests()).hasSize(1);
    }

    @Test
    void should_fail_on_a_refused_segment_when_the_refused_score_is_null() {

        ScoringModel scoringModel = DecisionScoringModel.builder()
                .decisionModel(refusingRequestsWith("blocked"))
                .refusedScore(null)
                .build();

        assertThatThrownBy(() -> scoringModel.scoreAll(
                        List.of(TextSegment.from("relevant"), TextSegment.from("blocked")), "query"))
                .isInstanceOf(ContentFilteredException.class);
        assertThat(scoringModel.scoreAsync(ScoringRequest.builder()
                        .documents(List.of("relevant", "blocked"))
                        .query("query")
                        .build()))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(ContentFilteredException.class);
    }

    @Test
    void should_fail_async_scoring_when_scoring_a_refused_segment_alone_fails() {

        MockDecisionModel decisionModel = MockDecisionModel.thatAnswersQuestions(question -> RefusalAnswer.of())
                .thenFails(new RuntimeException("down"))
                .thenRepeats();

        assertThat(new DecisionScoringModel(decisionModel)
                        .scoreAsync(ScoringRequest.builder()
                                .documents(List.of("first", "second"))
                                .query("query")
                                .build()))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableThat()
                .havingRootCause()
                .withMessage("down");
    }

    @Test
    void should_score_segments_refused_only_together_when_the_refused_score_is_null() {

        MockDecisionModel decisionModel = refusingRequestsWithSeveralSegments();
        ScoringModel scoringModel = DecisionScoringModel.builder()
                .decisionModel(decisionModel)
                .refusedScore(null)
                .build();

        Response<List<Double>> response =
                scoringModel.scoreAll(List.of(TextSegment.from("relevant"), TextSegment.from("other")), "query");

        assertThat(response.content()).containsExactly(0.9, 0.1);
        assertThat(decisionModel.requests())
                .extracting(request -> request.questions().size())
                .containsExactly(2, 1, 1);
    }

    @Test
    void should_score_segments_refused_only_together_asynchronously_when_the_refused_score_is_null() {

        MockDecisionModel decisionModel = refusingRequestsWithSeveralSegments();
        ScoringModel scoringModel = DecisionScoringModel.builder()
                .decisionModel(decisionModel)
                .refusedScore(null)
                .build();

        ScoringResponse response = scoringModel
                .scoreAsync(ScoringRequest.builder()
                        .documents(List.of("relevant", "other"))
                        .query("query")
                        .build())
                .join();

        assertThat(response.scores()).containsExactly(0.9, 0.1);
        assertThat(decisionModel.requests()).hasSize(3);
    }

    @Test
    void should_name_the_position_of_a_segment_that_is_still_refused() {

        ScoringModel scoringModel = DecisionScoringModel.builder()
                .decisionModel(refusingRequestsWith("blocked"))
                .refusedScore(null)
                .build();

        assertThatThrownBy(() -> scoringModel.scoreAll(
                        List.of(TextSegment.from("relevant"), TextSegment.from("other"), TextSegment.from("blocked")),
                        "query"))
                .isInstanceOf(ContentFilteredException.class)
                .hasMessage("The decision model refused to score the segment at index 2");
    }

    @Test
    void should_fail_async_scoring_as_soon_as_scoring_a_segment_alone_fails() {

        CountDownLatch release = new CountDownLatch(1);
        MockDecisionModel decisionModel = MockDecisionModel.thatAnswersQuestions(question -> RefusalAnswer.of())
                .thenFails(new RuntimeException("down"))
                .thenAnswers((DecisionRequest request) -> {
                    await(release); // the other segment is still being scored
                    return Map.of("document1", YesNoAnswer.from(0.5));
                });
        try {
            CompletableFuture<ScoringResponse> future = new DecisionScoringModel(decisionModel)
                    .scoreAsync(ScoringRequest.builder()
                            .documents(List.of("first", "second"))
                            .query("query")
                            .build());

            assertThat(future)
                    .failsWithin(Duration.ofSeconds(5))
                    .withThrowableThat()
                    .havingRootCause()
                    .withMessage("down");
        } finally {
            release.countDown();
        }
    }

    @Test
    void should_not_send_more_requests_once_async_scoring_is_cancelled() throws InterruptedException {

        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<CompletableFuture<ScoringResponse>> scoring = new AtomicReference<>();
        AtomicReference<Thread> segmentsAloneThread = new AtomicReference<>();
        MockDecisionModel decisionModel = MockDecisionModel.thatAnswers((DecisionRequest request) -> {
                    await(started);
                    return Map.of("document1", RefusalAnswer.of(), "document2", RefusalAnswer.of());
                })
                .thenAnswersQuestions(question -> YesNoAnswer.from(0.5))
                .thenRepeats();
        DecisionModelListener cancelOnFirstSegmentAlone = new DecisionModelListener() {
            @Override
            public void onRequest(DecisionModelRequestContext requestContext) {
                if (requestContext.decisionRequest().questions().size() == 1) {
                    segmentsAloneThread.set(Thread.currentThread());
                    scoring.get().cancel(true);
                }
            }
        };
        decisionModel.withListeners(cancelOnFirstSegmentAlone);

        scoring.set(new DecisionScoringModel(decisionModel)
                .scoreAsync(ScoringRequest.builder()
                        .documents(List.of("first", "second"))
                        .query("query")
                        .build()));
        started.countDown();

        assertThat(scoring.get()).failsWithin(Duration.ofSeconds(5));
        // the cancellation completes the future before the first segment alone is sent,
        // so wait until the thread that sends the segments alone is done
        segmentsAloneThread.get().join(5_000);
        assertThat(segmentsAloneThread.get().isAlive()).isFalse();
        assertThat(decisionModel.requests()).hasSize(2); // the batch and the first segment alone, not the second
    }

    @Test
    void should_keep_the_invocation_id_when_scoring_segments_alone_asynchronously() {

        UUID invocationId = UUID.randomUUID();
        List<UUID> invocationIds = new CopyOnWriteArrayList<>();
        MockDecisionModel decisionModel = refusingRequestsWith("blocked");
        decisionModel.withListeners(new DecisionModelListener() {
            @Override
            public void onRequest(DecisionModelRequestContext requestContext) {
                invocationIds.add(requestContext.invocationId());
            }
        });
        ScoringModel scoringModel = new DecisionScoringModel(decisionModel);

        CompletableFuture<ScoringResponse> future = CurrentInvocation.callWithId(
                invocationId,
                () -> scoringModel.scoreAsync(ScoringRequest.builder()
                        .documents(List.of("relevant", "blocked"))
                        .query("query")
                        .build()));
        future.join();

        assertThat(invocationIds).hasSize(3).containsOnly(invocationId);
    }

    @Test
    void should_score_in_batches_with_custom_question_template() {

        ScoringModel scoringModel = DecisionScoringModel.builder()
                .decisionModel(decisionModel)
                .maxSegmentsPerRequest(2)
                .questionTemplate(PromptTemplate.from("Is this document useful? {{document}}"))
                .build();

        Response<List<Double>> response = scoringModel.scoreAll(
                List.of(
                        TextSegment.from("relevant 1"),
                        TextSegment.from("other"),
                        TextSegment.from("relevant 2")),
                "query");

        assertThat(response.content()).containsExactly(0.9, 0.1, 0.9);
        assertThat(decisionModel.requests()).hasSize(2);
        assertThat(decisionModel.requests().get(1).questions())
                .containsOnlyKeys("document1")
                .containsEntry("document1", YesNoQuestion.from("Is this document useful? relevant 2"));
    }

    @Test
    void should_score_up_to_20_segments_per_request_by_default() {

        List<TextSegment> segments = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            segments.add(TextSegment.from("relevant " + i));
        }

        Response<List<Double>> response = new DecisionScoringModel(decisionModel).scoreAll(segments, "query");

        assertThat(response.content()).hasSize(50).containsOnly(0.9);
        assertThat(decisionModel.requests())
                .extracting(request -> request.questions().size())
                .containsExactly(20, 20, 10);
    }

    @Test
    void should_sum_token_usage_of_batches() {

        ScoringModel scoringModel = DecisionScoringModel.builder()
                .decisionModel(reporting(decisionModel, new TokenUsage(10, 1), null, null))
                .maxSegmentsPerRequest(2)
                .build();

        Response<List<Double>> response = scoringModel.scoreAll(
                List.of(TextSegment.from("relevant"), TextSegment.from("other"), TextSegment.from("relevant")),
                "query");

        assertThat(response.tokenUsage()).isEqualTo(new TokenUsage(20, 2));
    }

    @Test
    void should_return_no_scores_for_no_segments() {

        Response<List<Double>> response = new DecisionScoringModel(decisionModel).scoreAll(List.of(), "query");

        assertThat(response.content()).isEmpty();
        assertThat(decisionModel.requests()).isEmpty();
    }

    @Test
    void should_score_asynchronously() {

        ScoringModel scoringModel = DecisionScoringModel.builder()
                .decisionModel(reporting(decisionModel, new TokenUsage(10, 1), null, null))
                .maxSegmentsPerRequest(2)
                .build();

        ScoringResponse response = scoringModel
                .scoreAsync(ScoringRequest.builder()
                        .documents(List.of("relevant", "other", "relevant"))
                        .query("query")
                        .build())
                .join();

        assertThat(response.scores()).containsExactly(0.9, 0.1, 0.9);
        assertThat(response.tokenUsage()).isEqualTo(new TokenUsage(20, 2));
    }

    @Test
    void should_pass_model_name_of_async_request_to_decision_model() {

        new DecisionScoringModel(decisionModel)
                .scoreAsync(ScoringRequest.builder()
                        .documents(List.of("relevant"))
                        .query("query")
                        .parameters(DefaultScoringRequestParameters.builder()
                                .modelName("my-model")
                                .build())
                        .build())
                .join();

        assertThat(decisionModel.request().modelName()).isEqualTo("my-model");
    }

    @Test
    void should_fail_async_scoring_when_response_has_no_answer() {

        DecisionModel withoutAnswers =
                MockDecisionModel.thatAnswers(Map.of("unknown", YesNoAnswer.from(0.9)));

        assertThat(new DecisionScoringModel(withoutAnswers)
                        .scoreAsync(ScoringRequest.builder()
                                .documents(List.of("text"))
                                .query("query")
                                .build()))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(InvalidDecisionResponseException.class);
    }

    @Test
    void should_require_document_in_question_template() {

        assertThatThrownBy(() -> DecisionScoringModel.builder()
                        .decisionModel(decisionModel)
                        .questionTemplate(PromptTemplate.from("Is it relevant?"))
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("{{document}}");
    }

    @Test
    void should_reject_question_template_with_unknown_variables() {

        assertThatThrownBy(() -> DecisionScoringModel.builder()
                        .decisionModel(decisionModel)
                        .questionTemplate(PromptTemplate.from("Does {{document}} answer {{question}}?"))
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("can only use the {{document}} variable");
    }

    @Test
    void should_propagate_decision_model_errors() {

        ScoringModel scoringModel =
                new DecisionScoringModel(
                        MockDecisionModel.thatFails(new RuntimeException("down")).thenRepeats());

        assertThatThrownBy(() -> scoringModel.scoreAll(List.of(TextSegment.from("text")), "query"))
                .hasMessage("down");
        assertThat(scoringModel.scoreAsync(ScoringRequest.builder()
                        .documents(List.of("text"))
                        .query("query")
                        .build()))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableThat()
                .havingRootCause()
                .withMessage("down");
    }

    @Test
    void should_cancel_decision_model_call_when_async_scoring_is_cancelled() {

        CompletableFuture<DecisionResponse> inFlight = new CompletableFuture<>();
        MockDecisionModel pending = spy(MockDecisionModel.thatAnswersYesNoQuestions(question -> 0.5)); // its answer never arrives
        doReturn(inFlight).when(pending).doDecideAsync(any());

        new DecisionScoringModel(pending)
                .scoreAsync(ScoringRequest.builder()
                        .documents(List.of("text"))
                        .query("query")
                        .build())
                .cancel(true);

        assertThat(inFlight).isCancelled();
    }

    @Test
    void should_fail_async_scoring_and_cancel_other_batches_when_a_batch_fails() {

        CompletableFuture<DecisionResponse> pending = new CompletableFuture<>();
        MockDecisionModel decisionModel =
                spy(MockDecisionModel.thatAnswersYesNoQuestions(question -> 0.5)); // the second batch fails
        doAnswer(invocation -> ((DecisionRequest) invocation.getArgument(0))
                                .questions().values().stream()
                                        .anyMatch(question -> question.text().contains("second"))
                        ? CompletableFuture.failedFuture(new RuntimeException("down"))
                        : pending)
                .when(decisionModel)
                .doDecideAsync(any());

        CompletableFuture<ScoringResponse> response = DecisionScoringModel.builder()
                .decisionModel(decisionModel)
                .maxSegmentsPerRequest(1)
                .build()
                .scoreAsync(ScoringRequest.builder()
                        .documents(List.of("first", "second"))
                        .query("query")
                        .build());

        assertThat(response)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableThat()
                .havingRootCause()
                .withMessage("down");
        assertThat(pending).isCancelled();
    }

    @Test
    void should_validate_configuration() {

        assertThatThrownBy(() -> new DecisionScoringModel((DecisionModel) null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("decisionModel");
        assertThatThrownBy(() -> DecisionScoringModel.builder()
                        .decisionModel(decisionModel)
                        .maxSegmentsPerRequest(0)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxSegmentsPerRequest");
        for (double refusedScore : new double[] {-0.1, 1.5, Double.NaN}) {
            assertThatThrownBy(() -> DecisionScoringModel.builder()
                            .decisionModel(decisionModel)
                            .refusedScore(refusedScore)
                            .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("refusedScore");
        }
        for (double refusedScore : new double[] {0.0, 1.0}) {
            DecisionScoringModel.builder()
                    .decisionModel(decisionModel)
                    .refusedScore(refusedScore)
                    .build();
        }
    }

    // every question of a request with several segments is refused, as when segments are blocked only in combination
    private static MockDecisionModel refusingRequestsWithSeveralSegments() {
        return MockDecisionModel.thatAnswers((DecisionRequest request) -> {
                    Map<String, DecisionAnswer> answers = new HashMap<>();
                    request.questions()
                            .forEach((name, question) -> answers.put(
                                    name,
                                    request.questions().size() > 1
                                            ? RefusalAnswer.of()
                                            : YesNoAnswer.from(question.text().contains("relevant") ? 0.9 : 0.1)));
                    return answers;
                })
                .thenRepeats();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // like Google's decision models: every question of a request is refused when one segment contains the word
    private static MockDecisionModel refusingRequestsWith(String word) {
        return MockDecisionModel.thatAnswers((DecisionRequest request) -> {
                    boolean refused = request.questions().values().stream()
                            .anyMatch(question -> question.text().contains(word));
                    Map<String, DecisionAnswer> answers = new HashMap<>();
                    request.questions()
                            .forEach((name, question) -> answers.put(
                                    name,
                                    refused
                                            ? RefusalAnswer.of()
                                            : YesNoAnswer.from(question.text().contains("relevant") ? 0.9 : 0.1)));
                    return answers;
                })
                .thenRepeats();
    }

    @SuppressWarnings("unchecked")
    private static MockDecisionModel reporting(
            MockDecisionModel model, TokenUsage tokenUsage, String modelName, ModelProvider provider) {
        MockDecisionModel reporting = spy(model); // a decision model that reports token usage, a model name and a provider
        doAnswer(invocation -> withMetadata((DecisionResponse) invocation.callRealMethod(), tokenUsage, modelName))
                .when(reporting)
                .doDecide(any());
        doAnswer(invocation -> ((CompletableFuture<DecisionResponse>) invocation.callRealMethod())
                        .thenApply(response -> withMetadata(response, tokenUsage, modelName)))
                .when(reporting)
                .doDecideAsync(any());
        if (provider != null) {
            doReturn(provider).when(reporting).provider();
        }
        return reporting;
    }

    private static DecisionResponse withMetadata(DecisionResponse response, TokenUsage tokenUsage, String modelName) {
        return DecisionResponse.builder()
                .answers(response.answers())
                .tokenUsage(tokenUsage)
                .modelName(modelName)
                .build();
    }
}
