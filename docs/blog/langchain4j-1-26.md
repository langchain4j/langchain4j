---
title: "LangChain4j 1.26: highlights"
description: "Checkpoints, rollback and fork for agentic systems, tool hints for tool approval, new decision models for Elasticsearch and Jina, and more stable APIs."
slug: langchain4j-1-26
date: 2026-12-30
authors: [langchain4j]
tags: [release]
---

LangChain4j 1.26 lets you go back in time in an agentic system: an agent run keeps a history of checkpoints, and you can
roll it back to one of them or fork it. Tool approval can now decide by what a tool does, so you no longer list every
tool that needs approval. There are two new decision models, for Elasticsearch and for Jina. And more APIs and modules
are now stable.

<!-- truncate -->

To upgrade, set the version of the `langchain4j-bom` to `1.26.0`. The BOM also sets the versions of the modules that
are still in beta, such as `langchain4j-agentic` and `langchain4j-google-genai`, to `1.26.0-beta36`:

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-bom</artifactId>
            <version>1.26.0</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

Please read the [upgrade notes](#upgrade-notes) before you upgrade.

## Agents: checkpoints, rollback and fork

An agentic system is made of agents that work together, for example in a sequence, a loop or under a supervisor. While
it runs, the framework keeps its state in an `AgenticScope`. With a store, the scope is saved under a memory id after each
agent. A store that keeps checkpoints, such as `InMemoryAgenticScopeStore`, keeps each of these saved copies, so the
scope now has a history. You can:

- list the history with `scope.history()`, and the steps that led to the current state with `scope.checkpoints()`;
- go back with `scope.rollback(checkpointId)`: after a checkpoint in the middle of a call, the next call with the same
  memory id goes on from there, and the agents that had completed by then are not invoked again. After the checkpoint
  at the end of a call, the next call is a new one;
- create another scope from a checkpoint with `scope.fork(checkpointId, newMemoryId)`, to try another way from there
  and keep the first scope as it is.

The checkpoints also record the chat memories that belong to the memory id of the scope, so a rollback or a fork also
restores what the agents remembered. A chat memory that all scopes share, like the one of a typed agent whose method
has no `@MemoryId` parameter, is not restored. A store can refuse to record chat memories, for example because of rules
on personal data: `InMemoryAgenticScopeStore.builder().recordsChatMemories(false).build()`.

A rollback does not undo what the tools of the agents did outside the scope, for example an email that was sent.

```java
interface ReportWriter extends AgenticScopeAccess {

    @Agent
    String write(@MemoryId String memoryId, @V("topic") String topic);
}

ReportWriter reportWriter = AgenticServices.sequenceBuilder(ReportWriter.class)
        .subAgents(researcher, writer) // two agents, named "researcher" and "writer"
        .outputKey("report")
        .agenticScopeStore(new InMemoryAgenticScopeStore())
        .build();

reportWriter.write("report-1", "customer churn in the last quarter");

AgenticScope scope = reportWriter.getAgenticScope("report-1");
AgenticScopeCheckpoint afterTheResearch = scope.checkpoints().stream()
        .filter(checkpoint -> "researcher".equals(checkpoint.agentName()))
        .findFirst().orElseThrow();

// go back: a new call with "report-1" goes on after the researcher, so only the writer runs again
scope.rollback(afterTheResearch.id());
reportWriter.write("report-1", "customer churn in the last quarter");

// or, instead of the rollback: keep "report-1" as it is, and go on from the same point in another scope
scope.fork(afterTheResearch.id(), "report-2");
reportWriter.write("report-2", "customer churn in the last quarter");
```

`InMemoryAgenticScopeStore` keeps at most 100 checkpoints for each scope by default, and loses them when the JVM stops.
To keep checkpoints in a database, implement `AgenticScopeCheckpointStore`. A listener is told about a rollback with
`AgentListener.afterAgenticScopeRolledBack`.

Read more: [Checkpoints, rollback and fork](/tutorials/agents#checkpoints-rollback-and-fork)
([#7590](https://github.com/langchain4j/langchain4j/pull/7590))

## Tool hints: approval by what a tool does

[Tool approval](/tutorials/tool-approval), added in 1.25, lets a person or your code decide whether a tool call may
run. The built-in policies chose the tools that need approval by name. Now a tool can say what it does, and a policy
decides by that, the same way for your own tools and for MCP tools. A hint is a claim of the tool author that the tool
is safe in one way:

- `READ_ONLY`: the tool only reads or computes, and changes nothing;
- `NON_DESTRUCTIVE`: the tool may add data, but never deletes or overwrites anything;
- `CLOSED_WORLD`: the tool does not reach the outside world. A web search does, so it is not closed-world.

A tool without hints is treated as the worst case, so a hint that you forget leads to one more approval, never to a
call that skips approval. LangChain4j does not check the hints. `ToolCallPolicy.requireApprovalForSideEffects()` lets
a call run when its tool is read-only, or both non-destructive and closed-world, and asks for approval otherwise:

```java
import static dev.langchain4j.agent.tool.ToolHint.CLOSED_WORLD;
import static dev.langchain4j.agent.tool.ToolHint.NON_DESTRUCTIVE;
import static dev.langchain4j.agent.tool.ToolHint.READ_ONLY;

class BankTools {

    @Tool(description = "Returns the balance of an account", hints = READ_ONLY)
    String balance(String accountId) {
        return "1,250.00 EUR";
    }

    @Tool(description = "Adds a note to a customer", hints = {NON_DESTRUCTIVE, CLOSED_WORLD})
    String addNote(String customerId, String text) {
        return "Note added";
    }

    @Tool(description = "Transfers money") // no hints: needs approval
    String transfer(String from, String to, int amountInEur) {
        return "Transferred " + amountInEur + " EUR";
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
        .toolCallPolicy(ToolCallPolicy.requireApprovalForSideEffects())
        .build();
```

`balance` and `addNote` run, and `transfer` waits for approval. A tool with `@Tool(requiresApproval = true)` always
waits for approval, whatever its hints are. A read-only tool that reaches the outside world, such as a web search,
also runs without approval under this policy: its arguments can carry data from the conversation to a third party. To
ask for approval for these calls too, use
`ToolCallPolicy.requireApprovalUnlessAll(NON_DESTRUCTIVE, CLOSED_WORLD)`: a call runs only if its
tool has all the hints you name. Tools from an MCP server get hints from their MCP
tool annotations, when the MCP client is built with `trustToolHints(true)`. `McpToolCallPolicy` is deprecated for
removal: use `ToolCallPolicy.requireApprovalForSideEffects()` instead. Unlike `McpToolCallPolicy`, it applies to every
tool, not only to MCP tools. Tool hints are experimental.

Read more: [Approval by what a tool does](/tutorials/tool-approval#approval-by-what-a-tool-does-tool-hints)
([#7596](https://github.com/langchain4j/langchain4j/pull/7596))

## New decision models: Elasticsearch and Jina

A [decision model](/tutorials/decision-models) answers yes/no, choice and scale questions about an input, with a
probability for each answer. This release adds two decision models. `ElasticsearchDecisionModel` (in
`langchain4j-elasticsearch`) uses the `decision` task of the Elasticsearch inference API, which needs Elasticsearch 9.6
or later. It takes the id of an inference endpoint instead of a model name. `JinaDecisionModel` (in `langchain4j-jina`)
uses the Jina Decisions API with the `jina-decision-v1` model. Both are experimental. For example, with Jina:

```java
DecisionModel decisionModel = JinaDecisionModel.builder()
        .apiKey(System.getenv("JINA_API_KEY"))
        .modelName("jina-decision-v1")
        .build();

DecisionRequest request = DecisionRequest.builder()
        .input("Help! My payouts have been failing for 3 days.")
        .question("team", ChoiceQuestion.builder()
                .text("Which team should handle this ticket?")
                .option("billing", "Payments, payouts, invoices, refunds")
                .option("support", "Problems using the product")
                .build())
        .question("urgent", YesNoQuestion.from("Does this need attention today?"))
        .build();

DecisionResponse response = decisionModel.decide(request);

ChoiceAnswer team = response.choice("team");
YesNoAnswer urgent = response.yesNo("urgent");
```

Read more: [Elasticsearch](/integrations/decision-models/elasticsearch), [Jina](/integrations/decision-models/jina)
([#7807](https://github.com/langchain4j/langchain4j/pull/7807),
[#7802](https://github.com/langchain4j/langchain4j/pull/7802))

## More stable APIs

These APIs have had no incompatible change for six months or more, so they lost the `@Experimental` annotation.
Their signatures and behavior do not change:

- `AiMessage.thinking()` and `AiMessage.Builder.thinking(String)`
- `ModelCatalog`, `ModelDescription` and `ModelType`
- `AudioTranscriptionModel`, `AudioTranscriptionRequest` and `AudioTranscriptionResponse`
- `BeforeToolExecution`
- `AiMessage.attributes()` and `attribute(String, Class)`, `AiMessage.Builder.attributes(Map)`, and
  `UserMessage.attributes()` and `attribute(String, Class)`
- `ToolExecutionResultMessage.contents()`, `hasSingleText()` and the builder methods `contents(...)`,
  `ToolExecution.resultContents()` and `ToolExecutionResult.resultContents()`
- `StreamingChatResponseHandler.onUnmappedRawEvent(Object)` and `TokenStream.onUnmappedRawEvent(Consumer)`

The attributes of `SystemMessage` stay experimental because they are newer.

Seven modules are now stable and are released with the stable version (`1.26.0`) and not with a `-beta` version:
`langchain4j-reactive-streaming`, `langchain4j-document-loader-amazon-s3`,
`langchain4j-document-loader-azure-storage-blob`, `langchain4j-document-loader-playwright`,
`langchain4j-document-parser-apache-pdfbox`, `langchain4j-document-parser-apache-poi` and
`langchain4j-document-parser-markdown`. If you use the `langchain4j-bom`, nothing changes. Without the BOM, use `1.26.0`
for these modules.

The new [Stability and Versioning](/stability-and-versioning) page explains what stable, beta, `@Experimental` and
`@Internal` mean, how breaking changes and deprecations are announced, and how often releases come out.

Read more: [Stability and Versioning](/stability-and-versioning)
([#7838](https://github.com/langchain4j/langchain4j/pull/7838),
[#7839](https://github.com/langchain4j/langchain4j/pull/7839),
[#7906](https://github.com/langchain4j/langchain4j/pull/7906),
[#7547](https://github.com/langchain4j/langchain4j/pull/7547))

## Smaller changes

- **Google Custom Search ends on January 1, 2027:** Google discontinues the Custom Search JSON API, so
  `GoogleCustomWebSearchEngine` stops working on that date and is deprecated for removal. Use another
  `WebSearchEngine`, for example `TavilyWebSearchEngine` from `langchain4j-web-search-engine-tavily` or
  `SearchApiWebSearchEngine` from `langchain4j-web-search-engine-searchapi` ([#7822](https://github.com/langchain4j/langchain4j/pull/7822)).
- **Jlama:** `langchain4j-jlama` is deprecated for removal, because Jlama has had no release since January 2025. It will
  not be removed before July 2027. Use `OllamaChatModel` from `langchain4j-ollama` or, to run the model inside the JVM,
  `GPULlama3ChatModel` from `langchain4j-gpu-llama3`. For embeddings, use `AllMiniLmL6V2EmbeddingModel` from
  `langchain4j-embeddings-all-minilm-l6-v2` or `OllamaEmbeddingModel` ([#7918](https://github.com/langchain4j/langchain4j/pull/7918)).
- **Spring Boot:** `@AiService` supports tool call approval ([spring #273](https://github.com/langchain4j/langchain4j-spring/pull/273)). There are new starters for the
  TypeSafe decision model ([spring #217](https://github.com/langchain4j/langchain4j-spring/pull/217)), auto-configuration of Ollama decision models
  ([spring #240](https://github.com/langchain4j/langchain4j-spring/pull/240)), and `custom-parameters` for the OpenAI decision model ([spring #241](https://github.com/langchain4j/langchain4j-spring/pull/241)).
- **Agents:** a human-in-the-loop step now resumes from the answer wherever it is in the workflow, and an agent or a
  condition that reads an answer that is not there yet suspends the system instead of blocking a thread
  ([#7658](https://github.com/langchain4j/langchain4j/pull/7658), [#7731](https://github.com/langchain4j/langchain4j/pull/7731)). An untyped agentic system takes its memory id from the input map, under
  `UntypedAgent.MEMORY_ID_KEY` ([#7727](https://github.com/langchain4j/langchain4j/pull/7727)). A store can check versions: when two application instances work on
  the same saved `AgenticScope` at once, the one whose save is refused fails with an `AgenticScopeConflictException`
  ([#7497](https://github.com/langchain4j/langchain4j/pull/7497)). The goal-oriented planner no longer loops on cycles in its dependency graph ([#7677](https://github.com/langchain4j/langchain4j/pull/7677)).
  Declarative agents can set the strategy for hallucinated tool names with `@HallucinatedToolNameStrategySupplier`
  ([#7517](https://github.com/langchain4j/langchain4j/pull/7517)).
- **AI Services:** when the output token limit cuts off a response with tool calls, the cut-off call never runs, and
  the call fails with a `ResponseTruncatedException`. In the reactive mode, and with `TokenStream` and
  `executeToolsConcurrently()`, the complete calls before it may already have run ([#7340](https://github.com/langchain4j/langchain4j/pull/7340)).
- **Anthropic and Gemini:** thinking and thought signatures are sent back exactly as the model returned them, which
  fixes HTTP 400 errors in tool loops with Gemini 3 ([#7620](https://github.com/langchain4j/langchain4j/pull/7620), [#7647](https://github.com/langchain4j/langchain4j/pull/7647)).
- **Streaming:** Anthropic and Ollama streams that end too early, and OpenAI and Gemini streams that fail, now end
  with `onError` only ([#7147](https://github.com/langchain4j/langchain4j/pull/7147), [#7754](https://github.com/langchain4j/langchain4j/pull/7754), [#7769](https://github.com/langchain4j/langchain4j/pull/7769), [#6743](https://github.com/langchain4j/langchain4j/pull/6743)).
- **Decision models:** a confidence cascade can escalate or accept when its decision model fails
  (`fallbackStrategy(...)`, [#6992](https://github.com/langchain4j/langchain4j/pull/6992)). `DecisionScoringModel` scores a refused segment instead of failing the
  whole call ([#7594](https://github.com/langchain4j/langchain4j/pull/7594)). Decision Services take `instructions(...)` for all requests ([#7595](https://github.com/langchain4j/langchain4j/pull/7595)).
  Fallbacks fail on configuration errors instead of hiding them ([#7610](https://github.com/langchain4j/langchain4j/pull/7610)). `TypeSafeDecisionModel` accepts
  images and returns the request id ([#6754](https://github.com/langchain4j/langchain4j/pull/6754), [#6769](https://github.com/langchain4j/langchain4j/pull/6769)).
- **MCP:** the client keeps `items`, `properties`, `required` and `enum` of tool parameters whose `type` is an array,
  such as `["null", "array"]` ([#6995](https://github.com/langchain4j/langchain4j/pull/6995)), and keeps `enum` on integer, number and boolean parameters, so the
  model sees the allowed values ([#7504](https://github.com/langchain4j/langchain4j/pull/7504)). Prompts can contain audio ([#7717](https://github.com/langchain4j/langchain4j/pull/7717)) and embedded resources
  that carry binary data, which become image, audio, video, PDF or text content by their MIME type ([#7699](https://github.com/langchain4j/langchain4j/pull/7699)).
  A failure of a WebSocket connection fails the pending requests at once ([#7564](https://github.com/langchain4j/langchain4j/pull/7564)), and a request to a stdio
  server that has exited fails at once, not after the timeout ([#7565](https://github.com/langchain4j/langchain4j/pull/7565)).
- **RAG and stores:** `MongoDbEmbeddingStore` applies the search filter inside `$vectorSearch`, so a filtered search
  returns up to `maxResults` matching documents. Every metadata key that a search filter uses must now be indexed: see
  the [upgrade notes](#upgrade-notes) ([#7587](https://github.com/langchain4j/langchain4j/pull/7587)). `OnnxScoringModel`, `AstraDbEmbeddingStore`,
  `TablestoreEmbeddingStore`, `TablestoreChatMemoryStore` and `SessionsREPLTool` have builders ([#7912](https://github.com/langchain4j/langchain4j/pull/7912)).
  `GeminiFiles.listFiles()` returns the files of all pages ([#7583](https://github.com/langchain4j/langchain4j/pull/7583)).
- **Dependencies:** among others, Jackson 2.23.1 and 3.3.1 ([#7585](https://github.com/langchain4j/langchain4j/pull/7585)), the PostgreSQL JDBC driver 42.7.15 in
  `langchain4j-pgvector` ([#7492](https://github.com/langchain4j/langchain4j/pull/7492)), Hibernate ORM 8.0.0.CR3 in the Hibernate modules ([#7604](https://github.com/langchain4j/langchain4j/pull/7604)), the Pinecone client 6.3.1 ([#7529](https://github.com/langchain4j/langchain4j/pull/7529)), `httpclient5` 5.6.4 in
  `langchain4j-opensearch` ([#7746](https://github.com/langchain4j/langchain4j/pull/7746)), jitLLM 3.2.0, which needs TornadoVM 8.3.0 ([#7600](https://github.com/langchain4j/langchain4j/pull/7600)), and
  jinjava 2.7.7 in `langchain4j-jlama` ([#7916](https://github.com/langchain4j/langchain4j/pull/7916)).
- **Documentation:** new pages [When to Use What](/when-to-use-what), [AI Agents in Java](/tutorials/ai-agents-in-java)
  and [Stability and Versioning](/stability-and-versioning) ([#7546](https://github.com/langchain4j/langchain4j/pull/7546), [#7547](https://github.com/langchain4j/langchain4j/pull/7547)), a rewritten RAG
  introduction ([#7550](https://github.com/langchain4j/langchain4j/pull/7550)), recipes for decision models: thresholds, uncertain answers and several labels
  ([#7592](https://github.com/langchain4j/langchain4j/pull/7592)), and a guide to the stateless Streamable HTTP transport of the MCP server ([#7465](https://github.com/langchain4j/langchain4j/pull/7465)).

The release notes of [LangChain4j](https://github.com/langchain4j/langchain4j/releases/tag/1.26.0) and of the
[Spring Boot integration](https://github.com/langchain4j/langchain4j-spring/releases/tag/1.26.0-beta36) list every
change.

## Upgrade notes

This section lists every breaking change of 1.26.0. Most of them are in beta modules, and most of them fail with a
clear error. Check the ones for the modules that you use before you upgrade.

### Can change without an error

These changes do not fail at compile time or with a clear error, so check whether they affect your application:

- **Non-blocking AI Services** ([#7611](https://github.com/langchain4j/langchain4j/pull/7611)). Failures that happen
  before the model is called, such as a failed input guardrail, are no longer thrown from the AI Service method or from
  `TokenStream.start()`. They go to `onError`, to the returned future, or to the publisher. Code that caught these
  exceptions around the call must handle them there. With `ignoreErrors()` instead of `onError(...)`, they are still
  thrown from `start()`. If `onError` throws on the thread that calls `start()`, the exception now comes out of
  `start()`.

  ```java
  streamingAssistant.chat("Hello") // returns a TokenStream
          .onPartialResponse(System.out::print)
          .onError(error -> {
              // a failed input guardrail comes here now, as well as a failure of the model call
              System.err.println("The assistant failed: " + error.getMessage());
          })
          .start();
  ```

- **Anthropic and Gemini chat memory** ([#7620](https://github.com/langchain4j/langchain4j/pull/7620),
  [#7647](https://github.com/langchain4j/langchain4j/pull/7647)). With `returnThinking`, Anthropic models store the full
  response blocks of a response with thinking in the AI message. `langchain4j-google-ai-gemini` and
  `langchain4j-google-genai` store all parts of a response when one of them has a thought signature (Gemini 3). These
  blocks and parts are sent back as they were, so the chat memory gets bigger. `AnthropicTokenCountEstimator` counts
  the stored blocks, so a `TokenWindowChatMemory` that uses it keeps fewer messages for the same token limit. Also,
  text blocks of an Anthropic response that follow each other (for example around citations) are no longer joined
  with `"\n"`.
- **Re-ranking with `DecisionScoringModel` (experimental)** ([#7594](https://github.com/langchain4j/langchain4j/pull/7594)). When the decision model refuses a
  segment, the call no longer fails with a `ContentFilteredException`. The refused segment is sent again in a request
  of its own, and a segment that is still refused gets a score of 0. To keep the old behavior, call
  `refusedScore(null)` and `scoreRefusedSegmentsAlone(false)` on the builder.
- **TypeSafe decision responses (beta)** ([#6769](https://github.com/langchain4j/langchain4j/pull/6769)). The metadata of a `DecisionResponse` now contains the request
  id and the raw HTTP response, and `equals()` compares the metadata. So two responses with the same answers are no
  longer equal: compare their `answers()` instead. The JSON of a response, for example as the result of a `@Tool`
  method, now also contains the raw HTTP response.

### Fail with a clear error

These changes make the build or a request fail, with an error that names the problem:

- **Responses cut off with tool calls** ([#7340](https://github.com/langchain4j/langchain4j/pull/7340)). When the output token limit cuts off a response with tool calls,
  the call of the AI Service fails with a `ResponseTruncatedException`. Before, the tools ran, often with incomplete
  arguments. If you see this exception, give the chat model a higher output token limit. A `switch` expression over
  `CompensationReason` without a `default` branch no longer compiles, because of the new constant
  `RESPONSE_TRUNCATED`.
- **HTTP redirects (beta)** ([#7749](https://github.com/langchain4j/langchain4j/pull/7749)). The OkHttp and Apache HTTP clients no longer follow redirects by default.
  A redirect now fails the request with an `HttpException`. If your server needs redirects, call
  `followRedirects(true)` on `OkHttpClientBuilder` or `ApacheHttpClientBuilder`. Nothing changes if you give your own
  OkHttp or Apache client builder, or if you use the default JDK client.
- **MongoDB Atlas (beta)** ([#7587](https://github.com/langchain4j/langchain4j/pull/7587)). Every metadata key that a search filter uses must be a `filter` field of
  the vector search index. Otherwise MongoDB rejects the search with `Path 'metadata.<key>' needs to be indexed as
  filter`. If `MongoDbEmbeddingStore` creates the index, list the keys in `IndexMapping.metadataFieldNames(...)`.
  An existing index is not changed: add the `filter` fields to it in Atlas, and wait until the index is ready before
  you deploy. `ContainsString` is no longer supported in search filters. On MongoDB 7.0, filters on UUID values and
  `Not` filters fail: use MongoDB 8.0 or later for them.
- **Hibernate (beta)** ([#7604](https://github.com/langchain4j/langchain4j/pull/7604)). `langchain4j-hibernate`, `langchain4j-hibernate-milvus` and
  `langchain4j-experimental-hibernate` need Hibernate ORM 8. With Hibernate ORM 7, `HibernateEmbeddingStore` fails
  with a `NoClassDefFoundError`. If your application must stay on Hibernate ORM 7, keep these modules at
  `1.25.0-beta35`.
- **Pinecone (beta)** ([#7529](https://github.com/langchain4j/langchain4j/pull/7529)). `PineconeServerlessIndexConfig.Builder.deletionProtection(...)` takes a `String`,
  for example `"disabled"`. The Pinecone client needs `protobuf-java` 4.29.3 or later. If your build pins
  `protobuf-java` to 3.x, Pinecone calls fail with a `NoClassDefFoundError`.
- **OpenSearch (beta)** ([#7746](https://github.com/langchain4j/langchain4j/pull/7746)). If you give `OpenSearchEmbeddingStore` your own `OpenSearchClient` built with
  `ApacheHttpClient5TransportBuilder`, requests fail with `Not in GZIP format`. Turn off the decompression of that
  client with `.setRequestConfigCallback(requestConfig -> requestConfig.setContentCompressionEnabled(false))`.
- **pgvector (beta)** ([#7492](https://github.com/langchain4j/langchain4j/pull/7492)). The PostgreSQL JDBC driver 42.7.15 accepts only `true`, `false` or an empty
  value for `ssl` when `sslmode` is not set. Other values, such as `ssl=on`, fail with `Invalid ssl value`. Set
  `sslmode` to the mode that you want, or use `ssl=true`.
- **Decision model fallbacks (experimental)** ([#7610](https://github.com/langchain4j/langchain4j/pull/7610)). The decision model routers, the tool filter and the tool
  call policies and approvers no longer fall back when the configuration of their model is wrong, for example an
  invalid API key or an unknown model name. The request fails, and the exception says what is wrong. A response of a
  decision model that cannot be read now throws an `InvalidDecisionResponseException` instead of an
  `IllegalArgumentException`.
- **MCP (beta)** ([#7617](https://github.com/langchain4j/langchain4j/pull/7617)). The public constructors of `McpOperationHandler` are removed. If you create one
  yourself, for example in the tests of a custom `McpTransport`, use `McpOperationHandler.builder()`.

### Agents (beta)

- **Chat memory of untyped agents** ([#7727](https://github.com/langchain4j/langchain4j/pull/7727)). An untyped agent with a `chatMemoryProvider` that runs in a system
  called with a memory id now has one chat memory for each memory id, and no longer one shared `default` memory. The
  messages that a persistent `ChatMemoryStore` holds under `default` are not read by these agents any more. They stay
  in the store, and you can delete them. An untyped system that gets an `UntypedAgent.MEMORY_ID_KEY` entry in its
  input is now stateful: leave the entry out for a stateless call. An untyped system that gets a default memory id supplier from its builder now needs a
  name of its own, set with `.name(...)` on its builder, and its scopes that were saved before are not found any more.
- **Questions to a person** ([#7731](https://github.com/langchain4j/langchain4j/pull/7731), [#7842](https://github.com/langchain4j/langchain4j/pull/7842)). `readState` on a key that waits for an answer now throws an
  `AgenticSystemSuspendedException` instead of blocking. Code that reads the scope inside the system, such as an
  agent action or a condition, must let this exception through. To check for an answer without an exception, use
  `pendingResponseIds()`. An agent that is interrupted this way is invoked again when the system resumes, so its side
  effects should be safe to repeat. In a `VotingPlanner`, a voter that is asynchronous or a human-in-the-loop step
  needs an output key that no other voter has. A custom `Planner` that lets this exception out of `nextAction` is now
  called again with `nextAction` on resume, and its agent is not invoked again. The output function of a supervisor
  is called once for each invocation.
- **Blackboard and BDI** ([#7590](https://github.com/langchain4j/langchain4j/pull/7590)). A new call with the same memory id computes the result again: the results
  that the agents wrote in the previous call are removed first. A scope that was saved while an asynchronous agent ran,
  or in a checkpoint store, cannot be read by 1.25.0.

If you upgrade from 1.25.0 or earlier, also read the
[1.25.1 release notes](https://github.com/langchain4j/langchain4j/releases/tag/1.25.1).

## Thank you

Thank you to everyone who contributed to this release:
[@Anurag-5ingh](https://github.com/Anurag-5ingh),
[@ayseglaydgan](https://github.com/ayseglaydgan),
[@beikov](https://github.com/beikov),
[@CCCLL](https://github.com/CCCLL),
[@chagumu01](https://github.com/chagumu01),
[@CodeTerminator666](https://github.com/CodeTerminator666),
[@devops-thiago](https://github.com/devops-thiago),
[@dliubarskyi](https://github.com/dliubarskyi),
[@eastminnn](https://github.com/eastminnn),
[@erupts](https://github.com/erupts),
[@Funzhou000](https://github.com/Funzhou000),
[@jmartisk](https://github.com/jmartisk),
[@KurobaKaitou](https://github.com/KurobaKaitou),
[@lltx](https://github.com/lltx),
[@mariofusco](https://github.com/mariofusco),
[@ningyixi](https://github.com/ningyixi),
[@omatheusmesmo](https://github.com/omatheusmesmo),
[@pun-labs](https://github.com/pun-labs),
[@ravismash](https://github.com/ravismash),
[@stratika](https://github.com/stratika),
[@subhashpolisetti](https://github.com/subhashpolisetti),
[@vikkired-14](https://github.com/vikkired-14),
[@wangentong50-cmyk](https://github.com/wangentong50-cmyk) and
[@zhgao](https://github.com/zhgao).
