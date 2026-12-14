package dev.langchain4j.store.embedding.pinecone;

import static java.util.concurrent.TimeUnit.HOURS;
import static org.assertj.core.api.Assertions.assertThat;

import io.pinecone.clients.Pinecone;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.openapitools.db_control.client.model.IndexModel;
import org.openapitools.db_control.client.model.ServerlessSpecResponse;

@EnabledIfEnvironmentVariable(named = "PINECONE_API_KEY", matches = ".+")
class PineconeIndexCreationIT {

    private static final String API_KEY = System.getenv("PINECONE_API_KEY");
    private static final String INDEX_NAME_PREFIX = "lc4j-it-";

    private static Pinecone pinecone;

    // the creation time is part of the name, so that a later run can delete indexes left behind by a failed run
    private final String index = INDEX_NAME_PREFIX
            + System.currentTimeMillis()
            + "-"
            + UUID.randomUUID().toString().substring(0, 8);

    @BeforeAll
    static void deleteLeftoverIndexes() {
        pinecone = new Pinecone.Builder(API_KEY).build();
        long oneHourAgo = System.currentTimeMillis() - HOURS.toMillis(1);
        List<IndexModel> indexes = pinecone.listIndexes().getIndexes();
        if (indexes == null) {
            return;
        }
        for (IndexModel indexModel : indexes) {
            String name = indexModel.getName();
            if (name.startsWith(INDEX_NAME_PREFIX) && creationTime(name) < oneHourAgo) {
                pinecone.deleteIndex(name);
            }
        }
    }

    @AfterEach
    void deleteIndex() {
        try {
            pinecone.deleteIndex(index);
        } catch (Exception e) {
            // the index was not created, or deleting it failed: the next run deletes it
        }
    }

    @Test
    void should_create_serverless_index() {

        // given
        PineconeServerlessIndexConfig indexConfig = PineconeServerlessIndexConfig.builder()
                .dimension(3)
                .cloud("AWS")
                .region("us-east-1")
                .deletionProtection("disabled")
                .build();

        // when
        try (PineconeEmbeddingStore ignored = PineconeEmbeddingStore.builder()
                .apiKey(API_KEY)
                .index(index)
                .createIndex(indexConfig)
                .build()) {

            // then
            IndexModel indexModel = pinecone.describeIndex(index);
            assertThat(indexModel.getDimension()).isEqualTo(3);
            assertThat(indexModel.getMetric()).isEqualTo("cosine");
            assertThat(indexModel.getDeletionProtection()).isEqualTo("disabled");

            ServerlessSpecResponse serverless =
                    indexModel.getSpec().getIndexModelServerless().getServerless();
            assertThat(serverless.getCloud()).isEqualTo("aws");
            assertThat(serverless.getRegion()).isEqualTo("us-east-1");
        }
    }

    private static long creationTime(String indexName) {
        String[] parts = indexName.substring(INDEX_NAME_PREFIX.length()).split("-");
        try {
            return Long.parseLong(parts[0]);
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE; // not created by this test, keep it
        }
    }
}
