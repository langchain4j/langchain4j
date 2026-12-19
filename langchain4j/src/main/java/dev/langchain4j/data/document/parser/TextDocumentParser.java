package dev.langchain4j.data.document.parser;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static java.nio.charset.StandardCharsets.UTF_8;

import dev.langchain4j.data.document.BlankDocumentException;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import java.io.InputStream;
import java.nio.charset.Charset;

public class TextDocumentParser implements DocumentParser {

    private static final String BYTE_ORDER_MARK = "\uFEFF";

    private final Charset charset;

    public TextDocumentParser() {
        this(UTF_8);
    }

    public TextDocumentParser(Charset charset) {
        this.charset = ensureNotNull(charset, "charset");
    }

    @Override
    public Document parse(InputStream inputStream) {
        try {
            String text = new String(inputStream.readAllBytes(), charset);
            if (text.startsWith(BYTE_ORDER_MARK)) {
                // Java decoders keep a UTF-8 byte order mark (written e.g. by Windows Notepad) as a character
                text = text.substring(BYTE_ORDER_MARK.length());
            }
            if (text.isBlank()) {
                throw new BlankDocumentException();
            }
            return Document.from(text);
        } catch (BlankDocumentException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
