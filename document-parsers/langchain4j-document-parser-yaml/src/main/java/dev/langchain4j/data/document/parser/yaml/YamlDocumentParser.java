package dev.langchain4j.data.document.parser.yaml;

import static dev.langchain4j.internal.Utils.isNullOrBlank;

import dev.langchain4j.data.document.BlankDocumentException;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import java.io.InputStream;
import java.util.Objects;
import java.util.StringJoiner;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

/**
 * Parses YAML file into a {@link Document}.
 * please refer to the <a href="https://yaml.org/">official YAML website</a>.
 * <p>
 * A file can contain several YAML documents separated by {@code ---}. The text of the {@link Document}
 * then contains all of them, separated by a blank line. Empty documents are ignored.
 */
public class YamlDocumentParser implements DocumentParser {

    private static final String DOCUMENT_SEPARATOR = "\n\n";

    @Override
    public Document parse(final InputStream inputStream) {
        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setAllowDuplicateKeys(false);

        Yaml yaml = new Yaml(loaderOptions);

        // loadAll instead of load: load rejects any content after a "---" separator,
        // including the empty document that a trailing "---" starts
        StringJoiner text = new StringJoiner(DOCUMENT_SEPARATOR);
        for (Object yamlDocument : yaml.loadAll(inputStream)) {
            if (yamlDocument != null) {
                text.add(Objects.toString(yamlDocument));
            }
        }

        String joinedText = text.toString();
        if (isNullOrBlank(joinedText)) {
            throw new BlankDocumentException();
        }

        return Document.from(joinedText);
    }
}
