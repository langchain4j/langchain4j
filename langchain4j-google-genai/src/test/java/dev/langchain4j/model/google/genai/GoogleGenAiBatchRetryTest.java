package dev.langchain4j.model.google.genai;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.google.genai.Client;
import com.google.genai.types.File;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.HttpRetryOptions;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.model.batch.BatchPage;
import dev.langchain4j.model.batch.BatchPagination;
import dev.langchain4j.model.batch.BatchResponse;
import dev.langchain4j.model.batch.BatchState;
import dev.langchain4j.model.chat.request.ChatRequest;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

class GoogleGenAiBatchRetryTest {

    private static final String BATCH_ID = "batches/test";
    private static final String BATCH_RESPONSE = """
            {
              "name": "batches/test",
              "metadata": {
                "state": "BATCH_STATE_PENDING",
                "model": "models/gemini-test"
              }
            }
            """;
    private static final String LIST_RESPONSE =
            "{\"operations\":[" + BATCH_RESPONSE + "],\"nextPageToken\":\"page-2\"}";

    private final Queue<StubResponse> responses = new ConcurrentLinkedQueue<>();
    private final List<URI> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @ParameterizedTest(name = "{0} {1}, maxRetries={2}")
    @MethodSource("submissionRetryBudgets")
    void should_honor_submission_retry_budget(ModelKind kind, Operation operation, Integer maxRetries) {
        int expectedAttempts = maxRetries != null ? maxRetries + 1 : 4;
        for (int i = 0; i < expectedAttempts; i++) {
            enqueue(503, errorBody(503));
        }
        BatchCalls calls = calls(kind, maxRetries, null);

        Throwable error = catchThrowable(() -> operation.invoke(calls));

        assertThat(requests).hasSize(expectedAttempts);
        assertThat(error).isInstanceOf(InternalServerException.class);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("submissionOperations")
    void should_retry_submission_and_return_success(ModelKind kind, Operation operation) {
        enqueue(503, errorBody(503));
        enqueue(200, operation.successBody());
        BatchCalls calls = calls(kind, 1, null);

        Object result = operation.invoke(calls);

        assertThat(requests).hasSize(2);
        assertSuccessfulResult(operation, result);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("submissionOperations")
    void should_not_retry_invalid_submission(ModelKind kind, Operation operation) {
        enqueue(400, errorBody(400));
        BatchCalls calls = calls(kind, 1, null);

        Throwable error = catchThrowable(() -> operation.invoke(calls));

        assertThat(requests).hasSize(1);
        assertThat(error).isInstanceOf(InvalidRequestException.class);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("managementOperations")
    void should_preserve_sdk_retries_for_management_operations(ModelKind kind, Operation operation) {
        enqueue(503, errorBody(503));
        enqueue(200, operation.successBody());
        BatchCalls calls = calls(kind, 0, null);

        Object result = operation.invoke(calls);

        assertThat(requests).hasSize(2);
        assertSuccessfulResult(operation, result);
    }

    @ParameterizedTest
    @EnumSource(ModelKind.class)
    void should_keep_pagination_parameters_when_retrying(ModelKind kind) {
        enqueue(503, errorBody(503));
        enqueue(200, LIST_RESPONSE);
        BatchCalls calls = calls(kind, 0, null);

        BatchPage<?> page = calls.list().apply(new BatchPagination(2, "page-1"));

        assertThat(requests).hasSize(2);
        assertThat(requests)
                .allSatisfy(uri -> assertThat(uri.getRawQuery()).contains("pageSize=2", "pageToken=page-1"));
        assertThat(page.batches()).hasSize(1);
        assertThat(page.batches().get(0).batchId()).isEqualTo(BATCH_ID);
    }

    @ParameterizedTest(name = "{0} {1}, sdkAttempts={2}, maxRetries={3}")
    @MethodSource("customClientPolicies")
    void should_preserve_submission_retry_settings_of_a_custom_client(
            ModelKind kind, Operation operation, int sdkAttempts, int maxRetries) {
        enqueue(503, errorBody(503));
        enqueue(200, operation.successBody());
        try (Client client = Client.builder()
                .apiKey("test-key")
                .httpOptions(HttpOptions.builder()
                        .baseUrl(baseUrl)
                        .retryOptions(HttpRetryOptions.builder()
                                .attempts(sdkAttempts)
                                .initialDelay(0.001)
                                .maxDelay(0.001)
                                .jitter(0.0)
                                .build())
                        .build())
                .build()) {
            BatchCalls calls = calls(kind, maxRetries, client);

            Object result = operation.invoke(calls);

            assertThat(requests).hasSize(2);
            assertSuccessfulResult(operation, result);
        }
    }

    private static Stream<Arguments> submissionRetryBudgets() {
        return Arrays.stream(ModelKind.values())
                .flatMap(kind -> Stream.of(Operation.SUBMIT, Operation.SUBMIT_FILE)
                        .flatMap(operation -> Stream.<Integer>of(0, 1, null)
                                .map(maxRetries -> Arguments.of(kind, operation, maxRetries))));
    }

    private static Stream<Arguments> submissionOperations() {
        return Arrays.stream(ModelKind.values())
                .flatMap(kind -> Stream.of(Operation.SUBMIT, Operation.SUBMIT_FILE)
                        .map(operation -> Arguments.of(kind, operation)));
    }

    private static Stream<Arguments> managementOperations() {
        return Arrays.stream(ModelKind.values())
                .flatMap(kind -> Stream.of(Operation.RETRIEVE, Operation.CANCEL, Operation.DELETE, Operation.LIST)
                        .map(operation -> Arguments.of(kind, operation)));
    }

    private static Stream<Arguments> customClientPolicies() {
        return Arrays.stream(ModelKind.values())
                .flatMap(kind -> Stream.of(Operation.SUBMIT, Operation.SUBMIT_FILE)
                        .flatMap(operation ->
                                Stream.of(Arguments.of(kind, operation, 2, 0), Arguments.of(kind, operation, 1, 1))));
    }

    private BatchCalls calls(ModelKind kind, Integer maxRetries, Client client) {
        File file = File.builder().name("files/test").build();
        return switch (kind) {
            case CHAT -> {
                GoogleGenAiBatchChatModel model = GoogleGenAiBatchChatModel.builder()
                        .apiKey("test-key")
                        .apiEndpoint(baseUrl)
                        .modelName("gemini-test")
                        .maxRetries(maxRetries)
                        .client(client)
                        .build();
                ChatRequest request =
                        ChatRequest.builder().messages(UserMessage.from("Hi")).build();
                yield new BatchCalls(
                        () -> model.submit("test-batch", List.of(request)),
                        () -> model.submit("test-batch", file),
                        () -> model.retrieve(BATCH_ID),
                        () -> model.cancel(BATCH_ID),
                        () -> model.deleteBatchJob(BATCH_ID),
                        model::list);
            }
            case EMBEDDING -> {
                GoogleGenAiBatchEmbeddingModel model = GoogleGenAiBatchEmbeddingModel.builder()
                        .apiKey("test-key")
                        .apiEndpoint(baseUrl)
                        .modelName("gemini-test")
                        .maxRetries(maxRetries)
                        .client(client)
                        .build();
                yield new BatchCalls(
                        () -> model.submit("test-batch", List.of(TextSegment.from("Hi"))),
                        () -> model.submit("test-batch", file),
                        () -> model.retrieve(BATCH_ID),
                        () -> model.cancel(BATCH_ID),
                        () -> model.deleteBatchJob(BATCH_ID),
                        model::list);
            }
            case IMAGE -> {
                GoogleGenAiBatchImageModel model = GoogleGenAiBatchImageModel.builder()
                        .apiKey("test-key")
                        .apiEndpoint(baseUrl)
                        .modelName("gemini-test")
                        .maxRetries(maxRetries)
                        .client(client)
                        .build();
                yield new BatchCalls(
                        () -> model.submit("test-batch", List.of("Hi")),
                        () -> model.submit("test-batch", file),
                        () -> model.retrieve(BATCH_ID),
                        () -> model.cancel(BATCH_ID),
                        () -> model.deleteBatchJob(BATCH_ID),
                        model::list);
            }
        };
    }

    private static void assertSuccessfulResult(Operation operation, Object result) {
        if (result instanceof BatchResponse<?> response) {
            assertThat(response.batchId()).isEqualTo(BATCH_ID);
            assertThat(response.state()).isEqualTo(BatchState.PENDING);
        } else if (result instanceof BatchPage<?> page) {
            assertThat(page.batches()).hasSize(1);
            assertThat(page.batches().get(0).batchId()).isEqualTo(BATCH_ID);
            assertThat(page.batches().get(0).state()).isEqualTo(BatchState.PENDING);
        } else {
            assertThat(operation).isIn(Operation.CANCEL, Operation.DELETE);
            assertThat(result).isNull();
        }
    }

    private void enqueue(int status, String body) {
        responses.add(new StubResponse(status, body));
    }

    private void handle(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        requests.add(exchange.getRequestURI());
        StubResponse response = responses.poll();
        if (response == null) {
            // Stop unexpected retries without waiting for the SDK's full retry budget.
            response = new StubResponse(400, errorBody(400));
        }
        byte[] body = response.body().getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(response.status(), body.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private static String errorBody(int status) {
        return "{\"error\":{\"code\":" + status + ",\"message\":\"test error\"}}";
    }

    private enum ModelKind {
        CHAT,
        EMBEDDING,
        IMAGE
    }

    private enum Operation {
        SUBMIT,
        SUBMIT_FILE,
        RETRIEVE,
        CANCEL,
        DELETE,
        LIST;

        Object invoke(BatchCalls calls) {
            return switch (this) {
                case SUBMIT -> calls.submit().get();
                case SUBMIT_FILE -> calls.submitFile().get();
                case RETRIEVE -> calls.retrieve().get();
                case CANCEL -> {
                    calls.cancel().run();
                    yield null;
                }
                case DELETE -> {
                    calls.delete().run();
                    yield null;
                }
                case LIST -> calls.list().apply(new BatchPagination(2, "page-1"));
            };
        }

        String successBody() {
            return switch (this) {
                case SUBMIT, SUBMIT_FILE, RETRIEVE -> BATCH_RESPONSE;
                case CANCEL, DELETE -> "{}";
                case LIST -> LIST_RESPONSE;
            };
        }
    }

    private record BatchCalls(
            Supplier<BatchResponse<?>> submit,
            Supplier<BatchResponse<?>> submitFile,
            Supplier<BatchResponse<?>> retrieve,
            Runnable cancel,
            Runnable delete,
            Function<BatchPagination, BatchPage<?>> list) {}

    private record StubResponse(int status, String body) {}
}
