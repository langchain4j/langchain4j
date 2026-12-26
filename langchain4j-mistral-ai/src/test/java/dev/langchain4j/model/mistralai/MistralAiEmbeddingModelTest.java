package dev.langchain4j.model.mistralai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import java.util.List;
import org.junit.jupiter.api.Test;

class MistralAiEmbeddingModelTest {

    @Test
    void should_return_empty_embeddings_without_http_call_when_input_list_is_empty() {
        // given
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse());
        MistralAiEmbeddingModel model = model(mockHttpClient);

        // when
        Response<List<Embedding>> response = model.embedAll(List.of());

        // then
        assertThat(response.content()).isEmpty();
        assertThat(response.tokenUsage()).isNull();
        assertThat(mockHttpClient.requests()).isEmpty();
    }

    @Test
    void should_return_empty_embeddings_without_http_call_when_input_list_is_null() {
        // given
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse());
        MistralAiEmbeddingModel model = model(mockHttpClient);

        // when
        Response<List<Embedding>> response = model.embedAll(null);

        // then
        assertThat(response.content()).isEmpty();
        assertThat(response.tokenUsage()).isNull();
        assertThat(mockHttpClient.requests()).isEmpty();
    }

    @Test
    void should_send_single_request_and_return_embeddings_when_input_list_is_not_empty() {
        // given
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse());
        MistralAiEmbeddingModel model = model(mockHttpClient);

        // when
        Response<List<Embedding>> response =
                model.embedAll(List.of(TextSegment.from("hello"), TextSegment.from("world")));

        // then
        assertThat(mockHttpClient.requests()).hasSize(1);
        assertThat(mockHttpClient.request().body()).isEqualToIgnoringWhitespace("""
                {
                  "model": "mistral-embed",
                  "input": ["hello", "world"],
                  "encoding_format": "float"
                }
                """);
        assertThat(response.content()).hasSize(2);
        assertThat(response.content().get(0).vector()).containsExactly(0.1f, 0.2f);
        assertThat(response.content().get(1).vector()).containsExactly(0.3f, 0.4f);
        TokenUsage tokenUsage = response.tokenUsage();
        assertThat(tokenUsage.inputTokenCount()).isEqualTo(3);
        assertThat(tokenUsage.outputTokenCount()).isEqualTo(0);
        assertThat(tokenUsage.totalTokenCount()).isEqualTo(3);
    }

    private static MistralAiEmbeddingModel model(MockHttpClient mockHttpClient) {
        return MistralAiEmbeddingModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .apiKey("test-api-key")
                .modelName("mistral-embed")
                .maxRetries(0)
                .build();
    }

    private static SuccessfulHttpResponse embeddingResponse() {
        String body = """
                {
                  "id": "embd-1",
                  "object": "list",
                  "model": "mistral-embed",
                  "data": [
                    {"object": "embedding", "index": 0, "embedding": [0.1, 0.2]},
                    {"object": "embedding", "index": 1, "embedding": [0.3, 0.4]}
                  ],
                  "usage": {"prompt_tokens": 3, "completion_tokens": 0, "total_tokens": 3}
                }
                """;
        return SuccessfulHttpResponse.builder().statusCode(200).body(body).build();
    }
}
