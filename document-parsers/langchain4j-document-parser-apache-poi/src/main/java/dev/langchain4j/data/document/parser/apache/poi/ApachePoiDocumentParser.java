package dev.langchain4j.data.document.parser.apache.poi;

import static dev.langchain4j.internal.Exceptions.illegalArgument;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNullOrBlank;

import dev.langchain4j.data.document.BlankDocumentException;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream;
import org.apache.poi.EmptyFileException;
import org.apache.poi.extractor.ExtractorFactory;
import org.apache.poi.extractor.POITextExtractor;
import org.apache.poi.hssf.extractor.EventBasedExcelExtractor;
import org.apache.poi.hssf.record.crypto.Biff8EncryptionKey;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.usermodel.CharacterRun;
import org.apache.poi.hwpf.usermodel.Range;
import org.apache.poi.poifs.crypt.Decryptor;
import org.apache.poi.poifs.crypt.EncryptionInfo;
import org.apache.poi.poifs.filesystem.DirectoryNode;
import org.apache.poi.poifs.filesystem.DocumentEntry;
import org.apache.poi.poifs.filesystem.Entry;
import org.apache.poi.poifs.filesystem.FileMagic;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.sl.extractor.SlideShowExtractor;
import org.apache.poi.sl.usermodel.Shape;
import org.apache.poi.sl.usermodel.Slide;
import org.apache.poi.sl.usermodel.TextParagraph;
import org.apache.poi.sl.usermodel.TextRun;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.model.XWPFHeaderFooterPolicy;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFComment;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFHeaderFooter;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.jspecify.annotations.Nullable;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTMarkupRange;

/**
 * Parses Microsoft Office file into a {@link Document} using Apache POI library.
 * This parser supports various file formats, including doc, docx, ppt, pptx, xls, and xlsx.
 * For detailed information on supported formats,
 * please refer to the <a href="https://poi.apache.org/">official Apache POI website</a>.
 * <p>
 * Create a parser with the default settings using {@code new ApachePoiDocumentParser()},
 * or configure it with {@link #builder()}:
 * <pre>{@code
 * DocumentParser parser = ApachePoiDocumentParser.builder()
 *         .maxCharacters(20_000_000)
 *         .maxUncompressedGrowth(100_000_000)
 *         .build();
 * }</pre>
 *
 * <h2>Maximum number of extracted characters</h2>
 * By default, the parser extracts at most 10,000,000 characters of text from a document.
 * The count includes the line breaks and other whitespace that Apache POI adds to the text.
 * If a document contains more text, {@link #parse(InputStream)} throws a {@link RuntimeException}
 * instead of returning a {@link Document}. The exception message names the limit.
 * Some parts of a document are stored once, but appear many times in its text, so a small document can have a lot
 * of text. The parser checks the limit before Apache POI creates such text:
 * <ul>
 *     <li>For spreadsheets (xls, xlsx), the parser adds up the text of the cells, including formatted numbers,
 *     before it creates the text of the document, because many cells can refer to the same stored text or number
 *     format.</li>
 *     <li>For docx files, the parser adds up the text that Apache POI copies from footnotes and endnotes into each
 *     paragraph that refers to them, before Apache POI reads the document. Then it creates the text in the same way as
 *     Apache POI, which repeats the headers and footers for each section and the comments for each paragraph that
 *     refers to them, and stops as soon as the text has more characters than the limit.</li>
 *     <li>For presentations (ppt, pptx), the parser creates the text slide by slide in the same way as Apache POI,
 *     which adds the header and footer of the presentation to each slide, and stops as soon as the text has more
 *     characters than the limit.</li>
 *     <li>For doc files, the parser adds up the text of the embedded objects (for example other documents or
 *     spreadsheets) for each reference to them, because Apache POI extracts an embedded object again for each
 *     reference. Each reference after the first one counts at least the size of the embedded object in bytes,
 *     because Apache POI reads the object again. The parser reads each embedded object once, with the same
 *     limits.</li>
 * </ul>
 * If your application sets Apache POI to read xls files with its event-based extractor
 * ({@code ExtractorFactory.setAllThreadsPreferEventExtractors(true)} or
 * {@code ExtractorFactory.setThreadPrefersEventExtractors(true)}), the parser cannot check the limit before the text is
 * created. Then {@link #parse(InputStream)} throws an {@link IllegalStateException} for xls files,
 * unless the limit is turned off.
 * <p>
 * Use {@link Builder#maxCharacters(Integer)} to set a different limit, or {@code -1} to extract all the text.
 *
 * <h2>Maximum uncompressed growth</h2>
 * Files in the docx, pptx and xlsx formats are ZIP archives. Their parts (mostly XML) are compressed,
 * and Apache POI uncompresses them into memory to read the document.
 * Before that, the parser adds up how much the parts grow when they are uncompressed:
 * for each part, its uncompressed size minus its compressed size.
 * Images, videos and other media files in a document are already compressed, so they add almost nothing.
 * By default, the parts may grow by at most 50,000,000 bytes in total.
 * If they grow by more, {@link #parse(InputStream)} throws a {@link RuntimeException}
 * instead of returning a {@link Document}. The exception message names the limit.
 * The check also applies to such a file that is stored inside an OLE2 file, for example an encrypted docx.
 * Use {@link Builder#maxUncompressedGrowth(Integer)} to set a different limit, or {@code -1} to turn the check off.
 * The check does not apply to doc, ppt and xls files, which are not compressed.
 * <p>
 * {@code -1} turns off only the checks of this parser. The checks of Apache POI itself, described below, still apply.
 *
 * <h2>Documents from untrusted sources</h2>
 * The limits bound the extracted text and how much the compressed parts of a document grow.
 * They do not bound all the memory that Apache POI needs to read a document: Apache POI keeps the uncompressed XML
 * of a document in memory as objects that can need about 5 times the size of the XML, before any text is extracted.
 * Parts that are stored without compression do not grow, so they are limited only by the size of the file.
 * An {@link OutOfMemoryError} in the JVM of your application can affect the whole application, even with a heap limit
 * ({@code -Xmx}). So if you parse documents from sources you do not trust, limit the size of the files you accept,
 * and parse them in a separate process with its own heap limit.
 * <p>
 * Apache POI also rejects highly compressed parts of docx, pptx and xlsx files with a check of their compression
 * ratio. As soon as Apache Tika parses a document in the same JVM, or creates its parsers there (for example with
 * {@code new AutoDetectParser()}, also when that parser is then passed to Tika's {@code ForkParser}), Tika turns this
 * check off for the whole JVM. It also raises POI's limit on the number of files inside such a document from 1,000 to
 * 10,000 for the whole JVM. This also affects this parser, for example when
 * {@code langchain4j-document-parser-apache-tika} or Easy RAG is used in the same application.
 */
public class ApachePoiDocumentParser implements DocumentParser {

    private static final int DEFAULT_MAX_CHARACTERS = 10_000_000;
    private static final int DEFAULT_MAX_UNCOMPRESSED_GROWTH = 50_000_000;
    private static final int NO_LIMIT = -1;
    private static final int CHUNK_SIZE = 1024 * 1024;
    // Apache POI writes a zero-width space before and after the text of an embedded object
    private static final int CHARACTERS_AROUND_EMBEDDED_OBJECT = 2;

    private final int maxCharacters;
    private final int maxUncompressedGrowth;

    /**
     * Creates a parser with the default settings: it extracts at most 10,000,000 characters of text from a document,
     * and the compressed parts of a docx, pptx or xlsx file may grow by at most 50,000,000 bytes in total
     * when they are uncompressed.
     * To set other limits, use {@link #builder()}.
     */
    public ApachePoiDocumentParser() {
        this(builder());
    }

    /**
     * Creates a parser with the options of the given builder.
     * To create a parser, use {@link #builder()} and {@link Builder#build()}.
     * This constructor is for subclasses, which can use it to set the options of the parser, for example:
     * <pre>{@code
     * class MyDocumentParser extends ApachePoiDocumentParser {
     *
     *     MyDocumentParser() {
     *         super(ApachePoiDocumentParser.builder().maxCharacters(-1));
     *     }
     * }
     * }</pre>
     *
     * @param builder the builder with the options of the parser
     * @throws IllegalArgumentException if the options are not valid, see {@link Builder#build()}
     * @since 1.11.16
     */
    protected ApachePoiDocumentParser(Builder builder) {
        int maxCharacters = getOrDefault(builder.maxCharacters, DEFAULT_MAX_CHARACTERS);
        if (maxCharacters <= 0 && maxCharacters != NO_LIMIT) {
            throw illegalArgument(
                    "maxCharacters must be a positive number, or -1 for no limit, but was: %s", maxCharacters);
        }
        int maxUncompressedGrowth = getOrDefault(builder.maxUncompressedGrowth, DEFAULT_MAX_UNCOMPRESSED_GROWTH);
        if (maxUncompressedGrowth <= 0 && maxUncompressedGrowth != NO_LIMIT) {
            throw illegalArgument(
                    "maxUncompressedGrowth must be a positive number, or -1 for no limit, but was: %s",
                    maxUncompressedGrowth);
        }
        this.maxCharacters = maxCharacters;
        this.maxUncompressedGrowth = maxUncompressedGrowth;
    }

    @Override
    public Document parse(InputStream inputStream) {
        try (POITextExtractor extractor = createExtractor(inputStream)) {
            String text = textOf(extractor);

            if (text != null && maxCharacters != NO_LIMIT && text.length() > maxCharacters) {
                throw maxCharactersExceeded();
            }
            if (isNullOrBlank(text)) {
                throw new BlankDocumentException();
            }

            return Document.from(text);
        } catch (LimitException e) {
            throw e.exception;
        } catch (EmptyFileException e) {
            throw new BlankDocumentException();
        } catch (IOException | GeneralSecurityException e) {
            throw new RuntimeException(e);
        }
    }

    private POITextExtractor createExtractor(InputStream inputStream) throws IOException, GeneralSecurityException {
        if (maxUncompressedGrowth == NO_LIMIT && maxCharacters == NO_LIMIT) {
            return ExtractorFactory.createExtractor(inputStream);
        }

        InputStream markableInputStream = FileMagic.prepareToCheckMagic(inputStream);
        FileMagic fileMagic = FileMagic.valueOf(markableInputStream);

        if (fileMagic == FileMagic.OOXML) {
            List<byte[]> chunks = readChunks(markableInputStream);
            markableInputStream.close(); // Apache POI also closes the stream after reading it
            long size = chunks.stream().mapToLong(chunk -> chunk.length).sum();
            checkPackage(new ChunksInputStream(chunks, false), size);
            return ExtractorFactory.createExtractor(new ChunksInputStream(chunks, true));
        }

        if (fileMagic == FileMagic.OLE2) {
            POIFSFileSystem fileSystem = new POIFSFileSystem(markableInputStream);
            checkPackageInside(fileSystem.getRoot());
            return ExtractorFactory.createExtractor(fileSystem);
        }

        return ExtractorFactory.createExtractor(markableInputStream);
    }

    private void checkPackageInside(DirectoryNode root)
            throws IOException, GeneralSecurityException {
        // Apache POI also opens a docx, pptx or xlsx package that is stored inside an OLE2 file
        if (root.hasEntryCaseInsensitive(ExtractorFactory.OOXML_PACKAGE)) {
            DocumentEntry entry = (DocumentEntry) root.getEntryCaseInsensitive(ExtractorFactory.OOXML_PACKAGE);
            try (InputStream ooxmlPackage = root.createDocumentInputStream(entry)) {
                checkPackage(ooxmlPackage, entry.getSize());
            }
        } else if (root.hasEntryCaseInsensitive(Decryptor.DEFAULT_POIFS_ENTRY)) {
            Decryptor decryptor = new EncryptionInfo(root).getDecryptor();
            if (decryptor.verifyPassword(Biff8EncryptionKey.getCurrentUserPassword())) {
                try (InputStream ooxmlPackage = decryptor.getDataStream(root)) {
                    checkPackage(ooxmlPackage, decryptor.getLength());
                }
            }
        }
    }

    private @Nullable String textOf(POITextExtractor extractor) throws IOException, GeneralSecurityException {
        if (maxCharacters == NO_LIMIT) {
            return extractor.getText();
        }
        if (extractor instanceof EventBasedExcelExtractor) {
            throw eventBasedExtractorNotSupported();
        }
        Object document = extractor.getDocument();
        if (document instanceof Workbook workbook) {
            checkTextOfCells(workbook);
        }
        if (document instanceof HWPFDocument wordDocument) {
            checkEmbeddedObjects(wordDocument);
        }
        if (extractor instanceof XWPFWordExtractor wordExtractor) {
            return textOfWordDocument(wordExtractor);
        }
        if (extractor instanceof SlideShowExtractor<?, ?> slideShowExtractor) {
            return textOfSlideShow(slideShowExtractor);
        }
        return extractor.getText();
    }

    private void checkPackage(InputStream ooxmlPackage, long sizeOfPackage) throws IOException {
        FootnoteCopies footnoteCopies = new FootnoteCopies(maxCharacters);
        // read the package the same way as Apache POI does when it opens a docx, pptx or xlsx from a stream
        try (ZipArchiveInputStream zip =
                new ZipArchiveInputStream(ooxmlPackage, StandardCharsets.UTF_8.name(), true, true)) {
            long growthOfPreviousParts = 0;
            while (zip.getNextEntry() != null) {
                InputStream part = new PartInputStream(zip, sizeOfPackage, growthOfPreviousParts);
                if (maxCharacters != NO_LIMIT) {
                    footnoteCopies.addPart(part);
                }
                part.transferTo(OutputStream.nullOutputStream());
                growthOfPreviousParts += Math.max(0, zip.getUncompressedCount() - zip.getCompressedCount());
                if (maxUncompressedGrowth != NO_LIMIT && growthOfPreviousParts > maxUncompressedGrowth) {
                    throw maxUncompressedGrowthExceeded();
                }
            }
        }
        if (maxCharacters != NO_LIMIT && footnoteCopies.characters() > maxCharacters) {
            throw maxCharactersExceeded();
        }
    }

    /**
     * Reads one part of a package and fails as soon as the part alone makes the growth exceed the limit.
     */
    private final class PartInputStream extends FilterInputStream {

        private final ZipArchiveInputStream zip;
        private final long sizeOfPackage;
        private final long growthOfPreviousParts;

        private PartInputStream(ZipArchiveInputStream zip, long sizeOfPackage, long growthOfPreviousParts) {
            super(zip);
            this.zip = zip;
            this.sizeOfPackage = sizeOfPackage;
            this.growthOfPreviousParts = growthOfPreviousParts;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            checkGrowth();
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            int count = super.read(bytes, offset, length);
            checkGrowth();
            return count;
        }

        @Override
        public long skip(long count) throws IOException {
            // skips by reading, so that the growth is checked
            return count <= 0 ? 0 : Math.max(0, read(new byte[(int) Math.min(count, 8192)]));
        }

        @Override
        public void close() {
            // the next parts are read from the same stream
        }

        private void checkGrowth() {
            // a part cannot be larger than the package when it is compressed
            long minimumGrowthOfPart = zip.getUncompressedCount() - sizeOfPackage;
            if (maxUncompressedGrowth != NO_LIMIT
                    && growthOfPreviousParts + minimumGrowthOfPart > maxUncompressedGrowth) {
                throw maxUncompressedGrowthExceeded();
            }
        }
    }

    /**
     * Creates the same text as {@link XWPFWordExtractor#getText()}, but stops as soon as it is longer than the limit:
     * Apache POI repeats the headers and footers for each section, and the comments for each paragraph
     * that refers to them.
     */
    private String textOfWordDocument(XWPFWordExtractor extractor) {
        XWPFDocument document = extractor.getDocument();
        StringBuilder text = new StringBuilder(64);
        XWPFHeaderFooterPolicy headerFooterPolicy = document.getHeaderFooterPolicy();
        appendHeaders(text, headerFooterPolicy);
        checkLength(text, 0);
        Map<String, Integer> lengthsOfComments = new HashMap<>();
        for (IBodyElement element : document.getBodyElements()) {
            if (element instanceof XWPFParagraph paragraph) {
                checkLength(text, lengthOfComments(paragraph, document, lengthsOfComments));
            }
            extractor.appendBodyElementText(text, element);
            text.append('\n');
            checkLength(text, 0);
        }
        appendFooters(text, headerFooterPolicy);
        return text.toString();
    }

    /**
     * Creates the same text as {@link SlideShowExtractor#getText()}, but stops as soon as it is longer than the limit:
     * Apache POI adds the header and footer of a presentation to each slide, and a presentation can list
     * the same slide many times.
     */
    private <S extends Shape<S, P>, P extends TextParagraph<S, P, ? extends TextRun>> String textOfSlideShow(
            SlideShowExtractor<S, P> extractor) {
        StringBuilder text = new StringBuilder();
        for (Slide<S, P> slide : extractor.getDocument().getSlides()) {
            text.append(extractor.getText(slide));
            checkLength(text, 0);
        }
        return text.toString();
    }

    /**
     * Apache POI extracts the text of an embedded object (for example another document or a spreadsheet)
     * again for each reference to it.
     */
    private void checkEmbeddedObjects(HWPFDocument document) {
        Map<Integer, Long> references = new HashMap<>();
        Range range = document.getOverallRange();
        for (int i = 0; i < range.numCharacterRuns(); i++) {
            CharacterRun characterRun = range.getCharacterRun(i);
            if (characterRun.isOle2()) {
                references.merge(characterRun.getPicOffset(), 1L, Long::sum);
            }
        }
        long characters = 0;
        for (Map.Entry<Integer, Long> reference : references.entrySet()) {
            Entry entry = document.getObjectsPool().getObjectById("_" + reference.getKey());
            if (entry instanceof DirectoryNode embeddedObject) {
                // each further reference makes Apache POI read the object again, so it counts at least its size
                long furtherReferences = reference.getValue() - 1;
                long size = CHARACTERS_AROUND_EMBEDDED_OBJECT + sizeOf(embeddedObject);
                characters = addCopies(characters, furtherReferences, size);
                long lengthOfText = CHARACTERS_AROUND_EMBEDDED_OBJECT + lengthOfTextOfEmbeddedObject(embeddedObject);
                characters = addCopies(characters, 1, lengthOfText);
                characters = addCopies(characters, furtherReferences, Math.max(0, lengthOfText - size));
            }
        }
    }

    private long addCopies(long characters, long copies, long charactersOfEachCopy) {
        if (charactersOfEachCopy > 0 && copies > (maxCharacters - characters) / charactersOfEachCopy) {
            throw maxCharactersExceeded();
        }
        return characters + copies * charactersOfEachCopy;
    }

    private long lengthOfTextOfEmbeddedObject(DirectoryNode embeddedObject) {
        try {
            checkPackageInside(embeddedObject);
            // not closed, like Apache POI does: closing it would close the file system of the document
            POITextExtractor extractor = ExtractorFactory.createExtractor(embeddedObject);
            String text = textOf(extractor);
            return text == null ? 0 : text.length();
        } catch (LimitException e) {
            throw e;
        } catch (Exception e) {
            return 0; // Apache POI also leaves out the text of an embedded object that it cannot read
        }
    }

    private static long sizeOf(DirectoryNode directory) {
        long size = 0;
        for (Entry entry : directory) {
            if (entry instanceof DocumentEntry document) {
                size += document.getSize();
            } else if (entry instanceof DirectoryNode subdirectory) {
                size += sizeOf(subdirectory);
            }
        }
        return size;
    }

    private static void appendHeaders(StringBuilder text, @Nullable XWPFHeaderFooterPolicy headerFooterPolicy) {
        if (headerFooterPolicy != null) {
            appendText(text, headerFooterPolicy.getFirstPageHeader());
            appendText(text, headerFooterPolicy.getEvenPageHeader());
            appendText(text, headerFooterPolicy.getDefaultHeader());
        }
    }

    private static void appendFooters(StringBuilder text, @Nullable XWPFHeaderFooterPolicy headerFooterPolicy) {
        if (headerFooterPolicy != null) {
            appendText(text, headerFooterPolicy.getFirstPageFooter());
            appendText(text, headerFooterPolicy.getEvenPageFooter());
            appendText(text, headerFooterPolicy.getDefaultFooter());
        }
    }

    private static void appendText(StringBuilder text, @Nullable XWPFHeaderFooter headerOrFooter) {
        if (headerOrFooter != null) {
            text.append(headerOrFooter.getText());
        }
    }

    private static long lengthOfComments(
            XWPFParagraph paragraph, XWPFDocument document, Map<String, Integer> lengthsOfComments) {
        // the same comments as XWPFCommentsDecorator adds to the text of the paragraph
        long length = 0;
        for (CTMarkupRange commentRangeStart : paragraph.getCTP().getCommentRangeStartArray()) {
            BigInteger id = commentRangeStart.getId();
            if (id != null) {
                length += lengthsOfComments.computeIfAbsent(id.toString(), commentId -> {
                    XWPFComment comment = document.getCommentByID(commentId);
                    return comment == null
                            ? 0
                            : "\tComment by ".length()
                                    + String.valueOf(comment.getAuthor()).length()
                                    + ": ".length()
                                    + comment.getText().length();
                });
            }
        }
        return length;
    }

    private void checkLength(StringBuilder text, long charactersToAdd) {
        if (text.length() + charactersToAdd > maxCharacters) {
            throw maxCharactersExceeded();
        }
    }

    private void checkTextOfCells(Workbook workbook) {
        DataFormatter formatter = new DataFormatter();
        long characters = 0;
        for (Sheet sheet : workbook) {
            for (Row row : sheet) {
                for (Cell cell : row) {
                    characters += lengthOfText(cell, formatter);
                    if (characters > maxCharacters) {
                        throw maxCharactersExceeded();
                    }
                }
            }
        }
    }

    private static int lengthOfText(Cell cell, DataFormatter formatter) {
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        if (type == CellType.STRING) {
            String text = cell.getRichStringCellValue().getString();
            return text == null ? 0 : text.length();
        }
        if (type == CellType.NUMERIC) {
            CellStyle style = cell.getCellStyle();
            return formatter
                    .formatRawCellContents(cell.getNumericCellValue(), style.getDataFormat(), style.getDataFormatString())
                    .length();
        }
        return 0;
    }

    private LimitException maxUncompressedGrowthExceeded() {
        return new LimitException(new RuntimeException("The compressed parts of the document grow by more than " + maxUncompressedGrowth
                + " bytes when they are uncompressed, which is the maximum this parser accepts. "
                + "To parse it, set a higher limit with "
                + "ApachePoiDocumentParser.builder().maxUncompressedGrowth(...), or -1 for no limit."));
    }

    private static LimitException eventBasedExtractorNotSupported() {
        return new LimitException(new IllegalStateException("Apache POI is set to read xls files with its event-based extractor "
                + "(ExtractorFactory.setAllThreadsPreferEventExtractors or setThreadPrefersEventExtractors), "
                + "which creates all the text before this parser can limit it. To parse the document, turn this "
                + "setting off, or turn the limit off with ApachePoiDocumentParser.builder().maxCharacters(-1)."));
    }

    private LimitException maxCharactersExceeded() {
        return new LimitException(new RuntimeException("The text extracted from the document has more than " + maxCharacters
                + " characters, which is the maximum this parser extracts. To parse it, set a higher limit with "
                + "ApachePoiDocumentParser.builder().maxCharacters(...), or -1 for no limit."));
    }

    /**
     * Carries the exception that {@link #parse(InputStream)} throws when a limit is exceeded,
     * so that it is not mistaken for a failure of Apache POI while the parser reads an embedded object.
     */
    private static final class LimitException extends RuntimeException {

        private final RuntimeException exception;

        private LimitException(RuntimeException exception) {
            super(exception.getMessage(), null, false, false);
            this.exception = exception;
        }
    }

    private static List<byte[]> readChunks(InputStream inputStream) throws IOException {
        List<byte[]> chunks = new ArrayList<>();
        byte[] chunk;
        while ((chunk = inputStream.readNBytes(CHUNK_SIZE)).length > 0) {
            chunks.add(chunk);
        }
        return chunks;
    }

    /**
     * Reads the chunks one after another. If {@code releaseChunks} is {@code true}, it releases each chunk
     * as soon as it is read, so that a large document is not kept in memory twice while Apache POI reads it.
     */
    private static final class ChunksInputStream extends InputStream {

        private final List<byte[]> chunks;
        private final boolean releaseChunks;
        private int chunkIndex;
        private int position;

        private ChunksInputStream(List<byte[]> chunks, boolean releaseChunks) {
            this.chunks = chunks;
            this.releaseChunks = releaseChunks;
        }

        @Override
        public int read() {
            byte[] single = new byte[1];
            return read(single, 0, 1) == -1 ? -1 : single[0] & 0xFF;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) {
            if (length == 0) {
                return 0;
            }
            while (chunkIndex < chunks.size()) {
                byte[] chunk = chunks.get(chunkIndex);
                if (position < chunk.length) {
                    int count = Math.min(length, chunk.length - position);
                    System.arraycopy(chunk, position, bytes, offset, count);
                    position += count;
                    return count;
                }
                if (releaseChunks) {
                    chunks.set(chunkIndex, null);
                }
                chunkIndex++;
                position = 0;
            }
            return -1;
        }
    }

    /**
     * Creates a builder for an {@link ApachePoiDocumentParser}.
     * Every option is optional: options that are not set (or set to {@code null}) use their default values.
     *
     * @return a new builder
     * @since 1.11.16
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder for {@link ApachePoiDocumentParser}.
     * Options that are not set (or set to {@code null}) use their default values.
     *
     * @since 1.11.16
     */
    public static final class Builder {

        private @Nullable Integer maxCharacters;
        private @Nullable Integer maxUncompressedGrowth;

        private Builder() {}

        /**
         * Sets the maximum number of characters of text that the parser extracts from a document.
         * The count includes the line breaks and other whitespace that Apache POI adds to the text.
         * If a document contains more text, {@link ApachePoiDocumentParser#parse(InputStream)} throws a
         * {@link RuntimeException}.
         *
         * @param maxCharacters the maximum number of characters, a positive number, or {@code -1} for no limit;
         *                      {@code null} means the default, 10,000,000
         * @return this builder
         * @since 1.11.16
         */
        public Builder maxCharacters(@Nullable Integer maxCharacters) {
            this.maxCharacters = maxCharacters;
            return this;
        }

        /**
         * Sets how many bytes the compressed parts of a docx, pptx or xlsx file may grow in total
         * when they are uncompressed: for each part, its uncompressed size minus its compressed size.
         * If they grow by more, {@link ApachePoiDocumentParser#parse(InputStream)} throws a {@link RuntimeException}
         * before Apache POI reads the document.
         *
         * @param maxUncompressedGrowth the maximum growth in bytes, a positive number, or {@code -1} for no limit;
         *                              {@code null} means the default, 50,000,000
         * @return this builder
         * @since 1.11.16
         */
        public Builder maxUncompressedGrowth(@Nullable Integer maxUncompressedGrowth) {
            this.maxUncompressedGrowth = maxUncompressedGrowth;
            return this;
        }

        /**
         * Creates the parser.
         *
         * @return a new {@link ApachePoiDocumentParser}
         * @throws IllegalArgumentException if {@link #maxCharacters(Integer)} or
         *                                  {@link #maxUncompressedGrowth(Integer)} is not a positive number or {@code -1}
         * @since 1.11.16
         */
        public ApachePoiDocumentParser build() {
            return new ApachePoiDocumentParser(this);
        }
    }
}
