package dev.langchain4j.model.bedrock;

import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import java.net.URI;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;

class BedrockTitanEmbeddingModelAsyncIT {

    @Test
    void reuses_the_async_client_with_the_configured_region_and_credentials() throws Exception {
        var credentials = AwsBasicCredentials.create("test", "test");
        var model = BedrockTitanEmbeddingModel.builder()
                .model("amazon.titan-embed-text-v2:0")
                .region(Region.EU_WEST_1)
                .credentialsProvider(StaticCredentialsProvider.create(credentials))
                .build();

        try (var client = model.getAsyncClient()) {
            assertThat(model.getAsyncClient()).isSameAs(client);
            var config = client.serviceClientConfiguration();
            assertThat(config.region()).isEqualTo(Region.EU_WEST_1);
            assertThat(config.credentialsProvider().resolveIdentity().get(5, SECONDS))
                    .isEqualTo(credentials);
        }
    }

    @Test
    void retrieves_with_the_async_sdk_and_an_in_memory_store_without_offloading() throws Exception {
        var received = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var server = new WireMockServer(options().bindAddress("127.0.0.1").dynamicPort());
        server.start();
        try (var client = BedrockRuntimeAsyncClient.builder()
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .endpointOverride(URI.create("http://127.0.0.1:" + server.port()))
                .build()) {
            // Hold the HTTP response until retrieveAsync has returned to the caller.
            server.addMockServiceRequestListener((request, response) -> {
                received.complete(null);
                release.orTimeout(20, SECONDS).join();
            });
            server.stubFor(post(urlPathMatching("/model/.+/invoke"))
                    .withRequestBody(equalToJson("""
                            {"inputText":"Capital of France"}
                            """))
                    .willReturn(okJson("""
                            {"embedding":[0.0,1.0],"inputTextTokenCount":3}
                            """)));
            var model = BedrockTitanEmbeddingModel.builder()
                    .model("amazon.titan-embed-text-v2:0")
                    .asyncClient(client)
                    .build();
            var store = new InMemoryEmbeddingStore<TextSegment>();
            store.add(Embedding.from(new float[] {1, 0}), TextSegment.from("unrelated"));
            var match = TextSegment.from("Paris is the capital of France");
            store.add(Embedding.from(new float[] {0, 1}), match);
            var retriever = EmbeddingStoreContentRetriever.builder()
                    .embeddingModel(model)
                    .embeddingStore(store)
                    .maxResults(1)
                    .build();

            var result = retriever.retrieveAsync(Query.from("Capital of France"));

            received.get(15, SECONDS);
            assertThat(result).isNotDone();
            release.complete(null);
            assertThat(result.get(15, SECONDS)).extracting(Content::textSegment).containsExactly(match);
        } finally {
            release.complete(null);
            server.stop();
        }
    }
}
