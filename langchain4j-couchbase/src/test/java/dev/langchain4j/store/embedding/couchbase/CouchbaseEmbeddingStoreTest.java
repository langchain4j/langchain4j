package dev.langchain4j.store.embedding.couchbase;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Answers.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import org.junit.jupiter.api.Test;

class CouchbaseEmbeddingStoreTest {

    @Test
    void should_fail_search_with_filter_without_querying_the_cluster() {
        // created without a constructor: the store has no cluster, so any cluster access would fail differently
        CouchbaseEmbeddingStore store =
                mock(CouchbaseEmbeddingStore.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));

        EmbeddingSearchRequest request = EmbeddingSearchRequest.builder()
                .queryEmbedding(Embedding.from(new float[] {1f, 2f}))
                .filter(metadataKey("userId").isEqualTo("1"))
                .build();

        assertThatThrownBy(() -> store.search(request))
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessage("CouchbaseEmbeddingStore does not support EmbeddingSearchRequest.filter(). "
                        + "Use an embedding store that supports filtering by metadata.");
    }
}
