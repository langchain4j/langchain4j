package dev.langchain4j.data.document.parser.markdown;

import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static java.nio.charset.StandardCharsets.UTF_8;

import dev.langchain4j.data.document.BlankDocumentException;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import org.commonmark.node.Node;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.text.TextContentRenderer;

/**
 * Parses Markdown file into a {@link Document}.
 * please refer to the <a href="https://www.markdownguide.org/">official Markdown website</a>.
 */
public class MarkdownDocumentParser implements DocumentParser {

    private static final int BYTE_ORDER_MARK = '\uFEFF';

    @Override
    public Document parse(final InputStream inputStream) {
        try {
            Parser parser = Parser.builder().build();
            final Node node = parser.parseReader(skipByteOrderMark(new InputStreamReader(inputStream, UTF_8)));

            // Renders nodes to plain text
            final TextContentRenderer renderer = TextContentRenderer.builder().build();
            final String text = renderer.render(node);

            if (isNullOrBlank(text)) {
                throw new BlankDocumentException();
            }

            return Document.from(text);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Java decoders keep a UTF-8 byte order mark (written e.g. by Windows Notepad) as a character.
     * Left in place, it hides a heading on the first line and makes a BOM-only file non-blank.
     */
    private static Reader skipByteOrderMark(Reader reader) throws IOException {
        BufferedReader bufferedReader = new BufferedReader(reader);
        bufferedReader.mark(1);
        if (bufferedReader.read() != BYTE_ORDER_MARK) {
            bufferedReader.reset();
        }
        return bufferedReader;
    }
}
