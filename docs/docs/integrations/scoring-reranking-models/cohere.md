---
sidebar_position: 2
---

# Cohere

## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-cohere</artifactId>
    <version>1.26.0-beta36</version>
</dependency>
```


## Cohere Models

- `CohereScoringModel`


## Observability

Attach [listeners](../../tutorials/observability.md#scoringmodel-listener) with `CohereScoringModel.builder().listeners(...)` to observe
requests, responses and errors.

## Examples
- [Advanced RAG with re-ranking using Cohere](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_03_Advanced_RAG_with_ReRanking_Example.java)
