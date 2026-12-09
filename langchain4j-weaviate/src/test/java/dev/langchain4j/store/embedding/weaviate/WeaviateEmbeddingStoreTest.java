package dev.langchain4j.store.embedding.weaviate;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.filter.comparison.IsEqualTo;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WeaviateEmbeddingStoreTest {

    private static final String TEXT_FIELD = "text";
    private static final String METADATA_FIELD = "_metadata";

    private static Map<String, Object> rootModeProperties() {
        // Mirrors what buildObject() stores in root metadata mode: text, the Boolean index flags,
        // and metadata entries flattened into the root of the object.
        Map<String, Object> properties = new HashMap<>();
        properties.put(TEXT_FIELD, "hello");
        properties.put("indexFilterable", true);
        properties.put("indexSearchable", true);
        properties.put("key", "value");
        return properties;
    }

    private static Map<String, Object> nestedModeProperties() {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("key", "value");
        Map<String, Object> properties = new HashMap<>();
        properties.put(TEXT_FIELD, "hello");
        properties.put("indexFilterable", true);
        properties.put("indexSearchable", true);
        properties.put(METADATA_FIELD, metadata);
        return properties;
    }

    @Test
    void should_match_root_mode_when_filter_matches() {
        Filter filter = new IsEqualTo("key", "value");

        boolean matched = WeaviateEmbeddingStore.matchesFilter(rootModeProperties(), "", TEXT_FIELD, filter);

        assertThat(matched).isTrue();
    }

    @Test
    void should_not_match_root_mode_when_filter_does_not_match() {
        Filter filter = new IsEqualTo("key", "other");

        boolean matched = WeaviateEmbeddingStore.matchesFilter(rootModeProperties(), "", TEXT_FIELD, filter);

        assertThat(matched).isFalse();
    }

    @Test
    void should_match_nested_mode_when_filter_matches() {
        Filter filter = new IsEqualTo("key", "value");

        boolean matched =
                WeaviateEmbeddingStore.matchesFilter(nestedModeProperties(), METADATA_FIELD, TEXT_FIELD, filter);

        assertThat(matched).isTrue();
    }

    @Test
    void should_not_match_nested_mode_when_filter_does_not_match() {
        Filter filter = new IsEqualTo("key", "other");

        boolean matched =
                WeaviateEmbeddingStore.matchesFilter(nestedModeProperties(), METADATA_FIELD, TEXT_FIELD, filter);

        assertThat(matched).isFalse();
    }

    @Test
    void should_not_match_nested_mode_when_metadata_field_is_missing() {
        Map<String, Object> properties = new HashMap<>();
        properties.put(TEXT_FIELD, "hello");
        Filter filter = new IsEqualTo("key", "value");

        boolean matched = WeaviateEmbeddingStore.matchesFilter(properties, METADATA_FIELD, TEXT_FIELD, filter);

        assertThat(matched).isFalse();
    }

    @Test
    void should_not_throw_when_root_properties_contain_boolean_index_flags() {
        Filter filter = new IsEqualTo("key", "value");

        // Boolean index flags are not supported Metadata value types; matchesFilter must strip them
        // before constructing Metadata, otherwise new Metadata(...) throws IllegalArgumentException.
        assertThatCode(() -> WeaviateEmbeddingStore.matchesFilter(rootModeProperties(), "", TEXT_FIELD, filter))
                .doesNotThrowAnyException();
    }

    @Test
    void should_fail_search_with_filter_without_sending_any_request() {
        WireMockServer wireMockServer = new WireMockServer(0);
        wireMockServer.start();
        try {
            WeaviateEmbeddingStore store = WeaviateEmbeddingStore.builder()
                    .scheme("http")
                    .host("localhost")
                    .port(wireMockServer.port())
                    .objectClass("MyClass")
                    .build();

            EmbeddingSearchRequest request = EmbeddingSearchRequest.builder()
                    .queryEmbedding(Embedding.from(new float[] {1f, 2f}))
                    .filter(metadataKey("userId").isEqualTo("1"))
                    .build();

            assertThatThrownBy(() -> store.search(request))
                    .isExactlyInstanceOf(UnsupportedFeatureException.class)
                    .hasMessage("WeaviateEmbeddingStore does not support EmbeddingSearchRequest.filter(). "
                            + "Use an embedding store that supports filtering by metadata.");

            wireMockServer.verify(0, anyRequestedFor(anyUrl()));
        } finally {
            wireMockServer.stop();
        }
    }
}
