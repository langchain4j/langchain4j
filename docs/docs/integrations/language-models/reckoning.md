---
sidebar_position: 0
---

# Reckoning

[Reckoning](https://github.com/edwardcapriolo/reckoning) is a Java inference
engine for local text generation, embeddings, and classification. The
LangChain4j Community integration supports a Java 17 HTTP client for a running
Reckoning server.

## Installation

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-community-reckoning</artifactId>
    <version>${langchain4j.community.version}</version>
</dependency>
```

The HTTP module uses Reckoning client `0.0.17` and does not load model weights
inside the application process.

## Chat

Start a Reckoning server with a generation model loaded, then configure the
base URL and model name:

```java
ChatModel chatModel = ReckoningChatModel.builder()
        .baseUrl("http://localhost:8080")
        .modelName("Qwen3-0.6B-JQ4")
        .build();

String answer = chatModel.chat("What is the capital of France?");
```

## Embeddings

```java
EmbeddingModel embeddingModel = ReckoningEmbeddingModel.builder()
        .baseUrl("http://localhost:8080")
        .modelName("all-MiniLM-L6-v2-JQ4")
        .build();

Embedding embedding = embeddingModel.embed("A document for semantic search").content();
```

The server must expose the selected embedding model through Reckoning's
`/embeddings` endpoint.

## Embedded Runtime

Applications that intentionally use Java 25 can add
`langchain4j-community-reckoning-embedded`. This module loads cached Reckoning
models directly and is separate from the Java 17 HTTP integration.

## Capabilities

| Capability | HTTP module | Embedded module |
|---|---:|---:|
| ChatModel | Yes | Yes |
| EmbeddingModel | Yes | Yes |
| Structured JSON output | Supported by embedded guided JSON path | Yes |
| Tool calls | Model/template dependent | Model/template dependent |
| Classification | Separate Reckoning-specific adapter | `ReckoningEmbeddedClassifier` |

The embedded integration tests use cached models and disable downloads. See the
module README for the focused Failsafe command.
