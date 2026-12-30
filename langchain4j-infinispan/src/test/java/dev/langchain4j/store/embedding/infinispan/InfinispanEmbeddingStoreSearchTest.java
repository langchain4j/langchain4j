package dev.langchain4j.store.embedding.infinispan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import java.util.List;
import org.infinispan.client.hotrod.RemoteCache;
import org.infinispan.client.hotrod.RemoteCacheManager;
import org.infinispan.commons.api.query.Query;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class InfinispanEmbeddingStoreSearchTest {

    @Test
    void should_ask_for_at_least_max_results_neighbours() {
        assertThat(knnQueryFor(null, 10)).endsWith("~10");
    }

    @Test
    void should_keep_a_configured_distance_above_max_results() {
        assertThat(knnQueryFor(100, 10)).endsWith("~100");
    }

    @Test
    void should_keep_the_default_distance_for_small_max_results() {
        assertThat(knnQueryFor(null, 2)).endsWith("~3");
    }

    @SuppressWarnings("unchecked")
    private static String knnQueryFor(Integer distance, int maxResults) {
        RemoteCacheManager remoteCacheManager = mock(RemoteCacheManager.class);
        RemoteCache<Object, Object> remoteCache = mock(RemoteCache.class);
        Query<Object[]> query = mock(Query.class);
        when(remoteCacheManager.getCache("cache")).thenReturn(remoteCache);
        when(remoteCache.<Object[]>query(anyString())).thenReturn(query);
        when(query.maxResults(anyInt())).thenReturn(query);
        when(query.list()).thenReturn(List.of());

        InfinispanEmbeddingStore store = new InfinispanEmbeddingStore(
                remoteCacheManager,
                new InfinispanStoreConfiguration(
                        "cache", 2, distance, null, null, null, null, null, null, false, false));

        store.search(EmbeddingSearchRequest.builder()
                .queryEmbedding(Embedding.from(new float[] {1f, 0f}))
                .maxResults(maxResults)
                .build());

        ArgumentCaptor<String> queryString = ArgumentCaptor.forClass(String.class);
        verify(remoteCache).query(queryString.capture());
        verify(query).maxResults(maxResults);
        return queryString.getValue();
    }
}
