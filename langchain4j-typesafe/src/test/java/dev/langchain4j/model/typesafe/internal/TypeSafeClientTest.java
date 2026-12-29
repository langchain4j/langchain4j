package dev.langchain4j.model.typesafe.internal;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

class TypeSafeClientTest {

    @Test
    void decide_async_should_return_failed_future_when_custom_headers_supplier_throws() {

        // given
        MockHttpClient httpClient = new MockHttpClient();
        TypeSafeClient client = TypeSafeClient.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .baseUrl("https://api.typesafe.ai/")
                .apiPath("v1/decisions")
                .apiKey("test-key")
                .customHeaders(() -> {
                    throw new IllegalStateException("no token");
                })
                .build();

        // when-then
        assertThat(client.decideAsync(new TypeSafeRequest()))
                .failsWithin(Duration.ZERO)
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(IllegalStateException.class);
        assertThat(httpClient.requests()).isEmpty();
    }
}
