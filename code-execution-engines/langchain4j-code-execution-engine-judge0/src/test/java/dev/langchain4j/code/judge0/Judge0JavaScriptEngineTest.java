package dev.langchain4j.code.judge0;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class Judge0JavaScriptEngineTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private HttpServer server;
    private volatile String path;
    private volatile String query;
    private volatile Headers headers;
    private volatile String body;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            path = exchange.getRequestURI().getPath();
            query = exchange.getRequestURI().getRawQuery();
            headers = exchange.getRequestHeaders();
            body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] response = ("{\"stdout\":\"" + base64("hello\n")
                            + "\",\"status\":{\"id\":3,\"description\":\"Accepted\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(201, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void should_send_submission_to_base_url_with_auth_token() {
        Judge0JavaScriptEngine engine = new Judge0JavaScriptEngine(
                baseUrl() + "/api/judge0", "my-token", Judge0JavaScriptExecutionTool.JAVASCRIPT, TIMEOUT);

        String result = engine.execute("console.log('hello');");

        assertThat(result).isEqualTo("hello");
        assertThat(path).isEqualTo("/api/judge0/submissions");
        assertThat(query).isEqualTo("base64_encoded=true&wait=true&fields=*");
        assertThat(headers.getFirst("X-Auth-Token")).isEqualTo("my-token");
        assertThat(headers.containsKey("x-rapidapi-key")).isFalse();
        assertThat(headers.containsKey("x-rapidapi-host")).isFalse();
        assertThat(body).containsPattern("\"language_id\"\\s*:\\s*102").contains(base64("console.log('hello');"));
    }

    @Test
    void should_send_no_auth_token_when_api_key_is_not_set() {
        Judge0JavaScriptEngine engine =
                new Judge0JavaScriptEngine(baseUrl() + "/", null, Judge0JavaScriptExecutionTool.JAVASCRIPT, TIMEOUT);

        String result = engine.execute("console.log('hello');");

        assertThat(result).isEqualTo("hello");
        assertThat(path).isEqualTo("/submissions");
        assertThat(headers.containsKey("X-Auth-Token")).isFalse();
        assertThat(headers.containsKey("x-rapidapi-key")).isFalse();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
