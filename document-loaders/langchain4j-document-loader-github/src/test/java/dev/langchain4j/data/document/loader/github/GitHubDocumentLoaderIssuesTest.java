package dev.langchain4j.data.document.loader.github;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import dev.langchain4j.data.document.Document;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.kohsuke.github.GHException;
import org.kohsuke.github.GHIssueState;

@WireMockTest
class GitHubDocumentLoaderIssuesTest {

    private static final String ISSUES = "/repos/owner/repo/issues";
    private static final String ISSUE = """
        {
          "number": 42,
          "title": "Missing page",
          "body": "See **page 3**.",
          "state": "open",
          "html_url": "https://github.com/owner/repo/issues/42",
          "url": "https://api.github.com/repos/owner/repo/issues/42"
        }
        """;

    private GitHubDocumentLoader loader;
    private String nextPage;

    @BeforeEach
    void setUp(WireMockRuntimeInfo server) {
        loader = GitHubDocumentLoader.builder().apiUrl(server.getHttpBaseUrl()).build();
        nextPage = "<" + server.getHttpBaseUrl() + ISSUES + "?page=2>; rel=\"next\"";
        stubFor(get("/repos/owner/repo").willReturn(okJson("{\"full_name\":\"owner/repo\"}")));
    }

    @Test
    void should_load_open_issues_by_default_even_if_first_page_only_contains_pull_requests() {
        stubFor(get(urlPathEqualTo(ISSUES))
                .withQueryParam("state", equalTo("open"))
                .willReturn(okJson("[{\"number\":43,\"pull_request\":{}}]").withHeader("Link", nextPage)));
        stubFor(get(ISSUES + "?page=2").willReturn(okJson("[" + ISSUE + "]")));

        List<Document> documents = loader.loadIssues("owner", "repo");

        assertThat(documents).hasSize(1);
        Document document = documents.get(0);
        assertThat(document.text()).isEqualTo("Missing page\n\nSee **page 3**.");
        assertThat(document.metadata().toMap())
                .containsEntry("github_issue_number", 42)
                .containsEntry("github_issue_title", "Missing page")
                .containsEntry("github_issue_state", "open")
                .containsEntry("github_html_url", "https://github.com/owner/repo/issues/42")
                .containsEntry("github_url", "https://api.github.com/repos/owner/repo/issues/42");
    }

    @Test
    void should_load_all_states_in_order_and_use_the_title_when_the_body_is_missing() {
        stubFor(get(urlPathEqualTo(ISSUES))
                .withQueryParam("state", equalTo("all"))
                .willReturn(okJson("""
                    [
                      %s,
                      {
                        "number": 41,
                        "title": "Already fixed",
                        "body": null,
                        "state": "closed",
                        "html_url": "https://github.com/owner/repo/issues/41",
                        "url": "https://api.github.com/repos/owner/repo/issues/41"
                      }
                    ]
                    """.formatted(ISSUE))));

        List<Document> documents = loader.loadIssues("owner", "repo", GHIssueState.ALL);

        assertThat(documents)
                .extracting(Document::text)
                .containsExactly("Missing page\n\nSee **page 3**.", "Already fixed");
        assertThat(documents.get(1).metadata().getString("github_issue_state")).isEqualTo("closed");
    }

    @Test
    void should_return_an_empty_list_when_no_issues_match() {
        stubFor(get(urlPathEqualTo(ISSUES))
                .withQueryParam("state", equalTo("closed"))
                .willReturn(okJson("[]")));

        assertThat(loader.loadIssues("owner", "repo", GHIssueState.CLOSED)).isEmpty();
    }

    @Test
    void should_fail_instead_of_returning_partial_results_when_a_later_page_fails() {
        stubFor(get(urlPathEqualTo(ISSUES))
                .withQueryParam("state", equalTo("open"))
                .willReturn(okJson("[" + ISSUE + "]").withHeader("Link", nextPage)));
        stubFor(get(ISSUES + "?page=2").willReturn(notFound()));

        assertThatThrownBy(() -> loader.loadIssues("owner", "repo"))
                .hasMessageContaining("owner/repo")
                .hasCauseInstanceOf(GHException.class);
    }

    @Test
    void should_reject_invalid_arguments() {
        assertThatIllegalArgumentException().isThrownBy(() -> loader.loadIssues(" ", "repo"));
        assertThatIllegalArgumentException().isThrownBy(() -> loader.loadIssues("owner", ""));
        assertThatIllegalArgumentException().isThrownBy(() -> loader.loadIssues("owner", "repo", null));
    }
}
