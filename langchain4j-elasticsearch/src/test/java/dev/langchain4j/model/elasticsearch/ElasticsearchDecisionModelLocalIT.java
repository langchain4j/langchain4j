package dev.langchain4j.model.elasticsearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import dev.langchain4j.exception.ModelNotFoundException;
import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.YesNoQuestion;
import java.io.IOException;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Runs against a local Elasticsearch 9.6 started by Testcontainers. Without the Elastic Inference Service there is no
 * decision endpoint to answer, so this test checks the transport: the request reaches the decision task of
 * Elasticsearch and its error response is mapped, with any 9.x client.
 */
class ElasticsearchDecisionModelLocalIT {

    private static final String ELASTICSEARCH_VERSION = "9.6.0";

    private static ElasticsearchContainer elasticsearch;
    private static ElasticsearchClient client;

    @BeforeAll
    static void startElasticsearch() {
        elasticsearch = new ElasticsearchContainer(
                        DockerImageName.parse("docker.elastic.co/elasticsearch/elasticsearch")
                                .withTag(ELASTICSEARCH_VERSION))
                .withEnv("xpack.security.enabled", "false")
                .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m");
        elasticsearch.start();
        client = ElasticsearchClient.of(config -> config.host("http://" + elasticsearch.getHttpHostAddress()));
    }

    @AfterAll
    static void stopElasticsearch() throws IOException {
        if (client != null) {
            client.close();
        }
        if (elasticsearch != null) {
            elasticsearch.stop();
        }
    }

    private static DecisionModel model(String inferenceId) {
        return ElasticsearchDecisionModel.builder()
                .client(client)
                .inferenceId(inferenceId)
                .timeout(Duration.ofSeconds(10))
                .build();
    }

    private static DecisionRequest request() {
        return DecisionRequest.builder()
                .input("You won a free cruise, click here!")
                .question("spam", YesNoQuestion.from("Is this message spam?"))
                .build();
    }

    @Test
    void should_map_missing_inference_endpoint_to_model_not_found() {
        assertThatThrownBy(() -> model("does-not-exist").decide(request()))
                .isInstanceOf(ModelNotFoundException.class)
                .hasCauseInstanceOf(ElasticsearchException.class)
                .hasMessageContaining("does-not-exist");
    }

    @Test
    void should_map_missing_inference_endpoint_to_model_not_found_asynchronously() {
        assertThat(model("does-not-exist").decideAsync(request()))
                .failsWithin(Duration.ofSeconds(30))
                .withThrowableThat()
                .havingCause()
                .isInstanceOf(ModelNotFoundException.class)
                .withMessageContaining("does-not-exist");
    }
}
