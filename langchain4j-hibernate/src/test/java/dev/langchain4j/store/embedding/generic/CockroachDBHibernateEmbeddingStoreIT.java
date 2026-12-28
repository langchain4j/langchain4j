package dev.langchain4j.store.embedding.generic;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.shaded.org.apache.commons.lang3.RandomUtils.nextInt;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2q.AllMiniLmL6V2QuantizedEmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.EmbeddingStoreWithFilteringIT;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.filter.comparison.IsEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsGreaterThanOrEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsLessThan;
import dev.langchain4j.store.embedding.filter.comparison.IsNotEqualTo;
import dev.langchain4j.store.embedding.hibernate.DatabaseKind;
import dev.langchain4j.store.embedding.hibernate.HibernateEmbeddingStore;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.CockroachContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class CockroachDBHibernateEmbeddingStoreIT extends EmbeddingStoreWithFilteringIT {

    @Container
    static CockroachContainer databaseContainer = new CockroachContainer("cockroachdb/cockroach:v26.2.1")
            .withUsername("cockroachdb")
            .withPassword("cockroachdb");

    private final EmbeddingModel embeddingModel = new AllMiniLmL6V2QuantizedEmbeddingModel();

    private HibernateEmbeddingStore<?> embeddingStore;

    @Override
    protected void ensureStoreIsReady() {
        embeddingStore = HibernateEmbeddingStore.dynamicBuilder()
                .databaseKind(DatabaseKind.COCKROACHDB)
                .host(databaseContainer.getHost())
                .port(databaseContainer.getMappedPort(26257))
                .database(databaseContainer.getDatabaseName())
                .user(databaseContainer.getUsername())
                .password(databaseContainer.getPassword())
                .table("test" + nextInt(1, 1000))
                .dimension(embeddingModel.dimension())
                .createIndex(true)
                .createTable(true)
                .dropTableFirst(true)
                .build();
    }

    @AfterEach
    void clearData() {
        if (embeddingStore != null) {
            embeddingStore.close();
        }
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
    protected boolean supportsContains() {
        return true;
    }

    @Override
    @Disabled("Replaced by should_filter_by_metadata_override")
    protected void should_filter_by_metadata(
            Filter metadataFilter, List<Metadata> matchingMetadatas, List<Metadata> notMatchingMetadatas) {
        super.should_filter_by_metadata(metadataFilter, matchingMetadatas, notMatchingMetadatas);
    }

    @ParameterizedTest
    @MethodSource
    protected void should_filter_by_metadata_override(
            Filter metadataFilter, List<Metadata> matchingMetadatas, List<Metadata> notMatchingMetadatas) {
        super.should_filter_by_metadata(metadataFilter, matchingMetadatas, notMatchingMetadatas);
    }

    protected static Stream<Arguments> should_filter_by_metadata_override() {
        return EmbeddingStoreWithFilteringIT.should_filter_by_metadata()
                // CockroachDB seems to lose a bit of precision when converting floats, so matching close values is
                // inexact
                .filter(arguments -> !(arguments.get()[0] instanceof IsEqualTo isEqualTo
                                && isEqualTo.comparisonValue() instanceof Float)
                        && !(arguments.get()[0] instanceof IsGreaterThanOrEqualTo isGreaterThanOrEqualTo
                                && isGreaterThanOrEqualTo.comparisonValue() instanceof Float)
                        && !(arguments.get()[0] instanceof IsLessThan isLessThan
                                && isLessThan.comparisonValue() instanceof Float));
    }

    @Override
    @Disabled("Replaced by should_filter_by_metadata_not_override")
    protected void should_filter_by_metadata_not(
            final Filter metadataFilter,
            final List<Metadata> matchingMetadatas,
            final List<Metadata> notMatchingMetadatas) {
        super.should_filter_by_metadata_not(metadataFilter, matchingMetadatas, notMatchingMetadatas);
    }

    @ParameterizedTest
    @MethodSource
    protected void should_filter_by_metadata_not_override(
            Filter metadataFilter, List<Metadata> matchingMetadatas, List<Metadata> notMatchingMetadatas) {
        super.should_filter_by_metadata_not(metadataFilter, matchingMetadatas, notMatchingMetadatas);
    }

    protected static Stream<Arguments> should_filter_by_metadata_not_override() {
        return EmbeddingStoreWithFilteringIT.should_filter_by_metadata_not()
                // CockroachDB seems to lose a bit of precision when converting floats, so matching close values is
                // inexact
                .filter(arguments -> !(arguments.get()[0] instanceof IsNotEqualTo isNotEqualTo)
                        || !(isNotEqualTo.comparisonValue() instanceof Float));
    }

    @Test
    void should_reject_metadata_keys_with_json_path_characters() {
        JsonPathMetadataKeys.assertKeysWithJsonPathCharactersAreRejected(embeddingStore(), embeddingModel());
    }

    @Test
    void should_filter_by_metadata_when_the_database_kind_is_inferred_from_the_jdbc_url() {
        // CockroachDB uses the "jdbc:postgresql://" URL prefix, so the URL alone looks like PostgreSQL
        String table = "test_url" + nextInt(1, 1000);
        HibernateEmbeddingStore<?> withDatabaseKind = HibernateEmbeddingStore.dynamicBuilder()
                .databaseKind(DatabaseKind.COCKROACHDB)
                .host(databaseContainer.getHost())
                .port(databaseContainer.getMappedPort(26257))
                .database(databaseContainer.getDatabaseName())
                .user(databaseContainer.getUsername())
                .password(databaseContainer.getPassword())
                .table(table)
                .dimension(embeddingModel.dimension())
                .createTable(true)
                .dropTableFirst(true)
                .build();
        HibernateEmbeddingStore<?> withJdbcUrlOnly = HibernateEmbeddingStore.dynamicBuilder()
                .jdbcUrl(databaseContainer.getJdbcUrl())
                .user(databaseContainer.getUsername())
                .password(databaseContainer.getPassword())
                .table(table)
                .dimension(embeddingModel.dimension())
                .createTable(false)
                .build();
        try {
            TextSegment segment = TextSegment.from("hello", Metadata.from("name", "a"));
            Embedding embedding = embeddingModel.embed(segment).content();
            withDatabaseKind.add(embedding, segment);

            EmbeddingSearchResult<TextSegment> result = withJdbcUrlOnly.search(EmbeddingSearchRequest.builder()
                    .queryEmbedding(embedding)
                    .filter(metadataKey("name").isEqualTo("a"))
                    .maxResults(10)
                    .build());

            assertThat(result.matches()).hasSize(1);
        } finally {
            withJdbcUrlOnly.close();
            withDatabaseKind.close();
        }
    }
}
