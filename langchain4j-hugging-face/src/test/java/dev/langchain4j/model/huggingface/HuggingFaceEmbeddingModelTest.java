package dev.langchain4j.model.huggingface;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import dev.langchain4j.model.output.Response;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class HuggingFaceEmbeddingModelTest {

    @Test
    void should_build_with_custom_base_url_missing_trailing_slash() {
        // A custom base URL with a path but no trailing slash (e.g. the inference router URL
        // copied without the final '/') is rejected by Retrofit with "baseUrl must end in /",
        // so the client must normalize it.
        assertThatNoException()
                .isThrownBy(() -> HuggingFaceEmbeddingModel.builder()
                        .accessToken("hf_test_token")
                        .modelId("sentence-transformers/all-MiniLM-L6-v2")
                        .baseUrl("https://router.huggingface.co/hf-inference")
                        .build());
    }

    @Test
    void should_build_with_default_base_url() {
        assertThatNoException()
                .isThrownBy(() -> HuggingFaceEmbeddingModel.builder()
                        .accessToken("hf_test_token")
                        .modelId("sentence-transformers/all-MiniLM-L6-v2")
                        .build());
    }

    @Test
    void should_return_empty_embeddings_without_http_call_when_input_list_is_empty() {
        // given
        AtomicInteger httpCalls = new AtomicInteger();
        HuggingFaceEmbeddingModel model = HuggingFaceEmbeddingModel.builder()
                .httpClientBuilder(countingHttpClientBuilder(httpCalls))
                .accessToken("hf_test_token")
                .modelId("sentence-transformers/all-MiniLM-L6-v2")
                .build();

        // when
        Response<List<Embedding>> response = model.embedAll(List.of());

        // then
        assertThat(response.content()).isEmpty();
        assertThat(httpCalls.get()).isZero();
    }

    @Test
    void should_return_empty_embeddings_without_http_call_when_input_list_is_null() {
        // given
        AtomicInteger httpCalls = new AtomicInteger();
        HuggingFaceEmbeddingModel model = HuggingFaceEmbeddingModel.builder()
                .httpClientBuilder(countingHttpClientBuilder(httpCalls))
                .accessToken("hf_test_token")
                .modelId("sentence-transformers/all-MiniLM-L6-v2")
                .build();

        // when
        Response<List<Embedding>> response = model.embedAll(null);

        // then
        assertThat(response.content()).isEmpty();
        assertThat(httpCalls.get()).isZero();
    }

    private static HttpClientBuilder countingHttpClientBuilder(AtomicInteger httpCalls) {
        return new HttpClientBuilder() {
            private Duration connectTimeout;
            private Duration readTimeout;

            @Override
            public Duration connectTimeout() {
                return connectTimeout;
            }

            @Override
            public HttpClientBuilder connectTimeout(Duration timeout) {
                this.connectTimeout = timeout;
                return this;
            }

            @Override
            public Duration readTimeout() {
                return readTimeout;
            }

            @Override
            public HttpClientBuilder readTimeout(Duration timeout) {
                this.readTimeout = timeout;
                return this;
            }

            @Override
            public HttpClient build() {
                return new HttpClient() {
                    @Override
                    public SuccessfulHttpResponse execute(HttpRequest request) {
                        httpCalls.incrementAndGet();
                        throw new AssertionError("Should not execute HTTP request for empty input");
                    }

                    @Override
                    public void execute(
                            HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
                        httpCalls.incrementAndGet();
                        throw new AssertionError("Should not execute HTTP request for empty input");
                    }
                };
            }
        };
    }
}
