---
sidebar_position: 5
stableVersion: 1.25.1
betaVersion: 1.25.1-beta35
communityVersion: 1.25.0-beta35
description: Add LangChain4j to a Java project, chat with a model, and build your first AI Service with a tool and chat memory.
---

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

# Get Started

This guide takes you from an empty Java project to an AI Service that remembers the conversation
and calls your own Java code.

:::tip Using a framework?
Quarkus, Spring Boot, Helidon and Micronaut have their own integrations:
see [Quarkus](tutorials/quarkus-integration.md), [Spring Boot](tutorials/spring-boot-integration.md),
[Helidon](tutorials/helidon-integration.md) and [Micronaut](tutorials/micronaut-integration.md).
The concepts on this page (AI Services, tools, chat memory) are the same everywhere.
The setup is different: the framework integration brings the dependencies, creates the models from your
configuration and wires the AI Services, so follow its guide for those parts.
:::

## Prerequisites

- Java 17 or newer.
- An [OpenAI API key](https://platform.openai.com/api-keys).
  If you prefer a model that runs on your own machine, see [Use a local model](#use-a-local-model) below.

## 1. Add the dependencies

LangChain4j offers integrations with many [LLM providers](integrations/language-models/index.md),
[embedding (vector) stores](integrations/embedding-stores/index.md) and more.
Each integration has its own dependency. This guide uses OpenAI (`langchain4j-open-ai`).
The `langchain4j` dependency adds the high-level [AI Services](tutorials/ai-services.md) API.

<Tabs>
<TabItem value="maven" label="Maven" default>

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-open-ai</artifactId>
    <version>1.25.1</version>
</dependency>
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j</artifactId>
    <version>1.25.1</version>
</dependency>
```

</TabItem>
<TabItem value="gradle" label="Gradle">

```groovy
implementation 'dev.langchain4j:langchain4j-open-ai:1.25.1'
implementation 'dev.langchain4j:langchain4j:1.25.1'
```

</TabItem>
</Tabs>

<details>
<summary>Bill of Materials (BOM)</summary>

When you use several LangChain4j modules, import the BOM and leave out the versions of the single modules.
For Maven:

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-bom</artifactId>
            <version>1.25.1</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>dev.langchain4j</groupId>
        <artifactId>langchain4j-open-ai</artifactId>
    </dependency>
</dependencies>
```

For Gradle:

```groovy
implementation platform('dev.langchain4j:langchain4j-bom:1.25.1')
implementation 'dev.langchain4j:langchain4j-open-ai'
```

Community integrations (artifacts named `langchain4j-community-*`) have their own `langchain4j-community-bom`.

:::note
`langchain4j-bom` always contains the latest versions of all LangChain4j modules.
:::

:::note
While the `langchain4j-bom` version is `1.25.1`,
many of the modules still have version `1.25.1-beta35`,
so there might be some breaking changes for these modules in the future.
See [Stability and Versioning](stability-and-versioning.md).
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
        <version>1.26.0-SNAPSHOT</version>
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
        .reasoningEffort("none")
        .build();
```

`reasoningEffort("none")` turns off the model's reasoning, which makes answers faster and cheaper.
You need it for the tools in step 4: with this model, the OpenAI API that `OpenAiChatModel` uses
(Chat Completions) accepts tools only without reasoning.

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
`AiServices.create(...)` is a shortcut: the next steps use `AiServices.builder(...)`, which lets you add tools,
chat memory and more.
Methods of an AI Service can also take several parameters, use prompt templates,
and return your own classes and records instead of a `String`:
see [AI Services](tutorials/ai-services.md) and [Structured Outputs](tutorials/structured-outputs.md).

## 4. Give the model a tool

Tools let the model call your Java code. Annotate a method with `@Tool` and describe what it does,
then build the `assistant` with the tool instead of the one from step 3:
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

The user can influence which arguments the model passes, so treat them like user input: in a real application,
check for example that the order belongs to the current user.
Compile your code with the `-parameters` option, so that the model sees the real parameter names
(`orderId` instead of `arg0`): see [Parameter Name](tutorials/tools.md#parameter-name).
See [Tools](tutorials/tools.md) for more, and [MCP](tutorials/mcp.md) to use the tools of MCP servers.

## 5. Remember the conversation

By default, each call is independent: the model does not see your earlier messages.
Add a chat memory to keep the conversation, again instead of the `assistant` from the previous step:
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

`MessageWindowChatMemory` keeps up to 10 messages, including the system message, tool calls and tool results,
and sends them to the model with each new message.

This `assistant` has **one** conversation, shared by everyone who calls it. In an application with several users,
give each user their own memory with `@MemoryId` and a `chatMemoryProvider`
(see [Chat Memory in AI Services](tutorials/ai-services.md#chat-memory)); otherwise users see each other's messages.
To store conversations in a database, see [Chat Memory](tutorials/chat-memory.md).

<details>
<summary>Complete code</summary>

All steps in one file, ready to run:

```java
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;

public class GetStarted {

    interface Assistant {

        @SystemMessage("You are a friendly support agent of an online shop.")
        String chat(String userMessage);
    }

    static class OrderTools {

        @Tool("Returns the delivery status of an order")
        String getOrderStatus(String orderId) {
            return "Order " + orderId + ": shipped, arrives tomorrow";
        }
    }

    public static void main(String[] args) {
        ChatModel model = OpenAiChatModel.builder()
                .apiKey(System.getenv("OPENAI_API_KEY"))
                .modelName("gpt-6-luna")
                .reasoningEffort("none")
                .build();

        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(new OrderTools())
                .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                .build();

        System.out.println(assistant.chat("Where is my order 12345?"));
        System.out.println(assistant.chat("And when will it arrive?"));
    }
}
```

</details>

## Use a local model

To run a model on your own machine, install [Ollama](https://ollama.com/), download a model
(for example `ollama pull llama3.2`), and add the Ollama dependency:

<Tabs>
<TabItem value="maven" label="Maven" default>

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-ollama</artifactId>
    <version>1.25.1</version>
</dependency>
```

</TabItem>
<TabItem value="gradle" label="Gradle">

```groovy
implementation 'dev.langchain4j:langchain4j-ollama:1.25.1'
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

The rest of the code stays the same. This is how you switch between the
[supported LLM providers](integrations/language-models/index.md). The model and its integration need to support the
features you use: for example, tools need a model with tool calling (see the Tools column of the comparison table).

## Next steps

- [AI Services](tutorials/ai-services.md): everything an AI Service can do.
- [RAG (Retrieval-Augmented Generation)](tutorials/rag.md): answer questions from your own documents.
- [Agents](tutorials/agents.md): combine several AI Services and tools into workflows and agents.
- [Guardrails](tutorials/guardrails.md) and [tool guardrails](tutorials/tool-guardrails.md): check what goes into the
  model and what comes out, and the calls and the results of tools.
- [Observability](tutorials/observability.md) and [Testing](tutorials/testing.md): get ready for production.
- [Quarkus](tutorials/quarkus-integration.md), [Spring Boot](tutorials/spring-boot-integration.md),
  [Helidon](tutorials/helidon-integration.md) and [Micronaut](tutorials/micronaut-integration.md): use LangChain4j in your framework.
- [Examples](https://github.com/langchain4j/langchain4j-examples): complete applications in plain Java and with frameworks,
  and the [Quarkus LangChain4j samples](https://github.com/quarkiverse/quarkus-langchain4j/tree/main/samples).
