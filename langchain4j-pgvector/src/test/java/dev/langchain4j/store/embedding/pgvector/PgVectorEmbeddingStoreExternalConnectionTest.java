package dev.langchain4j.store.embedding.pgvector;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;

class PgVectorEmbeddingStoreExternalConnectionTest {

    private static final String CREATE_EXTENSION = "CREATE EXTENSION IF NOT EXISTS vector";
    private static final Embedding EMBEDDING = Embedding.from(new float[] {1.0f, 2.0f});

    private final Connection connection = mock(Connection.class);
    private final Statement statement = mock(Statement.class);
    private final PreparedStatement preparedStatement = mock(PreparedStatement.class);
    private final ResultSet resultSet = mock(ResultSet.class);

    @BeforeEach
    void setUp() throws SQLException {
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        when(connection.createArrayOf(anyString(), any())).thenReturn(mock(Array.class));
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        // PGvector.addVectorType() unwraps the connection to register the vector type.
        when(connection.unwrap(PGConnection.class)).thenReturn(mock(PGConnection.class));
    }

    private PgVectorEmbeddingStore.DatasourceBuilder builder() {
        return PgVectorEmbeddingStore.datasourceBuilder()
                .connection(connection)
                .table("embeddings")
                .createTable(false);
    }

    @Test
    void should_not_close_connection_when_initializing_the_table() throws SQLException {
        builder().createTable(true).dropTableFirst(true).dimension(2).build();

        verify(statement).executeUpdate(CREATE_EXTENSION);
        verify(statement).executeUpdate("DROP TABLE IF EXISTS embeddings");
        verify(statement, times(2)).close();
        verify(connection, never()).close();
    }

    @Test
    void should_not_close_connection_when_adding_embeddings() throws SQLException {
        PgVectorEmbeddingStore store = builder().build();

        store.add(EMBEDDING);
        store.addAll(singletonList(EMBEDDING), singletonList(TextSegment.from("text")));

        verify(preparedStatement, times(2)).executeBatch();
        verify(preparedStatement, times(2)).close();
        verify(connection, never()).close();
    }

    @Test
    void should_not_close_connection_when_searching() throws SQLException {
        PgVectorEmbeddingStore store = builder().build();

        store.search(EmbeddingSearchRequest.builder().queryEmbedding(EMBEDDING).build());

        verify(resultSet).close();
        verify(preparedStatement).close();
        verify(connection, never()).close();
    }

    @Test
    void should_not_close_connection_when_doing_a_hybrid_search() throws SQLException {
        PgVectorEmbeddingStore store =
                builder().searchMode(PgVectorEmbeddingStore.SearchMode.HYBRID).build();

        store.search(EmbeddingSearchRequest.builder()
                .queryEmbedding(EMBEDDING)
                .query("text")
                .build());

        verify(resultSet).close();
        verify(preparedStatement).close();
        verify(connection, never()).close();
    }

    @Test
    void should_not_close_connection_when_removing_embeddings() throws SQLException {
        PgVectorEmbeddingStore store = builder().build();

        store.remove("00000000-0000-0000-0000-000000000001");
        store.removeAll(metadataKey("key").isEqualTo("value"));
        store.removeAll();

        verify(preparedStatement, times(2)).executeUpdate();
        verify(statement).executeUpdate("TRUNCATE TABLE embeddings");
        verify(connection, never()).close();
    }

    @Test
    void should_not_close_connection_when_an_operation_fails() throws SQLException {
        SQLException failure = new SQLException("relation does not exist");
        when(preparedStatement.executeUpdate()).thenThrow(failure);
        PgVectorEmbeddingStore store = builder().build();

        assertThatThrownBy(() -> store.remove("00000000-0000-0000-0000-000000000001"))
                .hasCause(failure);

        verify(preparedStatement).close();
        verify(connection, never()).close();
    }

    @Test
    void should_not_close_connection_when_creating_the_vector_extension_fails() throws SQLException {
        SQLException failure = new SQLException("permission denied to create extension \"vector\"");
        when(statement.executeUpdate(CREATE_EXTENSION)).thenThrow(failure);
        PgVectorEmbeddingStore store = builder().build();

        assertThatThrownBy(store::getConnection).isSameAs(failure);
        assertThatThrownBy(store::removeAll).hasCause(failure);

        verify(connection, never()).close();
    }

    @Test
    void should_not_close_connection_when_registering_the_vector_type_fails() throws SQLException {
        SQLException failure = new SQLException("cannot unwrap to PGConnection");
        when(connection.unwrap(PGConnection.class)).thenThrow(failure);
        PgVectorEmbeddingStore store = builder().build();

        // the original exception is expected, not a reflection wrapper
        assertThatThrownBy(store::getConnection).isSameAs(failure);

        verify(connection, never()).close();
    }

    @Test
    void should_not_create_the_vector_extension_when_skipped() throws SQLException {
        PgVectorEmbeddingStore store = builder().skipCreateVectorExtension(true).build();

        store.getConnection().close();

        verify(statement, never()).executeUpdate(CREATE_EXTENSION);
        verify(connection).unwrap(PGConnection.class);
        verify(connection, never()).close();
    }

    @Test
    void should_never_commit_or_roll_back_the_connection() throws SQLException {
        PgVectorEmbeddingStore store = builder().createTable(true).dimension(2).build();

        store.add(EMBEDDING);
        store.removeAll();

        verify(connection, never()).commit();
        verify(connection, never()).rollback();
        verify(connection, never()).setAutoCommit(false);
    }

    @Test
    void should_fail_when_neither_datasource_nor_connection_is_set() {
        assertThatThrownBy(() -> PgVectorEmbeddingStore.datasourceBuilder()
                        .table("embeddings")
                        .createTable(false)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("datasource cannot be null");
    }

    @Test
    void should_fail_when_both_datasource_and_connection_are_set() {
        assertThatThrownBy(() -> builder().datasource(mock(DataSource.class)).build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("Only one of datasource or connection can be set");
    }

    @Test
    void should_still_close_connections_obtained_from_a_datasource() throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        PgVectorEmbeddingStore store = PgVectorEmbeddingStore.datasourceBuilder()
                .datasource(dataSource)
                .table("embeddings")
                .createTable(false)
                .build();

        assertThat(store.getConnection()).isSameAs(connection);
        store.add(EMBEDDING);
        store.search(EmbeddingSearchRequest.builder().queryEmbedding(EMBEDDING).build());
        store.removeAll();

        verify(connection, times(3)).close();
    }
}
