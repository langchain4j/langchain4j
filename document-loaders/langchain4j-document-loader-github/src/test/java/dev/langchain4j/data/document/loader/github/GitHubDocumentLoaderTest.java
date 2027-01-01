package dev.langchain4j.data.document.loader.github;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentParser;
import dev.langchain4j.data.document.parser.TextDocumentParser;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.kohsuke.github.GHContent;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GitHub;
import org.mockito.Mockito;

class GitHubDocumentLoaderTest {

    @Test
    void loadDocument_wraps_io_error_with_file_url_in_message() throws IOException {
        String htmlUrl = "https://github.com/owner/repo/blob/main/README.md";

        GHContent content = Mockito.mock(GHContent.class);
        when(content.isFile()).thenReturn(true);
        when(content.read()).thenThrow(new IOException("boom"));
        when(content.getHtmlUrl()).thenReturn(htmlUrl);

        GHRepository repository = Mockito.mock(GHRepository.class);
        when(repository.getFileContent("README.md", "main")).thenReturn(content);

        GitHub gitHub = Mockito.mock(GitHub.class);
        when(gitHub.getRepository("owner/repo")).thenReturn(repository);

        GitHubDocumentLoader loader = new GitHubDocumentLoader(gitHub);
        DocumentParser parser = new TextDocumentParser();

        assertThatThrownBy(() -> loader.loadDocument("owner", "repo", "main", "README.md", parser))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining(htmlUrl)
                .hasMessageNotContaining("{}");
    }

    @Test
    void loadDocuments_skips_blank_file_without_retrying_or_failing() throws IOException {
        GHContent readme = file("README.md", "Hello");
        GHContent gitkeep = file(".gitkeep", "");
        GitHubDocumentLoader loader = new GitHubDocumentLoader(gitHubWithDirectory(readme, gitkeep));

        List<Document> documents = loader.loadDocuments("owner", "repo", "main", "docs", new TextDocumentParser());

        assertThat(documents).extracting(Document::text).containsExactly("Hello");
        verify(gitkeep, times(1)).read();
    }

    @Test
    void loadDocuments_does_not_retry_parsing_failure() throws IOException {
        GHContent broken = file("broken.txt", "cannot be parsed");
        GHContent readme = file("README.md", "Hello");
        GitHubDocumentLoader loader = new GitHubDocumentLoader(gitHubWithDirectory(broken, readme));
        DocumentParser parser = inputStream -> {
            String text = new TextDocumentParser().parse(inputStream).text();
            if (text.equals("cannot be parsed")) {
                throw new IllegalStateException("unparsable");
            }
            return Document.from(text);
        };

        List<Document> documents = loader.loadDocuments("owner", "repo", "main", "docs", parser);

        assertThat(documents).extracting(Document::text).containsExactly("Hello");
        verify(broken, times(1)).read();
    }

    @Test
    void loadDocuments_retries_failed_download() throws IOException {
        GHContent readme = file("README.md", "Hello");
        when(readme.read())
                .thenThrow(new IOException("connection reset"))
                .thenAnswer(invocation -> new ByteArrayInputStream("Hello".getBytes(UTF_8)));
        GitHubDocumentLoader loader = new GitHubDocumentLoader(gitHubWithDirectory(readme));

        List<Document> documents = loader.loadDocuments("owner", "repo", "main", "docs", new TextDocumentParser());

        assertThat(documents).extracting(Document::text).containsExactly("Hello");
        verify(readme, times(2)).read();
    }

    private static GitHub gitHubWithDirectory(GHContent... contents) throws IOException {
        GHRepository repository = Mockito.mock(GHRepository.class);
        when(repository.getDirectoryContent("docs", "main")).thenReturn(List.of(contents));
        GitHub gitHub = Mockito.mock(GitHub.class);
        when(gitHub.getRepository("owner/repo")).thenReturn(repository);
        return gitHub;
    }

    private static GHContent file(String name, String text) throws IOException {
        GHContent content = Mockito.mock(GHContent.class);
        when(content.isFile()).thenReturn(true);
        when(content.read()).thenAnswer(invocation -> new ByteArrayInputStream(text.getBytes(UTF_8)));
        when(content.getName()).thenReturn(name);
        when(content.getPath()).thenReturn("docs/" + name);
        when(content.getHtmlUrl()).thenReturn("https://github.com/owner/repo/blob/main/docs/" + name);
        when(content.getUrl()).thenReturn("https://api.github.com/repos/owner/repo/contents/docs/" + name);
        when(content.getGitUrl()).thenReturn("https://api.github.com/repos/owner/repo/git/blobs/sha");
        when(content.getDownloadUrl()).thenReturn("https://raw.githubusercontent.com/owner/repo/main/docs/" + name);
        when(content.getSha()).thenReturn("sha");
        when(content.getEncoding()).thenReturn("base64");
        return content;
    }
}
