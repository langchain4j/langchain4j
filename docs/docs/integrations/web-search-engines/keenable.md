---
sidebar_position: 6
---

# Keenable

https://keenable.ai/

[Search API reference](https://docs.keenable.ai/api-reference/search)

## Maven Dependency

```xml

<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-community-web-search-engine-keenable</artifactId>
    <version>${latest version here}</version>
</dependency>
```

The module lives in [langchain4j-community](https://github.com/langchain4j/langchain4j-community) and will be versioned from that repository's BOM once it is released.

## APIs

- `KeenableWebSearchEngine`

`KeenableWebSearchEngine.builder().build()` uses the keyless public endpoint (`POST /v1/search/public`), which Keenable rate-limits per IP. `KeenableWebSearchEngine.withApiKey(...)` (or `builder().apiKey(...)`) sends `X-API-Key` to `POST /v1/search`.

`disableCards` defaults to `true`. Instant-answer cards are served from `cards.keenable.ai` URLs that expire after a day, so a URL kept from such a result can 404 later.

`WebSearchRequest.safeSearch()` is intentionally not mapped: `WebSearchRequest` turns it on by default, while Keenable's `safety_mode` defaults to off and is rejected outside the `pro` and `realtime` modes, so mapping it would filter every call.

## Examples

- [Advanced RAG with Web Search](https://github.com/langchain4j/langchain4j-examples/blob/main/rag-examples/src/main/java/_3_advanced/_08_Advanced_RAG_Web_Search_Example.java)
