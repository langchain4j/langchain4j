package dev.langchain4j.store.embedding.generic;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
 * Checks how metadata keys with characters that have a meaning in a JSON path are handled in filters.
 */
public class JsonPathMetadataKeys {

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

    static final List<String> KEYS_WITHOUT_JSON_PATH_CHARACTERS = List.of(
            "name", "user_id", "key-1", "größe", "with space", "*", "a$b", "it's", "a\"b", "a\\b", "a@b", "a?b", "a(b)",
            "a,b");

    static final List<String> KEYS_WITH_JSON_PATH_CHARACTERS = List.of("file.name", "a[0]", "a]");

    /**
     * For databases where Hibernate emulates JSON paths and quoted members are not supported:
     * keys with '.', '[' or ']' are rejected before any SQL is sent, and other keys keep working.
     */
    public static void assertKeysWithJsonPathCharactersAreRejected(
            EmbeddingStore<TextSegment> store, EmbeddingModel model) {
        List<Embedding> embeddings = new ArrayList<>();
        List<TextSegment> segments = new ArrayList<>();
        for (int i = 0; i < KEYS_WITHOUT_JSON_PATH_CHARACTERS.size(); i++) {
            TextSegment segment = TextSegment.from(
                    "segment " + i, new Metadata().put(KEYS_WITHOUT_JSON_PATH_CHARACTERS.get(i), "value-" + i));
            segments.add(segment);
            embeddings.add(model.embed(segment).content());
        }
        store.addAll(embeddings, segments);

        for (int i = 0; i < KEYS_WITHOUT_JSON_PATH_CHARACTERS.size(); i++) {
            assertThat(search(store, model, metadataKey(KEYS_WITHOUT_JSON_PATH_CHARACTERS.get(i)).isEqualTo("value-" + i)))
                    .as("key %s", KEYS_WITHOUT_JSON_PATH_CHARACTERS.get(i))
                    .containsExactly("segment " + i);
        }
        for (String key : KEYS_WITH_JSON_PATH_CHARACTERS) {
            assertThatThrownBy(() -> search(store, model, metadataKey(key).isEqualTo("x")))
                    .as("key %s", key)
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("The metadata key '" + key + "' cannot be used in a filter");
            assertThatThrownBy(() -> store.removeAll(metadataKey(key).isEqualTo("x")))
                    .as("key %s", key)
                    .isExactlyInstanceOf(IllegalArgumentException.class);
        }
        assertThat(search(store, model, metadataKey("name").isEqualTo("value-0"))).containsExactly("segment 0");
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
