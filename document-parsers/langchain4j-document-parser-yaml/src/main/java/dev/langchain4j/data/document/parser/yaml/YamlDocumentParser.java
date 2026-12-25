package dev.langchain4j.data.document.parser.yaml;

import static dev.langchain4j.internal.Exceptions.illegalArgument;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNullOrBlank;

import dev.langchain4j.data.document.BlankDocumentException;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import java.io.InputStream;
import java.util.AbstractCollection;
import java.util.AbstractMap;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.Constructor;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.reader.UnicodeReader;
import org.yaml.snakeyaml.representer.Representer;

/**
 * Parses a YAML file into a {@link Document}.
 * For more information about YAML, refer to the <a href="https://yaml.org/">official YAML website</a>.
 * <p>
 * The text of the document is the content of the YAML file in Java's {@code toString()} format,
 * for example {@code {name=LangChain4j, languages=[Java, Kotlin]}}.
 * A file can contain several YAML documents separated by {@code ---}. The text then contains all of them,
 * separated by a blank line. Empty documents are ignored.
 * <p>
 * Create a parser with the default settings using {@code new YamlDocumentParser()},
 * or configure it with {@link #builder()}:
 * <pre>{@code
 * DocumentParser parser = YamlDocumentParser.builder()
 *         .maxCharacters(20_000_000)
 *         .build();
 * }</pre>
 *
 * <h2>Maximum number of characters</h2>
 * By default, the text of a document has at most 10,000,000 characters, counting all YAML documents of the file.
 * In YAML, an alias ({@code *name}) repeats the content of an anchor ({@code &name}), so a small file can stand for
 * a very long text. If the text of a document has more characters, {@link #parse(InputStream)} throws a
 * {@link RuntimeException} instead of returning a {@link Document}. The exception message names the limit.
 * Use {@link Builder#maxCharacters(Integer)} to set a different limit, or {@code -1} for no limit.
 * <p>
 * <p>
 * A list or map that contains itself through an alias is written as {@code (this Collection)} or {@code (this Map)},
 * like Java's {@code toString()} does, for example {@code &a [ x, *a ]} becomes {@code [x, (this Collection)]}.
 * A document in which an alias refers to a list or map that contains it through other content
 * (for example {@code &a [ [ *a ] ]}) has no finite text, so {@link #parse(InputStream)} throws a
 * {@link RuntimeException} for it.
 */
public class YamlDocumentParser implements DocumentParser {

    private static final int DEFAULT_MAX_CHARACTERS = 10_000_000;
    private static final int NO_LIMIT = -1;
    private static final String DOCUMENT_SEPARATOR = "\n\n";

    private final int maxCharacters;

    /**
     * Creates a parser with the default settings.
     * The text of a document has at most 10,000,000 characters.
     */
    public YamlDocumentParser() {
        this(builder());
    }

    /**
     * Creates a parser with the options of the given builder.
     * To create a parser, use {@link #builder()} and {@link Builder#build()}.
     * This constructor is for subclasses, which can use it to set the options of the parser, for example:
     * <pre>{@code
     * class MyDocumentParser extends YamlDocumentParser {
     *
     *     MyDocumentParser() {
     *         super(YamlDocumentParser.builder().maxCharacters(-1));
     *     }
     * }
     * }</pre>
     *
     * @param builder the builder with the options of the parser
     * @throws IllegalArgumentException if the options are not valid, see {@link Builder#build()}
     * @since 1.26.0
     */
    protected YamlDocumentParser(Builder builder) {
        int maxCharacters = getOrDefault(builder.maxCharacters, DEFAULT_MAX_CHARACTERS);
        if (maxCharacters <= 0 && maxCharacters != NO_LIMIT) {
            throw illegalArgument(
                    "maxCharacters must be a positive number, or -1 for no limit, but was: %s", maxCharacters);
        }
        this.maxCharacters = maxCharacters;
    }

    @Override
    public Document parse(final InputStream inputStream) {
        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setAllowDuplicateKeys(false);

        NodeConstructor constructor = new NodeConstructor(loaderOptions);
        DumperOptions dumperOptions = new DumperOptions();
        Yaml yaml = new Yaml(constructor, new Representer(dumperOptions), dumperOptions, loaderOptions);

        // composeAll instead of compose: compose rejects any content after a "---" separator,
        // including the empty document that a trailing "---" starts
        TextWriter textWriter = new TextWriter();
        boolean hasContent = false;
        long partsOfAllDocuments = 0;
        for (Node node : yaml.composeAll(new UnicodeReader(inputStream))) {
            if (maxCharacters != NO_LIMIT) {
                partsOfAllDocuments +=
                        countParts(node, new IdentityHashMap<>(), Collections.newSetFromMap(new IdentityHashMap<>()));
                if (partsOfAllDocuments > maxCharacters) {
                    throw maxCharactersExceeded();
                }
            }

            Object obj = constructor.construct(node);
            if (obj == null) {
                continue; // an empty document
            }
            if (hasContent) {
                textWriter.append(DOCUMENT_SEPARATOR);
            }
            textWriter.write(obj);
            hasContent = true;
        }

        String text = textWriter.text();
        if (isNullOrBlank(text)) {
            throw new BlankDocumentException();
        }
        return Document.from(text);
    }

    /**
     * Counts the parts of the content as they appear in the text, with every alias replaced by its content.
     * Each part adds at least one character to the text (for example a comma, a bracket or {@code =}),
     * so this rejects a document with too much content before its Java objects are created.
     */
    private long countParts(Node node, Map<Node, Long> partsOfNode, Set<Node> nodesBeingCounted) {
        Long knownParts = partsOfNode.get(node);
        if (knownParts != null) {
            return knownParts;
        }
        if (!nodesBeingCounted.add(node)) {
            return 0; // content that contains itself is handled when the text is written
        }
        long parts = 0;
        if (node instanceof SequenceNode sequence) {
            for (Node element : sequence.getValue()) {
                parts += 1 + countParts(element, partsOfNode, nodesBeingCounted);
            }
        } else if (node instanceof MappingNode mapping) {
            for (NodeTuple entry : mapping.getValue()) {
                parts += 2
                        + countParts(entry.getKeyNode(), partsOfNode, nodesBeingCounted)
                        + countParts(entry.getValueNode(), partsOfNode, nodesBeingCounted);
            }
        }
        if (parts > maxCharacters) {
            throw maxCharactersExceeded();
        }
        nodesBeingCounted.remove(node);
        partsOfNode.put(node, parts);
        return parts;
    }

    private RuntimeException maxCharactersExceeded() {
        return new RuntimeException("The text of the YAML document has more than " + maxCharacters
                + " characters, which is the maximum this parser creates. To parse it, set a higher limit "
                + "with YamlDocumentParser.builder().maxCharacters(...), or -1 for no limit.");
    }

    private static final class NodeConstructor extends Constructor {

        private NodeConstructor(LoaderOptions loaderOptions) {
            super(loaderOptions);
        }

        private Object construct(Node node) {
            return constructDocument(node);
        }
    }

    /**
     * Writes the same text as {@code Objects.toString(obj)}, but stops as soon as the text would have more than
     * {@link #maxCharacters} characters, and fails for content that contains itself through other content.
     * It does not call itself for nested content, so deeply nested content cannot overflow the stack.
     */
    private final class TextWriter {

        private final StringBuilder text = new StringBuilder();
        private final Deque<Container> containers = new ArrayDeque<>();
        private final Set<Object> containersBeingWritten = Collections.newSetFromMap(new IdentityHashMap<>());

        void write(Object obj) {
            appendValue(obj);
            while (!containers.isEmpty()) {
                Container container = containers.peek();
                if (container.valueOfEntry != null) {
                    Map.Entry<?, ?> entry = container.valueOfEntry;
                    container.valueOfEntry = null;
                    append("=");
                    appendElement(entry.getValue(), container);
                } else if (container.elements.hasNext()) {
                    Object element = container.elements.next();
                    if (!container.first) {
                        append(", ");
                    }
                    container.first = false;
                    if (container.content instanceof AbstractMap<?, ?>) {
                        Map.Entry<?, ?> entry = (Map.Entry<?, ?>) element;
                        container.valueOfEntry = entry;
                        appendElement(entry.getKey(), container);
                    } else {
                        appendElement(element, container);
                    }
                } else {
                    append(container.end);
                    containersBeingWritten.remove(container.content);
                    containers.pop();
                }
            }
        }

        String text() {
            return text.toString();
        }

        private void appendElement(@Nullable Object element, Container container) {
            if (element == container.content) {
                append(container
                        .textForItself); // same text as AbstractMap.toString() and AbstractCollection.toString()
            } else {
                appendValue(element);
            }
        }

        private void appendValue(@Nullable Object value) {
            if (value instanceof AbstractMap<?, ?> map) {
                enter(map, map.entrySet().iterator(), "{", "}", "(this Map)");
            } else if (value instanceof AbstractCollection<?> collection) {
                enter(collection, collection.iterator(), "[", "]", "(this Collection)");
            } else {
                append(String.valueOf(value));
            }
        }

        private void enter(Object content, Iterator<?> elements, String start, String end, String textForItself) {
            if (!containersBeingWritten.add(content)) {
                throw new RuntimeException(
                        "The YAML document has an alias that refers to the content that contains it, "
                                + "so the document has no finite text and cannot be parsed.");
            }
            append(start);
            containers.push(new Container(content, elements, end, textForItself));
        }

        private void append(String part) {
            if (maxCharacters != NO_LIMIT && part.length() > maxCharacters - text.length()) {
                throw maxCharactersExceeded();
            }
            text.append(part);
        }
    }

    private static final class Container {

        private final Object content;
        private final Iterator<?> elements;
        private final String end;
        private final String textForItself;
        private boolean first = true;
        private Map.@Nullable Entry<?, ?> valueOfEntry;

        private Container(Object content, Iterator<?> elements, String end, String textForItself) {
            this.content = content;
            this.elements = elements;
            this.end = end;
            this.textForItself = textForItself;
        }
    }

    /**
     * Creates a builder for a {@link YamlDocumentParser}.
     * Every option is optional: options that are not set (or set to {@code null}) use their default values.
     *
     * @return a new builder
     * @since 1.26.0
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder for {@link YamlDocumentParser}.
     * Options that are not set (or set to {@code null}) use their default values.
     *
     * @since 1.26.0
     */
    public static final class Builder {

        private @Nullable Integer maxCharacters;

        private Builder() {}

        /**
         * Sets the maximum number of characters of the text of a document.
         * If the text of a document has more characters, {@link YamlDocumentParser#parse(InputStream)} throws a
         * {@link RuntimeException}.
         *
         * @param maxCharacters the maximum number of characters, a positive number, or {@code -1} for no limit;
         *                      {@code null} means the default, 10,000,000
         * @return this builder
         * @since 1.26.0
         */
        public Builder maxCharacters(@Nullable Integer maxCharacters) {
            this.maxCharacters = maxCharacters;
            return this;
        }

        /**
         * Creates the parser.
         *
         * @return a new {@link YamlDocumentParser}
         * @throws IllegalArgumentException if {@link #maxCharacters(Integer)} is not a positive number or {@code -1}
         * @since 1.26.0
         */
        public YamlDocumentParser build() {
            return new YamlDocumentParser(this);
        }
    }
}
