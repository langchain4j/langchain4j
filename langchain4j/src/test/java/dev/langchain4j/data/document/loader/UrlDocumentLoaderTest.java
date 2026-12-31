package dev.langchain4j.data.document.loader;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.parser.TextDocumentParser;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import org.assertj.core.api.WithAssertions;
import org.junit.jupiter.api.Test;

class UrlDocumentLoaderTest implements WithAssertions {
    @Test
    void bad_url() {
        String url = "bad_url";

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> UrlDocumentLoader.load(url, new TextDocumentParser()))
                .withMessageContaining("no protocol");
    }

    @Test
    void should_load_text_document() throws IOException {
        byte[] content = readResource("/test-file-utf8.txt");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/test-file-utf8.txt", exchange -> {
            exchange.sendResponseHeaders(HttpURLConnection.HTTP_OK, content.length);
            exchange.getResponseBody().write(content);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/test-file-utf8.txt";

            Document document = UrlDocumentLoader.load(url, new TextDocumentParser());

            assertThat(document.text()).isEqualTo("test\ncontent");
            assertThat(document.metadata().getString("url")).isEqualTo(url);
        } finally {
            server.stop(0);
        }
    }

    private static byte[] readResource(String name) throws IOException {
        try (InputStream inputStream = UrlDocumentLoaderTest.class.getResourceAsStream(name)) {
            return inputStream.readAllBytes();
        }
    }
}
