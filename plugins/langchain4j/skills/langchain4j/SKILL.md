---
name: langchain4j
description: LangChain4j is an open-source Java library for LLM apps and agents on the JVM. Use when adding LangChain4j dependencies, creating a ChatModel or AiServices assistant, switching providers (OpenAI, Ollama, …), or when the user mentions langchain4j, AI Services, or docs.langchain4j.dev.
---

# LangChain4j

LangChain4j (`dev.langchain4j`) is an idiomatic Java library for LLM-powered applications and agents. It is **not** a port of LangChain (Python): do not copy Python class names or `generate()`-era APIs.

Docs index for agents: https://docs.langchain4j.dev/llms.txt  
Javadoc: https://docs.langchain4j.dev/apidocs/index.html  
Get Started: https://docs.langchain4j.dev/get-started.md

## Requirements

- Java **17** or newer
- Released docs currently teach **1.24.1** (stable modules) and **1.24.1-beta34** (beta modules such as `langchain4j-mcp`, `langchain4j-agentic`, `langchain4j-easy-rag`)
- Prefer importing `langchain4j-bom` and omitting per-module versions

## Install (Maven)

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>dev.langchain4j</groupId>
      <artifactId>langchain4j-bom</artifactId>
      <version>1.24.1</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j</artifactId>
  </dependency>
  <dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-open-ai</artifactId>
  </dependency>
</dependencies>
```

Gradle: `implementation platform('dev.langchain4j:langchain4j-bom:1.24.1')` then add modules without versions.

Community integrations (`langchain4j-community-*`) use `langchain4j-community-bom`.

## First chat

```java
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;

ChatModel model = OpenAiChatModel.builder()
        .apiKey(System.getenv("OPENAI_API_KEY"))
        .modelName("gpt-6-luna")
        .reasoningEffort("none") // needed for tools with this Chat Completions path
        .build();

interface Assistant {
    @SystemMessage("You are a friendly support agent of an online shop.")
    String chat(String userMessage);
}

Assistant assistant = AiServices.create(Assistant.class, model);
String answer = assistant.chat("Hello!");
```

Low-level: `model.chat("Say 'Hello World'")`. High-level: prefer `AiServices`.

### Local model (Ollama)

```xml
<dependency>
  <groupId>dev.langchain4j</groupId>
  <artifactId>langchain4j-ollama</artifactId>
</dependency>
```

```java
import dev.langchain4j.model.ollama.OllamaChatModel;

ChatModel model = OllamaChatModel.builder()
        .baseUrl("http://localhost:11434")
        .modelName("llama3.2")
        .build();
```

Switching providers is changing the model builder and dependency; keep `AiServices` the same. The provider must support the features you use (tools, JSON schema, …).

## Do not use (1.x)

| Wrong (0.x / myths) | Correct |
|---|---|
| `ChatLanguageModel` / `StreamingChatLanguageModel` | `ChatModel` / `StreamingChatModel` |
| `.chatLanguageModel(...)` | `.chatModel(...)` / `.streamingChatModel(...)` |
| `generate(...)` for chat | `chat(...)` |
| LangChain Python class names | LangChain4j packages under `dev.langchain4j.*` |

## Sibling skills in this plugin

| Skill | When |
|---|---|
| `langchain4j-ai-services` | Tools (`@Tool`), chat memory, structured outputs, guardrails |
| `langchain4j-rag` | Documents, embeddings, Easy RAG, `EmbeddingStoreContentRetriever` |
| `langchain4j-mcp` | MCP **client** (`DefaultMcpClient`, transports, `McpToolProvider`) |
| `langchain4j-agentic` | Multi-agent workflows (`AgenticServices`) |

## Frameworks

Quarkus, Spring Boot, Helidon, and Micronaut have their own integrations that create models from config and wire AI Services. Concepts stay the same; follow each framework guide for setup: https://docs.langchain4j.dev/get-started.md

## Help

Discord: https://discord.gg/JzTFvyjG6R · Discussions / issues on https://github.com/langchain4j/langchain4j
