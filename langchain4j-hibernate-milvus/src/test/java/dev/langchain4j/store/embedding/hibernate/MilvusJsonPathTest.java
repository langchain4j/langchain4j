package dev.langchain4j.store.embedding.hibernate;

import static dev.langchain4j.store.embedding.hibernate.HibernateEmbeddingStore.jsonPathOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.store.embedding.hibernate.milvus.MilvusDatabaseKind;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Checks the JSON paths for Milvus without a database, so that it also runs where the Milvus ITs are skipped.
 * It is in the package of {@link HibernateEmbeddingStore} to access the package-private method.
 */
class MilvusJsonPathTest {

    @ParameterizedTest
    @ValueSource(strings = {"name", "user_id", "key-1", "größe", "with space", "*", "a$b", "a\"b", "a'b", "a\\b"})
    void should_not_quote_keys(String key) {
        assertThat(jsonPathOf(key, MilvusDatabaseKind.INSTANCE)).isEqualTo("$." + key);
    }

    @ParameterizedTest
    @ValueSource(strings = {"file.name", ".", "a[0]", "a[", "a]", "a\nb"})
    void should_reject_keys_with_json_path_characters(String key) {
        assertThatThrownBy(() -> jsonPathOf(key, MilvusDatabaseKind.INSTANCE))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("The metadata key '" + key + "' cannot be used in a filter on Milvus")
                .hasMessageContaining("'.', '[' and ']'");
    }
}
