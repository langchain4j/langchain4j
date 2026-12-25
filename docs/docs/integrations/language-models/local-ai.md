---
sidebar_position: 12
---

# LocalAI

https://localai.io/


## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-local-ai</artifactId>
    <version>1.25.0-beta35</version>
</dependency>
```


## APIs

- `LocalAiChatModel`
- `LocalAiStreamingChatModel`
- `LocalAiLanguageModel`
- `LocalAiStreamingLanguageModel`

For HTTP errors, `LocalAiStreamingChatModel` passes the same exception types to
`StreamingChatResponseHandler.onError` that `LocalAiChatModel` throws.
For example, HTTP 429 produces a `RateLimitException` with the original `HttpException` as its cause.


## Examples

- [LocalAiChatModelIT](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-local-ai/src/test/java/dev/langchain4j/model/localai/LocalAiChatModelIT.java)
- [LocalAiStreamingChatModelIT](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-local-ai/src/test/java/dev/langchain4j/model/localai/LocalAiStreamingChatModelIT.java)
- [LocalAiLanguageModelIT](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-local-ai/src/test/java/dev/langchain4j/model/localai/LocalAiLanguageModelIT.java)
- [LocalAiStreamingLanguageModelIT](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-local-ai/src/test/java/dev/langchain4j/model/localai/LocalAiStreamingLanguageModelIT.java)
