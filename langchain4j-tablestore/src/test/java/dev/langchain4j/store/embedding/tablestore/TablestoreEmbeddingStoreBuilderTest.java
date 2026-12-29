package dev.langchain4j.store.embedding.tablestore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.alicloud.openservices.tablestore.SyncClient;
import com.alicloud.openservices.tablestore.model.search.FieldSchema;
import com.alicloud.openservices.tablestore.model.search.FieldType;
import com.alicloud.openservices.tablestore.model.search.vector.VectorMetricType;
import java.util.List;
import org.junit.jupiter.api.Test;

class TablestoreEmbeddingStoreBuilderTest {

    private final SyncClient client = mock(SyncClient.class);

    @Test
    void builder_should_apply_defaults() {
        TablestoreEmbeddingStore store = TablestoreEmbeddingStore.builder()
                .client(client)
                .vectorDimension(384)
                .build();

        assertThat(store.getClient()).isSameAs(client);
        assertThat(store.getTableName()).isEqualTo("langchain4j_embedding_store_ots_v1");
        assertThat(store.getSearchIndexName()).isEqualTo("langchain4j_embedding_ots_index_v1");
        assertThat(store.getPkName()).isEqualTo("id");
        assertThat(store.getTextField()).isEqualTo("default_content");
        assertThat(store.getEmbeddingField()).isEqualTo("default_embedding");
        assertThat(store.getVectorDimension()).isEqualTo(384);
        assertThat(store.getVectorMetricType()).isEqualTo(VectorMetricType.COSINE);
        assertThat(store.getMetadataSchemaList())
                .extracting(FieldSchema::getFieldName)
                .containsExactly("default_content", "default_embedding");
    }

    @Test
    void builder_should_give_the_same_defaults_as_the_constructor() {
        TablestoreEmbeddingStore built = TablestoreEmbeddingStore.builder()
                .client(client)
                .vectorDimension(384)
                .build();
        TablestoreEmbeddingStore constructed = new TablestoreEmbeddingStore(client, 384);

        assertThat(built.getTableName()).isEqualTo(constructed.getTableName());
        assertThat(built.getSearchIndexName()).isEqualTo(constructed.getSearchIndexName());
        assertThat(built.getPkName()).isEqualTo(constructed.getPkName());
        assertThat(built.getTextField()).isEqualTo(constructed.getTextField());
        assertThat(built.getEmbeddingField()).isEqualTo(constructed.getEmbeddingField());
        assertThat(built.getVectorMetricType()).isEqualTo(constructed.getVectorMetricType());
        assertThat(built.getMetadataSchemaList())
                .extracting(FieldSchema::getFieldName)
                .isEqualTo(constructed.getMetadataSchemaList().stream()
                        .map(FieldSchema::getFieldName)
                        .toList());
    }

    @Test
    void builder_should_apply_explicit_values() {
        TablestoreEmbeddingStore store = TablestoreEmbeddingStore.builder()
                .client(client)
                .tableName("table")
                .searchIndexName("index")
                .pkName("pk")
                .textField("text")
                .embeddingField("vector")
                .vectorDimension(768)
                .vectorMetricType(VectorMetricType.DOT_PRODUCT)
                .metadataSchemaList(List.of(new FieldSchema("author", FieldType.KEYWORD)))
                .build();

        assertThat(store.getTableName()).isEqualTo("table");
        assertThat(store.getSearchIndexName()).isEqualTo("index");
        assertThat(store.getPkName()).isEqualTo("pk");
        assertThat(store.getTextField()).isEqualTo("text");
        assertThat(store.getEmbeddingField()).isEqualTo("vector");
        assertThat(store.getVectorDimension()).isEqualTo(768);
        assertThat(store.getVectorMetricType()).isEqualTo(VectorMetricType.DOT_PRODUCT);
        assertThat(store.getMetadataSchemaList())
                .extracting(FieldSchema::getFieldName)
                .containsExactly("text", "vector", "author");
    }

    @Test
    void builder_should_fail_without_client() {
        assertThatThrownBy(() ->
                        TablestoreEmbeddingStore.builder().vectorDimension(384).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("client cannot be null");
    }

    @Test
    void builder_should_fail_without_vector_dimension() {
        assertThatThrownBy(() -> TablestoreEmbeddingStore.builder().client(client).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("vectorDimension cannot be null");
    }
}
