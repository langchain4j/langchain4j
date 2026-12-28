package dev.langchain4j.http.client;

import static dev.langchain4j.http.client.HttpMethod.POST;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.exception.HttpException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public abstract class AbstractHttpClientRedirectTest {

    protected record ReceivedRequest(String method, String apiKey, String authorization, String body) {}

    private HttpServer redirectingServer;
    private HttpServer redirectTarget;
    private final List<ReceivedRequest> requestsAtTarget = new CopyOnWriteArrayList<>();
    private volatile int redirectStatus;

    protected abstract HttpClientBuilder clientBuilder();

    protected abstract boolean followsRedirectsByDefault();

    protected boolean followsCrossHost307RedirectsOfRequestsWithAuthorization() {
        return true;
    }

    @BeforeEach
    void startServers() throws IOException {
        redirectTarget = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirectTarget.createContext("/", exchange -> {
            requestsAtTarget.add(new ReceivedRequest(
                    exchange.getRequestMethod(),
                    exchange.getRequestHeaders().getFirst("X-Api-Key"),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    new String(exchange.getRequestBody().readAllBytes(), UTF_8)));
            byte[] body = "target".getBytes(UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        redirectTarget.start();

        redirectingServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirectingServer.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            // "localhost" instead of "127.0.0.1" and another port: the target is another origin
            exchange.getResponseHeaders()
                    .add("Location", "http://localhost:" + redirectTarget.getAddress().getPort() + "/target");
            exchange.sendResponseHeaders(redirectStatus, -1);
            exchange.close();
        });
        redirectingServer.start();
    }

    @AfterEach
    void stopServers() {
        redirectingServer.stop(0);
        redirectTarget.stop(0);
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 307})
    void follows_redirects_when_turned_on(int status) {
        redirectStatus = status;
        HttpClient client = clientBuilder().followRedirects(true).build();

        if (status == 307 && !followsCrossHost307RedirectsOfRequestsWithAuthorization()) {
            assertThatThrownBy(() -> client.execute(request()))
                    .isInstanceOf(HttpException.class)
                    .satisfies(e -> assertThat(((HttpException) e).statusCode()).isEqualTo(307));
            assertThat(requestsAtTarget).isEmpty();
            return;
        }
        SuccessfulHttpResponse response = client.execute(request());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("target");
        assertThat(requestsAtTarget).hasSize(1);
        if (status == 307) {
            assertThat(requestsAtTarget.get(0).method()).isEqualTo("POST");
            assertThat(requestsAtTarget.get(0).body()).isEqualTo("{\"a\":1}");
            assertThat(requestsAtTarget.get(0).apiKey()).isEqualTo("key");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 307})
    void does_not_follow_redirects_when_turned_off(int status) {
        redirectStatus = status;
        HttpClient client = clientBuilder().followRedirects(false).build();

        assertThatThrownBy(() -> client.execute(request()))
                .isInstanceOf(HttpException.class)
                .satisfies(e -> assertThat(((HttpException) e).statusCode()).isEqualTo(status));
        assertThat(requestsAtTarget).isEmpty();
    }

    @Test
    void keeps_the_default_of_the_client_when_not_configured() {
        redirectStatus = 302;
        HttpClient client = clientBuilder().build();

        if (followsRedirectsByDefault()) {
            assertThat(client.execute(request()).statusCode()).isEqualTo(200);
            assertThat(requestsAtTarget).hasSize(1);
        } else {
            assertThatThrownBy(() -> client.execute(request())).isInstanceOf(HttpException.class);
            assertThat(requestsAtTarget).isEmpty();
        }
    }

    protected List<ReceivedRequest> requestsAtTarget() {
        return requestsAtTarget;
    }

    protected HttpRequest request() {
        return HttpRequest.builder()
                .method(POST)
                .url("http://127.0.0.1:" + redirectingServer.getAddress().getPort() + "/mcp")
                .addHeader("Content-Type", "application/json")
                .addHeader("X-Api-Key", "key")
                .addHeader("Authorization", "Bearer token")
                .body("{\"a\":1}")
                .build();
    }
}
