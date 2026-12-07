package dev.langchain4j.data.document.parser.docling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.docling.serve.api.DoclingServeApi;
import ai.docling.serve.api.chunk.request.HierarchicalChunkDocumentRequest;
import ai.docling.serve.api.chunk.request.HybridChunkDocumentRequest;
import ai.docling.serve.api.chunk.response.Chunk;
import ai.docling.serve.api.chunk.response.ChunkDocumentResponse;
import ai.docling.serve.api.convert.request.BatchConvertDocumentRequest;
import ai.docling.serve.api.convert.request.ConvertDocumentRequest;
import ai.docling.serve.api.convert.request.options.ConvertDocumentOptions;
import ai.docling.serve.api.convert.request.source.FileSource;
import ai.docling.serve.api.convert.request.target.PresignedUrlTarget;
import ai.docling.serve.api.convert.response.DocumentResponse;
import ai.docling.serve.api.convert.response.InBodyConvertDocumentResponse;
import dev.langchain4j.data.document.BlankDocumentException;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.spi.CapturedContext;
import dev.langchain4j.spi.ExecutorProvider;
import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DoclingDocumentParserTest {

    private static final String PARSER_THREAD = "docling-parser-test-thread";
    private static final String PROVIDER_THREAD = "executor-provider-test-thread";
    private static final String CLIENT_THREAD = "docling-client-test-thread";

    @Mock
    private DoclingServeApi mockApi;

    @Test
    void shouldThrowWhenInputStreamIsNull() {
        DoclingDocumentParser parser =
                DoclingDocumentParser.builder().doclingClient(mockApi).build();

        assertThatThrownBy(() -> parser.parse(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot be null");
    }

    @Test
    void shouldThrowWhenInputStreamIsEmpty() {
        DoclingDocumentParser parser =
                DoclingDocumentParser.builder().doclingClient(mockApi).build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(new byte[0])))
                .isInstanceOf(BlankDocumentException.class);
    }

    @Test
    @SuppressWarnings("removal")
    void shouldThrowWhenApiInstanceIsNull() {
        assertThatThrownBy(() -> new DoclingDocumentParser(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @SuppressWarnings("removal")
    void shouldReturnDocumentWithParsedText() {
        mockResponseWithMarkdown("# Parsed Content");

        DoclingDocumentParser parser = new DoclingDocumentParser(mockApi);
        Document document = parser.parse(new ByteArrayInputStream("some bytes".getBytes()));

        assertThat(document.text()).isEqualTo("# Parsed Content");
    }

    @Test
    void shouldIncludeDocumentSizeBytesInMetadata() {
        byte[] content = "document content".getBytes();
        mockResponseWithMarkdown("Parsed text");

        DoclingDocumentParser parser =
                DoclingDocumentParser.builder().doclingClient(mockApi).build();
        Document document = parser.parse(new ByteArrayInputStream(content));

        assertThat(document.metadata().getString("document_size_bytes")).isEqualTo(String.valueOf(content.length));
    }

    @Test
    void shouldHandleEmptyDocumentWhenApiReturnsEmptyContent() {
        mockResponseWithMarkdown("");
        DoclingDocumentParser parser =
                DoclingDocumentParser.builder().doclingClient(mockApi).build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream("data".getBytes())))
                .isInstanceOf(BlankDocumentException.class);
    }

    @Test
    void shouldImplementDocumentParserInterface() {
        assertThat(DoclingDocumentParser.builder().doclingClient(mockApi).build())
                .isInstanceOf(DocumentParser.class);
    }

    @Test
    void shouldReturnDocumentWithParsedText_usingBuilder() {
        mockResponseWithMarkdown("# Parsed Content");

        var parser = DoclingDocumentParser.builder().doclingClient(mockApi).build();
        var document = parser.parse(new ByteArrayInputStream("some bytes".getBytes()));

        assertThat(document.text()).isEqualTo("# Parsed Content");
    }

    @Test
    void shouldThrowWhenDoclingClientIsNull_usingBuilder() {
        assertThatThrownBy(() -> DoclingDocumentParser.builder().build()).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldUseCustomDocumentTextExtractor() {
        mockResponseWith("# Markdown", "<h1>HTML</h1>", null, null);

        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .documentTextExtractor(response -> response.getDocument().getHtmlContent())
                .build();
        var document = parser.parse(new ByteArrayInputStream("some bytes".getBytes()));

        assertThat(document.text()).isEqualTo("<h1>HTML</h1>");
    }

    @Test
    void shouldUseDefaultMarkdownExtractorWhenNoneSpecified() {
        mockResponseWith("# Markdown", "<h1>HTML</h1>", "Plain text", null);

        var parser = DoclingDocumentParser.builder().doclingClient(mockApi).build();
        var document = parser.parse(new ByteArrayInputStream("some bytes".getBytes()));

        assertThat(document.text()).isEqualTo("# Markdown");
    }

    @Test
    void shouldThrowBlankDocumentExceptionWhenExtractorReturnsNull() {
        mockResponseWithMarkdown("# Markdown");

        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .documentTextExtractor(response -> null)
                .build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream("data".getBytes())))
                .isInstanceOf(BlankDocumentException.class);
    }

    @Test
    void shouldThrowBlankDocumentExceptionWhenExtractorReturnsBlank() {
        mockResponseWithMarkdown("# Markdown");

        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .documentTextExtractor(response -> "   ")
                .build();

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream("data".getBytes())))
                .isInstanceOf(BlankDocumentException.class);
    }

    @Test
    void shouldAllowAccessToFullResponse() {
        when(mockApi.convertSourceAsync(any(ConvertDocumentRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(InBodyConvertDocumentResponse.builder()
                        .document(DocumentResponse.builder()
                                .markdownContent("content")
                                .build())
                        .status("SUCCESS")
                        .processingTime(1.5)
                        .build()));

        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .documentTextExtractor(response -> "%s (status=%s, time=%.1f)"
                        .formatted(
                                response.getDocument().getMarkdownContent(),
                                response.getStatus(),
                                response.getProcessingTime()))
                .build();
        var document = parser.parse(new ByteArrayInputStream("data".getBytes()));

        assertThat(document.text()).isEqualTo("content (status=SUCCESS, time=1.5)");
    }

    @Test
    void shouldBuildWithConvertRequestOptions() {
        mockResponseWithMarkdown("# Content");

        var options = ConvertDocumentOptions.builder().build();
        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .documentRequest(
                        ConvertDocumentRequest.builder().options(options).build())
                .build();
        var document = parser.parse(new ByteArrayInputStream("data".getBytes()));

        assertThat(document.text()).isEqualTo("# Content");
    }

    @Test
    void shouldBuildWithDeprecatedOptionsDelegate() {
        mockResponseWithMarkdown("# Content");

        var options = ConvertDocumentOptions.builder().build();
        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .options(options)
                .build();
        var document = parser.parse(new ByteArrayInputStream("data".getBytes()));

        assertThat(document.text()).isEqualTo("# Content");
    }

    @Test
    void shouldRouteHierarchicalChunkRequestToChunkEndpoint() {
        when(mockApi.chunkSourceWithHierarchicalChunkerAsync(any(HierarchicalChunkDocumentRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(ChunkDocumentResponse.builder()
                        .chunk(Chunk.builder().text("first").build())
                        .chunk(Chunk.builder().text("second").build())
                        .build()));

        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .documentRequest(HierarchicalChunkDocumentRequest.builder().build())
                .build();
        var document = parser.parse(new ByteArrayInputStream("data".getBytes()));

        assertThat(document.text()).isEqualTo("first\nsecond");
        verify(mockApi, never()).convertSourceAsync(any());
        verify(mockApi, never()).chunkSourceWithHybridChunkerAsync(any());
    }

    @Test
    void shouldRouteHybridChunkRequestToChunkEndpoint() {
        when(mockApi.chunkSourceWithHybridChunkerAsync(any(HybridChunkDocumentRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(ChunkDocumentResponse.builder()
                        .chunk(Chunk.builder().text("only").build())
                        .build()));

        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .documentRequest(HybridChunkDocumentRequest.builder().build())
                .build();
        var document = parser.parse(new ByteArrayInputStream("data".getBytes()));

        assertThat(document.text()).isEqualTo("only");
        verify(mockApi, never()).convertSourceAsync(any());
    }

    @Test
    void shouldUseCustomChunkTextExtractor() {
        when(mockApi.chunkSourceWithHybridChunkerAsync(any(HybridChunkDocumentRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(ChunkDocumentResponse.builder()
                        .chunk(Chunk.builder().text("alpha").build())
                        .chunk(Chunk.builder().text("beta").build())
                        .build()));

        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .documentRequest(HybridChunkDocumentRequest.builder().build())
                .chunkTextExtractor(response -> response.getChunks().stream()
                        .map(Chunk::getText)
                        .reduce((a, b) -> a + " | " + b)
                        .orElse(""))
                .build();
        var document = parser.parse(new ByteArrayInputStream("data".getBytes()));

        assertThat(document.text()).isEqualTo("alpha | beta");
    }

    @Test
    void shouldThrowWhenBatchConvertRequestIsUsed() {
        var batchRequest = BatchConvertDocumentRequest.builder()
                .target(PresignedUrlTarget.builder().build())
                .build();

        assertThatThrownBy(() -> DoclingDocumentParser.builder()
                        .doclingClient(mockApi)
                        .documentRequest(batchRequest)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Batch");
    }

    @Test
    void shouldThrowWhenConvertRequestCarriesNonInBodyTarget() {
        var request = ConvertDocumentRequest.builder()
                .target(PresignedUrlTarget.builder().build())
                .build();

        assertThatThrownBy(() -> DoclingDocumentParser.builder()
                        .doclingClient(mockApi)
                        .documentRequest(request)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("in-body");
    }

    @Test
    void shouldIgnoreSourceCarriedByTemplate() {
        mockResponseWithMarkdown("# Content");
        var template = ConvertDocumentRequest.builder()
                .source(FileSource.builder()
                        .base64String("aWdub3JlZA==")
                        .filename("ignored.pdf")
                        .build())
                .build();

        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .documentRequest(template)
                .build();
        parser.parse(new ByteArrayInputStream("data".getBytes()));

        var request = captureConvertRequest();
        assertThat(request.getSources())
                .singleElement()
                .isInstanceOfSatisfying(
                        FileSource.class,
                        source -> assertThat(source.getFilename()).isEqualTo("document"));
    }

    @Test
    void shouldParseAsync() {
        mockResponseWithMarkdown("# Async");

        var parser = DoclingDocumentParser.builder().doclingClient(mockApi).build();
        var stage = parser.parseAsync(new ByteArrayInputStream("data".getBytes()));

        assertThat(stage.toCompletableFuture())
                .succeedsWithin(Duration.ofSeconds(5))
                .extracting(Document::text)
                .isEqualTo("# Async");
    }

    @Test
    void shouldReturnFailedStageForNullInput() {
        var parser = DoclingDocumentParser.builder().doclingClient(mockApi).build();

        // parseAsync must not throw synchronously — the failure is delivered through the returned stage.
        assertThat(parser.parseAsync(null).toCompletableFuture())
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldReturnFailedStageForEmptyInput() {
        var parser = DoclingDocumentParser.builder().doclingClient(mockApi).build();

        assertThat(parser.parseAsync(new ByteArrayInputStream(new byte[0])).toCompletableFuture())
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(BlankDocumentException.class);
    }

    @Test
    void shouldReturnFailedStageWhenExecutorFails() {
        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .requestExecutor((client, request) -> CompletableFuture.failedFuture(new RuntimeException("boom")))
                .build();

        assertThat(parser.parseAsync(new ByteArrayInputStream("data".getBytes()))
                        .toCompletableFuture())
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(RuntimeException.class)
                .withMessageContaining("boom");

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream("data".getBytes())))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Docling failed to parse document")
                .cause()
                .hasMessage("boom");
    }

    @Test
    void shouldUseCustomDocumentExtractor() {
        mockResponseWithMarkdown("# Markdown");

        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .documentExtractor(response ->
                        Document.from(response.getDocument().getMarkdownContent(), Metadata.from("provenance", "0-9")))
                .build();
        var document = parser.parse(new ByteArrayInputStream("data".getBytes()));

        assertThat(document.text()).isEqualTo("# Markdown");
        assertThat(document.metadata().getString("provenance")).isEqualTo("0-9");
        assertThat(document.metadata().getString("document_size_bytes")).isNotNull();
    }

    @Test
    void shouldUseCustomChunkExtractor() {
        when(mockApi.chunkSourceWithHybridChunkerAsync(any(HybridChunkDocumentRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(ChunkDocumentResponse.builder()
                        .chunk(Chunk.builder().text("a").build())
                        .chunk(Chunk.builder().text("b").build())
                        .build()));

        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .documentRequest(HybridChunkDocumentRequest.builder().build())
                .chunkExtractor(response ->
                        Document.from("count=" + response.getChunks().size(), Metadata.from("kind", "chunks")))
                .build();
        var document = parser.parse(new ByteArrayInputStream("data".getBytes()));

        assertThat(document.text()).isEqualTo("count=2");
        assertThat(document.metadata().getString("kind")).isEqualTo("chunks");
    }

    @Test
    void shouldFailWhenBothDocumentExtractorVariantsAreConfigured() {
        assertThatThrownBy(() -> DoclingDocumentParser.builder()
                        .doclingClient(mockApi)
                        .documentTextExtractor(
                                response -> response.getDocument().getMarkdownContent())
                        .documentExtractor(response -> Document.from("ignored"))
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("documentExtractor")
                .hasMessageContaining("documentTextExtractor");
    }

    @Test
    void shouldFailWhenBothChunkExtractorVariantsAreConfigured() {
        assertThatThrownBy(() -> DoclingDocumentParser.builder()
                        .doclingClient(mockApi)
                        .documentRequest(HybridChunkDocumentRequest.builder().build())
                        .chunkTextExtractor(response -> "text")
                        .chunkExtractor(response -> Document.from("ignored"))
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("chunkExtractor")
                .hasMessageContaining("chunkTextExtractor");
    }

    @Test
    void shouldUseCustomRequestExecutor() {
        var response = InBodyConvertDocumentResponse.builder()
                .document(DocumentResponse.builder()
                        .markdownContent("# From executor")
                        .build())
                .build();

        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .requestExecutor((client, request) -> CompletableFuture.completedFuture(response))
                .build();
        var document = parser.parse(new ByteArrayInputStream("data".getBytes()));

        assertThat(document.text()).isEqualTo("# From executor");
        verify(mockApi, never()).convertSourceAsync(any());
    }

    @Test
    void shouldAllowUnsupportedRequestTypeWithCustomExecutor() {
        var response = InBodyConvertDocumentResponse.builder()
                .document(DocumentResponse.builder().markdownContent("# Batch").build())
                .build();
        var batchRequest = BatchConvertDocumentRequest.builder()
                .target(PresignedUrlTarget.builder().build())
                .build();

        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .documentRequest(batchRequest)
                .requestExecutor((client, request) -> CompletableFuture.completedFuture(response))
                .build();
        var document = parser.parse(new ByteArrayInputStream("data".getBytes()));

        assertThat(document.text()).isEqualTo("# Batch");
    }

    @Test
    void shouldRunAllParsingWorkOnConfiguredExecutor() throws Exception {
        var executor = namedSingleThreadExecutor(PARSER_THREAD);

        try {
            assertThat(parseRecordingThreads(executor, builder -> builder.executor(executor), () -> {}))
                    .as("stream read, Docling invocation and response mapping threads")
                    .containsOnly(PARSER_THREAD);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldRunOnExecutorProviderExecutorWhenNoneConfigured() throws Exception {
        var executor = namedSingleThreadExecutor(PROVIDER_THREAD);
        var previousProvider = ExecutorProvider.get();

        try {
            // registered after the parser is built: the parser looks the executor up at every parse
            Runnable registerProvider = () -> ExecutorProvider.set(() -> executor);

            assertThat(parseRecordingThreads(executor, UnaryOperator.identity(), registerProvider))
                    .as("the ExecutorProvider SPI governs parsing when no executor is configured")
                    .containsOnly(PROVIDER_THREAD);
        } finally {
            ExecutorProvider.set(previousProvider);
            executor.shutdownNow();
        }
    }

    @Test
    void parseAsyncShouldMapTheResponseWithTheContextCapturedOnTheCallingThread() throws Exception {
        ThreadLocal<String> requestId = new ThreadLocal<>();
        var executor = namedSingleThreadExecutor(PARSER_THREAD);
        var previousProvider = ExecutorProvider.get();
        var seenOnMapping = new AtomicReference<String>();
        var stream = new ThreadRecordingInputStream("data".getBytes());
        var doclingResponse = new CompletableFuture<InBodyConvertDocumentResponse>();

        when(mockApi.convertSourceAsync(any(ConvertDocumentRequest.class))).thenAnswer(invocation -> doclingResponse);

        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .executor(executor)
                .documentTextExtractor(convertResponse -> {
                    seenOnMapping.set(requestId.get());
                    return convertResponse.getDocument().getMarkdownContent();
                })
                .build();

        ExecutorProvider.set(capturingProvider(requestId));
        try {
            requestId.set("request-42");
            var document = parser.parseAsync(stream).toCompletableFuture();
            requestId.remove();

            // single-thread executor: this no-op runs only after the parser's task has attached its continuation
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
            var client = new Thread(
                    () -> doclingResponse.complete(InBodyConvertDocumentResponse.builder()
                            .document(DocumentResponse.builder()
                                    .markdownContent("# Content")
                                    .build())
                            .build()),
                    CLIENT_THREAD);
            client.start();
            client.join();

            assertThat(document)
                    .succeedsWithin(Duration.ofSeconds(5))
                    .extracting(Document::text)
                    .isEqualTo("# Content");
            assertThat(seenOnMapping.get())
                    .as(
                            "mapping runs on the parser executor but with the caller's captured context, not the client thread")
                    .isEqualTo("request-42");
        } finally {
            ExecutorProvider.set(previousProvider);
            requestId.remove();
            executor.shutdownNow();
        }
    }

    @Test
    void parseAsyncShouldFailTheStageWhenTheExecutorRejectsTheTask() {
        var executor = Executors.newSingleThreadExecutor();
        executor.shutdown();
        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .executor(executor)
                .build();

        var stage = parser.parseAsync(new ByteArrayInputStream("data".getBytes()));

        assertThat(stage.toCompletableFuture())
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(RejectedExecutionException.class);
        verify(mockApi, never()).convertSourceAsync(any());
    }

    @Test
    void parseShouldRunAllParsingWorkOnTheCallingThreadAndNotUseTheExecutor() {
        // rejects every task, so parse() fails if it submits anything to the executor
        var executor = Executors.newSingleThreadExecutor();
        executor.shutdown();
        var stream = new ThreadRecordingInputStream("data".getBytes());
        var invocationThread = new AtomicReference<String>();
        var mappingThread = new AtomicReference<String>();

        when(mockApi.convertSourceAsync(any(ConvertDocumentRequest.class))).thenAnswer(invocation -> {
            invocationThread.set(Thread.currentThread().getName());
            var response = new CompletableFuture<InBodyConvertDocumentResponse>();
            new Thread(
                            () -> response.complete(InBodyConvertDocumentResponse.builder()
                                    .document(DocumentResponse.builder()
                                            .markdownContent("# Content")
                                            .build())
                                    .build()),
                            CLIENT_THREAD)
                    .start();
            return response;
        });

        var parser = DoclingDocumentParser.builder()
                .doclingClient(mockApi)
                .executor(executor)
                .documentTextExtractor(convertResponse -> {
                    mappingThread.set(Thread.currentThread().getName());
                    return convertResponse.getDocument().getMarkdownContent();
                })
                .build();

        assertThat(parser.parse(stream).text()).isEqualTo("# Content");
        assertThat(List.of(stream.readThread(), invocationThread.get(), mappingThread.get()))
                .as("stream read, Docling invocation and response mapping threads")
                .containsOnly(Thread.currentThread().getName());
    }

    /**
     * Parses a document and reports the thread each stage of {@code parseAsync} ran on: the blocking stream read, the
     * Docling invocation, and the mapping of the response to a {@link Document}. The Docling future is completed from
     * an unrelated thread only after the parser has attached its continuation, like a Docling client that completes
     * on its own I/O thread, so a mapping that is not pinned to the parser's executor always shows up.
     */
    private List<String> parseRecordingThreads(
            ExecutorService parserExecutor,
            UnaryOperator<DoclingDocumentParser.Builder> customizer,
            Runnable beforeParse)
            throws Exception {
        var stream = new ThreadRecordingInputStream("data".getBytes());
        var invocationThread = new AtomicReference<String>();
        var mappingThread = new AtomicReference<String>();
        var doclingResponse = new CompletableFuture<InBodyConvertDocumentResponse>();

        when(mockApi.convertSourceAsync(any(ConvertDocumentRequest.class))).thenAnswer(invocation -> {
            invocationThread.set(Thread.currentThread().getName());
            return doclingResponse;
        });

        var parser = customizer
                .apply(DoclingDocumentParser.builder().doclingClient(mockApi).documentTextExtractor(convertResponse -> {
                    mappingThread.set(Thread.currentThread().getName());
                    return convertResponse.getDocument().getMarkdownContent();
                }))
                .build();
        beforeParse.run();

        var document = parser.parseAsync(stream).toCompletableFuture();

        // single-thread executor: this no-op runs only after the parser's task has attached its continuation
        parserExecutor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        var client = new Thread(
                () -> doclingResponse.complete(InBodyConvertDocumentResponse.builder()
                        .document(DocumentResponse.builder()
                                .markdownContent("# Content")
                                .build())
                        .build()),
                CLIENT_THREAD);
        client.start();
        client.join();

        assertThat(document)
                .succeedsWithin(Duration.ofSeconds(5))
                .extracting(Document::text)
                .isEqualTo("# Content");

        return List.of(stream.readThread(), invocationThread.get(), mappingThread.get());
    }

    private static ExecutorService namedSingleThreadExecutor(String threadName) {
        return Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, threadName));
    }

    /** Records the thread that drains the stream, which is the thread the parser does its blocking read on. */
    private static final class ThreadRecordingInputStream extends ByteArrayInputStream {

        private final AtomicReference<String> readThread = new AtomicReference<>();

        private ThreadRecordingInputStream(byte[] content) {
            super(content);
        }

        @Override
        public synchronized byte[] readAllBytes() {
            this.readThread.set(Thread.currentThread().getName());
            return super.readAllBytes();
        }

        private String readThread() {
            return this.readThread.get();
        }
    }

    private ConvertDocumentRequest captureConvertRequest() {
        var captor = ArgumentCaptor.forClass(ConvertDocumentRequest.class);
        verify(mockApi).convertSourceAsync(captor.capture());
        return captor.getValue();
    }

    private void mockResponseWithMarkdown(String markdown) {
        mockResponseWith(markdown, null, null, null);
    }

    private void mockResponseWith(String markdown, String html, String text, String doctags) {
        when(mockApi.convertSourceAsync(any(ConvertDocumentRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(InBodyConvertDocumentResponse.builder()
                        .document(DocumentResponse.builder()
                                .markdownContent(markdown)
                                .htmlContent(html)
                                .textContent(text)
                                .doctagsContent(doctags)
                                .build())
                        .build()));
    }

    private static ExecutorProvider capturingProvider(ThreadLocal<String> requestId) {
        return new ExecutorProvider() {
            @Override
            public Executor executor() {
                return null;
            }

            @Override
            public CapturedContext captureContext() {
                String captured = requestId.get();
                return task -> () -> {
                    String previous = requestId.get();
                    requestId.set(captured);
                    try {
                        task.run();
                    } finally {
                        requestId.set(previous);
                    }
                };
            }
        };
    }
}
