package dev.langchain4j.http.client.jdk;

import static dev.langchain4j.http.client.HttpMethod.POST;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.http.client.HttpRequest;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class JdkHttpClientHeadersTest {

    @Test
    void should_send_the_last_case_insensitive_header_override() throws Exception {
        AtomicReference<List<String>> received = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/endpoint", exchange -> {
            received.set(exchange.getRequestHeaders().get("Content-Type"));
            exchange.getRequestBody().close();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try (JdkHttpClient client = JdkHttpClient.builder().build()) {
            HttpRequest request = HttpRequest.builder()
                    .method(POST)
                    .url("http://127.0.0.1:" + server.getAddress().getPort() + "/endpoint")
                    .addHeader("Content-Type", "application/json")
                    .addHeaders(Map.of("content-type", "application/custom+json"))
                    .body("{}")
                    .build();

            client.execute(request);

            assertThat(received.get()).containsExactly("application/custom+json");
        } finally {
            server.stop(0);
        }
    }
}
