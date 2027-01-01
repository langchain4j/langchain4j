package dev.langchain4j.code.azure.acads;

/**
 * Test Suite for SessionsREPLTool
 *
 * Testing Strategy:
 * -----------------
 * This test suite focuses on unit testing the SessionsREPLTool class which implements
 * the CodeExecutionEngine interface. The tests utilize a mock-based approach to isolate
 * the class under test from external dependencies like Azure services.
 *
 * Key test areas covered:
 * 1. Interface contract verification - Ensuring SessionsREPLTool correctly implements CodeExecutionEngine
 * 2. Input sanitization - Verifying code snippets are properly sanitized before execution
 * 3. HTTP request formation - Confirming requests to the Azure Container Apps service are properly formed
 * 4. Response handling - Testing that responses are correctly parsed and transformed
 *
 * Implementation approach:
 * - Uses a custom TestSessionsREPLTool subclass that injects the dependencies through the protected constructor
 * - Uses MockHttpClient to simulate Azure Container Apps service responses and to record the requests
 *
 * This approach allows comprehensive testing of the SessionsREPLTool's functionality
 * without requiring actual Azure credentials or incurring costs from real service calls.
 */
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenRequestContext;
import com.azure.identity.DefaultAzureCredential;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.code.CodeExecutionEngine;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.http.client.FormDataFile;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;

class SessionsREPLToolTest {

    private static final String TEST_ENDPOINT = "https://test-endpoint.com";
    private static final String TEST_CODE = "print('Hello World')";
    private static final String CODE_IN_MARKDOWN = "```python\nprint('Hello World')\n```";
    private static final String TEST_TOKEN = "test-token";
    private static final SuccessfulHttpResponse EXECUTION_RESPONSE = SuccessfulHttpResponse.builder()
            .statusCode(200)
            .headers(Map.of())
            .body("{\"properties\":{\"result\":\"Hello World\",\"stdout\":\"Hello World\",\"stderr\":\"\"}}")
            .build();
    private static final SuccessfulHttpResponse UPLOAD_RESPONSE = SuccessfulHttpResponse.builder()
            .statusCode(200)
            .headers(Map.of())
            .body("{\"value\":[{\"properties\":{\"filename\":\"data.bin\",\"size\":5}}]}")
            .build();

    @TempDir
    Path tempDir;

    private DefaultAzureCredential credential;

    @BeforeEach
    void setUp() {
        credential = mock(DefaultAzureCredential.class);
        AccessToken accessToken =
                new AccessToken(TEST_TOKEN, OffsetDateTime.now().plusHours(1));
        when(credential.getToken(any(TokenRequestContext.class))).thenReturn(Mono.just(accessToken));
    }

    @Test
    void testExecuteMethodImplementsCodeExecutionEngineInterface() {
        SessionsREPLTool sessionsREPLTool = tool(new MockHttpClient(EXECUTION_RESPONSE));

        // Verify that SessionsREPLTool implements CodeExecutionEngine
        assertThat(sessionsREPLTool).isInstanceOf(CodeExecutionEngine.class);

        // Execute code using the CodeExecutionEngine interface method
        String result = sessionsREPLTool.execute(TEST_CODE);

        // Verify result contains expected JSON structure
        assertThat(result).contains("\"result\"");
        assertThat(result).contains("\"stdout\"");
        assertThat(result).contains("\"stderr\"");
    }

    @Test
    void testUseMethodCallsExecuteCode() {
        MockHttpClient httpClient = new MockHttpClient(EXECUTION_RESPONSE);

        String result = tool(httpClient).use(TEST_CODE);

        // Verify that exactly one HTTP request was made
        assertThat(httpClient.request()).isNotNull();

        // Verify result contains expected JSON structure
        assertThat(result).contains("\"result\"");
        assertThat(result).contains("\"stdout\"");
        assertThat(result).contains("\"stderr\"");
    }

    @Test
    void testExecuteCodeSanitizesInput() {
        MockHttpClient httpClient = new MockHttpClient(EXECUTION_RESPONSE);

        Map<String, Object> result = tool(httpClient).executeCode(CODE_IN_MARKDOWN);

        // Verify that the request body contains the sanitized code
        String requestBody = httpClient.request().body();
        assertThat(requestBody).contains("print('Hello World')");
        assertThat(requestBody).doesNotContain("```python");
        assertThat(requestBody).doesNotContain("```");

        // Verify result structure
        assertThat(result).containsKey("result");
        assertThat(result).containsKey("stdout");
        assertThat(result).containsKey("stderr");
    }

    @Test
    void testExecuteCodeSanitizesLongRunsOfWhitespaceAndBackticksQuickly() throws Exception {
        MockHttpClient httpClient = new MockHttpClient(EXECUTION_RESPONSE);
        SessionsREPLTool sessionsREPLTool = tool(httpClient);

        String code = "print('a')" + " ".repeat(100_000) + "`".repeat(100_000) + "print('b')";
        String input = "` \n".repeat(20_000) + "python\n" + code + "\n` ".repeat(20_000);

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> sessionsREPLTool.executeCode(input));

        String sentCode = new ObjectMapper()
                .readTree(httpClient.request().body())
                .get("properties")
                .get("code")
                .asText();
        assertThat(sentCode).isEqualTo(code);
    }

    @Test
    void testDownloadFilePreservesBinaryBytes() {
        // A blob with bytes that are not valid UTF-8 (a fake PNG-ish header).
        byte[] binaryBytes = new byte[] {(byte) 0xFF, (byte) 0xFE, (byte) 0x00, (byte) 0x01, (byte) 0xC0};

        // Return a real SuccessfulHttpResponse so body()/bodyBytes() behave as in production.
        SuccessfulHttpResponse response = SuccessfulHttpResponse.builder()
                .statusCode(200)
                .body(binaryBytes)
                .headers(Map.of())
                .build();
        SessionsREPLTool sessionsREPLTool = tool(new MockHttpClient(response));

        SessionsREPLTool.DefaultFileDownloader downloader = sessionsREPLTool.new DefaultFileDownloader();

        String result = downloader.downloadFile("some/file.png");

        // Base64 must be computed from the canonical raw bytes, not a lossy String round-trip.
        assertThat(result).isEqualTo(Base64.getEncoder().encodeToString(binaryBytes));
    }

    @Test
    void testDownloadFileRoundTripsValidUtf8Text() {
        byte[] textBytes = "hello, world".getBytes(StandardCharsets.UTF_8);

        SuccessfulHttpResponse response = SuccessfulHttpResponse.builder()
                .statusCode(200)
                .body(textBytes)
                .headers(Map.of())
                .build();
        SessionsREPLTool sessionsREPLTool = tool(new MockHttpClient(response));

        SessionsREPLTool.DefaultFileDownloader downloader = sessionsREPLTool.new DefaultFileDownloader();

        String result = downloader.downloadFile("notes.txt");

        assertThat(result).isEqualTo(Base64.getEncoder().encodeToString(textBytes));
    }

    @Test
    void downloadFile_should_report_missing_file_when_404_body_does_not_mention_status_code() {
        SessionsREPLTool sessionsREPLTool = tool(MockHttpClient.thatAlwaysFails(
                new HttpException(404, "{\"error\":{\"code\":\"FileNotFound\",\"message\":\"File not found.\"}}")));

        String result = sessionsREPLTool.new DefaultFileDownloader().downloadFile("missing.txt");

        assertThat(result).isEqualTo("File not found: missing.txt");
    }

    @Test
    void downloadFile_should_not_report_missing_file_when_other_error_body_contains_404() {
        SessionsREPLTool sessionsREPLTool = tool(MockHttpClient.thatAlwaysFails(
                new HttpException(500, "{\"error\":{\"message\":\"Internal error\",\"traceId\":\"a1404b7\"}}")));

        assertThatThrownBy(() -> sessionsREPLTool.new DefaultFileDownloader().downloadFile("notes.txt"))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessageStartingWith("Failed to download file: ")
                .hasCauseInstanceOf(HttpException.class);
    }

    @Test
    void downloadFile_should_wrap_failure_without_message() {
        SessionsREPLTool sessionsREPLTool = tool(MockHttpClient.thatAlwaysFails(new IllegalStateException()));

        assertThatThrownBy(() -> sessionsREPLTool.new DefaultFileDownloader().downloadFile("notes.txt"))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessageStartingWith("Failed to download file: ")
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void uploadFile_should_send_multipart_request_through_configured_http_client() throws Exception {
        byte[] fileBytes = new byte[] {(byte) 0xFF, (byte) 0xFE, (byte) 0x00, (byte) 0x01, (byte) 0xC0};
        Path file = Files.write(tempDir.resolve("data.bin"), fileBytes);
        MockHttpClient httpClient = new MockHttpClient(UPLOAD_RESPONSE);
        SessionsREPLTool sessionsREPLTool = tool(httpClient);

        SessionsREPLTool.RemoteFileMetadata metadata = sessionsREPLTool.new DefaultFileUploader().uploadFileToAca(file);

        assertThat(metadata.getFilename()).isEqualTo("data.bin");
        assertThat(metadata.getSizeInBytes()).isEqualTo(5);

        HttpRequest request = httpClient.request();
        assertThat(request.method()).isEqualTo(HttpMethod.POST);
        assertThat(request.url())
                .isEqualTo(TEST_ENDPOINT + "/files/upload?identifier=test-session-id&api-version=2024-02-02-preview");
        assertThat(request.headers().get("Authorization")).containsExactly("Bearer " + TEST_TOKEN);
        assertThat(request.body()).isNull();
        assertThat(request.formDataFields()).isEmpty();
        assertThat(request.formDataFiles()).containsOnlyKeys("file");
        FormDataFile formDataFile = request.formDataFiles().get("file");
        assertThat(formDataFile.fileName()).isEqualTo("data.bin");
        assertThat(formDataFile.contentType()).isEqualTo("application/json");
        assertThat(formDataFile.content()).isEqualTo(fileBytes);
    }

    @Test
    void uploadFile_should_use_http_client_from_builder() throws Exception {
        Path file = Files.writeString(tempDir.resolve("notes.txt"), "hello, world");
        MockHttpClient httpClient = new MockHttpClient(UPLOAD_RESPONSE);
        SessionsREPLTool tool = SessionsREPLTool.builder()
                .poolManagementEndpoint(TEST_ENDPOINT)
                .sessionId("my-session")
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .credential(credential)
                .build();

        tool.new DefaultFileUploader().uploadFileToAca(file);

        HttpRequest request = httpClient.request();
        assertThat(request.url()).startsWith(TEST_ENDPOINT + "/files/upload?identifier=my-session&");
        assertThat(request.formDataFiles().get("file").content())
                .isEqualTo("hello, world".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void uploadFile_should_wrap_http_error() throws Exception {
        Path file = Files.writeString(tempDir.resolve("notes.txt"), "hello, world");
        SessionsREPLTool sessionsREPLTool =
                tool(MockHttpClient.thatAlwaysFails(new HttpException(500, "Internal Server Error")));

        assertThatThrownBy(() -> sessionsREPLTool.new DefaultFileUploader().uploadFileToAca(file))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessageStartingWith("Failed to upload file: Internal Server Error API URL: " + TEST_ENDPOINT)
                .hasCauseInstanceOf(HttpException.class);
    }

    @Test
    void builder_should_apply_defaults() {
        MockHttpClient httpClient = new MockHttpClient(EXECUTION_RESPONSE);
        SessionsREPLTool tool = SessionsREPLTool.builder()
                .poolManagementEndpoint(TEST_ENDPOINT)
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .credential(credential)
                .build();

        tool.executeCode(CODE_IN_MARKDOWN);

        HttpRequest request = httpClient.request();
        assertThat(request.url())
                .matches(".*identifier=[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}&.*");
        assertThat(request.body()).contains("print('Hello World')").doesNotContain("```");
        assertThat(request.headers().get("Authorization")).containsExactly("Bearer " + TEST_TOKEN);
    }

    @Test
    void builder_should_give_each_tool_its_own_session_by_default() {
        MockHttpClient httpClient = new MockHttpClient(EXECUTION_RESPONSE);
        SessionsREPLTool.Builder builder = SessionsREPLTool.builder()
                .poolManagementEndpoint(TEST_ENDPOINT)
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .credential(credential);
        SessionsREPLTool first = builder.build();
        SessionsREPLTool second = builder.build();

        first.executeCode(TEST_CODE);
        first.executeCode(TEST_CODE);
        second.executeCode(TEST_CODE);

        String firstSession = sessionIdentifier(httpClient.requests().get(0));
        assertThat(sessionIdentifier(httpClient.requests().get(1))).isEqualTo(firstSession);
        assertThat(sessionIdentifier(httpClient.requests().get(2))).isNotEqualTo(firstSession);
    }

    @Test
    void builder_should_apply_explicit_values() {
        MockHttpClient httpClient = new MockHttpClient(EXECUTION_RESPONSE);
        SessionsREPLTool tool = SessionsREPLTool.builder()
                .poolManagementEndpoint(TEST_ENDPOINT)
                .sessionId("my-session")
                .sanitizeInput(false)
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .credential(credential)
                .build();

        tool.executeCode(CODE_IN_MARKDOWN);

        HttpRequest request = httpClient.request();
        assertThat(request.url()).startsWith(TEST_ENDPOINT).contains("identifier=my-session&");
        assertThat(request.body()).contains("```python");
    }

    @Test
    void builder_should_fail_without_pool_management_endpoint() {
        assertThatThrownBy(() -> SessionsREPLTool.builder()
                        .httpClientBuilder(new MockHttpClientBuilder(new MockHttpClient(EXECUTION_RESPONSE)))
                        .credential(credential)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("poolManagementEndpoint cannot be null or blank");
    }

    private SessionsREPLTool tool(MockHttpClient httpClient) {
        return new TestSessionsREPLTool(TEST_ENDPOINT, credential, httpClient);
    }

    private static String sessionIdentifier(HttpRequest request) {
        return request.url().replaceAll(".*identifier=([^&]+)&.*", "$1");
    }

    /**
     * Custom SessionsREPLTool for testing that uses mocked dependencies
     */
    private static class TestSessionsREPLTool extends SessionsREPLTool {
        public TestSessionsREPLTool(
                String poolManagementEndpoint, DefaultAzureCredential credential, MockHttpClient httpClient) {
            // Use the protected constructor for testing that accepts pre-configured dependencies
            super(poolManagementEndpoint, "test-session-id", true, httpClient, credential);
        }
    }
}
