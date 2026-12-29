---
sidebar_position: 1
title: Introduction
description: LangChain4j is an open-source Java library for building applications and agents with large language models (LLMs). Learn what it offers and how it is organized.
---

# Introduction

LangChain4j is an open-source Java library for building applications and agents powered by large language models
(LLMs). It helps you add AI features to a Java application, from a single question to a model up to agents that use
tools, your own documents and other agents.

Here is what it gives you:

1. **One API for many providers.**
   LLM providers (such as OpenAI, Anthropic or Google Gemini) and embedding (vector) stores (such as PostgreSQL with
   pgvector, or Milvus) each have their own API. LangChain4j gives you one API for all of them, so you can try or
   switch providers without rewriting your code.
   It supports [20+ LLM providers](integrations/language-models/index.md)
   and [40+ embedding stores](integrations/embedding-stores/index.md).
2. **Building blocks for common patterns.**
   Prompt templates, chat memory, tools, structured outputs, retrieval-augmented generation (RAG), guardrails and
   agents each come as a Java interface with ready-to-use implementations.
   You can start with a few lines of code and customize each part when you need to.
3. **A library made for Java.**
   You work with interfaces, annotations, POJOs and records, dependency injection and fluent builders.
   LangChain4j works in plain Java and integrates with [Quarkus](tutorials/quarkus-integration.md),
   [Spring Boot](tutorials/spring-boot-integration.md), [Helidon](tutorials/helidon-integration.md),
   [Micronaut](tutorials/micronaut-integration.md) and [Jakarta EE](integrations/frameworks/cdi.md).
4. **Many examples.**
   The [examples repository](https://github.com/langchain4j/langchain4j-examples) shows how to build different kinds
   of applications, in plain Java and with the frameworks above. For Quarkus, see also the
   [Quarkus LangChain4j samples](https://github.com/quarkiverse/quarkus-langchain4j/tree/main/samples).

To write your first code, go to [Get Started](get-started.md).

:::note Not a port of LangChain (Python)
Despite the name, **LangChain4j is not a Java port of [LangChain](https://github.com/langchain-ai/langchain) (Python) — it is built for Java, not ported to it**.
It is designed from the ground up around Java conventions: type safety, POJOs, annotations, interfaces,
dependency injection and fluent APIs.
Its API, internals, and release cycle are independent of the Python LangChain project.
:::

## Two levels of abstraction

LangChain4j offers two levels of abstraction:
- **Low level.** Here you work directly with the building blocks, such as
  [ChatModel](tutorials/chat-and-language-models.md), `UserMessage`, `AiMessage`, `EmbeddingStore` and `Embedding`.
  You have full control over how to combine them, but you write more glue code.
- **High level.** Here you use APIs such as [AI Services](tutorials/ai-services.md) and [Agents](tutorials/agents.md).
  You declare what you need, for example as a Java interface, and LangChain4j does the work behind it.
  You can still adjust every part of the behavior.

![LangChain4j at two levels: AI Services and Agents on top of low-level building blocks for basics and RAG](/img/langchain4j-components.svg)

Not sure which level to use? See [When to Use What](when-to-use-what.md).

## Features

Models and stores:
- Integration with [20+ LLM providers](integrations/language-models/index.md)
- Integration with [40+ embedding (vector) stores](integrations/embedding-stores/index.md)
- Integration with [25+ embedding models](../category/embedding-models/), including models that run inside your JVM
- Integration with [15+ chat memory stores](../category/chat-memory-stores/)
- Integration with [10+ image generation models](../category/image-models/)
- Integration with [5+ scoring (re-ranking) models](../category/scoring-reranking-models/)
- Integration with moderation models (OpenAI, Mistral AI, watsonx and more)
- Multimodal inputs: text, images, audio, video and PDF, depending on the model and the integration (see the [comparison table](integrations/language-models/index.md))

Building applications:
- [AI Services](tutorials/ai-services.md): a high-level API where you declare a Java interface and LangChain4j implements it
- [Tools (function calling)](tutorials/tools.md)
- [Model Context Protocol (MCP)](tutorials/mcp.md): use the tools of MCP servers, or [build your own server](tutorials/mcp-stdio-server.md)
- [Structured outputs](tutorials/structured-outputs.md): answers as Java objects
- [Chat memory](tutorials/chat-memory.md): message window and token window, in memory or persisted
- Prompt templates
- [Streaming of responses](tutorials/response-streaming.md) and [non-blocking and reactive calls](tutorials/non-blocking.md)
- [Guardrails](tutorials/guardrails.md) for inputs and outputs, and [tool guardrails](tutorials/tool-guardrails.md) for
  the calls and the results of tools
- [Tool approval](tutorials/tool-approval.md): a person, or a model, approves risky tool calls before they run
- [Skills](tutorials/skills.md): reusable instructions that the model loads when it needs them
- [Classification](tutorials/classification.md) of text
- [Model routing](tutorials/model-routing.md): send each request to the model that fits it
- [Decision services](tutorials/decision-services.md) and [decision models](tutorials/decision-models.md): typed questions such as yes/no or one of several options
- [Code execution](../category/code-execution-engines/) of code generated by the model
- Tokenization and estimation of token counts
- [Kotlin extensions](tutorials/kotlin.md) with coroutine support

Agents:
- [AI agents in Java](tutorials/ai-agents-in-java.md): an overview of the ways to build agents, and of what helps to
  run them in production
- [Agents and agentic AI](tutorials/agents.md): workflows (sequence, loop, parallel, conditional), supervisor agents,
  more agentic patterns, human-in-the-loop steps, agent-to-agent (A2A) communication, and runs that can be suspended,
  persisted and resumed

[RAG (Retrieval-Augmented Generation)](tutorials/rag.md):
- Ingestion:
  - Loading documents of many types (TXT, PDF, DOC, PPT, XLS, etc.) from many sources (file system, URL, GitHub, Azure Blob Storage, Amazon S3, etc.)
  - Splitting documents into smaller segments using several splitting algorithms
  - Post-processing of documents and segments
  - Embedding segments using embedding models
  - Storing embeddings in an embedding (vector) store
- Retrieval (simple and advanced):
  - Transformation of queries (expansion, compression)
  - Routing of queries
  - Retrieving from a vector store and/or any custom sources
  - Re-ranking
  - Reciprocal Rank Fusion
  - Customization of each step in the RAG flow

Running in production:
- [Observability](tutorials/observability.md): listeners for model calls, tools, RAG and AI Service events, and Micrometer metrics
- [Logging](tutorials/logging.md) of requests and responses
- [Testing](tutorials/testing.md) with mock models and model-based checks, and [evaluation](tutorials/evaluation.md) of answer quality
- [A custom HTTP client](tutorials/customizable-http-client.md)

## Library structure

LangChain4j has a modular design:
- The `langchain4j-core` module defines the core abstractions (such as `ChatModel` and `EmbeddingStore`) and their APIs.
- The main `langchain4j` module contains high-level features such as [AI Services](tutorials/ai-services.md),
  as well as useful tools like document loaders and [chat memory](tutorials/chat-memory.md) implementations.
- Many `langchain4j-{integration}` modules each integrate one LLM provider, embedding store or other service.
  You can use an integration module on its own. For the high-level features, also add the main `langchain4j` module.
- The `langchain4j-bom` (bill of materials) keeps the versions of these modules in line, including the Spring Boot
  starters. Community integrations have their own `langchain4j-community-bom`. See [Get Started](get-started.md).

## Repositories

- [Main repository](https://github.com/langchain4j/langchain4j)
- [Community integrations](https://github.com/langchain4j/langchain4j-community)
- [Quarkus extension](https://github.com/quarkiverse/quarkus-langchain4j)
- [Spring Boot integration](https://github.com/langchain4j/langchain4j-spring)
- [Micronaut integration](https://github.com/micronaut-projects/micronaut-langchain4j)
- [Jakarta EE (CDI) integration](https://github.com/langchain4j/langchain4j-cdi)
- [Examples](https://github.com/langchain4j/langchain4j-examples)
- [Awesome LangChain4j](https://github.com/langchain4j/awesome-langchain4j): projects, articles and examples from the community

## Use cases

Some examples of what you can build:

- **Assistants that know your data and can act.** For example, a customer support assistant that answers questions
  from your documentation, and looks up, changes or cancels orders through your own services.
- **Agents for multi-step tasks.** Agents that plan and carry out a task with tools and other agents, and ask a person
  for approval when needed.
- **Extraction of structured data.** Turn unstructured text, documents and images (invoices, CVs, support tickets,
  customer reviews) into Java objects.
- **Classification and routing.** Sort support tickets, moderate content, or decide which workflow should handle a
  request.
- **Generation and transformation of text.** Write emails tailored to each customer, summarize, proofread, rewrite or
  translate.

## Community integrations

Some integrations are maintained in the [community repository](https://github.com/langchain4j/langchain4j-community).
They work with the same APIs as the integrations in the main repository.
Their artifact and package names contain `community` (for example `langchain4j-community-xinference`).
The community repository makes it easier to maintain more integrations, separately from the main repository.
