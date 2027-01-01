package dev.langchain4j.store.embedding.elasticsearch;

import static dev.langchain4j.internal.Utils.randomUUID;
import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ElasticsearchEmbeddingStoreNestedKnnIT {

    private static final ElasticsearchClientHelper helper = new ElasticsearchClientHelper();
    private static final String index = randomUUID();

    @BeforeAll
    static void createIndex() throws IOException {
        helper.startServices();
        helper.client
                .indices()
                .create(c -> c.index(index)
                        .mappings(m -> m.properties(
                                "paragraph",
                                p -> p.nested(n -> n.properties("vector", v -> v.denseVector(d -> d.dims(2)))
                                        .properties("text", t -> t.text(f -> f))))));
        helper.client.index(i -> i.index(index)
                .id("a")
                .document(Map.of(
                        "metadata",
                        Map.of("group", 1),
                        "paragraph",
                        List.of(
                                Map.of("text", "unrelated", "vector", List.of(0f, 1f)),
                                Map.of("text", "nearest", "vector", List.of(1f, 0f), "metadata", Map.of("page", 2))))));
        helper.client.index(i -> i.index(index)
                .id("b")
                .document(Map.of(
                        "metadata",
                        Map.of("group", 2),
                        "paragraph",
                        List.of(Map.of("text", "second", "vector", List.of(0.6f, 0.8f))))));
        helper.refreshIndex(index);
    }

    @AfterAll
    static void close() throws IOException {
        try {
            helper.removeDataStore(index);
        } finally {
            helper.stopServices();
        }
    }

    @Test
    void should_return_the_nearest_paragraph_of_each_parent() {
        List<EmbeddingMatch<TextSegment>> matches = search(2, 0.0);
        assertThat(matches).extracting(EmbeddingMatch::embeddingId).containsExactly("a", "b");
        assertThat(matches).extracting(match -> match.embedded().text()).containsExactly("nearest", "second");
        assertThat(matches.get(0).embedded().metadata().getInteger("page")).isEqualTo(2);
        assertThat(matches.get(0).score()).isGreaterThan(matches.get(1).score());
        assertThat(matches.get(0).embedding().vector()).containsExactly(1f, 0f);
    }

    @Test
    void should_limit_and_filter_parent_hits_by_score() {
        assertThat(search(1, 0.0)).extracting(EmbeddingMatch::embeddingId).containsExactly("a");
        assertThat(search(2, 0.95)).extracting(EmbeddingMatch::embeddingId).containsExactly("a");
    }

    @Test
    void should_filter_on_the_parent_and_return_the_child_without_requiring_metadata() {
        var matches = store(false)
                .search(EmbeddingSearchRequest.builder()
                        .queryEmbedding(Embedding.from(new float[] {1f, 0f}))
                        .filter(metadataKey("group").isEqualTo(2))
                        .maxResults(1)
                        .build())
                .matches();
        assertThat(matches).extracting(EmbeddingMatch::embeddingId).containsExactly("b");
        assertThat(matches.get(0).embedded().text()).isEqualTo("second");
        assertThat(matches.get(0).embedded().metadata().toMap()).isEmpty();
        if (helper.isGTENineTwo()) {
            assertThat(matches.get(0).embedding().vector()).isEmpty();
        }
    }

    @Test
    void should_reject_a_blank_nested_path() {
        assertThatThrownBy(() -> ElasticsearchConfigurationKnn.builder().nestedPath(" "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nestedPath");
    }

    @Test
    void should_keep_flat_search_as_the_default() throws IOException {
        String flatIndex = randomUUID();
        helper.client
                .indices()
                .create(c ->
                        c.index(flatIndex).mappings(m -> m.properties("vector", v -> v.denseVector(d -> d.dims(2)))));
        try {
            var flatStore = ElasticsearchEmbeddingStore.builder()
                    .client(helper.client)
                    .indexName(flatIndex)
                    .build();
            Embedding query = Embedding.from(new float[] {1f, 0f});
            String id = flatStore.add(query, TextSegment.from("flat text"));
            helper.refreshIndex(flatIndex);
            var matches = flatStore
                    .search(EmbeddingSearchRequest.builder()
                            .queryEmbedding(query)
                            .build())
                    .matches();
            assertThat(matches).extracting(EmbeddingMatch::embeddingId).containsExactly(id);
            assertThat(matches.get(0).embedded().text()).isEqualTo("flat text");
        } finally {
            helper.removeDataStore(flatIndex);
        }
    }

    private ElasticsearchEmbeddingStore store(boolean includeVector) {
        return ElasticsearchEmbeddingStore.builder()
                .client(helper.client)
                .indexName(index)
                .configuration(ElasticsearchConfigurationKnn.builder()
                        .nestedPath("paragraph")
                        .includeVectorResponse(includeVector)
                        .build())
                .build();
    }

    private List<EmbeddingMatch<TextSegment>> search(int maxResults, double minScore) {
        return store(helper.isGTENineTwo())
                .search(EmbeddingSearchRequest.builder()
                        .queryEmbedding(Embedding.from(new float[] {1f, 0f}))
                        .maxResults(maxResults)
                        .minScore(minScore)
                        .build())
                .matches();
    }
}
