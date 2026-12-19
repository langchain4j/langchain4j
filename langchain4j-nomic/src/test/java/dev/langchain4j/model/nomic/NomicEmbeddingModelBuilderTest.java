package dev.langchain4j.model.nomic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NomicEmbeddingModelBuilderTest {

    @Test
    void toString_should_mask_api_key() {
        String toString = NomicEmbeddingModel.builder()
                .apiKey("secret-api-key")
                .modelName("nomic-embed-text-v1.5")
                .toString();

        assertThat(toString).doesNotContain("secret-api-key").contains("apiKey=********");
    }

    @Test
    void toString_should_render_null_api_key_as_null() {
        String toString = new NomicEmbeddingModel.NomicEmbeddingModelBuilder().toString();

        assertThat(toString).contains("apiKey=null");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void builder_should_reject_max_segments_per_batch_below_one(int maxSegmentsPerBatch) {
        assertThatThrownBy(() -> NomicEmbeddingModel.builder()
                        .apiKey("test-api-key")
                        .modelName("nomic-embed-text-v1.5")
                        .maxSegmentsPerBatch(maxSegmentsPerBatch)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxSegmentsPerBatch");
    }

    @Test
    void builder_should_accept_max_segments_per_batch_of_one() {
        assertThatNoException()
                .isThrownBy(() -> NomicEmbeddingModel.builder()
                        .apiKey("test-api-key")
                        .modelName("nomic-embed-text-v1.5")
                        .maxSegmentsPerBatch(1)
                        .build());
    }
}
