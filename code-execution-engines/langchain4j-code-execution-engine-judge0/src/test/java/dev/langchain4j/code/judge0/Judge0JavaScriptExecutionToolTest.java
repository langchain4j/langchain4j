package dev.langchain4j.code.judge0;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class Judge0JavaScriptExecutionToolTest {

    @Test
    void should_require_api_key_when_base_url_is_not_set() {
        assertThatThrownBy(() -> Judge0JavaScriptExecutionTool.builder().build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Please provide a valid Rapid API key");
    }

    @Test
    void should_execute_code_on_base_url_without_api_key() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/submissions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String stdout = Base64.getEncoder().encodeToString("42\n".getBytes(StandardCharsets.UTF_8));
            byte[] response = ("{\"stdout\":\"" + stdout + "\",\"status\":{\"id\":3,\"description\":\"Accepted\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(201, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        server.start();
        try {
            Judge0JavaScriptExecutionTool tool = Judge0JavaScriptExecutionTool.builder()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                    .build();

            assertThat(tool.executeJavaScriptCode("console.log(6 * 7);")).isEqualTo("42");
        } finally {
            server.stop(0);
        }
    }
}
