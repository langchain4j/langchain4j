---
sidebar_position: 5
---

# Voyage AI

## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-voyage-ai</artifactId>
    <version>1.26.0-beta36</version>
</dependency>
```


## Voyage AI Models

- `VoyageAiScoringModel`


## Observability

Attach [listeners](../../tutorials/observability.md#scoringmodel-listener) with `VoyageAiScoringModel.builder().listeners(...)` to observe
requests, responses and errors.

## Examples
- [Advanced RAG with re-ranking](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_03_Advanced_RAG_with_ReRanking_Example.java)
- [VoyageAiScoringModelExample](https://github.com/langchain4j/langchain4j-examples/blob/main/voyage-ai-examples/src/main/java/VoyageAiScoringModelExample.java)
