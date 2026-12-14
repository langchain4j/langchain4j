package dev.langchain4j.model.openai.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class RequestExecutorEmptyBodyTest {

    static final String URL = "https://example.com/v1/chat/completions";

    private final HttpRequest httpRequest =
            HttpRequest.builder().method(HttpMethod.POST).url(URL).body("{}").build();

    private RequestExecutor<Map> executorReturning(String body) {
        HttpClient httpClient = mock(HttpClient.class);
        SuccessfulHttpResponse response =
                SuccessfulHttpResponse.builder().statusCode(200).body(body).build();
        when(httpClient.execute(httpRequest)).thenReturn(response);
        when(httpClient.executeAsync(httpRequest)).thenReturn(CompletableFuture.completedFuture(response));
        return new RequestExecutor<>(httpClient, httpRequest, Map.class);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", "\n"})
    void sync_should_throw_clear_exception_when_body_is_null_or_blank(String body) {

        assertThatThrownBy(() -> executorReturning(body).execute())
                .isExactlyInstanceOf(InternalServerException.class)
                .hasMessageContaining(URL)
                .hasMessageContaining("empty")
                .hasMessageContaining("200");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   "})
    void async_should_fail_with_clear_exception_when_body_is_null_or_blank(String body) {

        assertThat(executorReturning(body).executeRawAsync())
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableThat()
                .havingCause()
                .isExactlyInstanceOf(InternalServerException.class)
                .withMessageContaining(URL)
                .withMessageContaining("empty");
    }

    @Test
    void should_still_parse_non_empty_body() {

        assertThat(executorReturning("{\"a\": 1}").execute()).containsEntry("a", 1);
        assertThat(executorReturning("{\"a\": 1}").executeRawAsync().join().parsedResponse())
                .isEqualTo(Map.of("a", 1));
    }
}
