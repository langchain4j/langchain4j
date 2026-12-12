package dev.langchain4j.model.google.genai;

import static dev.langchain4j.model.output.FinishReason.CONTENT_FILTER;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(30)
class GoogleGenAiBlockedPromptTest {

    private static final String BLOCKED = """
            {"promptFeedback":{"blockReason":"SAFETY"},"usageMetadata":{"promptTokenCount":3,"totalTokenCount":3}}
            """.strip();
    private static final String USAGE = "{\"usageMetadata\":{\"promptTokenCount\":3,\"totalTokenCount\":3}}";

    private final List<String> partials = new CopyOnWriteArrayList<>();
    private final List<Object> rawEvents = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String endpoint;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_report_a_blocked_prompt(boolean async) throws Exception {
        serve("application/json", BLOCKED);
        GoogleGenAiChatModel model = GoogleGenAiChatModel.builder()
                .apiKey("test-key")
                .apiEndpoint(endpoint)
                .modelName("gemini-test")
                .maxRetries(0)
                .build();
        UserMessage message = UserMessage.from("Hi");

        ChatResponse response = async ? model.chatAsync(message).get(10, SECONDS) : model.chat(message);

        assertBlocked(response);
    }

    static Stream<List<String>> blockedStreams() {
        return Stream.of(
                List.of(BLOCKED),
                List.of("{\"promptFeedback\":{\"blockReason\":\"SAFETY\"}}", USAGE),
                List.of(BLOCKED, "{\"candidates\":[]}"));
    }

    @ParameterizedTest
    @MethodSource("blockedStreams")
    void should_complete_a_blocked_stream_without_emitting_placeholder_text(List<String> chunks) throws Exception {
        ChatResponse response = stream(chunks);

        assertThat(partials).isEmpty();
        assertBlocked(response);
        assertThat(rawEvents).hasSameSizeAs(chunks);
    }

    @Test
    void should_keep_text_received_before_a_candidate_was_filtered() throws Exception {
        String candidate = """
                {"candidates":[{"content":{"role":"model","parts":[{"text":"Hello"}]},"finishReason":"SAFETY"}]}
                """.strip();

        ChatResponse response = stream(List.of(candidate, USAGE));

        assertThat(partials).containsExactly("Hello");
        assertThat(response.aiMessage().text()).isEqualTo("Hello");
        assertThat(response.finishReason()).isEqualTo(CONTENT_FILTER);
        assertThat(response.tokenUsage().inputTokenCount()).isEqualTo(3);
    }

    private ChatResponse stream(List<String> chunks) throws Exception {
        serve("text/event-stream", "data: " + String.join("\n\ndata: ", chunks) + "\n\n");
        GoogleGenAiStreamingChatModel model = GoogleGenAiStreamingChatModel.builder()
                .apiKey("test-key")
                .apiEndpoint(endpoint)
                .modelName("gemini-test")
                .build();
        CompletableFuture<ChatResponse> result = new CompletableFuture<>();

        model.chat("Hi", new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String text) {
                partials.add(text);
            }

            @Override
            public void onUnmappedRawEvent(Object event) {
                rawEvents.add(event);
            }

            @Override
            public void onCompleteResponse(ChatResponse response) {
                result.complete(response);
            }

            @Override
            public void onError(Throwable error) {
                result.completeExceptionally(error);
            }
        });

        return result.get(10, SECONDS);
    }

    private static void assertBlocked(ChatResponse response) {
        assertThat(response.finishReason()).isEqualTo(CONTENT_FILTER);
        assertThat(response.aiMessage().text()).isEmpty();
        assertThat(response.tokenUsage().inputTokenCount()).isEqualTo(3);
        assertThat(response.tokenUsage().totalTokenCount()).isEqualTo(3);
        GoogleGenAiChatResponseMetadata metadata = (GoogleGenAiChatResponseMetadata) response.metadata();
        assertThat(metadata.rawResponse()
                        .promptFeedback()
                        .orElseThrow()
                        .blockReason()
                        .orElseThrow())
                .hasToString("SAFETY");
    }

    private void serve(String contentType, String body) {
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] bytes = body.getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", contentType);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
    }
}
