package dev.langchain4j.data.document.parser.apache.poi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.document.BlankDocumentException;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.apache.poi.extractor.ExtractorFactory;
import org.apache.poi.extractor.POITextExtractor;
import org.apache.poi.hssf.record.crypto.Biff8EncryptionKey;
import org.apache.poi.hslf.model.HeadersFooters;
import org.apache.poi.hslf.usermodel.HSLFSlideShow;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.poifs.crypt.EncryptionInfo;
import org.apache.poi.poifs.crypt.EncryptionMode;
import org.apache.poi.poifs.crypt.Encryptor;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.sl.usermodel.Placeholder;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.wp.usermodel.HeaderFooterType;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xssf.usermodel.XSSFRichTextString;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.model.XWPFHeaderFooterPolicy;
import org.apache.poi.xwpf.usermodel.XWPFComment;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFEndnote;
import org.apache.poi.xwpf.usermodel.XWPFFootnote;
import org.apache.poi.xwpf.usermodel.XWPFHeader;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTHdrFtrRef;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STHdrFtr;

class ApachePoiDocumentParserTest {

    @ParameterizedTest
    @ValueSource(strings = {"test-file.doc", "test-file.docx", "test-file.ppt", "test-file.pptx"})
    void should_parse_doc_and_ppt_files(String fileName) {

        DocumentParser parser = new ApachePoiDocumentParser();
        InputStream inputStream = getClass().getClassLoader().getResourceAsStream(fileName);

        Document document = parser.parse(inputStream);

        assertThat(document.text()).isEqualToIgnoringWhitespace("test content");
        assertThat(document.metadata().toMap()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"test-file.xls", "test-file.xlsx"})
    void should_parse_xls_files(String fileName) {

        DocumentParser parser = new ApachePoiDocumentParser();
        InputStream inputStream = getClass().getClassLoader().getResourceAsStream(fileName);

        Document document = parser.parse(inputStream);

        assertThat(document.text()).isEqualToIgnoringWhitespace("Sheet1\ntest content\nSheet2\ntest content");
        assertThat(document.metadata().toMap()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"empty-file.txt", "blank-file.txt", "blank-file.docx", "blank-file.pptx"
                // "blank-file.xlsx" TODO
            })
    void should_throw_BlankDocumentException(String fileName) {

        DocumentParser parser = new ApachePoiDocumentParser();
        InputStream inputStream = getClass().getClassLoader().getResourceAsStream(fileName);

        assertThatThrownBy(() -> parser.parse(inputStream)).isExactlyInstanceOf(BlankDocumentException.class);
    }

    @Test
    void should_fail_when_the_parts_of_a_docx_grow_by_more_than_the_limit() {

        byte[] docx = docx(2_000_000, 0);
        DocumentParser parser =
                ApachePoiDocumentParser.builder().maxUncompressedGrowth(1_000_000).build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(docx)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxUncompressedGrowthMessage(1_000_000));
    }

    @Test
    void should_parse_a_docx_whose_parts_grow_by_less_than_the_limit() {

        byte[] docx = docx(2_000_000, 0);

        Document document = ApachePoiDocumentParser.builder()
                .maxUncompressedGrowth(10_000_000)
                .build()
                .parse(new ByteArrayInputStream(docx));

        assertThat(document.text().trim()).hasSize(2_000_000);
    }

    @Test
    void should_parse_a_docx_without_a_limit_on_the_uncompressed_growth() {

        byte[] docx = docx(2_000_000, 0);

        Document document = ApachePoiDocumentParser.builder()
                .maxUncompressedGrowth(-1)
                .build()
                .parse(new ByteArrayInputStream(docx));

        assertThat(document.text().trim()).hasSize(2_000_000);
    }

    @Test
    void should_not_count_media_that_is_already_compressed() {

        byte[] docx = docx(1_000, 3_000_000);
        assertThat(docx.length).isGreaterThan(3_000_000);

        Document document = ApachePoiDocumentParser.builder()
                .maxUncompressedGrowth(1_000_000)
                .build()
                .parse(new ByteArrayInputStream(docx));

        assertThat(document.text().trim()).hasSize(1_000);
    }

    @Test
    void should_fail_when_a_docx_has_more_text_than_the_limit() {

        byte[] docx = docx(2_000_000, 0);
        DocumentParser parser =
                ApachePoiDocumentParser.builder().maxCharacters(1_000_000).build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(docx)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxCharactersMessage(1_000_000));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_fail_when_the_cells_of_a_spreadsheet_have_more_text_than_the_limit(boolean xlsx) {

        // 2,000 cells refer to the same stored text of 1,000 characters
        byte[] spreadsheet = spreadsheet(xlsx, 2_000, "x".repeat(1_000));
        DocumentParser parser =
                ApachePoiDocumentParser.builder().maxCharacters(1_000_000).build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(spreadsheet)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxCharactersMessage(1_000_000));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_parse_a_spreadsheet_without_a_limit_on_the_characters(boolean xlsx) {

        byte[] spreadsheet = spreadsheet(xlsx, 2_000, "x".repeat(1_000));

        Document document = ApachePoiDocumentParser.builder()
                .maxCharacters(-1)
                .build()
                .parse(new ByteArrayInputStream(spreadsheet));

        assertThat(document.text()).hasSizeGreaterThan(2_000_000);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_parse_a_spreadsheet_with_less_text_than_the_limit(boolean xlsx) {

        byte[] spreadsheet = spreadsheet(xlsx, 900, "x".repeat(1_000));

        Document document = ApachePoiDocumentParser.builder()
                .maxCharacters(1_000_000)
                .build()
                .parse(new ByteArrayInputStream(spreadsheet));

        assertThat(document.text()).contains("x".repeat(1_000));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -2, Integer.MIN_VALUE})
    void should_reject_invalid_max_characters(int maxCharacters) {

        assertThatThrownBy(() -> ApachePoiDocumentParser.builder()
                        .maxCharacters(maxCharacters)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxCharacters must be a positive number, or -1 for no limit, but was: " + maxCharacters);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -2, Integer.MIN_VALUE})
    void should_reject_invalid_max_uncompressed_growth(int maxUncompressedGrowth) {

        assertThatThrownBy(() -> ApachePoiDocumentParser.builder()
                        .maxUncompressedGrowth(maxUncompressedGrowth)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxUncompressedGrowth must be a positive number, or -1 for no limit, but was: "
                        + maxUncompressedGrowth);
    }

    @Test
    void should_check_the_growth_of_a_docx_inside_an_OLE2_file() throws IOException {

        ByteArrayOutputStream ole2 = new ByteArrayOutputStream();
        try (POIFSFileSystem fileSystem = new POIFSFileSystem()) {
            fileSystem.createDocument(new ByteArrayInputStream(docx(100_000, 0)), "Package");
            fileSystem.writeFilesystem(ole2);
        }
        DocumentParser parser =
                ApachePoiDocumentParser.builder().maxUncompressedGrowth(1_000).build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(ole2.toByteArray())))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxUncompressedGrowthMessage(1_000));
    }

    @Test
    void should_check_the_growth_of_an_encrypted_docx() throws Exception {

        ByteArrayOutputStream encrypted = new ByteArrayOutputStream();
        try (POIFSFileSystem fileSystem = new POIFSFileSystem()) {
            Encryptor encryptor = new EncryptionInfo(EncryptionMode.agile).getEncryptor();
            encryptor.confirmPassword("secret");
            try (OPCPackage ooxmlPackage = OPCPackage.open(new ByteArrayInputStream(docx(100_000, 0)));
                    OutputStream outputStream = encryptor.getDataStream(fileSystem)) {
                ooxmlPackage.save(outputStream);
            }
            fileSystem.writeFilesystem(encrypted);
        }
        DocumentParser parser =
                ApachePoiDocumentParser.builder().maxUncompressedGrowth(1_000).build();

        Biff8EncryptionKey.setCurrentUserPassword("secret");
        try {
            assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(encrypted.toByteArray())))
                    .isExactlyInstanceOf(RuntimeException.class)
                    .hasMessage(maxUncompressedGrowthMessage(1_000));

            Document document = new ApachePoiDocumentParser().parse(new ByteArrayInputStream(encrypted.toByteArray()));
            assertThat(document.text().trim()).hasSize(100_000);
        } finally {
            Biff8EncryptionKey.setCurrentUserPassword(null);
        }
    }

    @Test
    void should_accept_a_docx_whose_parts_grow_by_exactly_the_limit() throws IOException {

        byte[] docx = docx(500_000, 500_000);
        int growth = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(docx))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                zip.readAllBytes();
                growth += (int) Math.max(0, entry.getSize() - entry.getCompressedSize());
            }
        }

        Document document = ApachePoiDocumentParser.builder()
                .maxUncompressedGrowth(growth)
                .build()
                .parse(new ByteArrayInputStream(docx));
        assertThat(document.text().trim()).hasSize(500_000);

        DocumentParser belowLimit =
                ApachePoiDocumentParser.builder().maxUncompressedGrowth(growth - 1).build();
        assertThatThrownBy(() -> belowLimit.parse(new ByteArrayInputStream(docx)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxUncompressedGrowthMessage(growth - 1));
    }

    @Test
    void should_fail_when_the_parts_grow_by_more_than_the_default_limit() throws IOException {

        // a part that grows by 60,000,000 bytes, which is rejected before Apache POI reads the document
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(archive)) {
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            byte[] zeros = new byte[1_000_000];
            for (int i = 0; i < 60; i++) {
                zip.write(zeros);
            }
            zip.closeEntry();
        }

        assertThatThrownBy(() -> new ApachePoiDocumentParser().parse(new ByteArrayInputStream(archive.toByteArray())))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxUncompressedGrowthMessage(50_000_000));

        DocumentParser withoutLimit =
                ApachePoiDocumentParser.builder().maxUncompressedGrowth(-1).build();
        assertThatThrownBy(() -> withoutLimit.parse(new ByteArrayInputStream(archive.toByteArray())))
                .hasMessageNotContaining("maxUncompressedGrowth");
    }

    @Test
    void should_fail_before_creating_the_text_when_a_spreadsheet_has_more_than_the_default_limit() {

        // Apache POI would fail with its own exception while it creates the text, because it has more than
        // 10,485,760 characters: the parser fails before that, when it adds up the text of the cells
        byte[] xlsx = spreadsheet(true, 340, "x".repeat(32_767));

        assertThatThrownBy(() -> new ApachePoiDocumentParser().parse(new ByteArrayInputStream(xlsx)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxCharactersMessage(10_000_000));
    }

    @Test
    void should_count_formatted_numbers_of_a_spreadsheet() {

        byte[] xls;
        try (HSSFWorkbook workbook = new HSSFWorkbook();
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            CellStyle style = workbook.createCellStyle();
            style.setDataFormat(workbook.createDataFormat().getFormat("\"" + "x".repeat(200) + "\"0"));
            Sheet sheet = workbook.createSheet();
            for (int i = 0; i < 6_000; i++) {
                Cell cell = sheet.createRow(i).createCell(0);
                cell.setCellValue(1);
                cell.setCellStyle(style);
            }
            workbook.write(outputStream);
            xls = outputStream.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        DocumentParser parser =
                ApachePoiDocumentParser.builder().maxCharacters(1_000_000).build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(xls)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxCharactersMessage(1_000_000));
    }

    @Test
    void should_not_count_blank_cells_of_a_spreadsheet() {

        byte[] xls;
        try (HSSFWorkbook workbook = new HSSFWorkbook();
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet("S");
            Row row = sheet.createRow(0);
            row.createCell(0).setCellValue("x");
            for (int i = 1; i <= 100; i++) {
                row.createCell(i).setCellStyle(workbook.createCellStyle());
            }
            workbook.write(outputStream);
            xls = outputStream.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String text = ApachePoiDocumentParser.builder()
                .maxCharacters(-1)
                .build()
                .parse(new ByteArrayInputStream(xls))
                .text();

        Document document = ApachePoiDocumentParser.builder()
                .maxCharacters(text.length())
                .build()
                .parse(new ByteArrayInputStream(xls));

        assertThat(document.text()).isEqualTo(text);
    }

    @Test
    void should_parse_a_spreadsheet_with_an_empty_rich_text() {

        byte[] xlsx;
        try (XSSFWorkbook workbook = new XSSFWorkbook();
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            Row row = workbook.createSheet("S").createRow(0);
            row.createCell(0).setCellValue(new XSSFRichTextString());
            row.createCell(1).setCellValue("x");
            workbook.write(outputStream);
            xlsx = outputStream.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        Document document = new ApachePoiDocumentParser().parse(new ByteArrayInputStream(xlsx));

        assertThat(document.text()).contains("x");
    }

    @Test
    void should_fail_for_whitespace_longer_than_the_limit() {

        byte[] docx;
        try (XWPFDocument document = new XWPFDocument();
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            document.createParagraph().createRun().setText(" ".repeat(2_000));
            document.write(outputStream);
            docx = outputStream.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        DocumentParser parser =
                ApachePoiDocumentParser.builder().maxCharacters(1_000).build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(docx)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxCharactersMessage(1_000));
    }

    @ParameterizedTest
    @ValueSource(ints = {50_000_000, -1})
    void should_close_the_input_stream_like_before(int maxUncompressedGrowth) {

        AtomicBoolean closed = new AtomicBoolean();
        InputStream inputStream = new ByteArrayInputStream(docx(1_000, 0)) {
            @Override
            public void close() {
                closed.set(true);
            }
        };

        ApachePoiDocumentParser.builder()
                .maxUncompressedGrowth(maxUncompressedGrowth)
                .build()
                .parse(inputStream);

        assertThat(closed).isTrue();
    }

    @Test
    void should_stop_when_headers_repeated_for_each_section_exceed_the_limit() {

        byte[] docx = docxWithHeaderInEachSection(50, 10_000);
        DocumentParser parser =
                ApachePoiDocumentParser.builder().maxCharacters(100_000).build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(docx)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxCharactersMessage(100_000));
    }

    @Test
    void should_fail_before_creating_the_text_of_a_paragraph_whose_comments_exceed_the_limit() {

        byte[] docx;
        try (XWPFDocument document = new XWPFDocument();
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            XWPFComment comment = document.createComments().createComment(BigInteger.ONE);
            comment.createParagraph().createRun().setText(text(10_000));
            XWPFParagraph paragraph = document.createParagraph();
            paragraph.createRun().setText("x");
            for (int i = 0; i < 20; i++) {
                paragraph.getCTP().addNewCommentRangeStart().setId(BigInteger.ONE);
            }
            document.write(outputStream);
            docx = outputStream.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        DocumentParser parser =
                ApachePoiDocumentParser.builder().maxCharacters(100_000).build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(docx)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxCharactersMessage(100_000));
    }

    @ParameterizedTest
    @ValueSource(ints = {50_000_000, -1})
    void should_fail_before_loading_a_docx_whose_footnote_copies_exceed_the_limit(int maxUncompressedGrowth) {

        byte[] docx;
        try (XWPFDocument document = new XWPFDocument();
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            XWPFFootnote footnote = document.createFootnote();
            footnote.createParagraph().createRun().setText(text(10_000));
            for (int i = 0; i < 20; i++) {
                document.createParagraph().addFootnoteReference(footnote);
            }
            document.write(outputStream);
            docx = outputStream.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        DocumentParser parser = ApachePoiDocumentParser.builder()
                .maxCharacters(100_000)
                .maxUncompressedGrowth(maxUncompressedGrowth)
                .build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(docx)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxCharactersMessage(100_000));
    }

    @Test
    void should_fail_before_loading_a_docx_with_a_chain_of_footnotes() {

        // each footnote refers 10 times to the footnote before it, so Apache POI would copy
        // the text of the first footnote 10^9 times
        byte[] docx;
        try (XWPFDocument document = new XWPFDocument();
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            XWPFFootnote previous = document.createFootnote();
            previous.createParagraph().createRun().setText("footnote");
            for (int level = 0; level < 9; level++) {
                XWPFFootnote footnote = document.createFootnote();
                XWPFParagraph paragraph = footnote.createParagraph();
                for (int i = 0; i < 10; i++) {
                    paragraph.addFootnoteReference(previous);
                }
                previous = footnote;
            }
            document.createParagraph().addFootnoteReference(previous);
            document.write(outputStream);
            docx = outputStream.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        assertThatThrownBy(() -> new ApachePoiDocumentParser().parse(new ByteArrayInputStream(docx)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxCharactersMessage(10_000_000));
    }

    @Test
    void should_fail_before_loading_a_docx_whose_endnote_copies_exceed_the_limit() {

        byte[] docx;
        try (XWPFDocument document = new XWPFDocument();
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            XWPFEndnote endnote = document.createEndnote();
            endnote.createParagraph().createRun().setText(text(10_000));
            for (int i = 0; i < 20; i++) {
                document.createParagraph().addFootnoteReference(endnote);
            }
            document.write(outputStream);
            docx = outputStream.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        DocumentParser parser =
                ApachePoiDocumentParser.builder().maxCharacters(100_000).build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(docx)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxCharactersMessage(100_000));
    }

    @Test
    void should_create_the_same_text_of_a_docx_as_apache_poi() throws IOException {

        byte[] docx;
        try (XWPFDocument document = new XWPFDocument();
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            XWPFHeaderFooterPolicy policy = document.createHeaderFooterPolicy();
            policy.createHeader(XWPFHeaderFooterPolicy.DEFAULT).createParagraph().createRun().setText("header");
            policy.createFooter(XWPFHeaderFooterPolicy.DEFAULT).createParagraph().createRun().setText("footer");
            XWPFComment comment = document.createComments().createComment(BigInteger.ONE);
            comment.setAuthor("author");
            comment.createParagraph().createRun().setText("comment");
            XWPFFootnote footnote = document.createFootnote();
            footnote.createParagraph().createRun().setText("footnote");
            XWPFParagraph paragraph = document.createParagraph();
            paragraph.createRun().setText("paragraph with a comment and a footnote");
            paragraph.getCTP().addNewCommentRangeStart().setId(BigInteger.ONE);
            paragraph.addFootnoteReference(footnote);
            XWPFParagraph endOfSection = document.createParagraph();
            endOfSection.createRun().setText("end of the first section");
            CTSectPr sectionProperties = endOfSection.getCTP().addNewPPr().addNewSectPr();
            sectionProperties.addNewHeaderReference().setId(document.getRelationId(policy.getDefaultHeader()));
            XWPFTable table = document.createTable(2, 2);
            table.getRow(0).getCell(0).setText("cell");
            document.createParagraph().createRun().setText("last paragraph");
            document.write(outputStream);
            docx = outputStream.toByteArray();
        }
        String textOfApachePoi;
        try (POITextExtractor extractor = ExtractorFactory.createExtractor(new ByteArrayInputStream(docx))) {
            textOfApachePoi = extractor.getText();
        }

        Document document = new ApachePoiDocumentParser().parse(new ByteArrayInputStream(docx));

        assertThat(document.text()).isEqualTo(textOfApachePoi);
        assertThat(document.text())
                .contains("header", "footer", "Comment by author: comment", "footnote", "cell", "last paragraph");
    }

    @Test
    void should_fail_for_xls_when_apache_poi_uses_its_event_based_extractor() {

        byte[] xls = spreadsheet(false, 10, "x");
        ExtractorFactory.setThreadPrefersEventExtractors(true);
        try {
            assertThatThrownBy(() -> new ApachePoiDocumentParser().parse(new ByteArrayInputStream(xls)))
                    .isExactlyInstanceOf(IllegalStateException.class)
                    .hasMessage("Apache POI is set to read xls files with its event-based extractor "
                            + "(ExtractorFactory.setAllThreadsPreferEventExtractors or "
                            + "setThreadPrefersEventExtractors), which creates all the text before this parser can "
                            + "limit it. To parse the document, turn this setting off, or turn the limit off with "
                            + "ApachePoiDocumentParser.builder().maxCharacters(-1).");

            Document document = ApachePoiDocumentParser.builder()
                    .maxCharacters(-1)
                    .build()
                    .parse(new ByteArrayInputStream(xls));
            assertThat(document.text()).contains("x");
        } finally {
            ExtractorFactory.removeThreadPrefersEventExtractorsSetting();
        }
    }

    @Test
    void should_stop_when_the_footer_repeated_on_each_slide_exceeds_the_limit() throws IOException {

        byte[] ppt;
        try (HSLFSlideShow slideShow = new HSLFSlideShow();
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            for (int i = 0; i < 50; i++) {
                slideShow.createSlide().createTextBox().setPlaceholder(Placeholder.FOOTER);
            }
            HeadersFooters headersFooters = slideShow.getSlideHeadersFooters();
            headersFooters.setFootersText(text(10_000));
            headersFooters.setFooterVisible(true);
            slideShow.write(outputStream);
            ppt = outputStream.toByteArray();
        }
        DocumentParser parser =
                ApachePoiDocumentParser.builder().maxCharacters(100_000).build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(ppt)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxCharactersMessage(100_000));
    }

    @Test
    void should_stop_when_a_slide_listed_many_times_exceeds_the_limit() throws IOException {

        byte[] pptx;
        try (XMLSlideShow slideShow = new XMLSlideShow();
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            slideShow.createSlide().createTextBox().setText(text(10_000));
            slideShow.write(outputStream);
            pptx = listFirstSlideAgain(outputStream.toByteArray(), 20);
        }

        Document document = ApachePoiDocumentParser.builder()
                .maxCharacters(-1)
                .build()
                .parse(new ByteArrayInputStream(pptx));
        assertThat(document.text().length()).isGreaterThan(210_000);

        DocumentParser parser =
                ApachePoiDocumentParser.builder().maxCharacters(100_000).build();
        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(pptx)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxCharactersMessage(100_000));
    }

    @ParameterizedTest
    @ValueSource(strings = {"test-file.ppt", "test-file.pptx", "test-file.doc", "embedded-document-referenced-10-times.doc"})
    void should_create_the_same_text_as_apache_poi(String fileName) throws IOException {

        byte[] file = readResource(fileName);
        String textOfApachePoi;
        try (POITextExtractor extractor = ExtractorFactory.createExtractor(new ByteArrayInputStream(file))) {
            textOfApachePoi = extractor.getText();
        }

        Document document = new ApachePoiDocumentParser().parse(new ByteArrayInputStream(file));

        assertThat(document.text()).isEqualTo(textOfApachePoi);
    }

    @Test
    void should_count_each_reference_to_an_embedded_object() {

        // the document refers 10 times to an embedded document with about 1,000 characters,
        // and Apache POI extracts the embedded document again for each reference
        byte[] doc = readResource("embedded-document-referenced-10-times.doc");
        assertThat(new ApachePoiDocumentParser().parse(new ByteArrayInputStream(doc)).text())
                .hasSizeGreaterThan(10_000);

        // each further reference counts at least the size of the embedded object (about 20,000 bytes)
        DocumentParser parser =
                ApachePoiDocumentParser.builder().maxCharacters(100_000).build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(doc)))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage(maxCharactersMessage(100_000));
    }

    private static String maxUncompressedGrowthMessage(int maxUncompressedGrowth) {
        return "The compressed parts of the document grow by more than " + maxUncompressedGrowth
                + " bytes when they are uncompressed, which is the maximum this parser accepts. To parse it, "
                + "set a higher limit with ApachePoiDocumentParser.builder().maxUncompressedGrowth(...), "
                + "or -1 for no limit.";
    }

    private static String maxCharactersMessage(int maxCharacters) {
        return "The text extracted from the document has more than " + maxCharacters + " characters, "
                + "which is the maximum this parser extracts. To parse it, set a higher limit with "
                + "ApachePoiDocumentParser.builder().maxCharacters(...), or -1 for no limit.";
    }

    private static byte[] docx(int characters, int bytesOfMedia) {
        Random random = new Random(42);
        // text that compresses well, but not so well that Apache POI's own check of the compression ratio rejects it
        StringBuilder text = new StringBuilder(characters);
        for (int i = 0; i < characters; i++) {
            text.append(random.nextBoolean() ? 'a' : 'b');
        }
        try (XWPFDocument document = new XWPFDocument();
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            document.createParagraph().createRun().setText(text.toString());
            if (bytesOfMedia > 0) {
                byte[] media = new byte[bytesOfMedia];
                random.nextBytes(media);
                document.addPictureData(media, XWPFDocument.PICTURE_TYPE_PNG);
            }
            document.write(outputStream);
            return outputStream.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] spreadsheet(boolean xlsx, int cells, String textOfEachCell) {
        try (Workbook workbook = xlsx ? new XSSFWorkbook() : new HSSFWorkbook();
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet();
            for (int i = 0; i < cells; i++) {
                Row row = sheet.createRow(i);
                row.createCell(0).setCellValue(textOfEachCell);
            }
            workbook.write(outputStream);
            return outputStream.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] docxWithHeaderInEachSection(int sections, int charactersOfHeader) {
        try (XWPFDocument document = new XWPFDocument();
                ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            XWPFHeader header = document.createHeader(HeaderFooterType.DEFAULT);
            header.createParagraph().createRun().setText(text(charactersOfHeader));
            String relationId = document.getRelationId(header);
            for (int i = 0; i < sections; i++) {
                XWPFParagraph paragraph = document.createParagraph();
                paragraph.createRun().setText("section " + i);
                CTHdrFtrRef headerReference =
                        paragraph.getCTP().addNewPPr().addNewSectPr().addNewHeaderReference();
                headerReference.setId(relationId);
                headerReference.setType(STHdrFtr.DEFAULT);
            }
            document.write(outputStream);
            return outputStream.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] listFirstSlideAgain(byte[] pptx, int times) throws IOException {
        // adds slide IDs and relationships that all refer to the part of the first slide
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        try (ZipInputStream input = new ZipInputStream(new ByteArrayInputStream(pptx));
                ZipOutputStream output = new ZipOutputStream(outputStream)) {
            ZipEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                String content = new String(input.readAllBytes(), StandardCharsets.ISO_8859_1);
                if (entry.getName().equals("ppt/presentation.xml")) {
                    Matcher slideId = Pattern.compile("<p:sldId id=\"\\d+\" r:id=\"rId\\d+\"/>").matcher(content);
                    assertThat(slideId.find()).isTrue();
                    StringBuilder slideIds = new StringBuilder(slideId.group());
                    for (int i = 0; i < times; i++) {
                        slideIds.append("<p:sldId id=\"").append(1000 + i).append("\" r:id=\"rIdAgain").append(i).append("\"/>");
                    }
                    content = content.replace(slideId.group(), slideIds);
                } else if (entry.getName().equals("ppt/_rels/presentation.xml.rels")) {
                    Matcher relationship = Pattern.compile("Target=\"(slides/slide1.xml)\" Type=\"([^\"]+)\"").matcher(content);
                    assertThat(relationship.find()).isTrue();
                    StringBuilder relationships = new StringBuilder();
                    for (int i = 0; i < times; i++) {
                        relationships.append("<Relationship Id=\"rIdAgain").append(i).append("\" Target=\"")
                                .append(relationship.group(1)).append("\" Type=\"").append(relationship.group(2))
                                .append("\"/>");
                    }
                    content = content.replace("</Relationships>", relationships + "</Relationships>");
                }
                output.putNextEntry(new ZipEntry(entry.getName()));
                output.write(content.getBytes(StandardCharsets.ISO_8859_1));
                output.closeEntry();
            }
        }
        return outputStream.toByteArray();
    }

    private static byte[] readResource(String fileName) {
        try (InputStream inputStream = ApachePoiDocumentParserTest.class.getResourceAsStream("/" + fileName)) {
            return inputStream.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String text(int characters) {
        Random random = new Random(7);
        StringBuilder text = new StringBuilder(characters);
        for (int i = 0; i < characters; i++) {
            text.append((char) ('a' + random.nextInt(26)));
        }
        return text.toString();
    }
}
