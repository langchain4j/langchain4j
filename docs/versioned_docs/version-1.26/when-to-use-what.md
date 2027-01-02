---
sidebar_position: 3
title: When to Use What
description: "Choose how to build with LangChain4j: AI Services, agents (workflows or a supervisor), the low-level ChatModel API, a framework integration, and Easy RAG or a custom RAG pipeline."
---

# When to Use What

LangChain4j offers several ways to build the same thing, at different levels.
This page helps you choose. In short:

**Start with a Java interface. Use agents when you need them. Drop down to the building blocks when you need control.**

The levels are not separate products: they are built on each other, and you can mix them in one application.
An agent is built like an AI Service, an AI Service calls a `ChatModel`, and every part can be replaced
or customized.

## Overview

| You want to... | Use | Start with |
|---|---|---|
| Chat with a model, extract data into Java objects, let the model call your methods | An AI Service | [AI Services](tutorials/ai-services.md) |
| Answer questions from your own documents | RAG with an AI Service | [RAG](tutorials/rag.md) |
| Run several steps, each with its own instructions, in an order your code defines | An agentic workflow | [Workflows](tutorials/agents.md#workflow-patterns) |
| Let a model decide which agent to call next | A supervisor agent | [Supervisor](tutorials/agents.md#pure-agentic-ai) |
| Control every message and request yourself | The low-level `ChatModel` API | [Chat and Language Models](tutorials/chat-and-language-models.md) |
| Use LangChain4j in Quarkus, Spring Boot, Helidon, Micronaut or Jakarta EE | The integration for your framework | [Frameworks](#plain-java-or-a-framework-integration) |

## AI Services: start here

An [AI Service](tutorials/ai-services.md) is a Java interface that LangChain4j implements for you.
You declare what you need, and LangChain4j sends the request to the model and turns the answer into the return type
of your method:

```java
interface Assistant {

    @SystemMessage("You are a friendly support agent of an online shop.")
    String chat(String userMessage);
}

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(model)
        .tools(new OrderTools())
        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
        .build();
```

Here `OrderTools` is a class with methods annotated with `@Tool`, as in
[Get Started](get-started.md#4-give-the-model-a-tool).
The same interface can get [tools](tutorials/tools.md), [chat memory](tutorials/chat-memory.md),
[RAG](tutorials/rag.md), [guardrails](tutorials/guardrails.md) and [structured outputs](tutorials/structured-outputs.md)
(methods that return your own classes and records).
An AI Service with tools is already a simple agent: the model decides which tools to call, in a loop, until it can
answer.

Use an AI Service for most features: assistants, chatbots, extraction of data, classification, summaries,
and tasks where the model needs a few tools. It is the best place to start, also when you plan to build agents later.

## Agents: when one AI Service is not enough

The `langchain4j-agentic` module combines several agents into one system. Each agent is defined like an AI Service.
Consider it when:

- a task has several steps, and each step needs its own instructions, tools or model;
- one prompt with many tools gets too long, or the model mixes up its tasks;
- a run takes long, waits for a person, or must continue after a restart.

There are two main styles, and you can nest one in the other:

- A **workflow** (sequence, loop, parallel, conditional) runs the agents in an order that your code defines.
  It is predictable, uses only the model calls you planned, and is easy to test. Prefer it when you know the steps.
- A **supervisor** agent asks a model which agent to call next, until the request is done. It handles requests whose
  steps cannot be known in advance, but it makes more model calls and is harder to predict and test.

See [AI Agents in Java](tutorials/ai-agents-in-java.md) for an overview, and
[Agents and Agentic AI](tutorials/agents.md) for the full guide.

## The low-level API: full control

Below AI Services are the building blocks: [`ChatModel`](tutorials/chat-and-language-models.md),
messages such as `SystemMessage` and `UserMessage`, [`ChatMemory`](tutorials/chat-memory.md),
tool specifications, embedding models and stores. You combine them yourself:

```java
ChatRequest request = ChatRequest.builder()
        .messages(
                SystemMessage.from("You are a friendly support agent of an online shop."),
                UserMessage.from("Where is my order 12345?"))
        .temperature(0.2)
        .build();

ChatResponse response = model.chat(request);
String answer = response.aiMessage().text();
```

You decide which messages are sent, which parameters each request has, and what happens with each response,
for example whether a tool call requested by the model is run.
The price is more code: you write what an AI Service would do for you.

Use the low-level API when you need this control, or when you build your own abstraction on top of LangChain4j.
You can also mix the levels: an AI Service can use your own `ChatMemory`, `ContentRetriever` or tool executor.

## Plain Java or a framework integration

LangChain4j works in plain Java: you create the models and AI Services with builders, as in the examples on this
site. If your application uses a framework, its integration creates the models from your configuration and makes
AI Services available for injection:

- **Quarkus**: the [Quarkus LangChain4j extension](tutorials/quarkus-integration.md).
- **Spring Boot**: the [Spring Boot starters](tutorials/spring-boot-integration.md).
- **Helidon**: the [Helidon integration](tutorials/helidon-integration.md).
- **Micronaut**: the [Micronaut integration](tutorials/micronaut-integration.md).
- **Jakarta EE**: the [CDI integration](integrations/frameworks/cdi.md).

The concepts are the same everywhere (AI Services, tools, chat memory, RAG, agents), so what you learn on this site
applies. Use the integration of the framework you already have; without a framework, use plain Java.

## RAG: Easy RAG or a custom pipeline

To answer questions from your own documents, LangChain4j offers [RAG](tutorials/rag.md)
(retrieval-augmented generation) at several levels:

- **[Easy RAG](tutorials/rag.md#easy-rag)**: point it to your documents, and it chooses how to parse and split them,
  with an embedding model that runs inside your JVM. Good for a first try or a prototype.
- **[A custom pipeline](tutorials/rag.md#core-rag-apis)**: you choose how documents are loaded and split, the
  embedding model and the [embedding store](integrations/embedding-stores/index.md), for example a database that you
  already run.
- **[Advanced RAG](tutorials/rag.md#advanced-rag)**: add query transformation, routing between several sources,
  and re-ranking when the answers need to get better.

You can start with Easy RAG and replace its parts one by one when you need to.

## Next steps

- [Get Started](get-started.md): build your first AI Service with a tool and chat memory.
- [AI Services](tutorials/ai-services.md): everything an AI Service can do.
- [AI Agents in Java](tutorials/ai-agents-in-java.md): an overview of agents in LangChain4j.
