package dev.langchain4j.web.search.searchapi;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.web.search.WebSearchOrganicResult;
import dev.langchain4j.web.search.WebSearchRequest;
import dev.langchain4j.web.search.WebSearchResults;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SearchApiWebSearchEngineTest {

    private static final int RESULTS_ON_PAGE = 10;

    private HttpServer server;
    private SearchApiWebSearchEngine engine;

    @BeforeEach
    void startServer() throws IOException {
        String organicResults = IntStream.rangeClosed(1, RESULTS_ON_PAGE)
                .mapToObj(i -> """
                        {"position": "%d", "title": "Result %d", "link": "https://example.com/%d", "snippet": "Snippet %d"}""".formatted(i, i, i, i))
                .collect(Collectors.joining(","));
        byte[] body = ("{\"organic_results\": [" + organicResults + "]}").getBytes(UTF_8);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();

        engine = SearchApiWebSearchEngine.builder()
                .apiKey("test-api-key")
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .build();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void should_return_at_most_max_results() {
        WebSearchRequest request = WebSearchRequest.builder()
                .searchTerms("langchain4j")
                .maxResults(3)
                .build();

        WebSearchResults results = engine.search(request);

        assertThat(results.results())
                .extracting(WebSearchOrganicResult::title)
                .containsExactly("Result 1", "Result 2", "Result 3");
    }

    @Test
    void should_return_all_results_when_max_results_is_not_set() {
        WebSearchResults results = engine.search("langchain4j");

        assertThat(results.results()).hasSize(RESULTS_ON_PAGE);
    }

    @Test
    void should_return_all_results_when_max_results_is_larger_than_the_page() {
        WebSearchRequest request = WebSearchRequest.builder()
                .searchTerms("langchain4j")
                .maxResults(RESULTS_ON_PAGE + 5)
                .build();

        WebSearchResults results = engine.search(request);

        assertThat(results.results()).hasSize(RESULTS_ON_PAGE);
    }
}
