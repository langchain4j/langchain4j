package dev.langchain4j.store.embedding.mongodb;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Answers.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import org.junit.jupiter.api.Test;

class MongoDbEmbeddingStoreTest {

    @Test
    void should_reject_contains_string_filter_before_searching() {
        // a store without a MongoDB connection: any call to MongoDB would fail with a NullPointerException
        MongoDbEmbeddingStore store =
                mock(MongoDbEmbeddingStore.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
        EmbeddingSearchRequest request = EmbeddingSearchRequest.builder()
                .queryEmbedding(Embedding.from(new float[] {1, 0}))
                .filter(metadataKey("userId")
                        .isEqualTo("alice")
                        .and(metadataKey("text").containsString("x")))
                .build();

        assertThatThrownBy(() -> store.search(request))
                .isExactlyInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("ContainsString is not supported");
    }
}
