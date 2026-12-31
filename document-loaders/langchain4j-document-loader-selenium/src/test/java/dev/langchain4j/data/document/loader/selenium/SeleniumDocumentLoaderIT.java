package dev.langchain4j.data.document.loader.selenium;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import dev.langchain4j.data.document.parser.TextDocumentParser;
import dev.langchain4j.data.document.transformer.jsoup.HtmlToTextDocumentTransformer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.remote.RemoteWebDriver;
import org.openqa.selenium.support.ui.ExpectedCondition;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.BrowserWebDriverContainer;
import org.testcontainers.utility.DockerImageName;

class SeleniumDocumentLoaderIT {

    static final String PAGE_PATH = "/test-file-utf8.txt";

    static HttpServer pageServer;
    static String pageUrl;
    static SeleniumDocumentLoader loader;
    static BrowserWebDriverContainer<?> chromeContainer;
    static WebDriver webDriver;

    DocumentParser parser = new TextDocumentParser();
    HtmlToTextDocumentTransformer extractor = new HtmlToTextDocumentTransformer();

    @BeforeAll
    static void beforeAll() throws IOException {
        // Testcontainers picks the image from the Selenium version in the Selenium jar manifests,
        // which Selenium 4.54.0 no longer writes, so the image matching the client is set explicitly
        String seleniumVersion = System.getProperty("selenium.webdriver.version");
        assertThat(seleniumVersion)
                .withFailMessage("System property 'selenium.webdriver.version' is not set. Maven sets it from pom.xml;"
                        + " in an IDE, add -Dselenium.webdriver.version=<the version in pom.xml>")
                .isNotBlank();
        DockerImageName chromeImage = DockerImageName.parse("selenium/standalone-chrome:" + seleniumVersion);
        chromeContainer = new BrowserWebDriverContainer<>(chromeImage).withCapabilities(new ChromeOptions());
        startPageServer();
        chromeContainer.start();
        webDriver = new RemoteWebDriver(chromeContainer.getSeleniumAddress(), new ChromeOptions());
        loader = SeleniumDocumentLoader.builder()
                .webDriver(webDriver)
                .timeout(Duration.ofSeconds(30))
                .build();
    }

    @AfterAll
    static void afterAll() {
        if (loader != null) {
            loader.close();
        }
        if (webDriver != null) {
            webDriver.quit();
        }
        if (chromeContainer != null) {
            chromeContainer.stop();
        }
        if (pageServer != null) {
            pageServer.stop(0);
        }
    }

    private static void startPageServer() throws IOException {
        byte[] page = "test\ncontent".getBytes(UTF_8);
        pageServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        pageServer.createContext(PAGE_PATH, exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
                exchange.sendResponseHeaders(200, page.length);
                exchange.getResponseBody().write(page);
            }
        });
        pageServer.start();

        // Makes the port reachable from containers, only those started after this call
        int port = pageServer.getAddress().getPort();
        Testcontainers.exposeHostPorts(port);
        pageUrl = "http://host.testcontainers.internal:" + port + PAGE_PATH;
    }

    @BeforeEach
    void beforeEach() {
        // Reset or re-initialize state if needed
    }

    @Test
    void should_load_html_document() {
        Document document = loader.load(pageUrl, parser);
        Document textDocument = extractor.transform(document);
        assertThat(textDocument.text()).isEqualTo("test content");
        assertThat(document.text()).contains("test\ncontent");
        assertThat(document.metadata().getString(Document.URL)).isEqualTo(pageUrl);
    }

    @Test
    void should_fail_for_unresolvable_url() {
        String url = "https://a.a";
        assertThatExceptionOfType(RuntimeException.class)
                .isThrownBy(() -> loader.load(url, parser))
                .withMessageContaining("Failed to load document from URL");
    }

    @Test
    void should_fail_for_bad_url() {
        String url = "bad_url";
        assertThatExceptionOfType(RuntimeException.class)
                .isThrownBy(() -> loader.load(url, parser))
                .withMessageContaining("Failed to load document from URL");
    }

    @Test
    void should_support_custom_page_ready_condition() {
        SeleniumDocumentLoader customLoader = SeleniumDocumentLoader.builder()
                .webDriver(webDriver)
                .timeout(Duration.ofSeconds(10))
                .build()
                .pageReadyCondition((ExpectedCondition<Boolean>) wd -> true); // Always ready
        Document document = customLoader.load(pageUrl, parser);
        assertThat(document.text()).contains("test");
        customLoader.close();
    }

    @Test
    void should_load_raw_document_content() {
        Document document = loader.load(pageUrl);

        assertThat(document.text()).contains("test", "content"); // raw content
        assertThat(document.metadata().getString(Document.URL)).isEqualTo(pageUrl);
    }

    @Test
    void should_fail_to_load_from_unreachable_url_without_parser() {
        String url = "https://nonexistent.domain.abc123";

        assertThatExceptionOfType(RuntimeException.class)
                .isThrownBy(() -> loader.load(url))
                .withMessageContaining("Failed to load document from URL");
    }

    @Test
    void should_fail_to_load_from_malformed_url_without_parser() {
        String url = "ht!tp://bad_url";

        assertThatExceptionOfType(RuntimeException.class)
                .isThrownBy(() -> loader.load(url))
                .withMessageContaining("Failed to load document from URL");
    }
}
