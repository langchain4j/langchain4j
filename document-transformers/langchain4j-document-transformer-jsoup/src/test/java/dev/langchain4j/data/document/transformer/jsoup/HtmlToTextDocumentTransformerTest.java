package dev.langchain4j.data.document.transformer.jsoup;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.document.Document;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HtmlToTextDocumentTransformerTest {

    private static final String SAMPLE_HTML = "<html>" + "<body>"
            + "<h1 id=\"title\">Title</h1>"
            + "<p id=\"p1\">Paragraph 1<br>Something</p>"
            + "<p id=\"p2\">Paragraph 2</p>"
            + "<p id=\"p3\">More details <a href=\"http://example.org\">here</a>.</p>"
            + "List:<ul><li>Item one</li><li>Item two</li></ul>"
            + "</body>"
            + "</html>";

    private static final String SAMPLE_HTML_WITH_RELATIVE_LINKS =
            "<html>" + "<body>" + "<p>Follow the link <a href=\"/menu1\">here</a>.</p>" + "</body>" + "</html>";

    @Test
    void should_extract_all_text_from_html() {

        HtmlToTextDocumentTransformer transformer = new HtmlToTextDocumentTransformer();
        Document htmlDocument = Document.from(SAMPLE_HTML);

        Document transformedDocument = transformer.transform(htmlDocument);

        assertThat(transformedDocument.text())
                .isEqualTo("Title\n" + "\n"
                        + "Paragraph 1\n"
                        + "Something\n"
                        + "\n"
                        + "Paragraph 2\n"
                        + "\n"
                        + "More details here.\n"
                        + "List:\n"
                        + " * Item one\n"
                        + " * Item two");
    }

    @Test
    void should_extract_text_from_html_by_css_selector() {

        HtmlToTextDocumentTransformer transformer = new HtmlToTextDocumentTransformer("#p1", null, false);
        Document htmlDocument = Document.from(SAMPLE_HTML);

        Document transformedDocument = transformer.transform(htmlDocument);

        assertThat(transformedDocument.text()).isEqualTo("Paragraph 1\nSomething");
        assertThat(transformedDocument.metadata().toMap()).isEmpty();
    }

    @Test
    void should_extract_text_and_metadata_from_html_by_css_selectors() {

        Map<String, String> metadataCssSelectors = new HashMap<>();
        metadataCssSelectors.put("title", "#title");

        HtmlToTextDocumentTransformer transformer =
                new HtmlToTextDocumentTransformer("#p1", metadataCssSelectors, false);
        Document htmlDocument = Document.from(SAMPLE_HTML);

        Document transformedDocument = transformer.transform(htmlDocument);

        assertThat(transformedDocument.text()).isEqualTo("Paragraph 1\nSomething");

        assertThat(transformedDocument.metadata().toMap()).hasSize(1);
        assertThat(transformedDocument.metadata().getString("title")).isEqualTo("Title");
    }

    @Test
    void should_extract_text_with_links_from_html() {

        HtmlToTextDocumentTransformer transformer = new HtmlToTextDocumentTransformer(null, null, true);
        Document htmlDocument = Document.from(SAMPLE_HTML);

        Document transformedDocument = transformer.transform(htmlDocument);

        assertThat(transformedDocument.text())
                .isEqualTo("Title\n" + "\n"
                        + "Paragraph 1\n"
                        + "Something\n"
                        + "\n"
                        + "Paragraph 2\n"
                        + "\n"
                        + "More details here <http://example.org>.\n"
                        + "List:\n"
                        + " * Item one\n"
                        + " * Item two");
        assertThat(transformedDocument.metadata().toMap()).isEmpty();
    }

    @Test
    void should_extract_text_with_absolute_links_from_html_with_relative_links_and_url_metadata() {
        HtmlToTextDocumentTransformer transformer = new HtmlToTextDocumentTransformer(null, null, true);
        Document htmlDocument = Document.from(SAMPLE_HTML_WITH_RELATIVE_LINKS);
        htmlDocument.metadata().put(Document.URL, "https://example.org/page.html");

        Document transformedDocument = transformer.transform(htmlDocument);

        assertThat(transformedDocument.text()).isEqualTo("Follow the link here <https://example.org/menu1>.");
        assertThat(transformedDocument.metadata().toMap())
                .containsEntry(Document.URL, "https://example.org/page.html")
                .hasSize(1);
    }

    @Test
    void should_extract_text_with_absolute_links_from_html_with_absolute_links_and_url_metadata() {
        HtmlToTextDocumentTransformer transformer = new HtmlToTextDocumentTransformer(null, null, true);
        Document htmlDocument = Document.from(SAMPLE_HTML);
        htmlDocument.metadata().put(Document.URL, "https://other.example.org/page.html");

        Document transformedDocument = transformer.transform(htmlDocument);

        assertThat(transformedDocument.text())
                .isEqualTo("Title\n" + "\n"
                        + "Paragraph 1\n"
                        + "Something\n"
                        + "\n"
                        + "Paragraph 2\n"
                        + "\n"
                        + "More details here <http://example.org>.\n"
                        + "List:\n"
                        + " * Item one\n"
                        + " * Item two");
        assertThat(transformedDocument.metadata().toMap())
                .containsEntry(Document.URL, "https://other.example.org/page.html")
                .hasSize(1);
    }

    @Test
    void should_separate_text_of_adjacent_block_elements() {
        HtmlToTextDocumentTransformer transformer = new HtmlToTextDocumentTransformer();
        Document htmlDocument = Document.from("<html><body>"
                + "<header>Header</header>"
                + "<div>First</div><div>Second</div>"
                + "<section><article>Article</article></section>"
                + "Trailing text"
                + "</body></html>");

        Document transformedDocument = transformer.transform(htmlDocument);

        assertThat(transformedDocument.text()).isEqualTo("Header\nFirst\nSecond\nArticle\nTrailing text");
    }

    @Test
    void should_not_add_blank_lines_for_nested_or_whitespace_separated_block_elements() {
        HtmlToTextDocumentTransformer transformer = new HtmlToTextDocumentTransformer();
        Document htmlDocument = Document.from("<html><body>"
                + "<div>\n  <div>One</div>\n  <div>Two</div>\n</div>\n"
                + "<div><p>Paragraph</p></div>"
                + "</body></html>");

        Document transformedDocument = transformer.transform(htmlDocument);

        assertThat(transformedDocument.text()).isEqualTo("One\nTwo\n\nParagraph");
    }

    @Test
    void should_keep_list_item_prefix_when_list_item_contains_block_element() {
        HtmlToTextDocumentTransformer transformer = new HtmlToTextDocumentTransformer();
        Document htmlDocument = Document.from("<ul><li><div>Item one</div></li><li><div>Item two</div></li></ul>");

        Document transformedDocument = transformer.transform(htmlDocument);

        assertThat(transformedDocument.text()).isEqualTo("* Item one\n * Item two");
    }

    @Test
    void should_separate_text_of_adjacent_table_cells() {
        HtmlToTextDocumentTransformer transformer = new HtmlToTextDocumentTransformer();
        Document htmlDocument = Document.from("<p>Prices:</p><table>"
                + "<tr><th>Name</th><th>Price</th></tr>"
                + "<tr><td>Apple</td><td>1</td></tr>"
                + "</table><p>After</p>");

        Document transformedDocument = transformer.transform(htmlDocument);

        assertThat(transformedDocument.text()).isEqualTo("Prices:\n\nName Price\nApple 1\nAfter");
    }
}
