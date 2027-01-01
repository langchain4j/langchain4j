---
sidebar_position: 4
---

# GitHub


## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-document-loader-github</artifactId>
    <version>1.26.0-beta36</version>
</dependency>
```


## APIs

- `GitHubDocumentLoader`


## Load repository issues

{{since 1.26.0-beta36}}

Use `loadIssues` to load one `Document` per GitHub issue. By default, the loader retrieves open issues.
It follows all pages of results and excludes pull requests.

```java
GitHubDocumentLoader loader = new GitHubDocumentLoader();
List<Document> issues = loader.loadIssues("langchain4j", "langchain4j");

for (Document issue : issues) {
    System.out.println(issue.metadata().getString("github_html_url"));
    System.out.println(issue.text());
}
```

To load closed issues, pass `org.kohsuke.github.GHIssueState.CLOSED` as the third argument.
Use `GHIssueState.ALL` to load both open and closed issues.

```java
List<Document> closedIssues = loader.loadIssues("langchain4j", "langchain4j", GHIssueState.CLOSED);
```

Each document contains the title followed by the Markdown body. If the body is blank or missing, the document
contains only the title. The loader does not fetch comments.

| Metadata key | Value |
| --- | --- |
| `github_issue_number` | Issue number within the repository, as an integer |
| `github_issue_title` | Issue title |
| `github_issue_state` | `open` or `closed` |
| `github_html_url` | Link to the issue on GitHub |
| `github_url` | GitHub API URL for the issue |


## Examples

- [GitHubDocumentLoaderIT](https://github.com/langchain4j/langchain4j/blob/main/document-loaders/langchain4j-document-loader-github/src/test/java/dev/langchain4j/data/document/loader/github/GitHubDocumentLoaderIT.java)
