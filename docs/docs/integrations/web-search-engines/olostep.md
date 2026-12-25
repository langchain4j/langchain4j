---
sidebar_position: 6
---

# Olostep

https://www.olostep.com/

## Maven Dependency

```xml

<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-community-web-search-engine-olostep</artifactId>
    <version>1.25.0-beta35</version>
</dependency>
```

## APIs

- `OlostepWebSearchEngine`

## Examples

```java
WebSearchEngine webSearchEngine = OlostepWebSearchEngine.builder()
        .apiKey(System.getenv("OLOSTEP_API_KEY"))
        .scrapeContent(true) // optional: also return each result's page as Markdown
        .build();

WebSearchResults webSearchResults = webSearchEngine.search("What is LangChain4j?");
```

- [Advanced RAG with Web Search](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_08_Advanced_RAG_Web_Search_Example.java)
