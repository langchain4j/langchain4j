package dev.langchain4j.model.elasticsearch;

import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.common.AbstractDecisionModelIT;
import dev.langchain4j.model.decision.listener.DecisionModelListener;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.DecisionRequestParameters;
import dev.langchain4j.model.decision.request.YesNoQuestion;
import dev.langchain4j.model.decision.response.DecisionResponse;
import java.io.IOException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Runs the common decision model tests against an Elasticsearch cluster with the Elastic Inference Service (for
 * example Elastic Cloud).
 * <p>
 * It uses the inference endpoint named by {@code ELASTICSEARCH_DECISION_INFERENCE_ID}. If that variable is not set,
 * it creates (once) a decision endpoint with the service {@code elastic} and the model {@code jina-decision-v1}.
 */
@EnabledIfEnvironmentVariable(named = "ELASTICSEARCH_CLOUD_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "ELASTICSEARCH_CLOUD_API_KEY", matches = ".+")
class ElasticsearchDecisionModelIT extends AbstractDecisionModelIT {

    private static final String DEFAULT_INFERENCE_ID = "langchain4j-decision-it";

    private static final YesNoQuestion SPAM = YesNoQuestion.from("Is this message spam?");

    private static ElasticsearchClient client;
    private static String inferenceId;

    @BeforeAll
    static void createClientAndEndpoint() throws IOException {
        client = ElasticsearchClient.of(config -> config.host(System.getenv("ELASTICSEARCH_CLOUD_URL"))
                .apiKey(System.getenv("ELASTICSEARCH_CLOUD_API_KEY")));

        String configuredInferenceId = System.getenv("ELASTICSEARCH_DECISION_INFERENCE_ID");
        inferenceId = isNullOrBlank(configuredInferenceId) ? DEFAULT_INFERENCE_ID : configuredInferenceId;
        if (isNullOrBlank(configuredInferenceId) && !endpointExists(inferenceId)) {
            ElasticsearchDecisionTestEndpoints.create(client, inferenceId, "elastic", "jina-decision-v1");
        }
    }

    private static boolean endpointExists(String id) throws IOException {
        try {
            ElasticsearchDecisionTestEndpoints.get(client, id);
            return true;
        } catch (ElasticsearchException e) {
            if (e.status() == 404) {
                return false;
            }
            throw e;
        }
    }

    @AfterAll
    static void closeClient() throws IOException {
        if (client != null) {
            client.close();
        }
    }

    private static ElasticsearchDecisionModel.Builder modelBuilder() {
        return ElasticsearchDecisionModel.builder().client(client).inferenceId(inferenceId);
    }

    @Override
    protected DecisionModel model() {
        return modelBuilder().build();
    }

    @Override
    protected DecisionModel modelWithListener(DecisionModelListener listener) {
        return modelBuilder().listeners(listener).build();
    }

    @Override
    protected boolean reportsProbabilities() {
        return true;
    }

    @Override
    protected boolean supportsModelNames() {
        return false; // the inference endpoint chooses the model
    }

    @Override
    protected String requestModelName() {
        throw new UnsupportedOperationException("ElasticsearchDecisionModel does not use model names");
    }

    @Test
    void should_return_raw_response_body() {

        DecisionResponse response = model().decide(DecisionRequest.builder()
                .input("Congratulations! You won a free cruise, click here!")
                .question("spam", SPAM)
                .build());

        assertThat(response.metadata()).isInstanceOf(ElasticsearchDecisionResponseMetadata.class);
        assertThat(((ElasticsearchDecisionResponseMetadata) response.metadata()).rawResponseBody())
                .contains("\"spam\"");
        assertThat(response.modelName()).isNull();
    }

    @Test
    void should_reject_model_name() {

        DecisionModel model = model();

        assertThatThrownBy(() -> model.decide(DecisionRequest.builder()
                        .input("Hello")
                        .question("spam", SPAM)
                        .parameters(DecisionRequestParameters.builder()
                                .modelName("jina-decision-v1")
                                .build())
                        .build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("inferenceId(...)");
    }

    @Test
    void should_report_elastic_as_provider() {

        assertThat(model().provider()).isEqualTo(ModelProvider.ELASTIC);
    }
}
