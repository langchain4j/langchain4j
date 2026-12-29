package dev.langchain4j.model.mistralai;

import static dev.langchain4j.model.mistralai.MistralAiEmbeddingModelName.MISTRAL_EMBED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.model.output.Response;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MistralAiEmbeddingModelTest {

    private static final List<TextSegment> SEGMENTS = List.of(TextSegment.from("A"), TextSegment.from("B"));

    @Test
    void should_return_embeddings_in_input_order_when_response_is_out_of_order() {
        // given
        MistralAiEmbeddingModel model = modelWithData("""
                [
                    {"index": 1, "embedding": [2.0]},
                    {"index": 0, "embedding": [1.0]}
                ]
                """);

        // when
        Response<List<Embedding>> response = model.embedAll(SEGMENTS);

        // then
        assertThat(response.content()).containsExactly(Embedding.from(List.of(1.0f)), Embedding.from(List.of(2.0f)));
        assertThat(response.tokenUsage().totalTokenCount()).isEqualTo(2);
    }

    @Test
    void should_preserve_response_order_when_all_indexes_are_absent() {
        // given
        MistralAiEmbeddingModel model = modelWithData("""
                [
                    {"embedding": [2.0]},
                    {"index": null, "embedding": [1.0]}
                ]
                """);

        // when
        Response<List<Embedding>> response = model.embedAll(SEGMENTS);

        // then
        assertThat(response.content()).containsExactly(Embedding.from(List.of(2.0f)), Embedding.from(List.of(1.0f)));
    }

    @ParameterizedTest
    @CsvSource(
            value = {"null, 1", "0, null", "0, 0", "-1, 1", "0, 2"},
            nullValues = "null")
    void should_reject_mixed_duplicate_or_out_of_range_indexes(Integer firstIndex, Integer secondIndex) {
        // given
        MistralAiEmbeddingModel model = modelWithData("""
                [
                    {"index": %s, "embedding": [1.0]},
                    {"index": %s, "embedding": [2.0]}
                ]
                """.formatted(firstIndex, secondIndex));

        // when / then
        assertThatThrownBy(() -> model.embedAll(SEGMENTS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("index");
    }

    @Test
    void should_reject_missing_embeddings() {
        // given
        MistralAiEmbeddingModel model = modelWithData("""
                [{"index": 0, "embedding": [1.0]}]
                """);

        // when / then
        assertThatThrownBy(() -> model.embedAll(SEGMENTS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("embedding");
    }

    private static MistralAiEmbeddingModel modelWithData(String data) {
        String jsonResponse = """
                {
                    "data": %s,
                    "model": "mistral-embed",
                    "usage": {"prompt_tokens": 2, "total_tokens": 2}
                }
                """.formatted(data);
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(SuccessfulHttpResponse.builder()
                .statusCode(200)
                .body(jsonResponse)
                .build());

        return MistralAiEmbeddingModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .apiKey("test-api-key")
                .modelName(MISTRAL_EMBED)
                .build();
    }
}
