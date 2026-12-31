package dev.langchain4j.http.client.jdk;

import static dev.langchain4j.http.client.HttpMethod.POST;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.http.client.HttpRequest;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JdkHttpClientHeaderValueTest {

    private static final String SECRET = "sk-secret-123";

    @ParameterizedTest
    @ValueSource(strings = {"Authorization", "x-api-key"})
    void should_not_put_header_value_into_error_message_of_execute(String headerName) {

        // given
        JdkHttpClient client = JdkHttpClient.builder().build();
        HttpRequest request = request(headerName, "Bearer " + SECRET + "\n");

        // when / then
        assertThatThrownBy(() -> client.execute(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid value of HTTP header '" + headerName + "'")
                .hasNoCause();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Authorization", "x-api-key"})
    void should_not_put_header_value_into_error_message_of_executeAsync(String headerName) {

        // given
        JdkHttpClient client = JdkHttpClient.builder().build();
        HttpRequest request = request(headerName, "Bearer " + SECRET + "\r\n");

        // when
        CompletableFuture<?> future = client.executeAsync(request);

        // then
        assertThat(future)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingCause()
                .isInstanceOf(IllegalArgumentException.class)
                .withMessage("Invalid value of HTTP header '" + headerName + "'")
                .withNoCause();
    }

    private static HttpRequest request(String headerName, String headerValue) {
        return HttpRequest.builder()
                .method(POST)
                .url("http://localhost:1/test")
                .addHeader(headerName, headerValue)
                .body("{}")
                .build();
    }
}
