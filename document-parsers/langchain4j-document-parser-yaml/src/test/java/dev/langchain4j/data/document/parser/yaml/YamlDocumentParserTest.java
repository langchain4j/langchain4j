package dev.langchain4j.data.document.parser.yaml;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.document.BlankDocumentException;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.DuplicateKeyException;

public class YamlDocumentParserTest {

    @ParameterizedTest
    @ValueSource(strings = {"test1.yaml", "test3.yaml", "test4.yaml", "test5.yaml"})
    void should_parse_yaml_files(String fileName) {

        DocumentParser parser = new YamlDocumentParser();
        InputStream inputStream = getClass().getClassLoader().getResourceAsStream(fileName);

        Document document = parser.parse(inputStream);

        assertThat(document.text()).isNotBlank();
        assertThat(document.metadata().toMap()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"test2.yaml"})
    void should_throw_DuplicateKeyException(String fileName) {

        DocumentParser parser = new YamlDocumentParser();
        InputStream inputStream = getClass().getClassLoader().getResourceAsStream(fileName);

        assertThatThrownBy(() -> parser.parse(inputStream)).isExactlyInstanceOf(DuplicateKeyException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"test6.yaml"})
    void should_throw_BlankDocumentException(String fileName) {

        DocumentParser parser = new YamlDocumentParser();
        InputStream inputStream = getClass().getClassLoader().getResourceAsStream(fileName);

        assertThatThrownBy(() -> parser.parse(inputStream)).isExactlyInstanceOf(BlankDocumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"test1.yaml", "test3.yaml", "test4.yaml", "test5.yaml"})
    void should_create_the_same_text_as_toString(String fileName) {

        DocumentParser parser = new YamlDocumentParser();

        Document document = parser.parse(getClass().getClassLoader().getResourceAsStream(fileName));

        LoaderOptions loaderOptions = new LoaderOptions();
        Object content =
                new Yaml(loaderOptions).load(getClass().getClassLoader().getResourceAsStream(fileName));
        assertThat(document.text()).isEqualTo(Objects.toString(content));
    }

    @Test
    void should_create_the_same_text_as_toString_for_nested_content_with_aliases() {

        String yaml = """
                defaults: &defaults
                  adapter: postgres
                  hosts: [db1, db2]
                  options: {ssl: true, timeout: 30}
                development:
                  <<: *defaults
                  database: dev
                test:
                  settings: *defaults
                  empty_list: []
                  empty_map: {}
                  nothing: null
                  numbers: [1, 2.5, -3]
                  tags: !!set {a, b}
                """;

        Document document = new YamlDocumentParser().parse(inputStream(yaml));

        assertThat(document.text()).isEqualTo(Objects.toString(new Yaml().load(yaml)));
    }

    @Test
    void should_write_this_Collection_for_a_list_that_contains_itself() {

        Document document = new YamlDocumentParser().parse(inputStream("&a [x, *a]"));

        assertThat(document.text()).isEqualTo("[x, (this Collection)]");
    }

    @Test
    void should_fail_for_content_that_contains_itself_through_another_collection() {

        DocumentParser parser = new YamlDocumentParser();

        assertThatThrownBy(() -> parser.parse(inputStream("&a [x, [y, *a]]")))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessageContaining("alias that refers to the content that contains it");
    }

    @Test
    void should_fail_when_aliases_expand_to_more_than_the_default_limit() {

        // 22 levels, each referring twice to the level below: 2^22 copies of the 9 values of level 0
        String yaml = aliasChain(22);
        assertThat(yaml.length()).isLessThan(600);

        DocumentParser parser = new YamlDocumentParser();

        assertThatThrownBy(() -> parser.parse(inputStream(yaml)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage("The text of the YAML document has more than 10000000 characters, "
                        + "which is the maximum this parser creates. To parse it, set a higher limit "
                        + "with YamlDocumentParser.builder().maxCharacters(...), or -1 for no limit.");
    }

    @Test
    void should_respect_custom_max_characters() {

        String yaml = aliasChain(4);
        int length = Objects.toString(new Yaml().load(yaml)).length();

        Document atLimit =
                YamlDocumentParser.builder().maxCharacters(length).build().parse(inputStream(yaml));
        assertThat(atLimit.text()).hasSize(length);

        DocumentParser belowLimit =
                YamlDocumentParser.builder().maxCharacters(length - 1).build();
        assertThatThrownBy(() -> belowLimit.parse(inputStream(yaml)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessageStartingWith("The text of the YAML document has more than " + (length - 1) + " characters");
    }

    @Test
    void should_create_text_of_any_length_without_a_limit() {

        String yaml = aliasChain(17);

        Document document =
                YamlDocumentParser.builder().maxCharacters(-1).build().parse(inputStream(yaml));

        assertThat(document.text()).hasSizeGreaterThan(10_000_000);
    }

    @Test
    void should_fail_before_creating_a_duplicate_key_that_expands_to_more_than_the_limit() {

        // the same large key twice: the error for the duplicate key would contain the whole expanded key
        String yaml = aliasChain(22) + "? *l22\n: x\n? *l22\n: y\n";

        DocumentParser parser = new YamlDocumentParser();

        assertThatThrownBy(() -> parser.parse(inputStream(yaml)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessageStartingWith("The text of the YAML document has more than 10000000 characters");
    }

    @Test
    void should_still_reject_duplicate_keys() {

        DocumentParser parser = new YamlDocumentParser();

        assertThatThrownBy(() -> parser.parse(inputStream("a: 1\na: 2\n")))
                .isExactlyInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void should_write_deeply_nested_content_with_a_small_stack() throws InterruptedException {

        // each level nests the level below 40 times, so the content is about 1,000 levels deep
        StringBuilder yaml = new StringBuilder("l0: &l0 x\n");
        for (int level = 1; level <= 25; level++) {
            yaml.append("l")
                    .append(level)
                    .append(": &l")
                    .append(level)
                    .append(" ")
                    .append("[".repeat(40))
                    .append("*l")
                    .append(level - 1)
                    .append("]".repeat(40))
                    .append("\n");
        }
        AtomicReference<Object> result = new AtomicReference<>();
        Thread thread = new Thread(
                null,
                () -> {
                    try {
                        result.set(new YamlDocumentParser().parse(inputStream(yaml.toString())));
                    } catch (Throwable e) {
                        result.set(e);
                    }
                },
                "small-stack",
                256 * 1024);
        thread.start();
        thread.join();

        assertThat(result.get()).isInstanceOf(Document.class);
        assertThat(((Document) result.get()).text()).contains("[".repeat(1_000) + "x" + "]".repeat(1_000));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -2, Integer.MIN_VALUE})
    void should_reject_invalid_max_characters(int maxCharacters) {

        assertThatThrownBy(() -> YamlDocumentParser.builder()
                        .maxCharacters(maxCharacters)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxCharacters must be a positive number, or -1 for no limit, but was: " + maxCharacters);
    }

    @Test
    void should_parse_all_documents_of_a_multi_document_file() {
        String yaml = """
                apiVersion: v1
                kind: Service
                ---
                apiVersion: apps/v1
                kind: Deployment
                """;

        Document document = new YamlDocumentParser().parse(inputStream(yaml));

        assertThat(document.text()).isEqualTo("{apiVersion=v1, kind=Service}\n\n{apiVersion=apps/v1, kind=Deployment}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"name: a\n", "---\nname: a\n", "name: a\n---\n", "---\n---\nname: a\n---\n...\n"})
    void should_ignore_empty_documents(String yaml) {

        Document document = new YamlDocumentParser().parse(inputStream(yaml));

        assertThat(document.text()).isEqualTo("{name=a}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "---\n", "---\n---\n", "# only a comment\n---\n~\n", "\"  \"\n"})
    void should_throw_BlankDocumentException_when_all_documents_are_empty(String yaml) {

        assertThatThrownBy(() -> new YamlDocumentParser().parse(inputStream(yaml)))
                .isExactlyInstanceOf(BlankDocumentException.class);
    }

    @Test
    void should_throw_DuplicateKeyException_in_a_later_document() {
        String yaml = """
                name: a
                ---
                name: b
                name: c
                """;

        assertThatThrownBy(() -> new YamlDocumentParser().parse(inputStream(yaml)))
                .isExactlyInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void should_apply_max_characters_to_all_documents_together() {
        // "[a, b]" has 6 characters, the text of both documents "[a, b]\n\n[c, d]" has 14
        String yaml = "[a, b]\n---\n[c, d]\n";

        assertThat(YamlDocumentParser.builder()
                        .maxCharacters(14)
                        .build()
                        .parse(inputStream(yaml))
                        .text())
                .isEqualTo("[a, b]\n\n[c, d]");
        assertThatThrownBy(() ->
                        YamlDocumentParser.builder().maxCharacters(13).build().parse(inputStream(yaml)))
                .hasMessageContaining("more than 13 characters");
    }

    private static String aliasChain(int levels) {
        StringBuilder yaml = new StringBuilder("l0: &l0 [lol, lol, lol, lol, lol, lol, lol, lol, lol]\n");
        for (int level = 1; level <= levels; level++) {
            yaml.append("l")
                    .append(level)
                    .append(": &l")
                    .append(level)
                    .append(" [*l")
                    .append(level - 1)
                    .append(", *l")
                    .append(level - 1)
                    .append("]\n");
        }
        return yaml.toString();
    }

    private static InputStream inputStream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
