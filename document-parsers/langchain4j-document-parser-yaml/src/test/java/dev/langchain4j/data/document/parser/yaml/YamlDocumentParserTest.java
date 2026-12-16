package dev.langchain4j.data.document.parser.yaml;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.document.BlankDocumentException;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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

    @Test
    void should_parse_all_documents_of_a_multi_document_file() {
        String yaml = """
                apiVersion: v1
                kind: Service
                ---
                apiVersion: apps/v1
                kind: Deployment
                """;

        Document document = new YamlDocumentParser().parse(toInputStream(yaml));

        assertThat(document.text()).isEqualTo("{apiVersion=v1, kind=Service}\n\n{apiVersion=apps/v1, kind=Deployment}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"name: a\n", "---\nname: a\n", "name: a\n---\n", "---\n---\nname: a\n---\n...\n"})
    void should_ignore_empty_documents(String yaml) {

        Document document = new YamlDocumentParser().parse(toInputStream(yaml));

        assertThat(document.text()).isEqualTo("{name=a}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "---\n", "---\n---\n", "# only a comment\n---\n~\n", "\"  \"\n"})
    void should_throw_BlankDocumentException_when_all_documents_are_empty(String yaml) {

        assertThatThrownBy(() -> new YamlDocumentParser().parse(toInputStream(yaml)))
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

        assertThatThrownBy(() -> new YamlDocumentParser().parse(toInputStream(yaml)))
                .isExactlyInstanceOf(DuplicateKeyException.class);
    }

    private static InputStream toInputStream(String yaml) {
        return new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    }
}
