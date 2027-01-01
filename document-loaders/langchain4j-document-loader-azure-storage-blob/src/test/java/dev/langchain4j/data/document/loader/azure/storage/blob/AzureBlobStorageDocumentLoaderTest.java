package dev.langchain4j.data.document.loader.azure.storage.blob;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.azure.core.http.rest.PagedFlux;
import com.azure.core.http.rest.PagedIterable;
import com.azure.core.http.rest.PagedResponseBase;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.BlobItemProperties;
import com.azure.storage.blob.models.ListBlobsOptions;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import dev.langchain4j.data.document.parser.TextDocumentParser;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class AzureBlobStorageDocumentLoaderTest {

    private static final String CONTAINER = "container";

    private final DocumentParser parser = new TextDocumentParser();

    private BlobContainerClient containerClient;
    private AzureBlobStorageDocumentLoader loader;

    @BeforeEach
    void setUp() {
        BlobServiceClient blobServiceClient = mock(BlobServiceClient.class);
        containerClient = mock(BlobContainerClient.class);
        when(blobServiceClient.getBlobContainerClient(CONTAINER)).thenReturn(containerClient);

        loader = spy(new AzureBlobStorageDocumentLoader(blobServiceClient));
        doAnswer(invocation -> Document.from("content of " + invocation.getArgument(1)))
                .when(loader)
                .loadDocument(eq(CONTAINER), anyString(), any(DocumentParser.class));
    }

    @Test
    void should_skip_folder_placeholders_and_empty_blobs() {
        listing(
                blob("top.txt", 9),
                blob("docs/", 0), // folder placeholder created by tools such as Azure Storage Explorer
                blob("docs/nested.txt", 6),
                blob("docs/empty.txt", 0));

        List<Document> documents = loader.loadDocuments(CONTAINER, parser);

        assertThat(documents)
                .extracting(Document::text)
                .containsExactly("content of top.txt", "content of docs/nested.txt");
        verify(loader, never()).loadDocument(eq(CONTAINER), eq("docs/"), any(DocumentParser.class));
        verify(loader, never()).loadDocument(eq(CONTAINER), eq("docs/empty.txt"), any(DocumentParser.class));
    }

    @Test
    void should_skip_directories_of_accounts_with_hierarchical_namespace() {
        // With a hierarchical namespace (Data Lake Storage), a flat listing returns each directory
        // as an empty blob whose name does not end with "/"
        listing(blob("docs", 0), blob("docs/nested.txt", 6));

        List<Document> documents = loader.loadDocuments(CONTAINER, parser);

        assertThat(documents).extracting(Document::text).containsExactly("content of docs/nested.txt");
        verify(loader, never()).loadDocument(eq(CONTAINER), eq("docs"), any(DocumentParser.class));
    }

    private void listing(BlobItem... blobs) {
        PagedIterable<BlobItem> pagedIterable = new PagedIterable<>(new PagedFlux<>(
                () -> Mono.just(new PagedResponseBase<Void, BlobItem>(null, 200, null, List.of(blobs), null, null))));
        when(containerClient.listBlobs(any(ListBlobsOptions.class), isNull())).thenReturn(pagedIterable);
    }

    private static BlobItem blob(String name, long contentLength) {
        return new BlobItem().setName(name).setProperties(new BlobItemProperties().setContentLength(contentLength));
    }
}
