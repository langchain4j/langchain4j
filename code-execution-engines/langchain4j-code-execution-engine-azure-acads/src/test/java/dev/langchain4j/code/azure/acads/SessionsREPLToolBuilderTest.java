package dev.langchain4j.code.azure.acads;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.core.credential.TokenRequestContext;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import java.time.OffsetDateTime;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

class SessionsREPLToolBuilderTest {

    private static final String ENDPOINT = "https://test-endpoint.com";
    private static final String CODE_IN_MARKDOWN = "```python\nprint('Hello World')\n```";

    private HttpClient httpClient;
    private HttpClientBuilder httpClientBuilder;
    private TokenCredential credential;

    @BeforeEach
    void setUp() {
        httpClient = mock(HttpClient.class);
        when(httpClient.execute(any(HttpRequest.class)))
                .thenReturn(SuccessfulHttpResponse.builder()
                        .statusCode(200)
                        .headers(Map.of())
                        .body("{\"properties\":{\"result\":\"Hello World\",\"stdout\":\"\",\"stderr\":\"\"}}")
                        .build());
        httpClientBuilder = mock(HttpClientBuilder.class);
        when(httpClientBuilder.build()).thenReturn(httpClient);
        credential = mock(TokenCredential.class);
        when(credential.getToken(any(TokenRequestContext.class)))
                .thenReturn(Mono.just(new AccessToken("token", OffsetDateTime.now().plusHours(1))));
    }

    @Test
    void builder_should_apply_defaults() {
        SessionsREPLTool tool = SessionsREPLTool.builder()
                .poolManagementEndpoint(ENDPOINT)
                .httpClientBuilder(httpClientBuilder)
                .credential(credential)
                .build();

        HttpRequest request = execute(tool);

        assertThat(request.url()).matches(".*identifier=[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}&.*");
        assertThat(request.body()).contains("print('Hello World')").doesNotContain("```");
        assertThat(request.headers().get("Authorization")).containsExactly("Bearer token");
    }

    @Test
    void builder_should_give_each_tool_its_own_session_by_default() {
        SessionsREPLTool first = SessionsREPLTool.builder()
                .poolManagementEndpoint(ENDPOINT)
                .httpClientBuilder(httpClientBuilder)
                .credential(credential)
                .build();
        String firstUrl = execute(first).url();

        setUp();
        SessionsREPLTool second = SessionsREPLTool.builder()
                .poolManagementEndpoint(ENDPOINT)
                .httpClientBuilder(httpClientBuilder)
                .credential(credential)
                .build();

        assertThat(execute(second).url()).isNotEqualTo(firstUrl);
    }

    @Test
    void builder_should_apply_explicit_values() {
        SessionsREPLTool tool = SessionsREPLTool.builder()
                .poolManagementEndpoint(ENDPOINT)
                .sessionId("my-session")
                .sanitizeInput(false)
                .httpClientBuilder(httpClientBuilder)
                .credential(credential)
                .build();

        HttpRequest request = execute(tool);

        assertThat(request.url()).startsWith(ENDPOINT).contains("identifier=my-session&");
        assertThat(request.body()).contains("```python");
    }

    @Test
    void builder_should_fail_without_pool_management_endpoint() {
        assertThatThrownBy(() -> SessionsREPLTool.builder()
                        .httpClientBuilder(httpClientBuilder)
                        .credential(credential)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("poolManagementEndpoint cannot be null or blank");
    }

    private HttpRequest execute(SessionsREPLTool tool) {
        tool.executeCode(CODE_IN_MARKDOWN);
        ArgumentCaptor<HttpRequest> request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).execute(request.capture());
        return request.getValue();
    }
}
