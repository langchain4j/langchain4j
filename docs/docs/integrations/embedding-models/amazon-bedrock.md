---
sidebar_position: 2
---

# Amazon Bedrock


## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-bedrock</artifactId>
    <version>1.26.0</version>
</dependency>
```


## AWS credentials
In order to use Amazon Bedrock embeddings, you need to configure AWS credentials.
One of the options is to set the `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY` environment variables.
More information can be found [here](https://docs.aws.amazon.com/bedrock/latest/userguide/security-iam.html).

## Cohere Models
- `BedrockCohereEmbeddingModel`

## Cohere Embedding Models
Support is provided for Bedrock Cohere embedding models, enabling the use of the following versions:

- **`cohere.embed-english-v3`**
- **`cohere.embed-multilingual-v3`**

These models are ideal for generating high-quality text embeddings for English and multilingual text processing tasks.

### Implementation Example

Below is an example of how to configure and use a Bedrock embedding model:

```
BedrockCohereEmbeddingModel embeddingModel = BedrockCohereEmbeddingModel
        .builder()
        .region(Region.US_EAST_1)
        .model("cohere.embed-multilingual-v3")
        .inputType(BedrockCohereEmbeddingModel.InputType.SEARCH_QUERY)
        .truncation(BedrockCohereEmbeddingModel.Truncate.NONE)
        .build();
```

## APIs

- `BedrockTitanEmbeddingModel`
- `BedrockCohereEmbeddingModel`

## Titan Multimodal Embeddings

`BedrockTitanEmbeddingModel` supports Amazon Titan Multimodal Embeddings (`amazon.titan-embed-image-v1`): it
embeds text and/or a single image into one (fused) embedding.

```java
EmbeddingModel model = BedrockTitanEmbeddingModel.builder()
    .model("amazon.titan-embed-image-v1")
    .region(Region.US_EAST_1)
    .build();

EmbeddingResponse response = model.embed(EmbeddingRequest.builder()
    .input(TextContent.from("a photo of a cat"), ImageContent.from(base64Data, "image/png"))
    .build());
```

Titan requires **base64** image data (a URL is not supported). Listeners can be configured via
`.listeners(...)`. See [Embedding Model](../../tutorials/rag.md#embedding-model) for the request/response API.

## Asynchronous Titan embeddings

Starting with LangChain4j 1.26.0, the experimental `embedAsync` API supports Titan Text V1,
Text V2 and Multimodal Embeddings.
Titan sends one request per input in order. Cancelling the future stops the rest of the batch
and attempts to cancel the current AWS SDK request.

```java
BedrockTitanEmbeddingModel model = BedrockTitanEmbeddingModel.builder()
        .model("amazon.titan-embed-text-v2:0")
        .region(Region.US_EAST_1)
        .build();

CompletableFuture<EmbeddingResponse> response = model.embedAsync(
        EmbeddingRequest.builder().inputs("first", "second").build());
```

By default, the model creates one `BedrockRuntimeAsyncClient` on first use with the configured region and credentials.
Client setup and credential resolution can block. To initialize the client ahead of time, call `model.getAsyncClient()`.
Close it after all requests have finished, for example at application shutdown.

If you supply a custom synchronous client via `.client(...)`, also supply `.asyncClient(...)` for async calls.
This keeps the SDK from silently switching credentials or endpoints. You manage the lifetime of clients you supply.

## Examples

- [BedrockEmbeddingIT](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-bedrock/src/test/java/dev/langchain4j/model/bedrock/BedrockEmbeddingIT.java)
