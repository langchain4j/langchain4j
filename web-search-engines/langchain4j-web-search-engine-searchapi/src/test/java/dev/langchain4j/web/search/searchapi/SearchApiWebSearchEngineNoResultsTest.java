package dev.langchain4j.web.search.searchapi;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.web.search.WebSearchResults;
import java.io.IOException;
import java.net.InetSocketAddress;
import org.junit.jupiter.api.Test;

public class SearchApiWebSearchEngineNoResultsTest {
    @Test
    void should_return_empty_list_when_organic_results_is_missing() throws IOException {
        assertThat(searchWithResponse("{}").results()).isEmpty();
    }

    @Test
    void should_return_empty_list_when_organic_results_is_null() throws IOException {
        assertThat(searchWithResponse("{\"organic_results\": null}").results()).isEmpty();
    }

    @Test
    void should_return_empty_list_when_organic_results_is_empty() throws IOException {
        assertThat(searchWithResponse("{\"organic_results\": []}").results()).isEmpty();
    }

    private static WebSearchResults searchWithResponse(String json) throws IOException {
        byte[] body = json.getBytes(UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            return SearchApiWebSearchEngine.builder()
                    .apiKey("test-api-key")
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                    .build()
                    .search("anything");
        } finally {
            server.stop(0);
        }
    }
}
