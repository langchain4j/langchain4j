package dev.langchain4j.data.document.loader.oracle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The owner, table and column names of a table preference are put into the SQL text, so they are
 * checked before the loader prepares a statement. The connection here only records the SQL text and
 * then fails, so these tests run without a database.
 */
class OracleDocumentLoaderTableNamesTest {

    private final List<String> preparedSql = new ArrayList<>();
    private final OracleDocumentLoader loader = new OracleDocumentLoader(connectionRecordingSql());

    static Stream<Arguments> invalid_names() {
        List<String> names = List.of(
                "DOCS t, (select 1 from dual) x --",
                "a.b",
                "\"a\"\"b\"",
                "\"\"",
                "",
                " ",
                "1DOCS",
                "MY TABLE",
                "_DOCS",
                "\u0661DOCS",
                "DOCS\u00A0",
                "DOCS;",
                "\"DOCS\" x");
        return Stream.of("owner", "tablename", "colname")
                .flatMap(property -> names.stream().map(name -> Arguments.of(property, name)));
    }

    @ParameterizedTest
    @MethodSource("invalid_names")
    void should_reject_a_name_that_is_not_an_oracle_identifier(String property, String name) {
        Map<String, String> preference = preference("HR", "DOCS", "DATA");
        preference.put(property, name);

        assertThatThrownBy(() -> loader.loadDocuments(json(preference)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Invalid table preference: " + property + " must be an Oracle identifier");
        assertThat(preparedSql).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"DOCS", "docs", "doc$1", "DOC#2", "Doc_3", "\"My Table\"", "\"doc's\"", "GRÖSSE", "ДОКУМЕНТЫ", "文書"})
    void should_put_a_valid_name_into_the_sql_unchanged(String name) {
        assertThatThrownBy(() -> loader.loadDocuments(json(preference(name, name, name))))
                .isInstanceOf(SQLException.class)
                .hasMessage("no database in this test");

        assertThat(preparedSql)
                .singleElement()
                .satisfies(sql -> assertThat(sql)
                        .contains("utl_to_text(t." + name + ", json(?))")
                        .endsWith("from " + name + "." + name + " t"));
    }

    private static Map<String, String> preference(String owner, String table, String column) {
        Map<String, String> preference = new LinkedHashMap<>();
        preference.put("owner", owner);
        preference.put("tablename", table);
        preference.put("colname", column);
        return preference;
    }

    private static String json(Map<String, String> preference) {
        StringBuilder json = new StringBuilder("{");
        preference.forEach((key, value) -> {
            if (json.length() > 1) {
                json.append(',');
            }
            json.append('"').append(key).append("\":\"");
            json.append(value.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        });
        return json.append('}').toString();
    }

    private Connection connectionRecordingSql() {
        return (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("prepareStatement")) {
                        preparedSql.add((String) args[0]);
                        throw new SQLException("no database in this test");
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }
}
