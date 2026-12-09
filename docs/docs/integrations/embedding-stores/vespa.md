---
sidebar_position: 26
---

# Vespa

https://vespa.ai/


## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-vespa</artifactId>
    <version>1.18.1-beta28</version>
</dependency>
```


## APIs

- `VespaEmbeddingStore`


## Filtering by Metadata

`VespaEmbeddingStore` does not store metadata, so it does not support filtering search results by metadata.
Passing a filter in `EmbeddingSearchRequest` throws `UnsupportedFeatureException`.

## Examples

- [VespaEmbeddingStoreExample](https://github.com/langchain4j/langchain4j-examples/blob/main/vespa-example/src/main/java/VespaEmbeddingStoreExample.java)
