package dev.langchain4j.data.document.splitter;

import static dev.langchain4j.internal.Utils.firstChars;
import static dev.langchain4j.internal.ValidationUtils.ensureBetween;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.internal.Utils;
import dev.langchain4j.model.TokenCountEstimator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * Base class for hierarchical document splitters.
 *
 * <p>Extends {@link DocumentSplitter} and provides machinery for sub-splitting documents
 * when a single segment is too long.
 */
public abstract class HierarchicalDocumentSplitter implements DocumentSplitter {
    private HierarchicalDocumentSplitter overlapSentenceSplitter;

    private HierarchicalDocumentSplitter getOverlapSentenceSplitter() {
        if (overlapSentenceSplitter == null) {
            overlapSentenceSplitter = new DocumentBySentenceSplitter(1, 0, null, null);
        }
        return overlapSentenceSplitter;
    }

    private static final String INDEX = "index";

    protected final int maxSegmentSize;
    protected final int maxOverlapSize;
    protected final TokenCountEstimator tokenCountEstimator;
    protected final DocumentSplitter subSplitter;

    /**
     * Creates a new instance of {@link HierarchicalDocumentSplitter}.
     *
     * @param maxSegmentSizeInChars The maximum size of a segment in characters.
     * @param maxOverlapSizeInChars The maximum size of the overlap between segments in characters.
     */
    protected HierarchicalDocumentSplitter(int maxSegmentSizeInChars, int maxOverlapSizeInChars) {
        this(maxSegmentSizeInChars, maxOverlapSizeInChars, null, null);
    }

    /**
     * Creates a new instance of {@link HierarchicalDocumentSplitter}.
     *
     * @param maxSegmentSizeInChars The maximum size of a segment in characters.
     * @param maxOverlapSizeInChars The maximum size of the overlap between segments in characters.
     * @param subSplitter           The sub-splitter to use when a single segment is too long.
     */
    protected HierarchicalDocumentSplitter(
            int maxSegmentSizeInChars, int maxOverlapSizeInChars, HierarchicalDocumentSplitter subSplitter) {
        this(maxSegmentSizeInChars, maxOverlapSizeInChars, null, subSplitter);
    }

    /**
     * Creates a new instance of {@link HierarchicalDocumentSplitter}.
     *
     * @param maxSegmentSizeInTokens The maximum size of a segment in tokens.
     * @param maxOverlapSizeInTokens The maximum size of the overlap between segments in tokens.
     * @param tokenCountEstimator    The {@code TokenCountEstimator} to use to estimate the number of tokens in a text.
     */
    protected HierarchicalDocumentSplitter(
            int maxSegmentSizeInTokens, int maxOverlapSizeInTokens, TokenCountEstimator tokenCountEstimator) {
        this(maxSegmentSizeInTokens, maxOverlapSizeInTokens, tokenCountEstimator, null);
    }

    /**
     * Creates a new instance of {@link HierarchicalDocumentSplitter}.
     *
     * @param maxSegmentSizeInTokens The maximum size of a segment in tokens.
     * @param maxOverlapSizeInTokens The maximum size of the overlap between segments in tokens.
     * @param tokenCountEstimator    The {@code TokenCountEstimator} to use to estimate the number of tokens in a text.
     * @param subSplitter            The sub-splitter to use when a single segment is too long.
     */
    protected HierarchicalDocumentSplitter(
            int maxSegmentSizeInTokens,
            int maxOverlapSizeInTokens,
            TokenCountEstimator tokenCountEstimator,
            DocumentSplitter subSplitter) {
        this.maxSegmentSize = ensureGreaterThanZero(maxSegmentSizeInTokens, "maxSegmentSize");
        this.maxOverlapSize = ensureBetween(maxOverlapSizeInTokens, 0, maxSegmentSize, "maxOverlapSize");
        this.tokenCountEstimator = tokenCountEstimator;
        this.subSplitter = subSplitter == null ? defaultSubSplitter() : subSplitter;
    }

    /**
     * Splits the provided text into parts.
     * Implementation API.
     *
     * @param text The text to be split.
     * @return An array of parts.
     */
    protected abstract String[] split(String text);

    /**
     * Delimiter string to use to re-join the parts.
     *
     * @return The delimiter.
     */
    protected abstract String joinDelimiter();

    /**
     * The default sub-splitter to use when a single segment is too long.
     *
     * @return The default sub-splitter.
     */
    protected abstract DocumentSplitter defaultSubSplitter();

    @Override
    public List<TextSegment> split(Document document) {
        ensureNotNull(document, "document");

        List<TextSegment> segments = new ArrayList<>();
        new SegmentIterator(document, false).forEachRemaining(segments::add);
        return segments;
    }

    @Override
    public Iterable<TextSegment> splitToIterable(Document document) {
        ensureNotNull(document, "document");
        return () -> new SegmentIterator(document, true);
    }

    // Custom splitters may override split(String) with their own part boundaries.
    Iterator<String> splitParts(String text) {
        return Arrays.asList(split(text)).iterator();
    }

    private final class SegmentIterator implements Iterator<TextSegment> {

        private final Document document;
        private final boolean lazy;
        private final Iterator<String> parts;
        private final SegmentBuilder segmentBuilder =
                new SegmentBuilder(maxSegmentSize, HierarchicalDocumentSplitter.this::estimateSize, joinDelimiter());

        private int index;
        private String overlap;
        private String pendingPart;
        private int pendingPartSize;
        private Iterator<TextSegment> subSegments = Collections.emptyIterator();
        private String lastSubSegment;
        private String next;

        private SegmentIterator(Document document, boolean lazy) {
            this.document = document;
            this.lazy = lazy;
            this.parts = lazy
                    ? splitParts(document.text())
                    : Arrays.asList(split(document.text())).iterator();
        }

        @Override
        public boolean hasNext() {
            if (next == null) {
                next = advance();
            }
            return next != null;
        }

        @Override
        public TextSegment next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            TextSegment segment = createSegment(next, document, index++);
            next = null;
            return segment;
        }

        private String advance() {
            if (subSegments.hasNext()) {
                return nextSubSegment();
            }
            if (lastSubSegment != null) {
                startWithOverlap(lastSubSegment);
                lastSubSegment = null;
                subSegments = Collections.emptyIterator();
            }

            while (pendingPart != null || parts.hasNext()) {
                String part = pendingPart != null ? pendingPart : parts.next();
                int partSize = pendingPart != null ? pendingPartSize : segmentBuilder.sizeOf(part);
                pendingPart = null;
                if (segmentBuilder.hasSpaceFor(partSize)) {
                    segmentBuilder.append(part);
                } else if (hasNewText()) {
                    // Return the current segment before attempting to split the part that did not fit.
                    pendingPart = part;
                    pendingPartSize = partSize;
                    String text = segmentBuilder.toString();
                    startWithOverlap(text);
                    return text;
                } else {
                    splitFurther(part);
                    return nextSubSegment();
                }
            }
            if (!hasNewText()) {
                return null;
            }
            String text = segmentBuilder.toString();
            segmentBuilder.reset();
            return text;
        }

        private boolean hasNewText() {
            return segmentBuilder.isNotEmpty() && !segmentBuilder.toString().equals(overlap);
        }

        private void startWithOverlap(String text) {
            overlap = overlapFrom(text);
            segmentBuilder.reset();
            segmentBuilder.append(overlap);
        }

        private String nextSubSegment() {
            lastSubSegment = subSegments.next().text();
            return lastSubSegment;
        }

        private void splitFurther(String part) {
            if (subSplitter == null) {
                throw new RuntimeException(String.format(
                        "The text \"%s...\" (%s %s long) doesn't fit into the maximum segment size (%s %s), "
                                + "and there is no subSplitter defined to split it further.",
                        firstChars(part, 30),
                        estimateSize(part),
                        tokenCountEstimator == null ? "characters" : "tokens",
                        maxSegmentSize,
                        tokenCountEstimator == null ? "characters" : "tokens"));
            }

            segmentBuilder.append(part);
            String textToSubSplit = segmentBuilder.toString();
            segmentBuilder.reset();
            Document nested = Document.from(textToSubSplit);
            // Preserve overrides of split(Document) on the list-based path.
            subSegments = (lazy ? subSplitter.splitToIterable(nested) : subSplitter.split(nested)).iterator();
            if (!subSegments.hasNext()) {
                throw new RuntimeException(String.format(
                        "The subSplitter %s returned no segments for the text \"%s...\" (%s %s long), "
                                + "so it cannot be split further.",
                        subSplitter.getClass().getSimpleName(),
                        firstChars(textToSubSplit, 30),
                        estimateSize(textToSubSplit),
                        tokenCountEstimator == null ? "characters" : "tokens"));
            }
        }
    }

    /**
     * Returns the overlap region at the end of the provided segment text.
     *
     * @param segmentText The segment text.
     * @return The overlap region, or an empty string if there is no overlap.
     */
    String overlapFrom(String segmentText) {
        if (maxOverlapSize == 0) {
            return "";
        }

        // always split by sentence, as it is the smallest meaningful unit of text
        List<String> sentences = Arrays.asList(getOverlapSentenceSplitter().split(segmentText));
        Collections.reverse(sentences);

        SegmentBuilder overlapBuilder = new SegmentBuilder(maxOverlapSize, this::estimateSize, joinDelimiter());
        for (String sentence : sentences) {
            if (overlapBuilder.hasSpaceFor(sentence)) {
                overlapBuilder.prepend(sentence);
            } else {
                break;
            }
        }
        return overlapBuilder.toString();
    }

    /**
     * Estimates the size in the provided text.
     *
     * <p>If a {@link TokenCountEstimator} is provided, the number of tokens is estimated.
     * Otherwise, the number of characters is estimated.
     *
     * @param text The text.
     * @return The estimated number of tokens.
     */
    int estimateSize(String text) {
        if (tokenCountEstimator != null && !Utils.isNullOrBlank(text)) {
            return tokenCountEstimator.estimateTokenCountInText(text);
        }
        return text == null ? 0 : text.length();
    }

    /**
     * Creates a new {@link TextSegment} from the provided text and document.
     *
     * <p>The segment inherits all metadata from the document. The segment also includes
     * an "index" metadata key representing the segment position within the document.
     *
     * @param text     The text of the segment.
     * @param document The document to which the segment belongs.
     * @param index    The index of the segment within the document.
     */
    static TextSegment createSegment(String text, Document document, int index) {
        Metadata metadata = document.metadata().copy().put(INDEX, String.valueOf(index));
        return TextSegment.from(text, metadata);
    }
}
