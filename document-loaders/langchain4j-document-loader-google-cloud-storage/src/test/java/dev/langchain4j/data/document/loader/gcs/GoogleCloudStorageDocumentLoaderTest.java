package dev.langchain4j.data.document.loader.gcs;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.api.gax.paging.Page;
import com.google.cloud.ReadChannel;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.Storage.BlobListOption;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.parser.TextDocumentParser;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class GoogleCloudStorageDocumentLoaderTest {

    private static final String BUCKET = "bucket";

    private final Blob topLevelFile = file("top.txt", "top level");
    private final Blob nestedFile = file("docs/nested.txt", "nested");
    private final Blob nestedPdf = file("docs/manual.pdf", "pdf");
    private final Blob folderPlaceholder = file("docs/", "");
    private final Blob directory = directory("docs/");

    private Storage storage;

    @BeforeEach
    void setUp() {
        storage = mock(Storage.class);
        // Behaves like GCS: currentDirectory() lists only the top level, and each sub-folder as a directory
        when(storage.list(eq(BUCKET), any(BlobListOption[].class))).thenAnswer(invocation -> {
            List<Object> options =
                    Arrays.asList(invocation.getArguments()).subList(1, invocation.getArguments().length);
            boolean currentDirectory = options.contains(BlobListOption.currentDirectory());
            boolean onlyText = options.contains(BlobListOption.matchGlob("**.txt"));
            List<Blob> blobs;
            if (currentDirectory) {
                blobs = onlyText ? List.of(topLevelFile) : List.of(topLevelFile, directory);
            } else {
                blobs = onlyText
                        ? List.of(topLevelFile, nestedFile)
                        : List.of(topLevelFile, folderPlaceholder, nestedFile, nestedPdf);
            }
            return page(blobs);
        });
    }

    @Test
    void should_load_documents_in_sub_folders() {
        GoogleCloudStorageDocumentLoader loader = new GoogleCloudStorageDocumentLoader(storage);

        List<Document> documents = loader.loadDocuments(BUCKET, new TextDocumentParser());

        assertThat(documents)
                .extracting(document -> document.metadata().getString("name"))
                .containsExactly("top.txt", "docs/nested.txt", "docs/manual.pdf");
        assertThat(documents).extracting(Document::text).containsExactly("top level", "nested", "pdf");
    }

    @Test
    void should_load_documents_in_sub_folders_matching_glob() {
        GoogleCloudStorageDocumentLoader loader = new GoogleCloudStorageDocumentLoader(storage);

        List<Document> documents = loader.loadDocuments(BUCKET, "**.txt", new TextDocumentParser());

        assertThat(documents)
                .extracting(document -> document.metadata().getString("name"))
                .containsExactly("top.txt", "docs/nested.txt");
    }

    @SuppressWarnings("unchecked")
    private static Page<Blob> page(List<Blob> blobs) {
        Page<Blob> page = mock(Page.class);
        when(page.iterateAll()).thenReturn(blobs);
        return page;
    }

    private static Blob directory(String name) {
        Blob blob = mock(Blob.class);
        when(blob.getBucket()).thenReturn(BUCKET);
        when(blob.getName()).thenReturn(name);
        when(blob.isDirectory()).thenReturn(true);
        return blob;
    }

    private static Blob file(String name, String content) {
        byte[] bytes = content.getBytes(UTF_8);
        Blob blob = mock(Blob.class);
        when(blob.getBucket()).thenReturn(BUCKET);
        when(blob.getName()).thenReturn(name);
        when(blob.getSize()).thenReturn((long) bytes.length);
        when(blob.getCreateTimeOffsetDateTime()).thenReturn(OffsetDateTime.parse("2026-01-01T00:00:00Z"));
        when(blob.getUpdateTimeOffsetDateTime()).thenReturn(OffsetDateTime.parse("2026-01-01T00:00:00Z"));
        when(blob.reader()).thenAnswer(invocation -> readChannel(bytes));
        return blob;
    }

    private static ReadChannel readChannel(byte[] bytes) throws Exception {
        ByteArrayInputStream inputStream = new ByteArrayInputStream(bytes);
        ReadChannel channel = mock(ReadChannel.class);
        when(channel.isOpen()).thenReturn(true);
        when(channel.read(any(ByteBuffer.class))).thenAnswer(invocation -> {
            ByteBuffer buffer = invocation.getArgument(0);
            byte[] chunk = new byte[buffer.remaining()];
            int read = inputStream.read(chunk);
            if (read > 0) {
                buffer.put(chunk, 0, read);
            }
            return read;
        });
        return channel;
    }
}
