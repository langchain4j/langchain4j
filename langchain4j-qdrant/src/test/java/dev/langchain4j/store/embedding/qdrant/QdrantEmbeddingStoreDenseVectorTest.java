package dev.langchain4j.store.embedding.qdrant;

import static org.assertj.core.api.Assertions.assertThat;

import io.qdrant.client.grpc.Points.DenseVector;
import io.qdrant.client.grpc.Points.NamedVectorsOutput;
import io.qdrant.client.grpc.Points.ScoredPoint;
import io.qdrant.client.grpc.Points.VectorOutput;
import io.qdrant.client.grpc.Points.VectorsOutput;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Recent Qdrant servers return dense vectors in the {@code dense} field of {@link VectorOutput};
 * older ones in the deprecated {@code data} field.
 */
class QdrantEmbeddingStoreDenseVectorTest {

    private static VectorOutput inDenseField(Float... values) {
        return VectorOutput.newBuilder()
                .setDense(DenseVector.newBuilder().addAllData(List.of(values)))
                .build();
    }

    @SuppressWarnings("deprecation")
    private static VectorOutput inDataField(Float... values) {
        return VectorOutput.newBuilder().addAllData(List.of(values)).build();
    }

    private static ScoredPoint named(VectorOutput dense) {
        return ScoredPoint.newBuilder()
                .setVectors(VectorsOutput.newBuilder()
                        .setVectors(NamedVectorsOutput.newBuilder().putVectors("dense", dense)))
                .build();
    }

    private static ScoredPoint unnamed(VectorOutput vector) {
        return ScoredPoint.newBuilder()
                .setVectors(VectorsOutput.newBuilder().setVector(vector))
                .build();
    }

    private static QdrantEmbeddingStore hybridStore() {
        return QdrantEmbeddingStore.builder()
                .collectionName("c")
                .searchMode(SearchMode.HYBRID)
                .sparseEncoder(text -> null)
                .build();
    }

    private static QdrantEmbeddingStore vectorStore() {
        return QdrantEmbeddingStore.builder().collectionName("c").build();
    }

    @Test
    void should_read_named_dense_vector_from_dense_field() {
        QdrantEmbeddingStore store = hybridStore();
        try {
            assertThat(store.extractDenseEmbedding(named(inDenseField(0.1f, 0.2f, 0.3f)))
                            .vector())
                    .containsExactly(0.1f, 0.2f, 0.3f);
        } finally {
            store.close();
        }
    }

    @Test
    void should_read_named_dense_vector_from_deprecated_data_field() {
        QdrantEmbeddingStore store = hybridStore();
        try {
            assertThat(store.extractDenseEmbedding(named(inDataField(0.4f, 0.5f)))
                            .vector())
                    .containsExactly(0.4f, 0.5f);
        } finally {
            store.close();
        }
    }

    @Test
    void should_read_unnamed_vector_from_dense_or_deprecated_data_field() {
        QdrantEmbeddingStore store = vectorStore();
        try {
            assertThat(store.extractDenseEmbedding(unnamed(inDenseField(0.6f, 0.7f)))
                            .vector())
                    .containsExactly(0.6f, 0.7f);
            assertThat(store.extractDenseEmbedding(unnamed(inDataField(0.8f, 0.9f)))
                            .vector())
                    .containsExactly(0.8f, 0.9f);
        } finally {
            store.close();
        }
    }
}
