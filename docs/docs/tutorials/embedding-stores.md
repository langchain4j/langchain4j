---
sidebar_position: 14
description: "Embedding (vector) stores in LangChain4j: store the embeddings of your documents in a vector database and search them for RAG in Java. Links to every supported store."
---

# Embedding (Vector) Stores

Documentation on embedding stores can be found [here](/tutorials/rag#embedding-store).

All supported embedding stores can be found [here](/integrations/embedding-stores/).

:::note
An `EmbeddingStore` can implement `searchAsync(...)` so that it does not block a thread when used from a
non-blocking AI Service. A store that has not implemented it can still be used, but only if the retriever opts
into offloading with `offloadBlocking(true)`; otherwise the call fails loudly rather than blocking silently.
See [Non-blocking and Reactive](/tutorials/non-blocking).
:::

## Examples
- [Example of using in-memory embedding store](https://github.com/langchain4j/langchain4j-examples/blob/main/other-examples/src/main/java/embedding/store/InMemoryEmbeddingStoreExample.java)
- [Example of using Chroma embedding store](https://github.com/langchain4j/langchain4j-examples/blob/main/chroma-example/src/main/java/ChromaEmbeddingStoreExample.java)
- [Example of using Elasticsearch embedding store](https://github.com/langchain4j/langchain4j-examples/blob/main/elasticsearch-example/src/main/java/ElasticsearchEmbeddingStoreExample.java)
- [Example of using Milvus embedding store](https://github.com/langchain4j/langchain4j-examples/blob/main/milvus-example/src/main/java/MilvusEmbeddingStoreExample.java)
- [Example of using Neo4j embedding store](https://github.com/langchain4j/langchain4j-examples/blob/main/neo4j-example/src/main/java/Neo4jEmbeddingStoreExample.java)
- [Example of using OpenSearch embedding store](https://github.com/langchain4j/langchain4j-examples/blob/main/opensearch-example/src/main/java/OpenSearchEmbeddingStoreExample.java)
- [Example of using Pinecone embedding store](https://github.com/langchain4j/langchain4j-examples/blob/main/pinecone-example/src/main/java/PineconeEmbeddingStoreExample.java)
- [Example of using Qdrant embedding store](https://github.com/langchain4j/langchain4j-examples/blob/main/qdrant-example/src/main/java/QdrantEmbeddingStoreExample.java)
- [Example of using Redis embedding store](https://github.com/langchain4j/langchain4j-examples/blob/main/redis-example/src/main/java/RedisEmbeddingStoreExample.java)
- [Example of using Vespa embedding store](https://github.com/langchain4j/langchain4j-examples/blob/main/vespa-example/src/main/java/VespaEmbeddingStoreExample.java)
- [Example of using Weaviate embedding store](https://github.com/langchain4j/langchain4j-examples/blob/main/weaviate-example/src/main/java/WeaviateEmbeddingStoreExample.java)
- [Example of using PGVector embedding store](https://github.com/langchain4j/langchain4j-examples/blob/main/pgvector-example/src/main/java/PgVectorEmbeddingStoreExample.java)
