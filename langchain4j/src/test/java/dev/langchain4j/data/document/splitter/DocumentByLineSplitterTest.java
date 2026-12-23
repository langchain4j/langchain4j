package dev.langchain4j.data.document.splitter;

import static dev.langchain4j.data.document.Metadata.metadata;
import static dev.langchain4j.data.segment.TextSegment.textSegment;
import static java.lang.String.format;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.segment.TextSegment;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DocumentByLineSplitterTest {

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n", "\r", " \n", "\n ", " \t\n\t ", "\n\n", "\n \n", "\r\n\r\n"})
    void should_split_into_segments_with_one_line_per_segment(String separator) {

        int maxSegmentSize = 30;

        String firstLine = "This is a first line.";
        String secondLine = "This is a second line.";
        assertThat(firstLine + "\n" + secondLine).hasSizeGreaterThan(maxSegmentSize);

        Document document =
                Document.from(format(" %s%s%s ", firstLine, separator, secondLine), metadata("document", "0"));

        DocumentSplitter splitter = new DocumentByLineSplitter(maxSegmentSize, 0);

        List<TextSegment> segments = splitter.split(document);

        assertThat(segments)
                .containsExactly(
                        textSegment(firstLine, metadata("index", "0").put("document", "0")),
                        textSegment(secondLine, metadata("index", "1").put("document", "0")));
    }

    @Test
    void should_split_exactly_like_the_original_regex() {

        // the regex used before https://github.com/langchain4j/langchain4j/issues/1542 was fixed
        Pattern originalRegex = Pattern.compile("\\s*\\R\\s*");

        DocumentByLineSplitter splitter = new DocumentByLineSplitter(100, 0);

        Random random = new Random(1542);
        for (int i = 0; i < 100_000; i++) {
            String text = randomWhitespaceHeavyText(random);
            assertThat(splitter.split(text))
                    .as("text: %s", text.replace("\n", "\\n").replace("\r", "\\r"))
                    .containsExactly(originalRegex.split(text));
        }
    }

    @Test
    void should_split_text_with_long_whitespace_runs_in_linear_time() {

        // see https://github.com/langchain4j/langchain4j/issues/1542
        // with the original regex, this took minutes, as it was quadratic in the length of a whitespace run
        String whitespace = " ".repeat(200_000);
        String text = "first line" + whitespace + "still first line\n" + whitespace + "second line";

        DocumentByLineSplitter splitter = new DocumentByLineSplitter(100, 0);

        String[] lines = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> splitter.split(text));

        assertThat(lines).containsExactly("first line" + whitespace + "still first line", "second line");
    }

    /**
     * Generates short texts consisting mostly of whitespace and line terminators,
     * including the ones that are matched by {@code \R} but not by {@code \s} (e.g., {@code \u2028}).
     */
    static String randomWhitespaceHeavyText(Random random) {
        char[] alphabet = {
            'a', 'b', ' ', ' ', '\t', '\n', '\n', '\r', '\u000B', '\f', '\u0085', '\u2028', '\u2029', '\u00A0'
        };
        char[] text = new char[random.nextInt(16)];
        for (int i = 0; i < text.length; i++) {
            text[i] = alphabet[random.nextInt(alphabet.length)];
        }
        return new String(text);
    }
}
