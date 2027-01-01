package dev.langchain4j.model.google.genai;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.google.genai.Client;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.HttpRetryOptions;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(30)
class GoogleGenAiRetryTest {

    private static final String CHAT_RESPONSE = """
            {
              "candidates": [{
                "content": {"role": "model", "parts": [{"text": "Hello"}]},
                "finishReason": "STOP"
              }]
            }
            """;

    private HttpServer server;
    private String baseUrl;
    private final Queue<StubResponse> responses = new ConcurrentLinkedQueue<>();
    private final AtomicInteger requestCount = new AtomicInteger();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handleRequest);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void should_not_retry_when_max_retries_is_zero() {
        enqueueError(503);

        Throwable failure = catchThrowable(() -> chatModel(0).chat("Hi"));

        assertThat(requestCount.get()).isEqualTo(1);
        assertThat(failure).isExactlyInstanceOf(InternalServerException.class);
    }

    @ParameterizedTest
    @MethodSource("chatRetryCases")
    void should_honor_chat_retry_budget(boolean async, int status, Integer maxRetries, int expectedRequests) {
        for (int i = 0; i < expectedRequests; i++) {
            enqueueError(status);
        }
        GoogleGenAiChatModel model = chatModel(maxRetries);

        Throwable failure = catchThrowable(() -> chat(model, async));

        assertThat(requestCount.get()).isEqualTo(expectedRequests);
        assertFailure(failure, async, status == 429 ? RateLimitException.class : InternalServerException.class);
    }

    static Stream<Arguments> chatRetryCases() {
        return Stream.of(false, true)
                .flatMap(async -> Stream.of(429, 503)
                        .flatMap(status -> Stream.of(
                                Arguments.of(async, status, 0, 1),
                                Arguments.of(async, status, 1, 2),
                                Arguments.of(async, status, null, 3))));
    }

    @ParameterizedTest
    @MethodSource("transientErrors")
    void should_retry_transient_error_and_return_success(boolean async, int status) throws Exception {
        enqueueError(status);
        enqueue(200, CHAT_RESPONSE);

        String response = chat(chatModel(1), async);

        assertThat(response).isEqualTo("Hello");
        assertThat(requestCount.get()).isEqualTo(2);
    }

    static Stream<Arguments> transientErrors() {
        return Stream.of(false, true).flatMap(async -> Stream.of(429, 503).map(status -> Arguments.of(async, status)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_not_retry_invalid_request(boolean async) {
        enqueueError(400);

        Throwable failure = catchThrowable(() -> chat(chatModel(2), async));

        assertThat(requestCount.get()).isEqualTo(1);
        assertFailure(failure, async, InvalidRequestException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_preserve_retries_of_a_custom_client(boolean async) throws Exception {
        enqueueError(503);
        enqueue(200, CHAT_RESPONSE);
        HttpRetryOptions retryOptions = HttpRetryOptions.builder().attempts(2).build();
        try (Client client = customClient(retryOptions)) {
            GoogleGenAiChatModel model = GoogleGenAiChatModel.builder()
                    .client(client)
                    .modelName("gemini-test")
                    .maxRetries(0)
                    .build();

            assertThat(chat(model, async)).isEqualTo("Hello");
            assertThat(requestCount.get()).isEqualTo(2);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_retry_with_a_custom_non_retrying_client(boolean async) throws Exception {
        enqueueError(503);
        enqueue(200, CHAT_RESPONSE);
        HttpRetryOptions retryOptions = HttpRetryOptions.builder()
                .attempts(1)
                .httpStatusCodes(List.of())
                .build();
        try (Client client = customClient(retryOptions)) {
            GoogleGenAiChatModel model = GoogleGenAiChatModel.builder()
                    .client(client)
                    .modelName("gemini-test")
                    .maxRetries(1)
                    .build();

            assertThat(chat(model, async)).isEqualTo("Hello");
            assertThat(requestCount.get()).isEqualTo(2);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_preserve_request_level_sdk_retry_override(boolean async) throws Exception {
        enqueueError(503);
        enqueue(200, CHAT_RESPONSE);
        GoogleGenAiChatModel model = GoogleGenAiChatModel.builder()
                .apiKey("test-key")
                .apiEndpoint(baseUrl)
                .modelName("gemini-test")
                .maxRetries(0)
                .generateContentConfigCustomizer(config -> config.httpOptions(HttpOptions.builder()
                        .retryOptions(HttpRetryOptions.builder().attempts(2).build())
                        .build()))
                .build();

        assertThat(chat(model, async)).isEqualTo("Hello");
        assertThat(requestCount.get()).isEqualTo(2);
    }

    @ParameterizedTest
    @MethodSource("otherModelRetryCases")
    void should_honor_other_model_retry_budgets(
            ModelRequestFactory requestFactory, Integer maxRetries, int expectedRequests) {
        for (int i = 0; i < expectedRequests; i++) {
            enqueueError(503);
        }

        Throwable failure = catchThrowable(requestFactory.create(baseUrl, maxRetries));

        assertThat(requestCount.get()).isEqualTo(expectedRequests);
        assertThat(failure).isExactlyInstanceOf(InternalServerException.class);
    }

    static Stream<Arguments> otherModelRetryCases() {
        return otherModels()
                .flatMap(model ->
                        Stream.of(Arguments.of(model, 0, 1), Arguments.of(model, 1, 2), Arguments.of(model, null, 4)));
    }

    static Stream<Named<ModelRequestFactory>> otherModels() {
        return Stream.of(
                Named.of(
                        "embedding",
                        (url, maxRetries) -> () -> GoogleGenAiEmbeddingModel.builder()
                                .apiKey("test-key")
                                .apiEndpoint(url)
                                .modelName("gemini-test")
                                .maxRetries(maxRetries)
                                .build()
                                .embed("Hi")),
                Named.of(
                        "image",
                        (url, maxRetries) -> () -> GoogleGenAiImageModel.builder()
                                .apiKey("test-key")
                                .apiEndpoint(url)
                                .modelName("gemini-test")
                                .maxRetries(maxRetries)
                                .build()
                                .generate("Hi")),
                Named.of(
                        "text to speech",
                        (url, maxRetries) -> () -> GoogleGenAiTextToSpeechModel.builder()
                                .apiKey("test-key")
                                .apiEndpoint(url)
                                .modelName("gemini-test")
                                .maxRetries(maxRetries)
                                .build()
                                .synthesize("Hi")),
                Named.of(
                        "token counting",
                        (url, maxRetries) -> () -> GoogleGenAiTokenCountEstimator.builder()
                                .apiKey("test-key")
                                .apiEndpoint(url)
                                .modelName("gemini-test")
                                .maxRetries(maxRetries)
                                .build()
                                .estimateTokenCountInText("Hi")));
    }

    @ParameterizedTest
    @MethodSource("sdkManagedRequests")
    void should_keep_sdk_retries_when_there_is_no_framework_retry(Function<String, ThrowingCallable> requestFactory) {
        enqueueError(503);

        Throwable failure = catchThrowable(requestFactory.apply(baseUrl));

        assertThat(requestCount.get()).isEqualTo(2);
        assertThat(failure).isNotNull().hasMessageContaining("test error");
    }

    static Stream<Named<Function<String, ThrowingCallable>>> sdkManagedRequests() {
        return Stream.of(
                Named.of(
                        "files",
                        url -> () -> GoogleGenAiFiles.builder()
                                .apiKey("test-key")
                                .apiEndpoint(url)
                                .build()
                                .getMetadata("files/test")),
                Named.of(
                        "caches",
                        url -> () -> GoogleGenAiCaches.builder()
                                .apiKey("test-key")
                                .apiEndpoint(url)
                                .build()
                                .getCache("cachedContents/test")),
                Named.of(
                        "model catalog",
                        url -> () -> GoogleGenAiModelCatalog.builder()
                                .apiKey("test-key")
                                .apiEndpoint(url)
                                .build()
                                .listModels()));
    }

    @Test
    void should_keep_sdk_retries_for_streaming() throws Exception {
        enqueueError(503);
        CompletableFuture<Throwable> error = new CompletableFuture<>();
        GoogleGenAiStreamingChatModel model = GoogleGenAiStreamingChatModel.builder()
                .apiKey("test-key")
                .apiEndpoint(baseUrl)
                .modelName("gemini-test")
                .build();

        model.chat("Hi", new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String partialResponse) {}

            @Override
            public void onCompleteResponse(ChatResponse response) {
                error.completeExceptionally(new AssertionError("Expected the request to fail"));
            }

            @Override
            public void onError(Throwable failure) {
                error.complete(failure);
            }
        });

        assertThat(error.get(20, SECONDS)).isExactlyInstanceOf(InvalidRequestException.class);
        assertThat(requestCount.get()).isEqualTo(2);
    }

    private GoogleGenAiChatModel chatModel(Integer maxRetries) {
        return GoogleGenAiChatModel.builder()
                .apiKey("test-key")
                .apiEndpoint(baseUrl)
                .modelName("gemini-test")
                .maxRetries(maxRetries)
                .build();
    }

    private Client customClient(HttpRetryOptions retryOptions) {
        return Client.builder()
                .apiKey("test-key")
                .httpOptions(HttpOptions.builder()
                        .baseUrl(baseUrl)
                        .apiVersion("v1beta")
                        .retryOptions(retryOptions)
                        .build())
                .build();
    }

    private static String chat(GoogleGenAiChatModel model, boolean async) throws Exception {
        return async ? model.chatAsync("Hi").get(20, SECONDS) : model.chat("Hi");
    }

    private static void assertFailure(Throwable failure, boolean async, Class<? extends Throwable> expectedType) {
        if (async) {
            assertThat(failure).isExactlyInstanceOf(ExecutionException.class);
            assertThat(failure.getCause()).isExactlyInstanceOf(expectedType);
        } else {
            assertThat(failure).isExactlyInstanceOf(expectedType);
        }
    }

    private void enqueueError(int status) {
        enqueue(status, errorBody(status));
    }

    private void enqueue(int status, String body) {
        responses.add(new StubResponse(status, body));
    }

    private void handleRequest(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        requestCount.incrementAndGet();
        StubResponse response = responses.poll();
        if (response == null) {
            // An unexpected retry fails immediately instead of causing more SDK backoff.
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

    @FunctionalInterface
    private interface ModelRequestFactory {
        ThrowingCallable create(String baseUrl, Integer maxRetries);
    }

    private record StubResponse(int status, String body) {}
}
