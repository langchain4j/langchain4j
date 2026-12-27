package dev.langchain4j.store.embedding.mongodb;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Answers.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.EmbeddingStoreAddAllContract;
import dev.langchain4j.store.embedding.EmbeddingStoreRemoveAllContract;
import org.junit.jupiter.api.Test;

class MongoDbEmbeddingStoreContractTest implements EmbeddingStoreAddAllContract, EmbeddingStoreRemoveAllContract {

    @Override
    public EmbeddingStore<TextSegment> embeddingStore() {
        return mock(MongoDbEmbeddingStore.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
    }

    @Test
    void should_reject_contains_string_filter_before_searching() {
        // the store has no MongoDB connection: any call to MongoDB would fail with a NullPointerException
        EmbeddingSearchRequest request = EmbeddingSearchRequest.builder()
                .queryEmbedding(Embedding.from(new float[] {1, 0}))
                .filter(metadataKey("userId")
                        .isEqualTo("alice")
                        .and(metadataKey("text").containsString("x")))
                .build();

        assertThatThrownBy(() -> embeddingStore().search(request))
                .isExactlyInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("ContainsString (metadata key 'text') is not supported");
    }
}
