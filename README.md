# LangChain4j

[![Build Status](https://img.shields.io/github/actions/workflow/status/langchain4j/langchain4j/main.yaml?branch=main&style=for-the-badge&label=CI%20BUILD&logo=github)](https://github.com/langchain4j/langchain4j/actions/workflows/main.yaml)
[![Maven Version](https://img.shields.io/maven-central/v/dev.langchain4j/langchain4j?logo=apachemaven&style=for-the-badge)](https://central.sonatype.com/artifact/dev.langchain4j/langchain4j)
[![License](https://img.shields.io/github/license/langchain4j/langchain4j?style=for-the-badge)](https://github.com/langchain4j/langchain4j/blob/main/LICENSE)

[![Discord](https://img.shields.io/discord/1156626270772269217?logo=discord&style=for-the-badge)](https://discord.gg/JzTFvyjG6R)
[![BlueSky](https://img.shields.io/badge/@langchain4j-follow-blue?logo=bluesky&style=for-the-badge)](https://bsky.app/profile/langchain4j.dev)
[![X](https://img.shields.io/badge/@langchain4j-follow-blue?logo=x&style=for-the-badge)](https://x.com/langchain4j)

LangChain4j is an open-source Java library for building applications and agents powered by large language models
(LLMs).

Quarkus, Helidon, Micronaut, Apache Camel, Camunda, Kestra and WildFly [build on LangChain4j](#built-on-langchain4j).
[![GitHub stars](https://img.shields.io/github/stars/langchain4j/langchain4j?style=flat&label=GitHub%20stars)](https://github.com/langchain4j/langchain4j/stargazers)
[![Contributors](https://img.shields.io/github/contributors/langchain4j/langchain4j?style=flat&label=contributors)](https://github.com/langchain4j/langchain4j/graphs/contributors)
· [A new release about every three weeks](https://github.com/langchain4j/langchain4j/releases).

- **One API for many providers:** 20+ LLM providers and 40+ embedding (vector) stores. Switch between them without
  rewriting your code.
- **Building blocks that feel like plain Java:** AI Services, tools, MCP, RAG, agents, guardrails, structured outputs,
  chat memory, observability and testing support.
- **Works where your code runs:** plain Java, Quarkus, Spring Boot, Helidon, Micronaut and Jakarta EE.

## Quick start

Add the dependencies (Java 17 or newer):

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j</artifactId>
    <version>1.25.0</version>
</dependency>
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-open-ai</artifactId>
    <version>1.25.0</version>
</dependency>
```

Describe what you need as a Java interface, give the model a tool, and let LangChain4j do the rest:

```java
interface Assistant {

    @SystemMessage("You are a friendly support agent of an online shop.")
    String chat(String userMessage);
}

class OrderTools {

    @Tool("Returns the delivery status of an order")
    String getOrderStatus(String orderId) {
        return "Order " + orderId + ": shipped, arrives tomorrow";
    }
}

ChatModel model = OpenAiChatModel.builder()
        .apiKey(System.getenv("OPENAI_API_KEY"))
        .modelName("gpt-6-luna")
        .reasoningEffort("none") // tools with this model need it, see Get Started
        .build();

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(model)
        .tools(new OrderTools())
        .build();

String answer = assistant.chat("Where is my order 12345?");
// Your order 12345 has shipped and is expected to arrive tomorrow.
```

LangChain4j implements the `Assistant` interface for you. It sends the message to the model, runs `getOrderStatus`
when the model asks for it, and returns the model's final answer. To use another provider, such as a local model with
Ollama, you add its dependency and change how `model` is created. The model and its integration need to support the
features you use, such as tool calling: see the [comparison table](https://docs.langchain4j.dev/integrations/language-models/).

Continue with the [Get Started guide](https://docs.langchain4j.dev/get-started), which also shows the complete
program, and the [AI Services tutorial](https://docs.langchain4j.dev/tutorials/ai-services).
Using Quarkus, Spring Boot, Helidon or Micronaut? See [Frameworks](#frameworks).

## Features

- [AI Services](https://docs.langchain4j.dev/tutorials/ai-services): declare a Java interface and LangChain4j
  implements it. Methods can return text, your own classes and records, or a stream of tokens.
- [Tools](https://docs.langchain4j.dev/tutorials/tools) and [MCP](https://docs.langchain4j.dev/tutorials/mcp): let
  the model call your Java methods and the tools of Model Context Protocol servers.
- [RAG (retrieval-augmented generation)](https://docs.langchain4j.dev/tutorials/rag): load, split, embed and
  retrieve your documents, from a few lines of "Easy RAG" to a fully customized pipeline.
- [Agents](https://docs.langchain4j.dev/tutorials/ai-agents-in-java): workflows (sequence, loop, parallel,
  conditional), supervisor agents, more agentic patterns, human-in-the-loop steps, A2A, and runs that can be
  suspended, persisted and resumed ([full guide](https://docs.langchain4j.dev/tutorials/agents)).
- [Structured outputs](https://docs.langchain4j.dev/tutorials/structured-outputs): get answers as Java objects.
- [Chat memory](https://docs.langchain4j.dev/tutorials/chat-memory): keep the conversation, in memory or in a store.
- [Guardrails](https://docs.langchain4j.dev/tutorials/guardrails): check inputs and outputs, and let the model retry;
  [tool guardrails](https://docs.langchain4j.dev/tutorials/tool-guardrails) check the calls and the results of tools.
- [Streaming](https://docs.langchain4j.dev/tutorials/response-streaming) and
  [non-blocking calls](https://docs.langchain4j.dev/tutorials/non-blocking).
- Multimodal inputs: text, images, audio, video and PDF, depending on the model and the integration (see the
  [comparison table](https://docs.langchain4j.dev/integrations/language-models/)).
- [Observability](https://docs.langchain4j.dev/tutorials/observability): listeners for model calls, tools, RAG and
  AI Service events, and Micrometer metrics.
- [Testing](https://docs.langchain4j.dev/tutorials/testing): mock models for fast unit tests, and checks that use a
  model as a judge.
- [Decision services](https://docs.langchain4j.dev/tutorials/decision-services): ask typed questions (yes/no, one of
  several options) through plain Java interfaces.

Not sure where to start? [When to use what](https://docs.langchain4j.dev/when-to-use-what) compares AI Services,
agents, the low-level API and the framework integrations.

## Integrations

- **LLM providers:** OpenAI, Anthropic, Google Gemini, Amazon Bedrock, Azure OpenAI, Mistral AI, Ollama and
  [many more](https://docs.langchain4j.dev/integrations/language-models/).
- **Embedding (vector) stores:** PostgreSQL (pgvector), Elasticsearch, OpenSearch, MongoDB Atlas, Redis, Milvus,
  Qdrant, Pinecone, Weaviate, Chroma and
  [many more](https://docs.langchain4j.dev/integrations/embedding-stores/).
- **Also:** [embedding models](https://docs.langchain4j.dev/category/embedding-models) (including models that run
  inside your JVM), [document loaders](https://docs.langchain4j.dev/category/document-loaders) and
  [parsers](https://docs.langchain4j.dev/category/document-parsers),
  [re-ranking models](https://docs.langchain4j.dev/category/scoring-reranking-models),
  [image models](https://docs.langchain4j.dev/category/image-models),
  [web search engines](https://docs.langchain4j.dev/category/web-search-engines) and more.

Many integrations are maintained by the community in the
[langchain4j-community](https://github.com/langchain4j/langchain4j-community) repository.

## Frameworks

- **Quarkus:** the [Quarkus LangChain4j extension](https://docs.quarkiverse.io/quarkus-langchain4j/dev/index.html)
  ([samples](https://github.com/quarkiverse/quarkus-langchain4j/tree/main/samples)).
- **Spring Boot:** [Spring Boot starters](https://docs.langchain4j.dev/tutorials/spring-boot-integration) for Spring
  Boot 3.5+ and 4.
- **Helidon:** [Helidon integration](https://docs.langchain4j.dev/tutorials/helidon-integration).
- **Micronaut:** [Micronaut LangChain4j](https://micronaut-projects.github.io/micronaut-langchain4j/latest/guide/).
- **Jakarta EE:** [LangChain4j CDI](https://github.com/langchain4j/langchain4j-cdi).
- **Kotlin:** [coroutine support](https://docs.langchain4j.dev/tutorials/kotlin).

## Built on LangChain4j

Projects maintained by a foundation or a well-known company that use LangChain4j in a released version:

- [Quarkus](https://docs.quarkiverse.io/quarkus-langchain4j/dev/index.html),
  [Helidon](https://github.com/helidon-io/helidon-extensions/blob/main/extensions/langchain4j/docs/README.md) and
  [Micronaut](https://micronaut-projects.github.io/micronaut-langchain4j/latest/guide/): their own LangChain4j
  integrations (see [Frameworks](#frameworks)).
- [Apache Camel](https://camel.apache.org/components/latest/langchain4j-chat-component.html): LangChain4j components
  for integration routes.
- [Camunda](https://docs.camunda.io/docs/components/connectors/out-of-the-box-connectors/agentic-ai-aiagent/): the
  AI Agent connector for process orchestration.
- [Kestra](https://github.com/kestra-io/plugin-ai): the AI plugin for workflow orchestration.
- [WildFly](https://github.com/wildfly-extras/wildfly-ai-feature-pack): the AI feature pack.

## Versions and compatibility

- LangChain4j needs Java 17 or newer.
- [Release notes](https://github.com/langchain4j/langchain4j/releases) for every version.
- Use the `langchain4j-bom` to keep the versions of the LangChain4j modules in line, including the Spring Boot
  starters. Community integrations have their own `langchain4j-community-bom`. The
  [Get Started guide](https://docs.langchain4j.dev/get-started) shows how. With Quarkus, use the LangChain4j version
  that the Quarkus platform brings.
- Modules with a `-beta` version (for example `1.25.0-beta35`) and APIs marked `@Experimental` can still change in a
  future release.
- [Stability and versioning](https://docs.langchain4j.dev/stability-and-versioning) explains what stable, `-beta` and
  `@Experimental` mean, how breaking changes and deprecations are handled, and which older versions get fixes.

## Learn

- [Documentation](https://docs.langchain4j.dev) and [Javadoc](https://docs.langchain4j.dev/apidocs/index.html)
- [Ask the documentation chatbot](https://chat.langchain4j.dev/) (experimental)
- [Examples](https://github.com/langchain4j/langchain4j-examples): plain Java, Quarkus, Spring Boot, Helidon and more,
  and the [Quarkus LangChain4j samples](https://github.com/quarkiverse/quarkus-langchain4j/tree/main/samples)
- [LangChain4j for Beginners](https://github.com/microsoft/LangChain4j-for-Beginners), a free course by Microsoft
- [Useful materials](https://docs.langchain4j.dev/useful-materials)
- Using a coding agent? Point it to [llms.txt](https://docs.langchain4j.dev/llms.txt), or add `.md` to the address
  of any documentation page.
- This repository also ships an [agent skills marketplace](.agents/plugins/marketplace.json)
  (`plugins/langchain4j`) with installable skills for AI Services, RAG, the MCP client, and agentic
  workflows. Point a compatible agent at this repo as a local marketplace and install
  `langchain4j@langchain4j`. Claude Code and Codex can use the same plugin via their own manifests
  under `.claude-plugin/` and `plugins/langchain4j/.codex-plugin/`.

## Not a port of LangChain

Despite the name, LangChain4j is not a Java port of LangChain (Python). It is designed from the ground up for Java:
type safety, POJOs, annotations, interfaces, dependency injection and fluent APIs. Its API, internals and release
cycle are independent of the Python project.

## Get help

Ask on [Discord](https://discord.gg/JzTFvyjG6R) or in
[GitHub Discussions](https://github.com/langchain4j/langchain4j/discussions).
To request a feature or report a bug, [open an issue](https://github.com/langchain4j/langchain4j/issues/new/choose).
To report a security vulnerability, follow [SECURITY.md](https://github.com/langchain4j/langchain4j/blob/main/SECURITY.md)
and do not open a public issue.

## Contribute

See the [contribution guidelines](https://github.com/langchain4j/langchain4j/blob/main/CONTRIBUTING.md).

## License

LangChain4j is released under the [Apache License 2.0](https://github.com/langchain4j/langchain4j/blob/main/LICENSE).
