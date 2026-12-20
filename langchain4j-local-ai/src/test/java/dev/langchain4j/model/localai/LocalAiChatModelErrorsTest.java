package dev.langchain4j.model.localai;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class LocalAiChatModelErrorsTest {

    @Test
    void should_complete_a_successful_stream() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] body = """
                        data: {"choices":[{"index":0,"delta":{"content":"Hi"},"finish_reason":"stop"}]}

                        data: [DONE]

                        """.getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            assertThat(stream(baseUrl).get(5, SECONDS).aiMessage().text()).isEqualTo("Hi");
        } finally {
            server.stop(0);
        }
    }

    static Stream<Arguments> errors() {
        return Stream.of(
                Arguments.of(400, InvalidRequestException.class),
                Arguments.of(429, RateLimitException.class),
                Arguments.of(503, InternalServerException.class));
    }

    @ParameterizedTest
    @MethodSource("errors")
    void should_map_http_errors_consistently(int status, Class<? extends RuntimeException> expected) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(status, -1);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var model = LocalAiChatModel.builder()
                    .baseUrl(baseUrl)
                    .modelName("test")
                    .maxRetries(0)
                    .build();
            assertThatThrownBy(() -> model.chat("Hello")).isExactlyInstanceOf(expected);

            Throwable error =
                    stream(baseUrl).handle((response, failure) -> failure).get(5, SECONDS);
            assertThat(error).isExactlyInstanceOf(expected).hasCauseInstanceOf(HttpException.class);
            assertThat(((HttpException) error.getCause()).statusCode()).isEqualTo(status);
        } finally {
            server.stop(0);
        }
    }

    private static CompletableFuture<ChatResponse> stream(String baseUrl) {
        var model = LocalAiStreamingChatModel.builder()
                .baseUrl(baseUrl)
                .modelName("test")
                .build();
        CompletableFuture<ChatResponse> result = new CompletableFuture<>();
        model.chat("Hello", new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse response) {
                result.complete(response);
            }

            @Override
            public void onError(Throwable error) {
                result.completeExceptionally(error);
            }
        });
        return result;
    }
}
