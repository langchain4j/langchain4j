package dev.langchain4j.store.embedding.infinispan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.infinispan.testcontainers.InfinispanContainer.IMAGE_BASENAME;

import org.infinispan.client.hotrod.RemoteCacheContainer;
import org.infinispan.client.hotrod.RemoteCacheManager;
import org.infinispan.client.hotrod.configuration.ConfigurationBuilder;
import org.infinispan.commons.util.Version;
import org.infinispan.testcontainers.InfinispanContainer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class InfinispanEmbeddingStoreCloseIT {

    static InfinispanContainer infinispan = new InfinispanContainer(IMAGE_BASENAME + ":" + Version.getVersion());

    @BeforeAll
    static void beforeAll() {
        infinispan.start();
    }

    @AfterAll
    static void afterAll() {
        infinispan.stop();
    }

    @Test
    void should_close_the_remote_cache_manager_it_created() {
        InfinispanEmbeddingStore store = createStore("close-owned");
        RemoteCacheContainer remoteCacheManager = store.remoteCache().getRemoteCacheContainer();
        assertThat(remoteCacheManager.isStarted()).isTrue();

        store.close();
        assertThat(remoteCacheManager.isStarted()).isFalse();

        store.close(); // closing again has no effect
        assertThat(remoteCacheManager.isStarted()).isFalse();
    }

    @Test
    void should_not_close_a_remote_cache_manager_passed_to_it() {
        try (InfinispanEmbeddingStore storeThatCreatesTheCache = createStore("close-not-owned")) {
            ConfigurationBuilder builder = new ConfigurationBuilder();
            builder.uri(infinispan.getConnectionURI());
            builder.marshaller(storeThatCreatesTheCache.remoteCache().getRemoteCacheContainer().getMarshaller());

            try (RemoteCacheManager userRemoteCacheManager = new RemoteCacheManager(builder.build())) {
                InfinispanStoreConfiguration configuration =
                        storeThatCreatesTheCache.storeConfiguration();
                InfinispanEmbeddingStore store = new InfinispanEmbeddingStore(
                        userRemoteCacheManager,
                        new InfinispanStoreConfiguration(
                                configuration.cacheName(),
                                configuration.dimension(),
                                configuration.distance(),
                                configuration.similarity(),
                                configuration.cacheConfig(),
                                configuration.packageItem(),
                                configuration.fileName(),
                                configuration.langchainItemName(),
                                configuration.metadataItemName(),
                                false,
                                false));

                store.close();

                assertThat(userRemoteCacheManager.isStarted()).isTrue();
            }
        }
    }

    private static InfinispanEmbeddingStore createStore(String cacheName) {
        ConfigurationBuilder builder = new ConfigurationBuilder();
        builder.uri(infinispan.getConnectionURI());
        return InfinispanEmbeddingStore.builder()
                .cacheName(cacheName)
                .dimension(3)
                .infinispanConfigBuilder(builder)
                .build();
    }
}
