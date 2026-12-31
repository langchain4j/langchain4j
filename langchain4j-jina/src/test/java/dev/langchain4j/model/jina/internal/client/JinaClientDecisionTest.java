package dev.langchain4j.model.jina.internal.client;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.model.jina.internal.api.JinaDecisionRequest;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

class JinaClientDecisionTest {

    @Test
    void decide_async_should_return_failed_future_when_custom_headers_supplier_throws() {

        // given
        MockHttpClient httpClient = new MockHttpClient();
        JinaClient client = JinaClient.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .baseUrl("https://api.jina.ai/v1/")
                .apiKey("test-key")
                .timeout(Duration.ofSeconds(60))
                .customHeaders(() -> {
                    throw new IllegalStateException("no token");
                })
                .build();

        // when-then
        assertThat(client.decideAsync(new JinaDecisionRequest()))
                .failsWithin(Duration.ZERO)
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(IllegalStateException.class);
        assertThat(httpClient.requests()).isEmpty();
    }

    @Test
    void should_send_custom_headers_on_decision_requests_only_when_set() {

        // given
        MockHttpClient httpClient = new MockHttpClient();
        JinaClient client = JinaClient.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .baseUrl("https://api.jina.ai/v1/")
                .apiKey("test-key")
                .timeout(Duration.ofSeconds(60))
                .customHeaders(() -> Map.of("X-Custom", "value"))
                .build();

        // when
        client.decideAsync(new JinaDecisionRequest());

        // then
        assertThat(httpClient.request().headers().get("X-Custom")).containsExactly("value");
    }
}
