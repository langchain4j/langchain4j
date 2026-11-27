---
sidebar_position: 5
stableVersion: 1.24.1
betaVersion: 1.24.1-beta34
description: Add LangChain4j to a Java project, chat with a model, and build your first AI Service with a tool and chat memory.
---

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

# Get Started

This guide takes you from an empty Java project to an AI Service that remembers the conversation
and calls your own Java code.

:::tip Using a framework?
Quarkus, Spring Boot, Helidon and Micronaut have their own integrations:
see [Quarkus](/tutorials/quarkus-integration), [Spring Boot](/tutorials/spring-boot-integration),
[Helidon](/tutorials/helidon-integration) and [Micronaut](/tutorials/micronaut-integration).
The concepts on this page are the same everywhere, so it is a good place to start.
:::

## Prerequisites

- Java 17 or newer.
- An [OpenAI API key](https://platform.openai.com/api-keys).
  If you prefer a model that runs on your own machine, see [Use a local model](#use-a-local-model) below.

## 1. Add the dependencies

LangChain4j offers integrations with many [LLM providers](/integrations/language-models/),
[embedding (vector) stores](/integrations/embedding-stores) and more.
Each integration has its own dependency. This guide uses OpenAI (`langchain4j-open-ai`).
The `langchain4j` dependency adds the high-level [AI Services](/tutorials/ai-services) API.

<Tabs>
<TabItem value="maven" label="Maven" default>

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-open-ai</artifactId>
    <version>1.24.1</version>
</dependency>
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j</artifactId>
    <version>1.24.1</version>
</dependency>
```

</TabItem>
<TabItem value="gradle" label="Gradle">

```groovy
implementation 'dev.langchain4j:langchain4j-open-ai:1.24.1'
implementation 'dev.langchain4j:langchain4j:1.24.1'
```

</TabItem>
</Tabs>

<details>
<summary>Bill of Materials (BOM)</summary>

When you use several LangChain4j modules, import the BOM and leave out the versions of the single modules:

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
```

:::note
`langchain4j-bom` always contains the latest versions of all LangChain4j modules.
:::

:::note
While the `langchain4j-bom` version is `1.24.1`,
many of the modules still have version `1.24.1-beta34`,
so there might be some breaking changes for these modules in the future.
:::
</details>

<details>
<summary>SNAPSHOT dependencies (newest features)</summary>

If you'd like to test the newest features before their official release,
you can use the most recent `SNAPSHOT` dependency:
```xml
<repositories>
  <repository>
    <name>Central Portal Snapshots</name>
    <id>central-portal-snapshots</id>
    <url>https://central.sonatype.com/repository/maven-snapshots/</url>
    <releases>
      <enabled>false</enabled>
    </releases>
    <snapshots>
      <enabled>true</enabled>
    </snapshots>
  </repository>
</repositories>

<dependencies>
    <dependency>
        <groupId>dev.langchain4j</groupId>
        <artifactId>langchain4j</artifactId>
        <version>1.24.1-SNAPSHOT</version>
    </dependency>
</dependencies>
```
</details>

## 2. Chat with a model

Store your OpenAI API key in an environment variable rather than in your code,
so that it is not exposed by accident:
```java
String apiKey = System.getenv("OPENAI_API_KEY");
```

Create a `ChatModel`, here an `OpenAiChatModel`:
```java
ChatModel model = OpenAiChatModel.builder()
        .apiKey(apiKey)
        .modelName("gpt-6-luna")
        .build();
```

Now it is time to chat:
```java
String answer = model.chat("Say 'Hello World'");
System.out.println(answer); // Hello World
```

`ChatModel` is the low-level API: you control every message yourself.
Most applications use the high-level API instead, AI Services.

## 3. Create an AI Service

Describe what you need as a Java interface. LangChain4j implements it for you:
```java
interface Assistant {

    @SystemMessage("You are a friendly support agent of an online shop.")
    String chat(String userMessage);
}

Assistant assistant = AiServices.create(Assistant.class, model);

String answer = assistant.chat("Hello! How can you help me?");
```

When you call `chat`, LangChain4j sends the system message and your message to the model and returns its answer.
Methods of an AI Service can also take several parameters, use prompt templates,
and return your own classes and records instead of a `String`:
see [AI Services](/tutorials/ai-services) and [Structured Outputs](/tutorials/structured-outputs).

## 4. Give the model a tool

Tools let the model call your Java code. Annotate a method with `@Tool` and describe what it does:
```java
class OrderTools {

    @Tool("Returns the delivery status of an order")
    String getOrderStatus(String orderId) {
        return "Order " + orderId + ": shipped, arrives tomorrow";
    }
}

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(model)
        .tools(new OrderTools())
        .build();

String answer = assistant.chat("Where is my order 12345?");
// Your order 12345 has shipped and is expected to arrive tomorrow.
```

The model decides when it needs the tool. LangChain4j runs `getOrderStatus` with the order ID chosen by the model,
sends the result back to the model, and returns the model's final answer.
See [Tools](/tutorials/tools) for more, and [MCP](/tutorials/mcp) to use the tools of MCP servers.

## 5. Remember the conversation

By default, each call is independent: the model does not see your earlier messages.
Add a chat memory to keep the conversation:
```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(model)
        .tools(new OrderTools())
        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
        .build();

assistant.chat("Where is my order 12345?");
String answer = assistant.chat("And when will it arrive?");
// It is expected to arrive tomorrow.
```

`MessageWindowChatMemory` keeps the last 10 messages. To keep a separate conversation for each user,
and to store conversations in a database, see [Chat Memory](/tutorials/chat-memory).

## Use a local model

To run a model on your own machine, install [Ollama](https://ollama.com/), download a model
(for example `ollama pull llama3.2`), and add the Ollama dependency:

<Tabs>
<TabItem value="maven" label="Maven" default>

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-ollama</artifactId>
    <version>1.24.1</version>
</dependency>
```

</TabItem>
<TabItem value="gradle" label="Gradle">

```groovy
implementation 'dev.langchain4j:langchain4j-ollama:1.24.1'
```

</TabItem>
</Tabs>

Then create an `OllamaChatModel` instead of the `OpenAiChatModel`:
```java
ChatModel model = OllamaChatModel.builder()
        .baseUrl("http://localhost:11434")
        .modelName("llama3.2")
        .build();
```

The rest of the code stays the same. This is how you switch between any of the
[supported LLM providers](/integrations/language-models/).

## Next steps

- [AI Services](/tutorials/ai-services): everything an AI Service can do.
- [RAG (Retrieval-Augmented Generation)](/tutorials/rag): answer questions from your own documents.
- [Agents](/tutorials/agents): combine several AI Services and tools into workflows and agents.
- [Guardrails](/tutorials/guardrails): check what goes into the model and what comes out.
- [Observability](/tutorials/observability) and [Testing](/tutorials/testing): get ready for production.
- [Examples](https://github.com/langchain4j/langchain4j-examples): complete applications in plain Java and with frameworks.
