package dev.langchain4j.data.document.parser.markdown;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.document.BlankDocumentException;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class MarkdownDocumentParserTest {

    @ParameterizedTest
    @ValueSource(strings = {"test1.md", "test2.md", "test3.md", "test4.md", "test5.md"})
    void should_parse_markdown_files(String fileName) {

        DocumentParser parser = new MarkdownDocumentParser();
        InputStream inputStream = getClass().getClassLoader().getResourceAsStream(fileName);

        Document document = parser.parse(inputStream);

        assertThat(document.text()).isNotBlank();
        assertThat(document.metadata().toMap()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"test6.md"})
    void should_throw_BlankDocumentException(String fileName) {

        DocumentParser parser = new MarkdownDocumentParser();
        InputStream inputStream = getClass().getClassLoader().getResourceAsStream(fileName);

        assertThatThrownBy(() -> parser.parse(inputStream)).isExactlyInstanceOf(BlankDocumentException.class);
    }

    @Test
    void should_decode_multibyte_content_as_utf8() {

        String markdown = "café 한글 🚀";
        DocumentParser parser = new MarkdownDocumentParser();
        InputStream inputStream = new ByteArrayInputStream(markdown.getBytes(UTF_8));

        Document document = parser.parse(inputStream);

        assertThat(document.text()).contains("café").contains("한글").contains("🚀");
    }

    @Test
    void should_ignore_utf8_byte_order_mark() {

        DocumentParser parser = new MarkdownDocumentParser();
        InputStream withBom = new ByteArrayInputStream("\uFEFF# Title\n\nSome *text*.".getBytes(UTF_8));
        InputStream withoutBom = new ByteArrayInputStream("# Title\n\nSome *text*.".getBytes(UTF_8));

        Document document = parser.parse(withBom);

        assertThat(document.text()).isEqualTo(parser.parse(withoutBom).text());
        assertThat(document.text()).isEqualTo("Title\nSome text.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\uFEFF", "\uFEFF \n\t "})
    void should_throw_BlankDocumentException_when_only_byte_order_mark_and_whitespace(String markdown) {

        DocumentParser parser = new MarkdownDocumentParser();
        InputStream inputStream = new ByteArrayInputStream(markdown.getBytes(UTF_8));

        assertThatThrownBy(() -> parser.parse(inputStream)).isExactlyInstanceOf(BlankDocumentException.class);
    }
}
