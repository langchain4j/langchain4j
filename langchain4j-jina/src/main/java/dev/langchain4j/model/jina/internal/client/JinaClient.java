package dev.langchain4j.model.jina.internal.client;

import static dev.langchain4j.http.client.HttpMethod.POST;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Utils.ensureTrailingForwardSlash;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.model.jina.internal.client.JinaJsonUtils.fromJson;
import static dev.langchain4j.model.jina.internal.client.JinaJsonUtils.toJson;

import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpClientBuilderLoader;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.log.LoggingHttpClient;
import dev.langchain4j.model.jina.internal.api.JinaDecisionRequest;
import dev.langchain4j.model.jina.internal.api.JinaDecisionResponse;
import dev.langchain4j.model.jina.internal.api.JinaEmbeddingRequest;
import dev.langchain4j.model.jina.internal.api.JinaEmbeddingResponse;
import dev.langchain4j.model.jina.internal.api.JinaMultimodalEmbeddingRequest;
import dev.langchain4j.model.jina.internal.api.JinaRerankingRequest;
import dev.langchain4j.model.jina.internal.api.JinaRerankingResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.slf4j.Logger;

public class JinaClient {

    private final HttpClient httpClient;
    private final String baseUrl;
    private final String authorizationHeader;
    private final Supplier<Map<String, String>> customHeadersSupplier;

    JinaClient(JinaClientBuilder builder) {
        HttpClientBuilder httpClientBuilder =
                getOrDefault(builder.httpClientBuilder, HttpClientBuilderLoader::loadHttpClientBuilder);

        HttpClient httpClient = httpClientBuilder
                .connectTimeout(builder.timeout)
                .readTimeout(builder.timeout)
                .build();

        if (builder.logRequests || builder.logResponses) {
            this.httpClient =
                    new LoggingHttpClient(httpClient, builder.logRequests, builder.logResponses, builder.logger);
        } else {
            this.httpClient = httpClient;
        }

        this.baseUrl = ensureTrailingForwardSlash(builder.baseUrl);
        this.authorizationHeader = "Bearer " + ensureNotBlank(builder.apiKey, "apiKey");
        this.customHeadersSupplier = getOrDefault(builder.customHeadersSupplier, () -> Map::of);
    }

    public static JinaClientBuilder builder() {
        return new JinaClientBuilder();
    }

    public JinaEmbeddingResponse embed(JinaEmbeddingRequest request) {
        return post("v1/embeddings", request, JinaEmbeddingResponse.class);
    }

    public JinaEmbeddingResponse embedMultimodal(JinaMultimodalEmbeddingRequest request) {
        return post("v1/embeddings", request, JinaEmbeddingResponse.class);
    }

    public JinaRerankingResponse rerank(JinaRerankingRequest request) {
        return post("rerank", request, JinaRerankingResponse.class);
    }

    public JinaDecisionResponse decide(JinaDecisionRequest request) {
        return parseDecisionResponse(httpClient.execute(toHttpRequest("decisions", request)));
    }

    public CompletableFuture<JinaDecisionResponse> decideAsync(JinaDecisionRequest request) {
        CompletableFuture<SuccessfulHttpResponse> httpFuture =
                httpClient.executeAsync(toHttpRequest("decisions", request));
        CompletableFuture<JinaDecisionResponse> result = httpFuture.thenApply(JinaClient::parseDecisionResponse);
        propagateCancellation(result, httpFuture);
        return result;
    }

    private static JinaDecisionResponse parseDecisionResponse(SuccessfulHttpResponse httpResponse) {
        JinaDecisionResponse response = fromJson(httpResponse.body(), JinaDecisionResponse.class);
        if (response != null) {
            response.rawHttpResponse = httpResponse;
        }
        return response;
    }

    private <T> T post(String path, Object request, Class<T> responseType) {
        SuccessfulHttpResponse response = httpClient.execute(toHttpRequest(path, request));
        return fromJson(response.body(), responseType);
    }

    private HttpRequest toHttpRequest(String path, Object request) {
        HttpRequest.Builder builder = HttpRequest.builder()
                .method(POST)
                .url(baseUrl + path)
                .addHeader("Content-Type", "application/json")
                .addHeader("Authorization", authorizationHeader)
                .body(toJson(request));
        Map<String, String> customHeaders = customHeadersSupplier.get();
        if (customHeaders != null) {
            customHeaders.forEach(builder::addHeader);
        }
        return builder.build();
    }

    public static class JinaClientBuilder {
        private String baseUrl;
        private String apiKey;
        private Duration timeout;
        private boolean logRequests;
        private boolean logResponses;
        private Logger logger;
        private HttpClientBuilder httpClientBuilder;
        private Supplier<Map<String, String>> customHeadersSupplier;

        JinaClientBuilder() {}

        public JinaClientBuilder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        public JinaClientBuilder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public JinaClientBuilder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public JinaClientBuilder logRequests(boolean logRequests) {
            this.logRequests = logRequests;
            return this;
        }

        public JinaClientBuilder logResponses(boolean logResponses) {
            this.logResponses = logResponses;
            return this;
        }

        public JinaClientBuilder logger(Logger logger) {
            this.logger = logger;
            return this;
        }

        public JinaClientBuilder httpClientBuilder(HttpClientBuilder httpClientBuilder) {
            this.httpClientBuilder = httpClientBuilder;
            return this;
        }

        public JinaClientBuilder customHeaders(Supplier<Map<String, String>> customHeadersSupplier) {
            this.customHeadersSupplier = customHeadersSupplier;
            return this;
        }

        public JinaClient build() {
            return new JinaClient(this);
        }

        public String toString() {
            return "JinaClient.JinaClientBuilder(baseUrl=" + this.baseUrl + ", apiKey="
                    + (this.apiKey == null ? null : "********") + ", timeout=" + this.timeout + ", logRequests="
                    + this.logRequests + ", logResponses=" + this.logResponses + ")";
        }
    }
}
