package dev.langchain4j.store.embedding.pinecone;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.pinecone.clients.Pinecone;
import org.junit.jupiter.api.Test;
import org.openapitools.db_control.client.model.PodSpecMetadataConfig;

class PineconeIndexConfigTest {

    @Test
    void serverless_index_should_be_created_with_lower_case_cloud_and_deletion_protection_enabled_by_default() {

        // given
        Pinecone pinecone = mock(Pinecone.class);
        PineconeIndexConfig config = PineconeServerlessIndexConfig.builder()
                .dimension(384)
                .cloud("AWS")
                .region("us-east-1")
                .build();

        // when
        config.createIndex(pinecone, "test-index");

        // then
        verify(pinecone).createServerlessIndex("test-index", "cosine", 384, "aws", "us-east-1", "enabled", null);
    }

    @Test
    void serverless_index_should_be_created_with_custom_deletion_protection() {

        // given
        Pinecone pinecone = mock(Pinecone.class);
        PineconeIndexConfig config = PineconeServerlessIndexConfig.builder()
                .dimension(384)
                .cloud("aws")
                .region("us-east-1")
                .deletionProtection("disabled")
                .build();

        // when
        config.createIndex(pinecone, "test-index");

        // then
        verify(pinecone).createServerlessIndex("test-index", "cosine", 384, "aws", "us-east-1", "disabled", null);
    }

    @Test
    void pod_index_should_be_created_with_cosine_metric() {

        // given
        Pinecone pinecone = mock(Pinecone.class);
        PineconeIndexConfig config = PineconePodIndexConfig.builder()
                .dimension(384)
                .environment("us-east-1-aws")
                .podType("p1.x1")
                .build();

        // when
        config.createIndex(pinecone, "test-index");

        // then
        verify(pinecone).createPodsIndex("test-index", 384, "us-east-1-aws", "p1.x1", "cosine", (PodSpecMetadataConfig) null);
    }
}
