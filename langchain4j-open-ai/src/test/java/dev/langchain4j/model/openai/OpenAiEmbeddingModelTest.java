package dev.langchain4j.model.openai;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.listener.EmbeddingModelListener;
import dev.langchain4j.model.embedding.listener.EmbeddingModelRequestContext;
import dev.langchain4j.model.embedding.listener.EmbeddingModelResponseContext;
import dev.langchain4j.model.embedding.request.EmbeddingRequest;
import dev.langchain4j.model.embedding.response.EmbeddingResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class OpenAiEmbeddingModelTest {

    @Test
    void should_notify_configured_listener() {
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse());

        AtomicReference<EmbeddingModelRequestContext> requestContext = new AtomicReference<>();
        AtomicReference<EmbeddingModelResponseContext> responseContext = new AtomicReference<>();
        EmbeddingModelListener listener = new EmbeddingModelListener() {
            @Override
            public void onRequest(EmbeddingModelRequestContext ctx) {
                requestContext.set(ctx);
            }

            @Override
            public void onResponse(EmbeddingModelResponseContext ctx) {
                responseContext.set(ctx);
            }
        };

        EmbeddingModel model = OpenAiEmbeddingModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .modelName("text-embedding-3-small")
                .listeners(List.of(listener))
                .build();

        model.embed(EmbeddingRequest.builder().input("hello").dimensions(256).build());

        assertThat(requestContext.get()).isNotNull();
        assertThat(requestContext.get().textSegments()).hasSize(1);
        assertThat(requestContext.get().embeddingModel()).isSameAs(model);
        assertThat(requestContext.get().modelProvider()).isEqualTo(dev.langchain4j.model.ModelProvider.OPEN_AI);
        // the listener sees the full request, including per-call parameters
        assertThat(requestContext.get().embeddingRequest().dimensions()).isEqualTo(256);
        assertThat(responseContext.get()).isNotNull();
        assertThat(responseContext.get().response().content()).hasSize(1);
        // request and response share the same attributes map
        assertThat(responseContext.get().attributes())
                .isSameAs(requestContext.get().attributes());
    }

    @Test
    void should_send_custom_parameters() {
        // given
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse());

        EmbeddingModel model = OpenAiEmbeddingModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .modelName("nvidia/nv-embedqa-e5-v5")
                .customParameters(Map.<String, Object>of("input_type", "passage"))
                .build();

        // when
        model.embed("hello");

        // then
        assertThat(mockHttpClient.request().body()).isEqualToIgnoringWhitespace("""
                {
                  "model": "nvidia/nv-embedqa-e5-v5",
                  "input": [
                    "hello"
                  ],
                  "input_type": "passage"
                }
                """);
    }

    @Test
    void should_not_send_custom_parameters_when_absent() {
        // given
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse());

        EmbeddingModel model = OpenAiEmbeddingModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .modelName("text-embedding-3-small")
                .build();

        // when
        model.embed("hello");

        // then
        assertThat(mockHttpClient.request().body()).isEqualToIgnoringWhitespace("""
                {
                  "model": "text-embedding-3-small",
                  "input": [
                    "hello"
                  ]
                }
                """);
    }

    @Test
    void should_not_be_affected_when_custom_parameters_map_is_modified_after_build() {
        // given
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse());
        Map<String, Object> customParameters = new HashMap<>();
        customParameters.put("input_type", "passage");

        EmbeddingModel model = OpenAiEmbeddingModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .modelName("nvidia/nv-embedqa-e5-v5")
                .customParameters(customParameters)
                .build();

        customParameters.put("input_type", "query");
        customParameters.put("truncate", "NONE");

        // when
        model.embed("hello");

        // then
        assertThat(mockHttpClient.request().body()).isEqualToIgnoringWhitespace("""
                {
                  "model": "nvidia/nv-embedqa-e5-v5",
                  "input": [
                    "hello"
                  ],
                  "input_type": "passage"
                }
                """);
    }

    @Test
    void embedAsync_returns_the_embedding_via_the_async_http_path() throws Exception {
        // given
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse());

        EmbeddingModel model = OpenAiEmbeddingModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .modelName("text-embedding-3-small")
                .build();

        // when
        EmbeddingResponse response = model.embedAsync(
                        EmbeddingRequest.builder().input("hello").build())
                .get(5, SECONDS);

        // then
        assertThat(response.embeddings()).hasSize(1);
        assertThat(response.embeddings().get(0).vector()).hasSize(2);
        assertThat(mockHttpClient.request().body()).isEqualToIgnoringWhitespace("""
                {
                  "model": "text-embedding-3-small",
                  "input": [
                    "hello"
                  ]
                }
                """);
    }

    @Test
    void should_order_embeddings_by_response_index_in_sync_path() {
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse("""
                {"index": 1, "embedding": [0.2, 0.3]}
                """, """
                {"index": 0, "embedding": [0.1, 0.2]}
                """));

        EmbeddingModel model = OpenAiEmbeddingModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .modelName("text-embedding-3-small")
                .build();

        EmbeddingResponse response =
                model.embed(EmbeddingRequest.builder().inputs("first", "second").build());

        assertThat(response.embeddings().get(0).vectorAsList()).containsExactly(0.1f, 0.2f);
        assertThat(response.embeddings().get(1).vectorAsList()).containsExactly(0.2f, 0.3f);
    }

    @Test
    void should_order_embeddings_by_response_index_in_async_path() throws Exception {
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse("""
                {"index": 1, "embedding": [0.2, 0.3]}
                """, """
                {"index": 0, "embedding": [0.1, 0.2]}
                """));

        EmbeddingModel model = OpenAiEmbeddingModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .modelName("text-embedding-3-small")
                .build();

        EmbeddingResponse response = model.embedAsync(
                        EmbeddingRequest.builder().inputs("first", "second").build())
                .get(5, SECONDS);

        assertThat(response.embeddings().get(0).vectorAsList()).containsExactly(0.1f, 0.2f);
        assertThat(response.embeddings().get(1).vectorAsList()).containsExactly(0.2f, 0.3f);
    }

    @Test
    void should_order_embeddings_by_response_index_with_batching() {
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse("""
                {"index": 1, "embedding": [0.2, 0.3]}
                """, """
                {"index": 0, "embedding": [0.1, 0.2]}
                """));

        EmbeddingModel model = OpenAiEmbeddingModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .modelName("text-embedding-3-small")
                .maxSegmentsPerBatch(2)
                .build();

        EmbeddingResponse response = model.embed(EmbeddingRequest.builder()
                .inputs("first", "second", "third", "fourth")
                .build());

        assertThat(response.embeddings()).hasSize(4);
        assertThat(response.embeddings().get(0).vectorAsList()).containsExactly(0.1f, 0.2f);
        assertThat(response.embeddings().get(1).vectorAsList()).containsExactly(0.2f, 0.3f);
        assertThat(response.embeddings().get(2).vectorAsList()).containsExactly(0.1f, 0.2f);
        assertThat(response.embeddings().get(3).vectorAsList()).containsExactly(0.2f, 0.3f);
    }

    @Test
    void should_preserve_encounter_order_when_indexes_are_omitted() {
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse("""
                {"embedding": [0.2, 0.3]}
                """, """
                {"embedding": [0.1, 0.2]}
                """));

        EmbeddingModel model = OpenAiEmbeddingModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .modelName("text-embedding-3-small")
                .build();

        EmbeddingResponse response =
                model.embed(EmbeddingRequest.builder().inputs("first", "second").build());

        assertThat(response.embeddings().get(0).vectorAsList()).containsExactly(0.2f, 0.3f);
        assertThat(response.embeddings().get(1).vectorAsList()).containsExactly(0.1f, 0.2f);
    }

    @Test
    void should_reject_mixed_indexes() {
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse("""
                {"index": 0, "embedding": [0.1, 0.2]}
                """, """
                {"embedding": [0.2, 0.3]}
                """));

        EmbeddingModel model = OpenAiEmbeddingModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .modelName("text-embedding-3-small")
                .build();

        assertThatThrownBy(() -> model.embed(
                        EmbeddingRequest.builder().inputs("first", "second").build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mix of indexed and unindexed");
    }

    @Test
    void should_reject_duplicate_indexes() {
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse("""
                {"index": 0, "embedding": [0.1, 0.2]}
                """, """
                {"index": 0, "embedding": [0.2, 0.3]}
                """));

        EmbeddingModel model = OpenAiEmbeddingModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .modelName("text-embedding-3-small")
                .build();

        assertThatThrownBy(() -> model.embed(
                        EmbeddingRequest.builder().inputs("first", "second").build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate index 0");
    }

    @Test
    void should_reject_negative_and_out_of_range_indexes() {
        for (String item :
                List.of("{\"index\": -1, \"embedding\": [0.1, 0.2]}", "{\"index\": 2, \"embedding\": [0.1, 0.2]}")) {
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse(item));
            EmbeddingModel model = OpenAiEmbeddingModel.builder()
                    .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                    .modelName("text-embedding-3-small")
                    .build();

            assertThatThrownBy(() -> model.embed(
                            EmbeddingRequest.builder().input("first").build()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("out of range");
        }
    }

    @Test
    void should_reject_invalid_indexes_in_async_path() {
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(embeddingResponse("""
                {"index": 0, "embedding": [0.1, 0.2]}
                """, """
                {"index": 0, "embedding": [0.2, 0.3]}
                """));

        EmbeddingModel model = OpenAiEmbeddingModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .modelName("text-embedding-3-small")
                .build();

        assertThatThrownBy(() -> model.embedAsync(EmbeddingRequest.builder()
                                .inputs("first", "second")
                                .build())
                        .join())
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("OpenAI embedding response contains duplicate index 0");
    }

    private static SuccessfulHttpResponse embeddingResponse(String... data) {
        String items = data.length == 0 ? "{\"index\": 0, \"embedding\": [0.1, 0.2]}" : String.join(",", data);
        return SuccessfulHttpResponse.builder()
                .statusCode(200)
                .body("""
                        {
                          "model": "text-embedding-3-small",
                          "data": [
                            %s
                          ],
                          "usage": {
                            "prompt_tokens": 1,
                            "total_tokens": 1
                          }
                        }
                        """.formatted(items))
                .build();
    }
}
