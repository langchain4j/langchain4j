package dev.langchain4j.data.document.transformer.jsoup;

import static dev.langchain4j.data.document.Document.URL;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static java.lang.String.format;
import static java.util.stream.Collectors.joining;
import static org.jsoup.internal.StringUtil.in;
import static org.jsoup.select.NodeTraversor.traverse;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentTransformer;
import dev.langchain4j.data.document.Metadata;
import java.util.Map;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.NodeVisitor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Extracts plain text from a given HTML document.
 * A CSS selector can be specified to extract text only from desired HTML element(s).
 * Also, multiple CSS selectors can be specified to extract metadata from desired HTML elements.
 */
public class HtmlToTextDocumentTransformer implements DocumentTransformer {

    private static final Logger log = LoggerFactory.getLogger(HtmlToTextDocumentTransformer.class);

    private final String cssSelector;
    private final Map<String, String> metadataCssSelectors;
    private final boolean includeLinks;

    /**
     * Constructs an instance of HtmlToTextTransformer that extracts all text from a given Document containing HTML.
     */
    public HtmlToTextDocumentTransformer() {
        this(null, null, false);
    }

    /**
     * Constructs an instance of HtmlToTextTransformer that extracts text from HTML elements matching the specified CSS selector.
     *
     * @param cssSelector A CSS selector.
     *                    For example, "#page-content" will extract text from the HTML element with the id "page-content".
     */
    public HtmlToTextDocumentTransformer(String cssSelector) {
        this(cssSelector, null, false);
    }

    /**
     * Constructs an instance of HtmlToTextTransformer that extracts text from HTML elements matching the specified CSS selector.
     *
     * @param cssSelector          A CSS selector.
     *                             For example, "#page-content" will extract text from the HTML element with the id "page-content".
     * @param metadataCssSelectors A mapping from metadata keys to CSS selectors.
     *                             For example, Map.of("title", "#title") will extract all text from the HTML element
     *                             with id "title" and store it in {@link Metadata} under the key "title".
     * @param includeLinks         Specifies whether links should be included in the extracted text.
     */
    public HtmlToTextDocumentTransformer(
            String cssSelector, Map<String, String> metadataCssSelectors, boolean includeLinks) {
        this.cssSelector = cssSelector;
        this.metadataCssSelectors = metadataCssSelectors;
        this.includeLinks = includeLinks;
    }

    @Override
    public Document transform(Document document) {
        String html = document.text();
        String url = document.metadata().getString(URL);
        org.jsoup.nodes.Document jsoupDocument = Jsoup.parse(html, getOrDefault(url, ""));

        String text;
        if (cssSelector != null) {
            text = extractText(jsoupDocument, cssSelector, includeLinks);
        } else {
            text = extractText(jsoupDocument, includeLinks);
        }

        Metadata metadata = document.metadata().copy();
        if (metadataCssSelectors != null) {
            metadataCssSelectors.forEach((metadataKey, cssSelector) ->
                    metadata.put(metadataKey, jsoupDocument.select(cssSelector).text()));
        }

        return Document.from(text, metadata);
    }

    private static String extractText(
            org.jsoup.nodes.Document jsoupDocument, String cssSelector, boolean includeLinks) {
        return jsoupDocument.select(cssSelector).stream()
                .map(element -> extractText(element, includeLinks))
                .collect(joining("\n\n"));
    }

    private static String extractText(Element element, boolean includeLinks) {
        NodeVisitor visitor = new TextExtractingVisitor(includeLinks);
        traverse(visitor, element);
        return visitor.toString().trim();
    }

    // taken from https://github.com/jhy/jsoup/blob/master/src/main/java/org/jsoup/examples/HtmlToPlainText.java
    private static class TextExtractingVisitor implements NodeVisitor {

        // Block elements without their own formatting rule below. Their text has to start on its own line,
        // otherwise the text of adjacent elements such as <div>one</div><div>two</div> runs together as "onetwo".
        private static final String[] BLOCK_ELEMENTS = {
            "address", "article", "aside", "blockquote", "details", "div", "dl", "fieldset", "figcaption", "figure",
            "footer", "form", "header", "hr", "main", "nav", "pre", "section", "summary", "table"
        };

        private final StringBuilder textBuilder = new StringBuilder();
        private final boolean includeLinks;
        private int lineStart; // where the text of the current line starts, after any line prefix such as " * "
        private boolean lineBreakPending; // a block element ended or started; break the line before more text

        private TextExtractingVisitor(boolean includeLinks) {
            this.includeLinks = includeLinks;
        }

        @Override
        public void head(Node node, int depth) { // hit when the node is first seen
            String name = node.nodeName();
            if (node instanceof TextNode) appendText(((TextNode) node).text());
            else if (name.equals("li")) startLine("\n * ");
            else if (name.equals("dt")) startLineAfterPendingBreak("  ");
            else if (in(name, "p", "h1", "h2", "h3", "h4", "h5", "h6", "tr")) startLine("\n");
            else if (in(name, "td", "th")) separateCell();
            else if (in(name, BLOCK_ELEMENTS)) requestLineBreak();
        }

        @Override
        public void tail(Node node, int depth) { // hit when all the node's children (if any) have been visited
            String name = node.nodeName();
            if (in(name, "br", "dd", "dt", "p", "h1", "h2", "h3", "h4", "h5", "h6")) startLine("\n");
            else if (in(name, BLOCK_ELEMENTS)) requestLineBreak();
            else if (includeLinks && name.equals("a")) {
                String link = node.absUrl("href");
                if (link.isEmpty() && node.baseUri().isEmpty()) {
                    log.warn("No 'URL' metadata found for document. Link will be empty");
                }
                appendText(format(" <%s>", link));
            }
        }

        private void appendText(String text) {
            breakLineIfPending();
            if (currentLineIsBlank()) {
                text = text.stripLeading(); // whitespace between block elements must not indent the next line
            }
            textBuilder.append(text);
        }

        private void breakLineIfPending() {
            if (lineBreakPending) {
                trimTrailingSpaces();
                startLine("\n");
            }
        }

        private void startLineAfterPendingBreak(String prefix) {
            breakLineIfPending();
            startLine(prefix);
        }

        private void startLine(String prefix) {
            lineBreakPending = false;
            textBuilder.append(prefix);
            lineStart = textBuilder.length();
        }

        private void requestLineBreak() {
            if (!currentLineIsBlank()) {
                lineBreakPending = true;
            }
        }

        private void separateCell() {
            breakLineIfPending();
            if (!currentLineIsBlank() && !Character.isWhitespace(textBuilder.charAt(textBuilder.length() - 1))) {
                textBuilder.append(" ");
            }
        }

        private boolean currentLineIsBlank() {
            for (int i = textBuilder.length() - 1; i >= lineStart; i--) {
                if (!Character.isWhitespace(textBuilder.charAt(i))) {
                    return false;
                }
            }
            return true;
        }

        private void trimTrailingSpaces() {
            int length = textBuilder.length();
            while (length > lineStart && textBuilder.charAt(length - 1) == ' ') {
                length--;
            }
            textBuilder.setLength(length);
        }

        @Override
        public String toString() {
            return textBuilder.toString();
        }
    }
}
