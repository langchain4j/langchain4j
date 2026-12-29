package dev.langchain4j.model.jina;

import static java.util.Collections.emptyMap;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import java.util.List;
import org.junit.jupiter.api.Test;

class JinaEmbeddingModelTest {

    @Test
    void should_return_embeddings_in_the_order_of_the_inputs_when_the_response_is_out_of_order() {
        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(SuccessfulHttpResponse.builder()
                .statusCode(200)
                .headers(emptyMap())
                .body("""
                        {
                          "model": "jina-embeddings-v3",
                          "data": [
                            {"object": "embedding", "index": 1, "embedding": [2.0, 2.0]},
                            {"object": "embedding", "index": 0, "embedding": [1.0, 1.0]}
                          ],
                          "usage": {"total_tokens": 2}
                        }
                        """)
                .build());

        JinaEmbeddingModel model = JinaEmbeddingModel.builder()
                .apiKey("test-key")
                .modelName("jina-embeddings-v3")
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .build();

        // when
        List<Embedding> result = model.embedAll(List.of(TextSegment.from("first"), TextSegment.from("second")))
                .content();

        // then
        assertThat(result).extracting(Embedding::vector).containsExactly(new float[] {1f, 1f}, new float[] {2f, 2f});
    }
}
