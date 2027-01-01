package dev.langchain4j.data.document.splitter;

import static dev.langchain4j.data.document.Metadata.metadata;
import static dev.langchain4j.data.segment.TextSegment.textSegment;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.ExampleTestTokenCountEstimator;
import java.util.List;
import org.junit.jupiter.api.Test;

class DocumentByCharacterSplitterTest {

    @Test
    void should_split_text_without_overlap() {
        Document document = Document.from("abcdefghij", metadata("document", "0"));
        DocumentSplitter splitter = new DocumentByCharacterSplitter(4, 0);

        List<TextSegment> segments = splitter.split(document);

        assertThat(segments)
                .containsExactly(
                        textSegment("abcd", metadata("index", "0").put("document", "0")),
                        textSegment("efgh", metadata("index", "1").put("document", "0")),
                        textSegment("ij", metadata("index", "2").put("document", "0")));
    }

    @Test
    void should_split_text_with_overlap_when_there_are_no_sentence_boundaries() {
        String text = "当回顾一个软件项目的实施过程时，总结经验教训是非常重要的，这有助于团队在未来项目中避免同样的错误，并提高整体的项目管理能力";

        int maxSegmentSize = 50;
        int maxOverlapSize = 10;
        DocumentSplitter splitter = new DocumentByCharacterSplitter(maxSegmentSize, maxOverlapSize);

        List<TextSegment> segments = splitter.split(Document.from(text));

        assertThat(segments).hasSize(2);
        assertThat(segments)
                .allSatisfy(segment -> assertThat(segment.text().length()).isLessThanOrEqualTo(maxSegmentSize));
        assertThat(segments.get(0).text()).isEqualTo("当回顾一个软件项目的实施过程时，总结经验教训是非常重要的，这有助于团队在未来项目中避免同样的错误，并");
        assertThat(segments.get(1).text()).isEqualTo("中避免同样的错误，并提高整体的项目管理能力");
    }

    @Test
    void should_split_english_text_with_overlap() {
        Document document = Document.from("Hello world, this is a simple test.");
        DocumentSplitter splitter = new DocumentByCharacterSplitter(20, 5);

        List<TextSegment> segments = splitter.split(document);

        assertThat(segments)
                .containsExactly(
                        textSegment("Hello world, this is", metadata("index", "0")),
                        textSegment("is is a simple test.", metadata("index", "1")));
    }

    @Test
    void should_split_text_with_overlap_using_token_count_estimator() {
        Document document = Document.from("one two three four five six");
        DocumentSplitter splitter = new DocumentByCharacterSplitter(4, 3, new ExampleTestTokenCountEstimator());

        List<TextSegment> segments = splitter.split(document);

        assertThat(segments)
                .containsExactly(
                        textSegment("one two three f", metadata("index", "0")),
                        textSegment("three four five s", metadata("index", "1")),
                        textSegment("five six", metadata("index", "2")));
    }

    @Test
    void overlapFrom_should_return_empty_for_zero_overlap_or_empty_text() {
        DocumentByCharacterSplitter zeroOverlapSplitter = new DocumentByCharacterSplitter(10, 0);
        assertThat(zeroOverlapSplitter.overlapFrom("abcdef")).isEmpty();

        DocumentByCharacterSplitter splitter = new DocumentByCharacterSplitter(10, 3);
        assertThat(splitter.overlapFrom(null)).isEmpty();
        assertThat(splitter.overlapFrom("")).isEmpty();
    }

    @Test
    void should_fail_when_arguments_are_invalid() {
        assertThatThrownBy(() -> new DocumentByCharacterSplitter(0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DocumentByCharacterSplitter(10, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DocumentByCharacterSplitter(10, 11)).isInstanceOf(IllegalArgumentException.class);

        DocumentByCharacterSplitter splitter = new DocumentByCharacterSplitter(10, 2);
        assertThatThrownBy(() -> splitter.split((Document) null)).isInstanceOf(IllegalArgumentException.class);
    }
}
