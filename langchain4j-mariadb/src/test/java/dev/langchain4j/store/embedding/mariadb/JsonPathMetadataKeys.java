package dev.langchain4j.store.embedding.mariadb;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import java.util.ArrayList;
import java.util.List;

/**
 * Checks that metadata keys with characters that have a meaning in a JSON path are matched as plain keys.
 */
class JsonPathMetadataKeys {

    static final List<String> KEYS = List.of("file.name", "a\"b", "a\\b", "*", "with space", "it's", "a[0]", "plain");

    static void assertKeysAreMatchedAsPlainKeys(EmbeddingStore<TextSegment> store, EmbeddingModel model) {
        List<Embedding> embeddings = new ArrayList<>();
        List<TextSegment> segments = new ArrayList<>();
        for (int i = 0; i < KEYS.size(); i++) {
            TextSegment segment = TextSegment.from("segment " + i, new Metadata().put(KEYS.get(i), "value-" + i));
            segments.add(segment);
            embeddings.add(model.embed(segment).content());
        }
        store.addAll(embeddings, segments);

        for (int i = 0; i < KEYS.size(); i++) {
            assertThat(search(store, model, metadataKey(KEYS.get(i)).isEqualTo("value-" + i)))
                    .as("key %s", KEYS.get(i))
                    .containsExactly("segment " + i);
        }

        int other = KEYS.indexOf("plain");
        assertThat(search(store, model, metadataKey("*").isEqualTo("value-" + other)))
                .as("the key * must not match the value of another key")
                .isEmpty();
        assertThat(search(store, model, metadataKey("file").isEqualTo("value-" + KEYS.indexOf("file.name"))))
                .isEmpty();
    }

    private static List<String> search(EmbeddingStore<TextSegment> store, EmbeddingModel model, Filter filter) {
        EmbeddingSearchRequest request = EmbeddingSearchRequest.builder()
                .queryEmbedding(model.embed("segment").content())
                .filter(filter)
                .maxResults(100)
                .build();
        return store.search(request).matches().stream()
                .map(EmbeddingMatch::embedded)
                .map(TextSegment::text)
                .toList();
    }
}
