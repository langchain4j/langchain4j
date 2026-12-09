---
sidebar_position: 3
---

# Azure AI Search

https://azure.microsoft.com/en-us/products/ai-services/ai-search/


## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-azure-ai-search</artifactId>
    <version>1.24.1-beta34</version>
</dependency>
```

## APIs

- `AzureAiSearchEmbeddingStore` - supports vector search
- `AzureAiSearchContentRetriever` - supports vector, full-text, hybrid searches and re-ranking


## Metadata filters on numbers

With the default index, which `AzureAiSearchEmbeddingStore` and `AzureAiSearchContentRetriever` create,
all metadata values are stored as text, and the filter is sent to Azure AI Search as a text comparison.
So when a filter compares a metadata value with a number (`isEqualTo`, `isNotEqualTo`, `isGreaterThan`,
`isGreaterThanOrEqualTo`, `isLessThan`, `isLessThanOrEqualTo`, `isIn` or `isNotIn` with numbers),
the result of Azure AI Search is checked again in your application, with the same number semantics as
`Filter.test(...)`. The whole filter is checked, including `and`, `or` and `not`.
A document that does not satisfy the filter is not returned by a search, and its id is not used by
`removeAll(Filter)`:

```java
import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

ContentRetriever retriever = AzureAiSearchContentRetriever.builder()
        .endpoint(endpoint)
        .tokenCredential(tokenCredential)
        .dimensions(1536)
        .embeddingModel(embeddingModel)
        .queryType(AzureAiSearchQueryType.VECTOR)
        .filter(metadataKey("price").isGreaterThan(10))
        .maxResults(5)
        .build();
```

With this filter, a document with `price` `9` is not returned, even though `"9"` is greater than `"10"` as text.

Keep in mind:

- The check can only remove documents. A document that satisfies the filter, but that Azure AI Search does not
  return because it compares text, is missed. For example, `isGreaterThan(2)` can miss a document with the value
  `10`, because `"10"` is smaller than `"2"` as text. This can happen when the values have a different number of
  digits, or when they are negative or decimal numbers.
- A search can return fewer documents than `maxResults`, because documents are removed after Azure AI Search
  has chosen its best results.
- A stored value that is not a number is handled like a missing key, as in `Filter.test(...)`: it does not
  satisfy `isEqualTo`, `isGreaterThan`, `isIn` and the other comparisons with a number, and it satisfies
  `isNotEqualTo` and `isNotIn`.
- A comparison with a value that is not a number, a `String` or a `UUID` (for example a `Boolean` or a date)
  cannot be checked again. A document is then removed only when the rest of the filter shows that it does not
  satisfy the filter.
- The check is done when the store uses the default filter mapper and an index with the layout of the default
  index, which includes an existing index that you reference only by its name. It is not done if you set your own
  `SearchIndex`, or your own `AzureAiSearchFilterMapper` (also a subclass of `DefaultAzureAiSearchFilterMapper`).
  In these cases the result of Azure AI Search is used as it is.

## Metadata from a bring-your-own index

By default `AzureAiSearchContentRetriever` and `AzureAiSearchEmbeddingStore` read segment metadata from the
nested `metadata` field they write themselves. When you point them at a pre-existing index
(`createOrUpdateIndex(false)`) whose fields are stored at the document root, use `metadataFieldNames` on
either builder to list the top-level fields to expose as metadata:

```java
ContentRetriever retriever = AzureAiSearchContentRetriever.builder()
        .endpoint(endpoint)
        .tokenCredential(tokenCredential)
        .indexName(indexName)
        .createOrUpdateIndex(false)
        .queryType(AzureAiSearchQueryType.FULL_TEXT)
        .metadataFieldNames(List.of("sourcepage", "weburl", "topic", "role"))
        .maxResults(4)
        .build();
```

Each listed field is copied into the segment `Metadata` when its value is a type `Metadata` supports
(`String`, `Integer`, `Long`, `Float`, `Double`, or `UUID`). Fields that are absent, `null` or of another
type (for example the embedding vector) are skipped. A field must be marked as retrievable in the Azure
index for its value to be returned, and when a field name matches a key in the nested `metadata`, the
top-level value takes precedence.

This option only configures metadata extraction; the existing requirements for the index's core ID,
content, vector, and semantic-search fields remain unchanged.

## Examples

- [AzureAiSearchEmbeddingStoreIT](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-azure-ai-search/src/test/java/dev/langchain4j/store/embedding/azure/search/AzureAiSearchEmbeddingStoreIT.java)
- [AzureAiSearchContentRetrieverIT](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-azure-ai-search/src/test/java/dev/langchain4j/rag/content/retriever/azure/search/AzureAiSearchContentRetrieverIT.java)
