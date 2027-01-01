package dev.langchain4j.model.cohere;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CohereModelBuilderTest {

    @Test
    void embeddingModelBuilder_toString_should_mask_api_key() {
        String toString = CohereEmbeddingModel.builder()
                .apiKey("secret-api-key")
                .modelName("embed-english-v3.0")
                .toString();

        assertThat(toString).doesNotContain("secret-api-key").contains("apiKey=********");
    }

    @Test
    void embeddingModelBuilder_toString_should_render_null_api_key_as_null() {
        String toString = new CohereEmbeddingModel.CohereEmbeddingModelBuilder().toString();

        assertThat(toString).contains("apiKey=null");
    }

    @Test
    void scoringModelBuilder_toString_should_mask_api_key() {
        String toString = CohereScoringModel.builder()
                .apiKey("secret-api-key")
                .modelName("rerank-english-v3.0")
                .toString();

        assertThat(toString).doesNotContain("secret-api-key").contains("apiKey=********");
    }

    @Test
    void scoringModelBuilder_toString_should_render_null_api_key_as_null() {
        String toString = new CohereScoringModel.CohereScoringModelBuilder().toString();

        assertThat(toString).contains("apiKey=null");
    }

    @Test
    void clientBuilder_toString_should_mask_api_key() {
        String toString = CohereClient.builder().apiKey("secret-api-key").toString();

        assertThat(toString).doesNotContain("secret-api-key").contains("apiKey=********");
    }

    @Test
    void clientBuilder_toString_should_render_null_api_key_as_null() {
        String toString = CohereClient.builder().toString();

        assertThat(toString).contains("apiKey=null");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void embeddingModelBuilder_should_reject_max_segments_per_batch_below_one(int maxSegmentsPerBatch) {
        assertThatThrownBy(() -> CohereEmbeddingModel.builder()
                        .apiKey("test-api-key")
                        .modelName("embed-english-v3.0")
                        .maxSegmentsPerBatch(maxSegmentsPerBatch)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxSegmentsPerBatch");
    }

    @Test
    void embeddingModelBuilder_should_accept_max_segments_per_batch_of_one() {
        assertThatNoException()
                .isThrownBy(() -> CohereEmbeddingModel.builder()
                        .apiKey("test-api-key")
                        .modelName("embed-english-v3.0")
                        .maxSegmentsPerBatch(1)
                        .build());
    }
}
