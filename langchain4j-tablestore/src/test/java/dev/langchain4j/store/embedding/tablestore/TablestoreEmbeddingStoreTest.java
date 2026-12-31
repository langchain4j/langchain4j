package dev.langchain4j.store.embedding.tablestore;

import static dev.langchain4j.store.embedding.tablestore.TablestoreUtils.embeddingToString;
import static dev.langchain4j.store.embedding.tablestore.TablestoreUtils.parseEmbeddingString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.alicloud.openservices.tablestore.SyncClient;
import com.alicloud.openservices.tablestore.model.search.FieldSchema;
import com.alicloud.openservices.tablestore.model.search.FieldType;
import com.alicloud.openservices.tablestore.model.search.vector.VectorMetricType;
import dev.langchain4j.data.document.Metadata;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TablestoreEmbeddingStoreTest {

    @Test
    void parse_embedding_string() {
        float[] floats = parseEmbeddingString("   [1,2,3,4,  5.678, 9.12345 ,  -0.0123] ");
        float[] expect = new float[] {1, 2, 3, 4, 5.678f, 9.12345f, -0.0123f};
        assertThat(floats).containsExactly(expect, within(0.000001f));
    }

    @Test
    void embedding_to_string() {
        float[] expect = new float[] {1, 2, 3, 4, 5.678f, 9.12345f, -0.0123f};
        String embeddingToString = embeddingToString(expect);
        assertThat(embeddingToString).isEqualTo("[1.0,2.0,3.0,4.0,5.678,9.12345,-0.0123]");
    }

    @Test
    void testj_supported_value_types() throws Exception {
        Field field = Metadata.class.getDeclaredField("SUPPORTED_VALUE_TYPES");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<Class<?>> supportedValueTypes = (Set<Class<?>>) field.get(new Metadata());
        assertThat(supportedValueTypes.size())
                .as("when Metadata#SUPPORTED_VALUE_TYPES add new types, we should modify:\n"
                        + "1. write logic: innerAdd.\n"
                        + "2. read logic: rowToMetadata")
                .isEqualTo(10);
    }

    @Test
    void parse_embedding_string_with_empty_array() {
        float[] floats = parseEmbeddingString("[]");
        assertThat(floats).isEmpty();
    }

    @Test
    void parse_embedding_string_with_single_value() {
        float[] floats = parseEmbeddingString("[1.1]");
        assertThat(floats).containsExactly(1.1f);
    }

    @Test
    void parse_embedding_string_with_invalid_format() {
        assertThatThrownBy(() -> parseEmbeddingString("[1.0, a, 1.0]")).isInstanceOf(NumberFormatException.class);
    }

    @Test
    void parse_embedding_string_null_input() {
        assertThatThrownBy(() -> parseEmbeddingString(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void embedding_to_string_empty_array() {
        float[] empty = new float[0];
        String result = embeddingToString(empty);
        assertThat(result).isEqualTo("[]");
    }

    @Test
    void embedding_to_string_null_array() {
        assertThatThrownBy(() -> embeddingToString(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testEmbeddingToStringWithEmptyArray() {
        float[] embedding = {};
        String result = embeddingToString(embedding);
        assertThat(result).isEqualTo("[]");
    }

    @Test
    void testEmbeddingToStringWithNullArray() {
        assertThatThrownBy(() -> embeddingToString(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void testParseEmbeddingStringWithEmptyArray() {
        String embeddingString = "[]";
        float[] result = parseEmbeddingString(embeddingString);
        assertThat(result).isEmpty();
    }

    @Test
    void testParseEmbeddingStringWithNullString() {
        assertThatThrownBy(() -> parseEmbeddingString(null)).isInstanceOf(IllegalArgumentException.class);
    }

    private final SyncClient client = mock(SyncClient.class);

    @Test
    void builder_should_apply_defaults() {
        TablestoreEmbeddingStore store = TablestoreEmbeddingStore.builder()
                .client(client)
                .dimension(384)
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
                .dimension(384)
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
                .dimension(768)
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
                        TablestoreEmbeddingStore.builder().dimension(384).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("client cannot be null");
    }

    @Test
    void builder_should_fail_without_vector_dimension() {
        assertThatThrownBy(() -> TablestoreEmbeddingStore.builder().client(client).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("dimension cannot be null");
    }

    @Test
    void builder_should_fail_with_a_non_positive_vector_dimension() {
        assertThatThrownBy(() -> TablestoreEmbeddingStore.builder()
                        .client(client)
                        .dimension(0)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("dimension must be greater than zero, but is: 0");
    }

    @Test
    void builder_should_fail_with_a_blank_name() {
        assertThatThrownBy(() -> TablestoreEmbeddingStore.builder()
                        .client(client)
                        .dimension(384)
                        .tableName(" ")
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("tableName cannot be null or blank");
        assertThatThrownBy(() -> TablestoreEmbeddingStore.builder()
                        .client(client)
                        .dimension(384)
                        .embeddingField("")
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("embeddingField cannot be null or blank");
    }

    @Test
    void builder_should_fail_when_a_metadata_field_has_the_name_of_the_text_field() {
        assertThatThrownBy(() -> TablestoreEmbeddingStore.builder()
                        .client(client)
                        .dimension(384)
                        .textField("text")
                        .metadataSchemaList(List.of(new FieldSchema("text", FieldType.KEYWORD)))
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("matches the system text field");
    }
}
