---
sidebar_position: 36
---

# Non-blocking and Reactive

:::note
Asynchronous and reactive support is experimental. The asynchronous and reactive APIs on this page are
annotated `@Experimental`;
APIs and behavior may still change in future releases. The synchronous and `TokenStream` APIs are unaffected.
:::

By default, calling an AI Service blocks the calling thread for the whole interaction: the LLM call, tool
executions, chat memory access and guardrails all happen before the method returns. That is simple and works well
for most applications.

If you are building on a reactive stack (Quarkus/Mutiny, Vert.x, Spring WebFlux) or you need one thread to drive
many concurrent interactions, LangChain4j can run the same interaction without blocking. You choose by declaring a
different **return type** on your AI Service method — nothing else about the interface changes.

## The four modes

| Return type | Nature |
|---|---|
| `String`, a POJO, `Result<T>`, … | synchronous, blocks the calling thread |
| `TokenStream` | streaming via callbacks |
| `CompletableFuture<T>`, `CompletionStage<T>` | one response, non-blocking |
| `Flow.Publisher<AiServiceStreamingEvent>`, `Flow.Publisher<String>` | a stream of events, non-blocking |

```java
interface Assistant {

    // synchronous
    String chat(String message);

    // one response, without blocking the caller
    CompletableFuture<String> chatAsync(String message);

    // the answer, streamed token by token
    Flow.Publisher<String> chatStreaming(String message);

    // everything that happens during the interaction, as events
    Flow.Publisher<AiServiceStreamingEvent> chatEvents(String message);
}
```

## Getting one response without blocking

```java
CompletableFuture<String> future = assistant.chatAsync("Tell me a joke");

future.thenAccept(System.out::println);
```

Cancelling the future (`future.cancel(true)`) releases the caller, stops further LLM rounds and makes a
best-effort attempt to abort the in-flight HTTP call.

:::note
The future is completed on the model's own thread — for HTTP models, the transport's I/O worker that reads the
response. A continuation attached without an explicit executor (`thenApply`, `thenAccept`, …) therefore runs on
that thread, where blocking degrades throughput for every in-flight call. Keep continuations non-blocking, or pass
your own `Executor`: `future.thenApplyAsync(fn, executor)`.
:::

## Streaming the answer

A method returning `Flow.Publisher<String>` streams the text of the answer, chunk by chunk:

```java
Flow.Publisher<String> publisher = assistant.chatStreaming("Tell me a joke");
```

The publisher is **cold**: nothing happens until you subscribe, and each subscription starts a new interaction.
A publisher of an AI Service that has a chat memory accepts only one subscription, because a second one would run the
interaction again and store its messages twice: it fails with an error instead.

## Streaming everything that happens

`Flow.Publisher<AiServiceStreamingEvent>` surfaces the whole interaction, not just the answer text — the same
information the callback-based `TokenStream` gives you:

| Event | Meaning |
|---|---|
| `PartialResponseEvent` | a chunk of the answer |
| `PartialThinkingEvent` | a chunk of the model's reasoning |
| `PartialToolCallEvent`, `CompleteToolCallEvent` | a tool call being assembled, then completed |
| `BeforeToolExecutionEvent`, `AfterToolExecutionEvent` | a tool about to run, and its result |
| `IntermediateResponseEvent` | the response that closed one tool-calling round |
| `RetrievedContentsEvent` | content retrieved by RAG |
| `ToolCompensatedEvent` | a completed tool was compensated (rolled back), because another tool call failed (see [Compensating Tool Actions](/tutorials/tools#compensating-tool-actions)) or a [tool guardrail](/tutorials/tool-guardrails#compensation) rejected a call or a result; `compensationError()` returns the error when the rollback failed. A rollback after a cancellation is not in the stream, because nothing is delivered after a cancel: register a `ToolCompensatedEventListener` for it (see [Observability](/tutorials/observability)) |
| `RawEvent` | a provider-specific event LangChain4j does not map |
| `FinalResponseEvent` | the final answer |
| `ToolApprovalRequestedEvent` | the invocation suspended, because tool calls wait for approval: it is the last event, instead of `FinalResponseEvent` (see [Tool Approval](/tutorials/tool-approval)) |

```java
assistant.chatEvents("What is the weather in Munich?").subscribe(new Flow.Subscriber<>() {

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
        subscription.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(AiServiceStreamingEvent event) {
        // the event types are nested in AiServiceStreamingEvent:
        // import dev.langchain4j.service.AiServiceStreamingEvent.PartialResponseEvent;
        if (event instanceof PartialResponseEvent partial) {
            System.out.print(partial.partialResponse().text());
        }
    }

    @Override
    public void onError(Throwable error) { }

    @Override
    public void onComplete() { }
});
```

New event types may be added over time, so handle unrecognized ones gracefully — do not write an exhaustive type
switch without a default branch.

:::note
Do not block in `onNext`. Events are delivered on whichever thread produced them: the model's transport I/O worker
for the token-level events, or the thread that completed a tool call for the tool-execution events. Offload heavy
per-event work to your own `Executor`. Events are relayed through a bounded buffer, so a subscriber that falls far
enough behind terminates with an `IllegalStateException` instead of buffering without limit; the size defaults to 16384 events and is
configurable with `AiServices.builder(...).streamingBufferSize(int)`.
Overflow stops the active tool loop. No new tool or model call starts. Running tools finish, and
[cancellation cleanup](/tutorials/tools#compensating-tool-actions) can continue after `onError`.
:::

## Third-party reactive types

AI Service methods return JDK types — `CompletableFuture` and `Flow.Publisher` — so the API does not tie you to
any particular reactive programming library.

Reactor types are supported through the `langchain4j-reactor` module — `Mono<T>` for the single-response mode
and `Flux<AiServiceStreamingEvent>` for the reactive one. Adding the dependency is enough; the adapters register
themselves via `ServiceLoader`.

```java
interface Assistant {

    Mono<String> answer(String userMessage);

    Flux<AiServiceStreamingEvent> events(String userMessage);
}
```

:::note
Mutiny's `Uni`/`Multi` are not supported yet. The seam is there — the `CompletableFutureAdapter` and
`PublisherAdapter` SPIs, discovered via `ServiceLoader` — but no adapter ships for them, so declaring such a
return type currently fails. Use `CompletableFuture` or `Flow.Publisher` and adapt at the call site.
:::

`Flux<String>` is served by the older `TokenStream`-based adapter in the same module — see
[AI Services](/tutorials/ai-services#flux). It predates this feature, is not part of the non-blocking path
described here, and works with every provider.

## What has to be non-blocking

Non-blocking has to hold at every layer: a blocking step anywhere makes the whole call blocking again. Each layer
has an asynchronous counterpart alongside its existing blocking method:

| Layer | Blocking | Non-blocking counterpart |
|---|---|---|
| Chat model | `chat(ChatRequest)` | `chatAsync(ChatRequest)`, and `chat(ChatRequest)` returning a `Publisher` on `StreamingChatModel` |
| Embedding model | `embed(...)` | `embedAsync(...)` |
| Scoring model | `scoreAll(...)` | `scoreAsync(...)` |
| Chat memory | `add`, `messages`, `set` | `addAsync`, `messagesAsync`, `setAsync` |
| Chat memory store | `getMessages`, `updateMessages`, `deleteMessages` | `getMessagesAsync`, `updateMessagesAsync`, `deleteMessagesAsync` |
| Guardrails | `validate(...)` | `validateAsync(...)` |
| Tools | `ToolExecutor.execute(...)` | `ToolExecutor.executeAsync(...)` |
| RAG | `RetrievalAugmentor.augment(...)`, retrievers, routers, aggregators, query transformers | `augmentAsync(...)`, `retrieveAsync(...)`, `routeAsync(...)`, `aggregateAsync(...)`, `transformAsync(...)` |
| Embedding store | `search(...)` | `searchAsync(...)` |
| Web search | `search(...)` | `searchAsync(...)` |
| MCP | `McpClient.executeTool(...)` | `executeToolAsync(...)` |
| Guardrail execution | `ChatExecutor.execute(...)` | `ChatExecutor.executeAsync(...)` |
| HTTP client | `execute(...)` | `executeAsync(...)`, `stream(...)` |

A component that has not implemented its counterpart **fails loudly** rather than silently blocking: the returned
future or publisher fails with an `AsyncNotSupportedException` naming the component and the missing method.
`AsyncNotSupportedException` is an `UnsupportedFeatureException`, so one catch clause covers both flavours of
"not supported", and it is never retried.

The asynchronous methods never throw: every failure, including an invalid request, a configuration error of the
AI Service method and an `Error` such as an `AssertionError`, completes the returned future exceptionally or reaches
the subscriber's `onError`. Only a `VirtualMachineError`, such as an `OutOfMemoryError`, is thrown. The other
exception is a `Flow.Publisher` method whose element type is not supported: no such publisher can be built, so the
call throws an `IllegalConfigurationException`. So handle errors on the future (for example with
`exceptionally(...)` or `whenComplete(...)`) or in `onError`, not with a `try`/`catch` around the call.

## Blocking code you cannot avoid

Tools are the common case: a tool that calls a database or a blocking HTTP API cannot be made non-blocking. Such
tools are offloaded so they never block the model's own thread.

:::note
On Java 21 and later the offload executor creates virtual threads, so a blocking tool parks a *virtual* thread,
which unmounts from its carrier instead of occupying it. LangChain4j targets Java 17, and on Java 17-20 the same
executor is an **unbounded pool of platform threads** — a very different resource profile under load. Supply your
own bounded `Executor` (see below) if that matters to you.
:::

This applies to `@Tool`-annotated methods. A hand-written `ToolExecutor` that does not override `executeAsync`
fails loudly with an `AsyncNotSupportedException` instead, like any other component that has not opted in.
The built-in [tool search](/tutorials/tools#tool-search) executor implements `executeAsync`.
It runs the strategy's synchronous `search` method on the tool executor, so a blocking search occupies a worker until it returns.

Compensating actions (see [Compensating Tool Actions](/tutorials/tools#compensating-tool-actions)) run on a thread
that depends on what starts the rollback. After a tool error, the rollback runs on the thread that processes the round,
and its context is not restored. When the invocation is canceled, the cleanup, including the rollback, runs on the tool
executor with the captured context restored (see
[Enabling Compensation](/tutorials/tools#enabling-compensation)). In neither case does LangChain4j move a blocking
compensating action off that thread, so one that blocks should do its work on its own executor and return a
`CompletableFuture`.

After a cancellation of a `CompletableFuture` or `Flow.Publisher` invocation with compensation enabled, the chat memory
keeps a note for each rolled-back tool of the cancelled round, so no tool call is left without a result. Before 1.26.0
those results were absent.

Tools run **concurrently** by default in the asynchronous and reactive modes. To run them one at a time, pass a
single-threaded executor:

```java
AiServices.builder(Assistant.class)
        .chatModel(model)
        .tools(new MyTools())
        .executeToolsConcurrently(Executors.newSingleThreadExecutor())
        .build();
```

For RAG, a retriever that has not implemented `retrieveAsync` fails by default rather than silently blocking. Opt
in to offloading it instead with `offloadBlocking(true)` on `DefaultRetrievalAugmentor` or
`EmbeddingStoreContentRetriever`.

## Defaults that differ from the synchronous modes

The asynchronous and reactive modes are not just the same interaction on another thread — a few defaults are
deliberately different. If you are migrating an existing method, these are the ones to check.

| | Synchronous / `TokenStream` | `CompletableFuture` / `Flow.Publisher` |
|---|---|---|
| Multiple tool calls | executed **sequentially** | executed **concurrently** |
| Tool **execution** error | sent back to the LLM | **fails the invocation**, unless the exception implements `ToolErrorVisibleToLlm` |
| Tool **argument-parse** error | **fails the invocation** | sent back to the LLM |
| `@Moderate` | supported | not supported: the invocation fails with an `IllegalConfigurationException` |

### Tool errors

The two tool error defaults are reversed on purpose. Sending an *execution* failure to the LLM hides a bug in your
tool from you and invites the model to invent an answer around it, so the asynchronous modes fail the invocation
instead, unless the exception itself says what the LLM may be told
(see [`ToolErrorVisibleToLlm`](/tutorials/tools#deciding-per-exception-what-the-llm-sees)). A malformed *argument* string, on the other hand, is something the model produced and can usually fix
when told, so it is sent back rather than failing the call.

Both remain configurable, and an explicitly configured handler is used by every mode:

```java
AiServices.builder(Assistant.class)
        .chatModel(model)
        .tools(new MyTools())
        .toolExecutionErrorHandler(myExecutionErrorHandler)
        .toolArgumentsErrorHandler(myArgumentsErrorHandler)
        .build();
```

See [Error Handling](/tutorials/tools#error-handling) for what those handlers can do.
When a tool error ends the call, a result for every tool call of that LLM response is still saved in the
`ChatMemory`, so that the next call in the same conversation sends a valid history
(see [When a Tool Error Ends the Call](/tutorials/tools#when-a-tool-error-ends-the-call)).

### Tool concurrency

Because tools always run on an `Executor` in these modes, several tool calls in one LLM response run at the same
time. If your tools are not safe to run concurrently, pass a single-threaded executor:
`executeToolsConcurrently(Executors.newSingleThreadExecutor())`.
If the executor rejects a tool call, the other tool calls of the response still run, and the invocation fails once
all of them have finished (see [Executing Tools Concurrently](/tutorials/tools#executing-tools-concurrently)).

A model can request a tool in the complete response without announcing it first.
When announcing only some calls through `CompleteToolCallEvent` or `onCompleteToolCall`, use each
call's zero-based index in the final list. An offset can associate an eager result with the wrong call.
For example, announcing A at position 1 and then returning `[A, B]` can run A twice and assign its
first result to B. The service checks positions even with sequential `TokenStream` execution or a
policy that defers all calls.
Announcing a call and then returning only text fails both `TokenStream` and the publisher
with an `IllegalStateException` identifying the unmatched position.
The AI Service waits for tools that already started before reporting the failure.
With [compensation](/tutorials/tools#compensating-tool-actions) enabled, successful compensable calls are rolled
back before the caller receives the error.

If the model call, a response listener, the round limit or saving the model's reply to chat memory fails
after a tool starts early, the service waits for the started tools before reporting the failure. Successful calls
still register their compensating actions with the agentic system, if one is in use. Such a failure does not roll the
tools back by itself: only a tool error or a cancellation does. If a store saved the reply before reporting a write
failure, the service also tries to save the missing tool results.

### Canceling a buffered response or approval request

A final response or approval request can wait in the publisher's buffer for demand. Canceling before
delivery triggers cleanup, including rollback when enabled. Cleanup tries to remove a buffered
approval from memory. Once the terminal `onNext` callback begins, canceling from that callback
leaves the delivered answer or pending approval intact. A store that writes a new approval and
then throws can leave a [pending approval](/tutorials/tool-approval#frameworks-with-their-own-tool-loop)
even when the application never receives the request.

### Event ordering

The publisher emits `CompleteToolCallEvent` before requesting execution. An eligible tool can start when
the model announces the next distinct call. The last call waits for the full response because the output
token limit can still cut it off. Their `BeforeToolExecutionEvent` and `AfterToolExecutionEvent` can arrive
before the round's `IntermediateResponseEvent`. The same ordering is possible on `TokenStream` with
`executeToolsConcurrently()`. A tool call policy makes both modes wait for the full response before
executing any tools.

A round that would exceed `maxToolCallingRoundTrips` starts no tool: its `CompleteToolCallEvent`s are still
emitted, and the stream fails with the limit error once the round's response is complete.

## Controlling the executor and propagating context

Everywhere LangChain4j runs work off the caller thread — concurrent tool calls, offloaded retrieval, retry backoff
— it takes the executor from one pluggable seam, the `ExecutorProvider` SPI:

```java
public interface ExecutorProvider {

    Executor executor();

    default CapturedContext captureContext() {
        return CapturedContext.NONE;
    }
}
```

Register one via `ServiceLoader`, or programmatically for tests and non-DI applications:

```java
ExecutorProvider.set(() -> myExecutor);
```

Without one, LangChain4j uses a virtual-thread-per-task executor on Java 21 or later, and an unbounded
platform-thread pool on Java 17-20.

:::note
A single invocation crosses several threads, so ambient `ThreadLocal` state — MDC logging context, tracing spans,
security context — is **not** automatically propagated the way it is in the fully synchronous mode. To make it
follow the work, implement `captureContext()`. LangChain4j calls it once per invocation, on the thread that calls
the AI Service method, and runs every task that the invocation offloads to the executor (tools, blocking RAG stages,
moderation, and the cleanup after a cancellation) with the captured context. A lambda registered with
`ExecutorProvider.set(() -> myExecutor)` cannot do this, so register a class instead, for example with Micrometer
context propagation:

```java
import dev.langchain4j.spi.CapturedContext;
import dev.langchain4j.spi.ExecutorProvider;
import io.micrometer.context.ContextSnapshotFactory;
import java.util.concurrent.Executor;

public class ContextPropagatingExecutorProvider implements ExecutorProvider {

    private static final ContextSnapshotFactory CONTEXT_SNAPSHOT_FACTORY = ContextSnapshotFactory.builder().build();

    @Override
    public Executor executor() {
        return null; // keeps the built-in default
    }

    @Override
    public CapturedContext captureContext() {
        return CONTEXT_SNAPSHOT_FACTORY.captureAll()::wrap;
    }
}
```

```java
ExecutorProvider.set(new ContextPropagatingExecutorProvider());
```

With OpenTelemetry, `captureContext()` is `return Context.current()::wrap;`. With MicroProfile Context
Propagation:

```java
private static final ThreadContext THREAD_CONTEXT = ThreadContext.builder().build();

@Override
public CapturedContext captureContext() {
    Executor callerContext = THREAD_CONTEXT.currentContextExecutor();
    return task -> () -> callerContext.execute(task);
}
```

`captureContext()` is called on every invocation, so it must be cheap. The `CapturedContext` it returns may wrap
several tasks that run at the same time, and each wrapped task must restore the previous context of the thread it
runs on when it completes: tasks run on pooled threads, so a context left behind would leak into unrelated tasks.
The examples above follow these rules.

Some things to be aware of:

- A context-propagating executor alone (a `ManagedExecutor`, a `TaskDecorator`-wrapped executor,
  `Context.taskWrapping(executor)`, …) is not enough: it captures the context of the thread that *submits* a task,
  and most offloaded work is submitted after the model has answered, from the thread that delivered the answer. It
  can be combined with `captureContext()`: tasks then run with the captured context.
- Work that LangChain4j does not offload — guardrails, chat memory, listeners, streaming callbacks — runs on
  whichever thread is current and does not get the captured context. The exception is a tool call whose
  [tool guardrails](/tutorials/tool-guardrails#non-blocking-and-reactive-modes) complete on another thread: the rest
  of its round moves back to the executor of the tools, with the captured context, so adding an asynchronous tool
  guardrail does not move your callbacks and the listeners of the tool events to a thread of the guardrail. The
  listeners of the tool guardrail events themselves run on the thread that completes the guardrail.
- Work offloaded outside an AI Service invocation does not get it either: retry backoff, threads that a model
  integration starts on its own (for example to read a streaming response), and the parallel and asynchronous agents
  of `langchain4j-agentic`. Combine `captureContext()` with a context-propagating executor if you need context
  there.
- The lazy resolution of the A2A and MCP client agents of `langchain4j-agentic` (fetching the agent card, creating
  the MCP client and listing its tools) runs with the context of the invocation that started it, also for the other
  invocations waiting on it.
- For methods returning `Flow.Publisher`, `Mono` or `Flux`, the context is captured when the method is called, not
  when the result is subscribed.
- The captured context is kept for as long as the invocation, so offloaded work may run with it after the request
  that started the invocation has completed (for example with the security context of a session that has since
  ended).
- Only the `ExecutorProvider` captures context. Tools that run on an executor passed to an AI Service (with
  `executeToolsConcurrently(executor)`) still run with the context it captured.
- This applies to AI Services created with `AiServices`. A framework that builds its own AI Service implementation
  decides itself how it propagates context.

`InvocationContext` is unaffected — it is passed explicitly as a parameter, never through a thread-local. Its
`parentInvocationId()` is not carried by the captured context either, see
[Linking nested invocations](/tutorials/observability#linking-nested-invocations).
:::

## Model listeners must not block

`ChatModelListener` and `EmbeddingModelListener` callbacks are invoked synchronously on the model's own threads and
are never offloaded. On the asynchronous and reactive APIs that means the transport's I/O worker. A listener that
performs blocking I/O there stalls that worker and degrades throughput for every in-flight call — offload such work
to your own executor from inside the callback. See [Observability](/tutorials/observability).

## Provider support

:::warning
**The non-blocking modes only work with providers that have implemented them.** Declaring a
`CompletableFuture` or `Flow.Publisher` return type against any other provider compiles, and then fails at
runtime with an `AsyncNotSupportedException` naming the component and the missing method. There is no silent
fallback to a blocking call — that is the point, but it means the return type you can use depends on your
provider.
:::

Support is opt-in per provider and is being rolled out gradually. Today:

| Provider | `CompletableFuture` (`chatAsync`) | `Flow.Publisher` (reactive `chat`) |
|---|---|---|
| OpenAI — Chat Completions | ✅ | ✅ |
| OpenAI — Responses | ✅ | ✅ |
| Anthropic | ✅ | ✅ |
| Bedrock | ✅ | ✅ |
| Google GenAI | ✅ | ❌ |
| every other provider | ❌ | ❌ |

Beyond chat models: OpenAI implements asynchronous embeddings (`embedAsync`), Cohere asynchronous scoring
(`scoreAsync`) and Tavily asynchronous web search (`searchAsync`). The decision models of OpenAI, OpenAI Official,
Ollama, TypeSafe, Google AI Gemini and Google GenAI implement asynchronous decisions (`decideAsync`).

A provider that has not opted in is unaffected on the synchronous and `TokenStream` APIs — those keep working
exactly as before. One exception: a `TokenStream` AI Service with a [tool call policy](/tutorials/tool-approval), or
with a tool that requires approval, decides about the tool calls without blocking (see below).

### The same applies to everything else in the call

A chat model that supports the mode is necessary but not sufficient: a single blocking component anywhere in the
interaction fails the call the same way. In practice that means:

| Component | What it must implement | Bundled implementations |
|---|---|---|
| Chat memory | `addAsync` / `messagesAsync` / `setAsync` | `MessageWindowChatMemory`, `InMemoryChatMemoryStore` and `InfinispanChatMemoryStore` already do |
| Guardrails, including [tool guardrails](/tutorials/tool-guardrails) | `validateAsync` | none — a guardrail you write must override it, even if it does no I/O |
| Content retriever, query router, aggregator | `retrieveAsync`, `routeAsync`, `aggregateAsync` | opt into offloading instead with `offloadBlocking(true)` |
| Embedding store | `searchAsync` | `InMemoryEmbeddingStore` and `InfinispanEmbeddingStore` already do; for other stores, use the retriever's `offloadBlocking(true)` |
| Custom `ToolExecutor` | `executeAsync` | `@Tool`-annotated methods are offloaded for you |
| Chat model router ([`RoutingChatModel`](/tutorials/model-routing)) | `routeAsync` | `DecisionModelChatModelRouter` does, if its decision model supports `decideAsync` |
| [Tool call policy](/tutorials/tool-approval) | `decideAsync` | the built-in policies do; `DecisionModelToolCallPolicy` if its decision model supports `decideAsync`, and `ChatModelToolCallPolicy` if its chat model supports `chatAsync` |
| [Tool call approver](/tutorials/tool-approval#tool-call-approvers) | `decideAsync` | `ToolCallApprover.forEachToolCall(...)` does; `DecisionModelToolCallApprover` if its decision model supports `decideAsync`, and `ChatModelToolCallApprover` if its chat model supports `chatAsync` |

A `TokenStream` AI Service with a tool call policy, or with a tool that requires approval, decides about the tool
calls of each response in the same way,
without blocking the thread that streams the response of the model: its policy and its approver must implement
`decideAsync`, and its tool input guardrails `validateAsync`, as in the table above. Its tools and its other guardrails run as usual for a
`TokenStream`.

A guardrail that does no blocking work can call `validate(...)` directly. Like every asynchronous method, it reports
a failure through the returned future instead of throwing:

```java
@Override
public CompletableFuture<InputGuardrailResult> validateAsync(InputGuardrailRequest request) {
    try {
        return CompletableFuture.completedFuture(validate(request));
    } catch (Throwable e) {
        return CompletableFuture.failedFuture(e);
    }
}
```

[Tool guardrails](/tutorials/tool-guardrails) have the same contract, and `ToolInputGuardrail` and `ToolOutputGuardrail` have a `validateAsync` too. A tool guardrail that does not implement it fails the call with an `AsyncNotSupportedException`, reported as a fatal `ToolInputGuardrailException` or `ToolOutputGuardrailException`. In these modes, a fatal tool guardrail failure fails the future (or the publisher), it is never thrown from a callback thread, and the [compensable tools](/tutorials/tools#compensating-tool-actions) are rolled back before the `CompletableFuture` or the `Flow.Publisher` fails.

### Spring Boot

`Flux<String>` keeps working with **every** provider, including those in the ❌ row: it is served by the
`TokenStream`-based adapter in `langchain4j-reactor`, not by the non-blocking path described on this page.

`Mono<T>` and `Flux<AiServiceStreamingEvent>` come from the `langchain4j-reactor` module and carry the same
provider constraint as the JDK types — see [Third-party reactive types](#third-party-reactive-types) above.

With the OpenAI starter, the non-blocking modes are sent with Spring's `WebClient`, so they need it on the classpath
(`spring-boot-starter-webclient` on Spring Boot 4, `spring-webflux` on Spring Boot 3). See
[Spring Boot Integration](/tutorials/spring-boot-integration) for which dependency to add and which customizations
apply.

To make ambient context follow an asynchronous invocation, let LangChain4j offload to the application's own
executor rather than its default one:

```properties
langchain4j.executor.use-spring-task-executor=true
```

LangChain4j then runs offloaded work on the application's task executor, whose pool follows
`spring.task.execution.*`. It is off by default because the setting is process-wide, not scoped to one application
context.

Starting with version 1.23.0-beta33 of the Spring Boot starters, the caller's context is captured as well (see
[above](#controlling-the-executor-and-propagating-context)), so that tracing spans, MDC and security context follow
the work LangChain4j offloads:

- if the application defines `TaskDecorator` beans (for example a `ContextPropagatingTaskDecorator`), they define
  what is captured, as for the application's own task executor (on Spring Boot 3, only when there is exactly one);
- otherwise, Micrometer context propagation is used if it is on the classpath.
