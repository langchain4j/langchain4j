package dev.langchain4j.store.embedding.astradb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.dtsx.astra.sdk.AstraDBCollection;
import org.junit.jupiter.api.Test;

class AstraDbEmbeddingStoreTest {

    private final AstraDBCollection collection = mock(AstraDBCollection.class);

    @Test
    void builder_should_apply_defaults() {
        AstraDbEmbeddingStore store =
                AstraDbEmbeddingStore.builder().astraDBCollection(collection).build();

        assertThat(store.astraDBCollection()).isSameAs(collection);
        assertThat(store.itemsPerChunk()).isEqualTo(20);
        assertThat(store.concurrentThreads()).isEqualTo(8);
    }

    @Test
    void builder_should_give_the_same_defaults_as_the_constructor() {
        AstraDbEmbeddingStore built =
                AstraDbEmbeddingStore.builder().astraDBCollection(collection).build();
        AstraDbEmbeddingStore constructed = new AstraDbEmbeddingStore(collection);

        assertThat(built.itemsPerChunk()).isEqualTo(constructed.itemsPerChunk());
        assertThat(built.concurrentThreads()).isEqualTo(constructed.concurrentThreads());
    }

    @Test
    void builder_should_apply_explicit_values() {
        AstraDbEmbeddingStore store = AstraDbEmbeddingStore.builder()
                .astraDBCollection(collection)
                .itemsPerChunk(5)
                .concurrentThreads(2)
                .build();

        assertThat(store.itemsPerChunk()).isEqualTo(5);
        assertThat(store.concurrentThreads()).isEqualTo(2);
    }

    @Test
    void builder_should_use_defaults_for_null_values() {
        AstraDbEmbeddingStore store = AstraDbEmbeddingStore.builder()
                .astraDBCollection(collection)
                .itemsPerChunk(null)
                .concurrentThreads(null)
                .build();

        assertThat(store.itemsPerChunk()).isEqualTo(20);
        assertThat(store.concurrentThreads()).isEqualTo(8);
    }

    @Test
    void builder_should_fail_without_collection() {
        assertThatThrownBy(() -> AstraDbEmbeddingStore.builder().build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("astraDBCollection cannot be null");
    }

    @Test
    void builder_should_validate_items_per_chunk_like_the_constructor() {
        assertThatThrownBy(() -> AstraDbEmbeddingStore.builder()
                        .astraDBCollection(collection)
                        .itemsPerChunk(21)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("'itemsPerChunk' should be in between 1 and 20");
    }

    @Test
    void builder_should_validate_the_lower_bound_of_items_per_chunk() {
        assertThat(AstraDbEmbeddingStore.builder()
                        .astraDBCollection(collection)
                        .itemsPerChunk(1)
                        .build()
                        .itemsPerChunk())
                .isEqualTo(1);
        assertThatThrownBy(() -> AstraDbEmbeddingStore.builder()
                        .astraDBCollection(collection)
                        .itemsPerChunk(0)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("'itemsPerChunk' should be in between 1 and 20");
    }

    @Test
    void builder_should_validate_the_lower_bound_of_concurrent_threads() {
        assertThat(AstraDbEmbeddingStore.builder()
                        .astraDBCollection(collection)
                        .concurrentThreads(1)
                        .build()
                        .concurrentThreads())
                .isEqualTo(1);
        assertThatThrownBy(() -> AstraDbEmbeddingStore.builder()
                        .astraDBCollection(collection)
                        .concurrentThreads(0)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("'concurrentThreads' should be at least 1");
    }
}
