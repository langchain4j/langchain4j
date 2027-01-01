package dev.langchain4j.model.voyageai;

import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class VoyageAiEmbeddingModelBuilderTest {

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void builder_should_reject_max_segments_per_batch_below_one(int maxSegmentsPerBatch) {
        assertThatThrownBy(() -> VoyageAiEmbeddingModel.builder()
                        .apiKey("test-api-key")
                        .modelName("voyage-3")
                        .maxSegmentsPerBatch(maxSegmentsPerBatch)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxSegmentsPerBatch");
    }

    @Test
    void builder_should_accept_max_segments_per_batch_of_one() {
        assertThatNoException()
                .isThrownBy(() -> VoyageAiEmbeddingModel.builder()
                        .apiKey("test-api-key")
                        .modelName("voyage-3")
                        .maxSegmentsPerBatch(1)
                        .build());
    }
}
