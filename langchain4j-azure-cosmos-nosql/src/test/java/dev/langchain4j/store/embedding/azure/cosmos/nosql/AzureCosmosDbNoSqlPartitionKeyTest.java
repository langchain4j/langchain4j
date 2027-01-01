package dev.langchain4j.store.embedding.azure.cosmos.nosql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.azure.cosmos.CosmosAsyncContainer;
import com.azure.cosmos.models.CosmosItemOperation;
import com.azure.cosmos.models.PartitionKey;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/**
 * Verifies the partition key that {@link AbstractAzureCosmosDBNoSqlEmbeddingStore#addAll(List, List, List)}
 * attaches to each document. The container is mocked, so no Azure credentials are required.
 */
class AzureCosmosDbNoSqlPartitionKeyTest {

    private AbstractAzureCosmosDBNoSqlEmbeddingStore store;
    private CosmosAsyncContainer container;
    private final List<CosmosItemOperation> sentOperations = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        store = new AbstractAzureCosmosDBNoSqlEmbeddingStore();
        setField("searchQueryType", AzureCosmosDBSearchQueryType.VECTOR);

        container = mock(CosmosAsyncContainer.class);
        when(container.executeBulkOperations(any())).thenAnswer(invocation -> {
            Flux<CosmosItemOperation> operations = invocation.getArgument(0);
            sentOperations.addAll(operations.collectList().block());
            return Flux.empty();
        });
        setField("container", container);
    }

    @Test
    void should_use_id_as_partition_key() throws Exception {
        setField("partitionKeyPath", "/id");

        store.addAll(List.of("id-1"), List.of(embedding()), List.of(TextSegment.from("text")));

        assertThat(sentOperations)
                .extracting(CosmosItemOperation::getPartitionKeyValue)
                .containsExactly(new PartitionKey("id-1"));
    }

    @Test
    void should_use_metadata_value_as_partition_key() throws Exception {
        setField("partitionKeyPath", "/metadata/tenant");

        store.addAll(
                List.of("id-1", "id-2"),
                List.of(embedding(), embedding()),
                List.of(
                        TextSegment.from("first", Metadata.from("tenant", "acme")),
                        TextSegment.from("second", Metadata.from("tenant", "globex"))));

        assertThat(sentOperations)
                .extracting(CosmosItemOperation::getPartitionKeyValue)
                .containsExactly(new PartitionKey("acme"), new PartitionKey("globex"));
    }

    @Test
    void should_use_metadata_value_as_partition_key_when_adding_a_single_segment() throws Exception {
        setField("partitionKeyPath", "/metadata/tenant");

        store.add(embedding(), TextSegment.from("text", Metadata.from("tenant", "acme")));

        assertThat(sentOperations)
                .extracting(CosmosItemOperation::getPartitionKeyValue)
                .containsExactly(new PartitionKey("acme"));
    }

    @Test
    void should_fail_when_segment_has_no_value_for_the_metadata_partition_key() throws Exception {
        setField("partitionKeyPath", "/metadata/tenant");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> store.addAll(
                        List.of("id-1"),
                        List.of(embedding()),
                        List.of(TextSegment.from("text", Metadata.from("other", "value")))))
                .withMessage("Partition key 'tenant' not found in document metadata.");

        verify(container, never()).executeBulkOperations(any());
    }

    @Test
    void should_fail_when_metadata_partition_key_is_used_without_segments() throws Exception {
        setField("partitionKeyPath", "/metadata/tenant");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> store.addAll(List.of("id-1"), List.of(embedding()), null))
                .withMessage("Partition key 'tenant' not found in document metadata.");

        verify(container, never()).executeBulkOperations(any());
    }

    private static Embedding embedding() {
        return Embedding.from(new float[] {1.0f, 2.0f, 3.0f});
    }

    private void setField(String name, Object value) throws Exception {
        Field field = AbstractAzureCosmosDBNoSqlEmbeddingStore.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(store, value);
    }
}
