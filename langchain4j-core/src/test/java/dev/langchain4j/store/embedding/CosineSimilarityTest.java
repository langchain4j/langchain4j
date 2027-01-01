package dev.langchain4j.store.embedding;

import static org.assertj.core.data.Percentage.withPercentage;

import dev.langchain4j.data.embedding.Embedding;
import java.util.stream.Stream;
import org.assertj.core.api.WithAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class CosineSimilarityTest implements WithAssertions {
    @Test
    void bad() {
        Embedding embeddingA = Embedding.from(new float[] {1, 1, 1});
        Embedding embeddingB = Embedding.from(new float[] {1, 1, 1, 1});

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> CosineSimilarity.between(embeddingA, embeddingB))
                .withMessage("Length of vector a (3) must be equal to the length of vector b (4)");
    }

    @Test
    void zeros() {
        Embedding embeddingA = Embedding.from(new float[] {0, 0, 0});
        Embedding embeddingB = Embedding.from(new float[] {0, 0, 0});

        assertThat(CosineSimilarity.between(embeddingA, embeddingB)).isCloseTo(0, withPercentage(1));
    }

    @Test
    void should_calculate_cosine_similarity() {
        Embedding embeddingA = Embedding.from(new float[] {1, -1, 1});
        Embedding embeddingB = Embedding.from(new float[] {-1, 1, -1});

        assertThat(CosineSimilarity.between(embeddingA, embeddingA)).isCloseTo(1, withPercentage(1));
        assertThat(CosineSimilarity.between(embeddingA, embeddingB)).isCloseTo(-1, withPercentage(1));
    }

    @Test
    void should_calculate_cosine_similarity_for_large_finite_values() {
        Embedding embeddingA = Embedding.from(new float[] {6e20f, -8e20f});
        Embedding embeddingB = Embedding.from(new float[] {-6e20f, 8e20f});

        assertThat(CosineSimilarity.between(embeddingA, embeddingA)).isCloseTo(1, withPercentage(1));
        assertThat(CosineSimilarity.between(embeddingA, embeddingB)).isCloseTo(-1, withPercentage(1));
    }

    @Test
    void should_calculate_cosine_similarity_for_orthogonal_vectors_with_large_finite_values() {
        Embedding embeddingA = Embedding.from(new float[] {Float.MAX_VALUE, Float.MAX_VALUE});
        Embedding embeddingB = Embedding.from(new float[] {Float.MAX_VALUE, -Float.MAX_VALUE});

        assertThat(CosineSimilarity.between(embeddingA, embeddingB)).isCloseTo(0, withPercentage(1));
    }

    @ParameterizedTest
    @MethodSource
    void should_calculate_the_same_similarity_with_a_precalculated_norm(float[] vectorA, float[] vectorB) {
        Embedding embeddingA = Embedding.from(vectorA);
        Embedding embeddingB = Embedding.from(vectorB);

        assertThat(CosineSimilarity.between(embeddingA, embeddingB, CosineSimilarity.norm(embeddingB)))
                .isEqualTo(CosineSimilarity.between(embeddingA, embeddingB));
    }

    static Stream<Arguments> should_calculate_the_same_similarity_with_a_precalculated_norm() {
        return Stream.of(
                Arguments.of(new float[] {0.1f, -0.7f, 0.3f}, new float[] {0.9f, 0.2f, -0.4f}),
                Arguments.of(new float[] {1, 2, 3}, new float[] {0, 0, 0}),
                Arguments.of(new float[] {1e-5f, 0}, new float[] {1e-5f, 0}),
                Arguments.of(new float[] {6e20f, -8e20f}, new float[] {Float.MAX_VALUE, 1}));
    }

    @Test
    void should_fail_with_a_precalculated_norm_when_lengths_differ() {
        Embedding embeddingA = Embedding.from(new float[] {1, 1, 1});
        Embedding embeddingB = Embedding.from(new float[] {1, 1, 1, 1});

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> CosineSimilarity.between(embeddingA, embeddingB, 2))
                .withMessage("Length of vector a (3) must be equal to the length of vector b (4)");
    }

    @Test
    void should_convert_relevance_score_into_cosine_similarity() {
        assertThat(CosineSimilarity.fromRelevanceScore(0)).isEqualTo(-1);
        assertThat(CosineSimilarity.fromRelevanceScore(0.5)).isEqualTo(0);
        assertThat(CosineSimilarity.fromRelevanceScore(1)).isEqualTo(1);
    }
}
