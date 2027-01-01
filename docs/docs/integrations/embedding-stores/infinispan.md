---
sidebar_position: 13
---

# Infinispan

Infinispan is an open-source (Apache 2) in-memory key-value database and cache, can hold nearly any type of data, from plain-text 
to structured objects, is designed for high performance, scalability, and low-latency data access. 
It supports both embedded and client-server modes, allowing applications to 
use it as a local cache or a remote server database. 

Infinispan is built in Java and provides features such as persistence, transactions, 
querying (full-text and vector search included), clustering, and support for Protobuf-based data indexing—making it suitable 
for use cases ranging from simple caching to complex real-time data processing in 
microservices and AI applications.

More in https://infinispan.org/

From 15.2 Infinispan Server and above, metadata filtering is supported.

## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-infinispan</artifactId>
    <version>1.26.0-beta36</version>
</dependency>
```


## APIs

- `InfinispanEmbeddingStore`
- `InfinispanChatMemoryStore`
- `InfinispanContentRetriever`

Both `InfinispanEmbeddingStore` and `InfinispanChatMemoryStore` implement the non-blocking methods of their
interfaces: `searchAsync` on `InfinispanEmbeddingStore`, and `getMessagesAsync`, `updateMessagesAsync` and
`deleteMessagesAsync` on `InfinispanChatMemoryStore`. They use the asynchronous API of the Infinispan Hot Rod
client, so you can use them in asynchronous and reactive AI Services and RAG without blocking a thread.
The returned futures complete on the I/O threads of the Hot Rod client, so do not block in code that you chain to them.
See [Non-blocking and Reactive](../../tutorials/non-blocking.md).

### InfinispanChatMemoryStore

A `ChatMemoryStore` backed by an Infinispan cache. Messages are serialized to JSON
using `ChatMessageSerializer`, supporting all message types including multimodal
content (images, audio, video, PDF), tool calls, and provider-specific attributes.

```java
// Using a ConfigurationBuilder
InfinispanChatMemoryStore store = InfinispanChatMemoryStore.builder()
    .infinispanConfigBuilder(builder)
    .build();
```

When using a pre-configured `RemoteCacheManager` (e.g. in Quarkus):

```java
InfinispanChatMemoryStore store = InfinispanChatMemoryStore.builder()
    .remoteCacheManager(remoteCacheManager)
    .build();
```

### InfinispanContentRetriever

A `ContentRetriever` that uses Infinispan's full-text search (Ickle queries powered by Hibernate Search / Lucene)
to retrieve relevant content. The query does not need an embedding model. This is useful for RAG pipelines where you
want keyword-based retrieval instead of (or in addition to) vector similarity search.

The retriever is built from an existing `InfinispanEmbeddingStore`, reusing its remote cache and configuration.
The store must have full-text indexing enabled on the text field.

Multi-word queries are split into individual terms and matched with OR logic, ranked by score. A query
like "What is Infinispan?" matches any document containing "what", "is", or "infinispan".

```java
// 1. Build the store with full-text annotation enabled
InfinispanEmbeddingStore store = InfinispanEmbeddingStore.builder()
    .cacheName("my-cache")
    .dimension(384)
    .textFieldAnnotation(InfinispanStoreConfiguration.TEXT_FIELD_ANNOTATION_FULLTEXT)
    .infinispanConfigBuilder(builder)
    .build();

// 2. Build the retriever from the store
InfinispanContentRetriever retriever = InfinispanContentRetriever.builder()
    .embeddingStore(store)
    .maxResults(5)
    .build();

List<Content> results = retriever.retrieve(new Query("search terms"));
```

Each returned `Content` has the full-text score (`ContentMetadata.SCORE`) and the id of the stored entry
(`ContentMetadata.EMBEDDING_ID`) in its metadata. The retriever also supports non-blocking retrieval via
`retrieveAsync`.

If the cache already holds data that was stored with the default text field annotation, switching the store to
full-text is not enough: the existing index does not change by itself, and the retriever fails with
`ISPN028521: Full-text queries cannot be applied to property 'text'`. Update the index schema and reindex the
cache once:

```java
store.remoteCache().getRemoteCacheManager().administration().updateIndexSchema("my-cache");
store.remoteCache().getRemoteCacheManager().administration().reindexCache("my-cache");
```

#### Custom text field annotation

By default, `InfinispanEmbeddingStore` uses `@Basic(projectable=true)` on the text field (no full-text
analysis needed for vector search). To enable full-text search, set
`textFieldAnnotation(InfinispanStoreConfiguration.TEXT_FIELD_ANNOTATION_FULLTEXT)` which uses the
`standard` analyzer (tokenizes text and applies lowercase normalization).

For a different analyzer, pass a custom annotation to the store builder. For example, the `stemmer` analyzer also
matches other forms of a word ("run" finds "running") and ignores common English words such as "what" and "is":

```java
InfinispanEmbeddingStore store = InfinispanEmbeddingStore.builder()
    .cacheName("my-cache")
    .dimension(384)
    .textFieldAnnotation("@Text(projectable=true, analyzer=\"stemmer\")")
    .infinispanConfigBuilder(builder)
    .build();
```

See the [Infinispan indexing documentation](https://infinispan.org/docs/stable/titles/query/query.html)
for the full list of available analyzers and annotation options.

## Spring Boot

LangChain4j has two Spring Boot starters for Infinispan. They create an `InfinispanEmbeddingStore` bean that connects
to an Infinispan server. The starters are available since `1.25.0-beta35`.

For Spring Boot 3:

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-infinispan-spring-boot-starter</artifactId>
    <version>1.26.0-beta36</version>
</dependency>
```

For Spring Boot 4:

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-infinispan-spring-boot4-starter</artifactId>
    <version>1.26.0-beta36</version>
</dependency>
```

### Infinispan client version

The embedding store needs the Infinispan client 16 or later. Spring Boot 3.5 and 4.0 manage Infinispan 15.2, so with
them you must set a newer version yourself. If you do not, the application fails at startup with a message that
says what to change. Spring Boot 4.1 manages Infinispan 16.1, so with it you do not need to change anything.

With Maven and `spring-boot-starter-parent`, set the `infinispan.version` property:

```xml
<properties>
    <infinispan.version>16.3.1</infinispan.version>
</properties>
```

With Gradle and the `io.spring.dependency-management` plugin, set the same property:

```groovy
ext['infinispan.version'] = '16.3.1'
```

If you import `spring-boot-dependencies` in your own `<dependencyManagement>` section, import
`org.infinispan:infinispan-bom` with a 16.x version before it.

### Configuration

Set the dimension of the embeddings, and the connection to the server if it is not `localhost:11222`:

```properties
langchain4j.infinispan.host=infinispan.example.com
langchain4j.infinispan.username=my-user
langchain4j.infinispan.password=my-password
langchain4j.infinispan.embedding-store.cache-name=documents
langchain4j.infinispan.embedding-store.dimension=384
```

If you do not set the dimension, the starter takes it from your `EmbeddingModel` bean.

Connection properties:

| Property | Description | Default |
|---|---|---|
| `langchain4j.infinispan.host` | Host of the Infinispan server | `localhost` |
| `langchain4j.infinispan.port` | Hot Rod port of the Infinispan server | `11222` |
| `langchain4j.infinispan.username` | User name. Set it together with the password, or leave both unset to connect without authentication | |
| `langchain4j.infinispan.password` | Password. Set it together with the user name | |

Embedding store properties:

| Property | Description | Default |
|---|---|---|
| `langchain4j.infinispan.embedding-store.enabled` | Set it to `false` to turn off the auto-configuration | `true` |
| `langchain4j.infinispan.embedding-store.cache-name` | Name of the cache that holds the embeddings | `langchain4j-cache` |
| `langchain4j.infinispan.embedding-store.dimension` | Dimension of the embeddings | taken from the `EmbeddingModel` bean |
| `langchain4j.infinispan.embedding-store.distance` | Number of nearest neighbours (k) that the vector query searches for. A search always asks for at least its `maxResults` | `3` |
| `langchain4j.infinispan.embedding-store.similarity` | Vector similarity of the index: `L2`, `INNER_PRODUCT`, `MAX_INNER_PRODUCT` or `COSINE` | `COSINE` |
| `langchain4j.infinispan.embedding-store.cache-config` | Full cache configuration, used when the cache is created | a distributed cache that indexes the embeddings |
| `langchain4j.infinispan.embedding-store.create-cache` | Whether to create the cache when it does not exist. Set it to `false` when your user is not allowed to create caches | `true` |
| `langchain4j.infinispan.embedding-store.register-schema` | Whether to register the Protobuf schema on the server. Set it to `false` when your user is not allowed to register schemas | `true` |
| `langchain4j.infinispan.embedding-store.text-field-annotation` | Protobuf annotation of the text field. Set it to `@Text(projectable=true, analyzer="standard")` to use the cache with an `InfinispanContentRetriever` | `@Basic(projectable=true)` |
| `langchain4j.infinispan.embedding-store.package-name` | Package of the Protobuf schema | `dev.langchain4j` |
| `langchain4j.infinispan.embedding-store.file-name` | File name of the Protobuf schema | `<package>.dimension.<dimension>.proto` |
| `langchain4j.infinispan.embedding-store.langchain-item-name` | Name of the Protobuf message of an entry | `LangChainItem<dimension>` |
| `langchain4j.infinispan.embedding-store.metadata-item-name` | Name of the Protobuf message of the metadata | `LangChainMetadata<dimension>` |

The default schema names depend only on the dimension. If several applications use the same Infinispan server and
the same dimension, but different settings, give each of them its own `package-name`. Otherwise they overwrite each
other's schema.

### Your own client configuration

The starter builds the Hot Rod client from a `ConfigurationBuilder` bean. To use TLS, several servers or other client
settings, define this bean yourself. The connection properties above are then ignored:

```java
@Configuration
class InfinispanConfig {

    @Bean
    ConfigurationBuilder infinispanConfigurationBuilder() {
        ConfigurationBuilder builder = new ConfigurationBuilder();
        builder.addServers("infinispan-1.example.com:11222;infinispan-2.example.com:11222");
        builder.security()
                .authentication()
                .username("my-user")
                .password("my-password");
        builder.security()
                .ssl()
                .enable()
                .trustStoreFileName("/path/to/truststore.p12")
                .trustStorePassword("truststore-password".toCharArray());
        return builder;
    }
}
```

The embedding store adds its own cache configuration and Protobuf marshaller to this builder, so do not use the same
builder for other Infinispan clients.

To configure the store completely yourself, define your own `InfinispanEmbeddingStore` bean. The starter then does not
create one.

## Examples

- [InfinispanEmbeddingStoreExample](https://github.com/langchain4j/langchain4j-examples/blob/main/infinispan-example/src/main/java/InfinispanEmbeddingStoreExample.java)
