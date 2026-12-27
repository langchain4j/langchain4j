---
title: "LangChain4j 1.25: highlights"
description: "Tool approval and tool guardrails for AI Services, Gemini built-in tools together with your own tools, agent listeners that see what the planning models answered, one place to configure every A2A client agent, full-text retrieval with Infinispan, and a guide to testing."
slug: langchain4j-1-25
date: 2026-12-10
authors: [langchain4j]
tags: [release]
---

LangChain4j 1.25 lets you decide whether a tool call may run: a person, your code or a model can approve a call before
it runs, and guardrails check what goes into a tool and what comes out of it. Gemini can use Google Search, Google
Maps, URL context and code execution together with your own tools. Agent listeners now see what the models of the
agentic patterns answered, one class can configure every A2A client agent of an application, and Infinispan gets
full-text retrieval and non-blocking stores. Failures in non-blocking code now always reach the future or the `onError`
callback, and the documentation has a new guide to testing.

<!-- truncate -->

To upgrade, set the version of the `langchain4j-bom` to `1.25.0`. The BOM also sets the versions of the modules that
are still in beta, such as `langchain4j-agentic` and `langchain4j-google-genai`, to `1.25.0-beta35`:

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-bom</artifactId>
            <version>1.25.0</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

Please read the [breaking changes](#breaking-changes) before you upgrade.

## Tool approval: decide whether a tool call may run

With [tools](/tutorials/tools), the model decides which tool to call and with which arguments. Some calls are harmless,
such as looking up the weather. Others are not, such as transferring money or sending an email. Mark such a tool with
`@Tool(requiresApproval = true)`. Before an AI Service runs a call of this tool, it stops and returns a
`ToolApprovalRequest` with the calls to approve. Your application asks the user and then resumes the AI Service with the
answer. Approved calls run. For a rejected call, the model gets your text as the result of the tool, and the
conversation goes on:

```java
class BankTools {

    @Tool(description = "Transfers money to another account", requiresApproval = true)
    String transferMoney(@P("the recipient") String recipient, @P("the amount in EUR") int amount) {
        return "Transferred " + amount + " EUR to " + recipient;
    }
}

interface Assistant {

    Result<String> chat(String userMessage);

    Result<String> resume(ToolApprovalResponse response);
}

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .build();

Result<String> result = assistant.chat("Send 50 EUR to Bob");

while (result.toolApprovalRequest() != null) {
    ToolApprovalResponse response = result.toolApprovalRequest().decide(call -> askTheUser(call)
            ? ToolApprovalDecision.approve()
            : ToolApprovalDecision.reject("The user did not approve this transfer."));
    result = assistant.resume(response);
}
```

Here, `askTheUser` stands for your own user interface. You do not have to mark each tool: a `ToolCallPolicy` decides for
each call, for example by tool name, by argument or by how often a tool was called. A policy or an automatic approver
can also be a decision model or a chat model, which approves the routine calls and leaves the rest to a person. Tool
approval works with every kind of tool, including MCP tools, and in every kind of AI Service method, such as
`CompletableFuture` and `TokenStream`. Two new events, `ToolCallEscalatedEvent` and `ToolCallDecidedEvent`, give an audit
log the whole route of each call.

Tool approval is experimental. It is not applied yet when the Quarkus LangChain4j extension builds the AI Service.

Read more: [Tool Approval](/tutorials/tool-approval)
([#7404](https://github.com/langchain4j/langchain4j/pull/7404))

## Tool guardrails: check what goes into a tool and what comes out

The model chooses the arguments of a tool call, and the text that a tool returns, such as a fetched web page, goes
straight back to the model. Both can be abused: a web page can hide instructions for the model, which is called
indirect prompt injection. A tool input guardrail runs before a tool and can accept the arguments, rewrite them or
reject the call. A tool output guardrail runs after a tool and can accept the result, rewrite it or reject it, before
the model sees it. Tool guardrails work for `@Tool` methods, programmatic tools, tools from a `ToolProvider` and MCP
tools. They are experimental, and not applied yet when the Quarkus LangChain4j extension builds the AI Service.

Read more: [Tool Guardrails](/tutorials/tool-guardrails)
([#7202](https://github.com/langchain4j/langchain4j/pull/7202))

## Gemini: built-in tools together with your own tools

With `GoogleGenAiChatModel` and `GoogleGenAiStreamingChatModel`, your tools now work in the same request as Google
Search, Google Maps, URL context and code execution. The model can search the web or run code first, and then call one
of your tools with the result. Before, the Gemini API rejected requests that combined both kinds of tools.

```java
ChatModel gemini = GoogleGenAiChatModel.builder()
        .apiKey(System.getenv("GOOGLE_AI_GEMINI_API_KEY"))
        .modelName("gemini-3.8-flash")
        .enableGoogleSearch(true)
        .build();

WeatherAssistant assistant = AiServices.builder(WeatherAssistant.class)
        .chatModel(gemini)
        .tools(new WeatherForecastService())
        .build();

String answer = assistant.chat("Which city hosts the next Summer Olympics, and what is its weather forecast?");
```

The searches, page reads and code runs that Gemini returns are kept in the `AiMessage` and sent back in the next
request, as the Gemini API requires, so they count as input tokens. The Gemini API accepts this combination from
Gemini 3 models on, as a preview feature.

Read more: [Combining your tools with built-in tools](/integrations/language-models/google-genai#combining-your-tools-with-built-in-tools)
([#6772](https://github.com/langchain4j/langchain4j/pull/6772))

## Agents: see what the planning models answered

Some agentic patterns call a model themselves to decide what to do next: the supervisor and the peer-to-peer planner
call a chat model, while the decision router, the confidence cascade and the decision scheduler ask a decision model.
An `AgentListener` is told about each of these calls in `onPlannerModelResponse`, but until now it got only the token
usage and the model name. Now `PlannerModelResponse` also gives you the response: `chatResponse()` for a chat model,
and `decisionResponse()`, with the answers and their probabilities, for a decision model. This listener prints the
answers of each decision, for example to tune the thresholds of a decision scheduler:

```java
AgentListener decisionPrinter = new AgentListener() {
    @Override
    public void onPlannerModelResponse(PlannerModelResponse response) {
        DecisionResponse decision = response.decisionResponse();
        if (decision != null) {
            decision.answers().forEach((question, answer) -> System.out.println(question + ": " + answer));
        }
    }
};
```

A listener that logs or exports everything it receives now also gets the content of these responses, such as the
plan of a supervisor.

Also new: several listeners on one agent are notified in the order you registered them, and the callbacks that end a
step, such as `afterAgentInvocation`, in the reverse order. Before, the order could change from one run to the next.
So a listener that makes a context current, for example for tracing, now gives it to the listeners registered after
it.

Read more: [Observability of agents](/tutorials/agents#observability)
([#7333](https://github.com/langchain4j/langchain4j/pull/7333), [#7250](https://github.com/langchain4j/langchain4j/pull/7250))

## One place to configure every A2A client agent

An application that calls remote agents over the A2A protocol often needs the same settings, such as credentials,
for all of them. Implement `A2AClientConfigurator` and register it with the Java `ServiceLoader`: it is applied to
every A2A client agent, including the ones you declare with annotations.

```java
public class BearerTokenConfigurator implements A2AClientConfigurator {

    @Override
    public Map<String, String> agentCardHeaders(A2AClientContext context) {
        return authorization();
    }

    @Override
    public Map<String, String> messageHeaders(A2AClientContext context) {
        return authorization();
    }

    private static Map<String, String> authorization() {
        return Map.of("Authorization", "Bearer " + System.getenv("A2A_TOKEN"));
    }
}
```

Register it in `META-INF/services/dev.langchain4j.agentic.a2a.A2AClientConfigurator`:

```text
com.example.BearerTokenConfigurator
```

`agentCardHeaders` is called each time the Agent Card is fetched and `messageHeaders` for every message, so both can
return a fresh token. The `A2AClientContext` says which agent is being configured, so the credentials can differ per
agent. For anything that headers cannot do, `customize(A2AClientContext, ClientBuilder)` gives you the client builder
of the A2A Java SDK.

Read more: [Configuring every A2A client](/tutorials/agents#configuring-every-a2a-client)
([#7158](https://github.com/langchain4j/langchain4j/pull/7158))

## Infinispan: full-text retrieval and non-blocking stores

The new `InfinispanContentRetriever` finds content with the full-text search of Infinispan, so it needs no embedding
model. Use it for keyword search in a RAG pipeline, instead of or next to vector search. It reads the text that an
`InfinispanEmbeddingStore` stores, once the store indexes that text for full-text search:

```java
InfinispanEmbeddingStore store = InfinispanEmbeddingStore.builder()
        .cacheName("my-cache")
        .dimension(384)
        .textFieldAnnotation(InfinispanStoreConfiguration.TEXT_FIELD_ANNOTATION_FULLTEXT)
        .infinispanConfigBuilder(infinispanConfig)
        .build();

InfinispanContentRetriever retriever = InfinispanContentRetriever.builder()
        .embeddingStore(store)
        .maxResults(5)
        .build();

List<Content> results = retriever.retrieve(Query.from("vector search in Infinispan"));
```

`InfinispanEmbeddingStore` and `InfinispanChatMemoryStore` now also implement the non-blocking methods, such as
`searchAsync` and `getMessagesAsync`, so you can use them in asynchronous and reactive AI Services without blocking a
thread.

Read more: [Infinispan](/integrations/embedding-stores/infinispan#infinispancontentretriever)
([#7208](https://github.com/langchain4j/langchain4j/pull/7208), [#7195](https://github.com/langchain4j/langchain4j/pull/7195))

## Error handling you can rely on in every mode

Asynchronous methods now report every failure through the returned future or the `onError` callback, instead of
throwing it, also for an invalid request. Before, some of them threw at once: for example, `chatAsync` with an empty
list of messages threw an `IllegalArgumentException`. Now one handler is enough:

```java
model.chatAsync("Hello")
        .thenAccept(System.out::println)
        .exceptionally(error -> {
            System.err.println("The call failed: " + error);
            return null;
        });
```

The same holds for streaming with a `StreamingChatResponseHandler`, for `TokenStream` in AI Services, and for the
asynchronous methods of the other models, RAG components, guardrails, HTTP clients and the MCP client. Code that
caught these exceptions around the call must now handle them in the future or in `onError`: see
[breaking changes](#breaking-changes).

Rolling back tools also works the same way in every AI Service mode now. With `compensateOnToolErrors(true)`
(experimental), the tool calls that succeeded and have a `@CompensateFor` action are rolled back when another tool
fails. Before, the synchronous mode did not roll back when the tool error ended the call, and the `TokenStream` mode
did not roll back at all. Now both work like the other modes, also when a `TokenStream` call is cancelled.

Read more: [Non-blocking and Reactive](/tutorials/non-blocking),
[Compensating Tool Actions](/tutorials/tools#compensating-tool-actions)
([#7106](https://github.com/langchain4j/langchain4j/pull/7106), [#7168](https://github.com/langchain4j/langchain4j/pull/7168))

## A guide to testing

A model can answer differently each time, each call costs time and money, and whether an answer is right is often a
question of meaning. The new [Testing](/tutorials/testing) guide shows how to test an LLM application anyway, with the
`langchain4j-test` module, JUnit and AssertJ: unit tests with a mock model, checking which tools an AI Service
executed and with which arguments, judging answers with a model, and tests with a real model.

```java
@Test
void should_cancel_the_booking() {
    MockChatModel model = MockChatModel.thatCallsTool("cancelBooking", Map.of("bookingNumber", "MS-777"))
            .thenResponds("Your booking MS-777 is cancelled.");

    Assistant assistant = AiServices.builder(Assistant.class)
            .chatModel(model)
            .tools(new BookingTools("MS-777"))
            .build();

    AiServiceCapture capture = capture(() -> assistant.chat("Please cancel my booking MS-777"));

    assertThat(capture)
            .hasToolExecutedWith("cancelBooking", Map.of("bookingNumber", "MS-777"))
            .hasNoFailedToolExecutions()
            .hasOwnChatModelCallCount(2);
}
```

A new [Evaluation](/tutorials/evaluation) page explains how evaluation, which measures how good the answers are with
the real model and realistic data, differs from testing.

## Smaller changes

- **AI Services:** a tool error that ends the call no longer leaves tool calls without results in the chat memory. Before,
  most providers rejected every later call of that conversation with an error
  ([#7297](https://github.com/langchain4j/langchain4j/pull/7297)). `@Tool` also accepts `description` as another name
  of `value`, for example `@Tool(name = "fetch_page", description = "Fetches a web page")`
  ([#7405](https://github.com/langchain4j/langchain4j/pull/7405)).
- **Decision models:** `DecisionRequest.builder().instructions(...)` gives rules that apply to all questions of one
  request, such as the meaning of a term ([#7428](https://github.com/langchain4j/langchain4j/pull/7428)).
- **Mistral AI:** `reasoningEffort` and `customParameters` can be set on the chat models and on the request
  parameters ([#7460](https://github.com/langchain4j/langchain4j/pull/7460)).
- **MCP:** when listening for list-change notifications fails, the client subscribes again, with a growing delay
  ([#7286](https://github.com/langchain4j/langchain4j/pull/7286)). The registry client encodes its query parameters
  ([#7329](https://github.com/langchain4j/langchain4j/pull/7329)) and no longer changes the header map you give it
  ([#7327](https://github.com/langchain4j/langchain4j/pull/7327)). Listing resource templates passes on the invocation
  context ([#7322](https://github.com/langchain4j/langchain4j/pull/7322)).
- **MCP:** frameworks can adjust every Streamable HTTP and WebSocket transport of an application, for example to route
  it through a proxy, with the internal `McpTransportCustomizer` SPI
  ([#7170](https://github.com/langchain4j/langchain4j/pull/7170)).
- **Agents:** an agentic system that saves its `AgenticScope` can now resume every pattern from a saved scope. The
  resumed call returns the result of the uninterrupted run and invokes only the subagents that had not completed.
  Before, this worked only for some patterns ([#7426](https://github.com/langchain4j/langchain4j/pull/7426)).
- **Agents:** `@A2AClientAgent` and `@McpClientAgent` agents declared on a class, and not on an interface, now work.
  They are created through the `agentInstanceFactory` of an `AgentConfigurator`, which Quarkus LangChain4j uses for
  agents that are CDI beans ([#7309](https://github.com/langchain4j/langchain4j/pull/7309)).
- **Agents:** the parallel mapper accepts arrays of primitive types
  ([#7162](https://github.com/langchain4j/langchain4j/pull/7162)), and passes each item to the first argument that the
  framework does not provide, also when the subagent takes the `AgenticScope` first
  ([#7280](https://github.com/langchain4j/langchain4j/pull/7280)).
- **RAG:** the SQL and Hibernate content retrievers return no content when the model answers without text, instead of
  failing with a `NullPointerException`, and fail with a clear exception when the answer was cut off or filtered
  ([#7293](https://github.com/langchain4j/langchain4j/pull/7293)).
- **OpenAI Official and Azure OpenAI:** streaming no longer fails when the first chunks arrive very quickly, and a
  handler can cancel the stream from the first chunk ([#7310](https://github.com/langchain4j/langchain4j/pull/7310)).
- **Dependencies:** among others, Hibernate ORM 7.4.17, the OpenSearch Java client 2.26.0 and the Elasticsearch
  client 9.5.7.
- **Documentation:** coding agents can read the documentation as Markdown, through
  [llms.txt](https://docs.langchain4j.dev/llms.txt) ([#7356](https://github.com/langchain4j/langchain4j/pull/7356)).
  The [Get Started](/get-started) page now goes from the first chat call to an AI Service with a tool and chat memory
  ([#7357](https://github.com/langchain4j/langchain4j/pull/7357)), the diagrams are redrawn
  ([#7361](https://github.com/langchain4j/langchain4j/pull/7361)), and the comparison tables of the integrations are
  corrected ([#7355](https://github.com/langchain4j/langchain4j/pull/7355)).

The [release notes](https://github.com/langchain4j/langchain4j/releases/tag/1.25.0) list every change.

## Breaking changes

- **Streaming with a handler no longer throws** ([#7106](https://github.com/langchain4j/langchain4j/pull/7106)).
  `StreamingChatModel.chat(..., handler)` now reports every failure, also an invalid request such as a parameter that
  the model does not support, to the `onError` of the handler, which can be called before `chat(...)` returns. The
  same applies to `TokenStream.start()` of AI Services, and an AI Service method that returns a Reactor `Flux` now
  returns a failing `Flux`. A `null` handler is rejected with an `IllegalArgumentException`. Move the handling of
  these failures from a `try`/`catch` around the call to `onError`:

  ```java
  model.chat(chatRequest, new StreamingChatResponseHandler() {

      @Override
      public void onCompleteResponse(ChatResponse completeResponse) {
          // use the response
      }

      @Override
      public void onError(Throwable error) {
          // an invalid request now arrives here, like any other failure
      }
  });
  ```

- **Anthropic** ([#7353](https://github.com/langchain4j/langchain4j/pull/7353)).
  `AnthropicChatModelName.CLAUDE_SONNET_4_5_20250929` is removed: the model is retired, so requests with it already
  fail. Use another model, for example `CLAUDE_SONNET_4_6`. `CLAUDE_OPUS_4_5_20251101` is deprecated for removal, as
  the model retires on January 22, 2027.
- **Gemini code execution** ([#6772](https://github.com/langchain4j/langchain4j/pull/6772)). With
  `enableCodeExecution(true)` and the default `includeCodeExecutionOutput(false)`, the executed code and its result are
  now sent back to the model in the next requests, where they count as input tokens. Before, they were dropped.
- **RAG routing in asynchronous and reactive AI Services**
  ([#7106](https://github.com/langchain4j/langchain4j/pull/7106)). A `LanguageModelQueryRouter` with a chat model that
  has no native asynchronous support, such as Ollama, Mistral or Azure OpenAI, used to route nowhere with the default
  fallback strategy. It now fails with an `UnsupportedFeatureException`. Call `offloadBlocking(true)` on the
  `DefaultRetrievalAugmentor` builder, or route with a chat model that has native asynchronous support.
- **Embedding stores without filter support** ([#7482](https://github.com/langchain4j/langchain4j/pull/7482)).
  `search()` of `WeaviateEmbeddingStore`, `VespaEmbeddingStore` and `CouchbaseEmbeddingStore` now throws an
  `UnsupportedFeatureException` when the request has a filter. These stores never supported metadata filters, and they
  ignored the filter without a warning, so you got unfiltered results. Use an embedding store that supports filtering
  by metadata, or remove the filter from the request.
- **Prompt injection guardrail** ([#7017](https://github.com/langchain4j/langchain4j/pull/7017)).
  `PatternBasedPromptInjectionGuardrail` logs only the pattern that matched, no longer the blocked message, which can
  contain private data.
- **Tool compensation (experimental)** ([#7168](https://github.com/langchain4j/langchain4j/pull/7168)). Code that
  creates a `ToolCompensatedEvent` itself must now call `compensationError(...)` on its builder, with `null` when the
  rollback worked. The text that replaces the result of a rolled-back tool has changed. With
  `executeToolsConcurrently(...)`, a tool call that the executor rejects now counts as a failed tool call.
- **Agents (beta)** ([#7333](https://github.com/langchain4j/langchain4j/pull/7333)). The question that the decision
  router asks its decision model is now named `agent` instead of `decision-agent`
  (`DecisionRouterPlanner.CHOICE_QUESTION_NAME`).

If you upgrade from 1.24.0, also read the breaking changes of
[1.24.1](https://github.com/langchain4j/langchain4j/releases/tag/1.24.1), which made the handling of untrusted input
safer:

- LangChain4j no longer downloads media given by URL, and no longer reads local files from `file:` URLs. Amazon
  Bedrock, Ollama and Workers AI image editing reject images and PDF files given by URL: create the content from a
  file or from its bytes instead. The Gemini integrations pass `http` and `https` media URLs on to Gemini, which must
  be able to reach them ([#7267](https://github.com/langchain4j/langchain4j/pull/7267)).
- The Apache Tika and Apache PDFBox document parsers limit the text they extract, and `SqlFilterParser` limits the
  size, nesting and parse time of a filter. You can raise these limits
  ([#7271](https://github.com/langchain4j/langchain4j/pull/7271),
  [#7300](https://github.com/langchain4j/langchain4j/pull/7300),
  [#7275](https://github.com/langchain4j/langchain4j/pull/7275)).

## Thank you

Thank you to everyone who contributed to this release:
[@arizedatngo](https://github.com/arizedatngo),
[@Ayomipo18](https://github.com/Ayomipo18),
[@carlesarnal](https://github.com/carlesarnal),
[@CryoThrust](https://github.com/CryoThrust),
[@dliubarskyi](https://github.com/dliubarskyi),
[@dmytrodanilenkov](https://github.com/dmytrodanilenkov),
[@edeandrea](https://github.com/edeandrea),
[@geoand](https://github.com/geoand),
[@glaforge](https://github.com/glaforge),
[@karesti](https://github.com/karesti),
[@king-wwwhhh](https://github.com/king-wwwhhh),
[@kingofalldevs](https://github.com/kingofalldevs),
[@liotur](https://github.com/liotur),
[@mariofusco](https://github.com/mariofusco),
[@markksantos](https://github.com/markksantos),
[@ningyixi](https://github.com/ningyixi),
[@stratika](https://github.com/stratika),
[@subhashpolisetti](https://github.com/subhashpolisetti),
[@Tundesjaiyesmi](https://github.com/Tundesjaiyesmi),
[@uhhgxg](https://github.com/uhhgxg) and
[@ZYZ666-RGB](https://github.com/ZYZ666-RGB).
