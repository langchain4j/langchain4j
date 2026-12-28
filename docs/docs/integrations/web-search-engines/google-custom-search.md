---
sidebar_position: 1
---

# Google Custom Search

:::warning Deprecated
Google discontinues the Custom Search JSON API on **January 1, 2027**, and it is already closed to new customers
(see the [announcement](https://developers.google.com/custom-search/v1/overview)).
After that date, `GoogleCustomWebSearchEngine` will no longer work.
The `langchain4j-web-search-engine-google-custom` module is deprecated and will be removed in a future release.

Use another web search engine instead, for example [Tavily](/integrations/web-search-engines/tavily)
or [SearchApi](/integrations/web-search-engines/searchapi). All of them implement `WebSearchEngine`,
so you only need to change the dependency and the code that creates the engine.
:::

https://programmablesearchengine.google.com/

## Maven Dependency

```xml

<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-web-search-engine-google-custom</artifactId>
    <version>1.25.1-beta35</version>
</dependency>
```

## APIs

- `GoogleCustomWebSearchEngine`

## Examples

- [Advanced RAG with Web Search](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_08_Advanced_RAG_Web_Search_Example.java)
