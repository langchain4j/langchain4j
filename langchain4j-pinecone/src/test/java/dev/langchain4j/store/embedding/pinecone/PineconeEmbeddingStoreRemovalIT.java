package dev.langchain4j.store.embedding.pinecone;

import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2q.AllMiniLmL6V2QuantizedEmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.EmbeddingStoreWithRemovalIT;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static dev.langchain4j.internal.Utils.randomUUID;

@EnabledIfEnvironmentVariable(named = "PINECONE_API_KEY", matches = ".+")
public class PineconeEmbeddingStoreRemovalIT extends EmbeddingStoreWithRemovalIT {

    private static final String API_KEY = System.getenv("PINECONE_API_KEY");
    private static final String INDEX = "test";
    private final String namespace = randomUUID();

    static EmbeddingModel embeddingModel = new AllMiniLmL6V2QuantizedEmbeddingModel();

    PineconeEmbeddingStore embeddingStore = PineconeEmbeddingStore.builder()
            .apiKey(API_KEY)
            .index(INDEX)
            .nameSpace(namespace)
            .createIndex(PineconeServerlessIndexConfig.builder()
                    .cloud("AWS")
                    .region("us-east-1")
                    .dimension(embeddingModel.dimension())
                    .build())
            .build();

    @AfterEach
    void afterEach() {
        PineconeNamespaceHelper.deleteNamespace(API_KEY, INDEX, namespace);
        embeddingStore.close();
    }

    @Override
    protected EmbeddingStore<TextSegment> embeddingStore() {
        return embeddingStore;
    }

    @Override
    protected EmbeddingModel embeddingModel() {
        return embeddingModel;
    }

    @Override
    protected boolean supportsRemoveAllByFilter() {
        return false;
    }
}
