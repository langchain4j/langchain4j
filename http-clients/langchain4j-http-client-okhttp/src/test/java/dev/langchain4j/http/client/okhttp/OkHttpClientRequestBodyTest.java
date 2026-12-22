package dev.langchain4j.http.client.okhttp;

import static dev.langchain4j.http.client.HttpMethod.DELETE;
import static dev.langchain4j.http.client.HttpMethod.POST;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class OkHttpClientRequestBodyTest {

    private HttpServer server;
    private String baseUrl;
    private Dispatcher dispatcher;
    private ConnectionPool connectionPool;
    private OkHttpClient client;
    private final AtomicReference<List<String>> receivedContentTypes = new AtomicReference<>();
    private final AtomicReference<byte[]> receivedBody = new AtomicReference<>();

    @BeforeEach
    void startServer() throws IOException {
        receivedContentTypes.set(null);
        receivedBody.set(null);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/echo", exchange -> {
            try (exchange) {
                List<String> contentTypes = exchange.getRequestHeaders().get("Content-Type");
                receivedContentTypes.set(contentTypes != null ? List.copyOf(contentTypes) : null);
                receivedBody.set(exchange.getRequestBody().readAllBytes());
                byte[] responseBytes = "ok".getBytes(UTF_8);
                exchange.sendResponseHeaders(200, responseBytes.length);
                try (OutputStream outputStream = exchange.getResponseBody()) {
                    outputStream.write(responseBytes);
                }
            }
        });
        server.start();
        InetAddress address = server.getAddress().getAddress();
        String host = address instanceof Inet6Address ? "[" + address.getHostAddress() + "]" : address.getHostAddress();
        baseUrl = "http://" + host + ":" + server.getAddress().getPort();
        dispatcher = new Dispatcher();
        connectionPool = new ConnectionPool();
        client = OkHttpClient.builder()
                .okHttpClientBuilder(new okhttp3.OkHttpClient.Builder()
                        .proxy(Proxy.NO_PROXY)
                        .dispatcher(dispatcher)
                        .connectionPool(connectionPool))
                .build();
    }

    @AfterEach
    void stopServer() {
        if (dispatcher != null) {
            dispatcher.cancelAll();
            dispatcher.executorService().shutdown();
            dispatcher = null;
        }
        if (connectionPool != null) {
            connectionPool.evictAll();
            connectionPool = null;
        }
        client = null;
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @ParameterizedTest
    @CsvSource({
        "Content-Type, application/x-www-form-urlencoded",
        "content-type, text/plain; charset=utf-8",
        "CONTENT-TYPE, application/json"
    })
    void execute_should_preserve_explicit_content_type_verbatim(String headerName, String contentType) {
        HttpRequest request = HttpRequest.builder()
                .method(POST)
                .url(baseUrl + "/echo")
                .addHeader(headerName, contentType)
                .body("grant_type=client_credentials")
                .build();

        SuccessfulHttpResponse response = client.execute(request);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(receivedContentTypes.get()).containsExactly(contentType);
        assertThat(new String(receivedBody.get(), UTF_8)).isEqualTo("grant_type=client_credentials");
    }

    @ParameterizedTest
    @CsvSource({"Content-Type, application/x-www-form-urlencoded", "content-type, text/plain; charset=utf-8"})
    void executeAsync_should_preserve_explicit_content_type_verbatim(String headerName, String contentType)
            throws Exception {
        HttpRequest request = HttpRequest.builder()
                .method(POST)
                .url(baseUrl + "/echo")
                .addHeader(headerName, contentType)
                .body("grant_type=client_credentials")
                .build();

        SuccessfulHttpResponse response = client.executeAsync(request).get(5, SECONDS);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(receivedContentTypes.get()).containsExactly(contentType);
        assertThat(new String(receivedBody.get(), UTF_8)).isEqualTo("grant_type=client_credentials");
    }

    @Test
    void execute_should_default_to_application_json_when_content_type_is_omitted() {
        HttpRequest request = HttpRequest.builder()
                .method(POST)
                .url(baseUrl + "/echo")
                .body("{\"key\":\"value\"}")
                .build();

        SuccessfulHttpResponse response = client.execute(request);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(receivedContentTypes.get()).singleElement().asString().startsWith("application/json");
        assertThat(new String(receivedBody.get(), UTF_8)).isEqualTo("{\"key\":\"value\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void execute_should_default_to_application_json_when_content_type_is_blank(String blankContentType) {
        HttpRequest request = HttpRequest.builder()
                .method(POST)
                .url(baseUrl + "/echo")
                .addHeader("Content-Type", blankContentType)
                .body("{\"key\":\"value\"}")
                .build();

        SuccessfulHttpResponse response = client.execute(request);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(receivedContentTypes.get()).singleElement().asString().startsWith("application/json");
        assertThat(new String(receivedBody.get(), UTF_8)).isEqualTo("{\"key\":\"value\"}");
    }

    @Test
    void execute_should_preserve_explicit_content_type_when_body_is_empty() {
        HttpRequest request = HttpRequest.builder()
                .method(POST)
                .url(baseUrl + "/echo")
                .addHeader("Content-Type", "text/plain")
                .body("")
                .build();

        SuccessfulHttpResponse response = client.execute(request);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(receivedContentTypes.get()).containsExactly("text/plain");
        assertThat(receivedBody.get()).isEmpty();
    }

    @Test
    void execute_should_encode_non_ascii_utf8_body_with_explicit_content_type() {
        String body = "message=你好世界&accent=café";
        HttpRequest request = HttpRequest.builder()
                .method(POST)
                .url(baseUrl + "/echo")
                .addHeader("Content-Type", "text/plain")
                .body(body)
                .build();

        SuccessfulHttpResponse response = client.execute(request);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(receivedContentTypes.get()).containsExactly("text/plain");
        assertThat(receivedBody.get()).isEqualTo(body.getBytes(UTF_8));
    }

    @Test
    void execute_delete_with_body_should_preserve_explicit_content_type() {
        HttpRequest request = HttpRequest.builder()
                .method(DELETE)
                .url(baseUrl + "/echo")
                .addHeader("Content-Type", "application/merge-patch+json")
                .body("{\"id\":1}")
                .build();

        SuccessfulHttpResponse response = client.execute(request);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(receivedContentTypes.get()).containsExactly("application/merge-patch+json");
        assertThat(new String(receivedBody.get(), UTF_8)).isEqualTo("{\"id\":1}");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void execute_should_allow_multipart_file_with_null_or_blank_content_type(String fileContentType) {
        byte[] fileBytes = "hello multipart".getBytes(UTF_8);
        HttpRequest request = HttpRequest.builder()
                .method(POST)
                .url(baseUrl + "/echo")
                .addFormDataField("purpose", "assistants")
                .addFormDataFile("file", "notes.txt", fileContentType, fileBytes)
                .build();

        SuccessfulHttpResponse response = client.execute(request);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(receivedContentTypes.get()).singleElement().asString().startsWith("multipart/form-data");
        String payload = new String(receivedBody.get(), UTF_8);
        assertThat(payload)
                .contains("Content-Disposition: form-data; name=\"purpose\"")
                .contains("assistants")
                .contains("Content-Disposition: form-data; name=\"file\"; filename=\"notes.txt\"")
                .contains("hello multipart")
                .doesNotContain("Content-Type:");
    }

    @Test
    void executeAsync_should_allow_multipart_file_with_null_content_type() throws Exception {
        byte[] fileBytes = "async multipart".getBytes(UTF_8);
        HttpRequest request = HttpRequest.builder()
                .method(POST)
                .url(baseUrl + "/echo")
                .addFormDataFile("file", "notes.txt", null, fileBytes)
                .build();

        SuccessfulHttpResponse response = client.executeAsync(request).get(5, SECONDS);

        assertThat(response.statusCode()).isEqualTo(200);
        String payload = new String(receivedBody.get(), UTF_8);
        assertThat(payload)
                .contains("Content-Disposition: form-data; name=\"file\"; filename=\"notes.txt\"")
                .contains("async multipart")
                .doesNotContain("Content-Type:");
    }

    @Test
    void execute_should_include_part_content_type_when_multipart_file_specifies_it() {
        byte[] fileBytes = "typed file".getBytes(UTF_8);
        HttpRequest request = HttpRequest.builder()
                .method(POST)
                .url(baseUrl + "/echo")
                .addFormDataFile("file", "notes.txt", "text/plain", fileBytes)
                .build();

        SuccessfulHttpResponse response = client.execute(request);

        assertThat(response.statusCode()).isEqualTo(200);
        String payload = new String(receivedBody.get(), UTF_8);
        assertThat(payload)
                .contains("Content-Disposition: form-data; name=\"file\"; filename=\"notes.txt\"")
                .contains("Content-Type: text/plain")
                .contains("typed file");
    }
}
