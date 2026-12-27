package dev.langchain4j.store.embedding.hibernate;

import static dev.langchain4j.store.embedding.hibernate.HibernateEmbeddingStore.jsonPathOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HibernateEmbeddingStoreJsonPathTest {

    @Test
    void should_quote_the_metadata_key_as_a_json_path_member() {
        assertThat(jsonPathOf("author", DatabaseKind.POSTGRESQL)).isEqualTo("$.\"author\"");
    }

    @Test
    void should_keep_json_path_characters_of_the_key_as_part_of_the_key() {
        assertThat(jsonPathOf("file.name", DatabaseKind.POSTGRESQL)).isEqualTo("$.\"file.name\"");
        assertThat(jsonPathOf("*", DatabaseKind.MARIADB)).isEqualTo("$.\"*\"");
        assertThat(jsonPathOf("a[0]", DatabaseKind.MSSQL)).isEqualTo("$.\"a[0]\"");
    }

    @Test
    void should_escape_quotes_and_backslashes_in_the_key() {
        assertThat(jsonPathOf("a\"b", DatabaseKind.ORACLE)).isEqualTo("$.\"a\\\"b\"");
        assertThat(jsonPathOf("a\\b", DatabaseKind.ORACLE)).isEqualTo("$.\"a\\\\b\"");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "name", "user_id", "key-1", "Key2", "größe", "with space", "a:b", "a/b", "*", "a$b", "$", "a@b", "a?b",
                "a(b)", "a,b", "a\"b", "a'b", "a\\b"
            })
    void should_not_quote_keys_on_databases_where_hibernate_emulates_json_paths(String key) {
        assertThat(jsonPathOf(key, DatabaseKind.COCKROACHDB)).isEqualTo("$." + key);
        assertThat(jsonPathOf(key, DatabaseKind.DB2)).isEqualTo("$." + key);
    }

    @ParameterizedTest
    @ValueSource(strings = {"file.name", ".", "a[0]", "a[", "a]", "a\nb", "a\u0000b"})
    void should_reject_keys_with_json_path_characters_on_databases_where_hibernate_emulates_json_paths(String key) {
        assertThatThrownBy(() -> jsonPathOf(key, DatabaseKind.COCKROACHDB))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("The metadata key '" + key + "' cannot be used in a filter on CockroachDB")
                .hasMessageContaining("'.', '[' and ']'");
        assertThatThrownBy(() -> jsonPathOf(key, DatabaseKind.DB2))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("The metadata key '" + key + "' cannot be used in a filter on DB2");
    }
}
