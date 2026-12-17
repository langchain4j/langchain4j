package dev.langchain4j.data.document.loader.oracle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.internal.Json;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.Blob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OracleDocumentLoaderMetadataTest {

    @Test
    void should_use_working_directory_for_bare_filename() throws Exception {
        Metadata metadata = loadMetadata(Path.of("pom.xml"));

        assertThat(metadata.getString(Document.FILE_NAME)).isEqualTo("pom.xml");
        assertThat(metadata.getString(Document.ABSOLUTE_DIRECTORY_PATH))
                .isEqualTo(Path.of("").toAbsolutePath().toString());
    }

    @Test
    void should_resolve_relative_directory_to_absolute_path() throws Exception {
        Path directory = Path.of("src/test/resources/example-files");
        Metadata metadata = loadMetadata(directory.resolve("story-about-happy-carrot.txt"));

        assertThat(metadata.getString(Document.ABSOLUTE_DIRECTORY_PATH))
                .isEqualTo(directory.toAbsolutePath().toString());
    }

    @Test
    void should_preserve_absolute_directory(@TempDir Path directory) throws Exception {
        Path file = Files.writeString(directory.resolve("note.txt"), "Hello");
        Metadata metadata = loadMetadata(file);

        assertThat(metadata.getString(Document.FILE_NAME)).isEqualTo("note.txt");
        assertThat(metadata.getString(Document.ABSOLUTE_DIRECTORY_PATH)).isEqualTo(directory.toString());
    }

    @Test
    void should_reject_missing_file(@TempDir Path directory) {
        assertThatThrownBy(() -> loadMetadata(directory.resolve("missing.txt")))
                .isInstanceOf(NoSuchFileException.class);
    }

    private static Metadata loadMetadata(Path file) throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(connection.createBlob()).thenReturn(mock(Blob.class));
        when(statement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("text")).thenReturn("Hello");
        when(resultSet.getString("metadata")).thenReturn("<html></html>");

        OracleDocumentLoader loader = new OracleDocumentLoader(connection);
        String preference = Json.toJson(Map.of("file", file.toString()));
        return loader.loadDocuments(preference).get(0).metadata();
    }
}
