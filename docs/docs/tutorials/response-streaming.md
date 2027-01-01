---
sidebar_position: 5
description: "Stream LLM responses token by token in Java with StreamingChatModel and StreamingChatResponseHandler, the low-level streaming API of LangChain4j."
---

# Response Streaming

:::note
This page describes response streaming with a low-level LLM API.
See [AI Services](ai-services.md#streaming) for a high-level LLM API.
A streaming AI Service with [tool approval](tool-approval.md) also needs `onToolApprovalRequested(...)`:
see [Streaming and asynchronous AI Services](tool-approval.md#streaming-and-asynchronous-ai-services).
:::

LLMs generate text one token at a time, so many LLM providers offer a way to stream the response
token-by-token instead of waiting for the entire text to be generated.
This significantly improves the user experience, as the user does not need to wait an unknown
amount of time and can start reading the response almost immediately.

For the `ChatModel` and `LanguageModel` interfaces, there are corresponding
`StreamingChatModel` and `StreamingLanguageModel` interfaces.
These have a similar API but can stream the responses.
They accept an implementation of the `StreamingChatResponseHandler` interface as an argument.

```java
public interface StreamingChatResponseHandler {

    default void onPartialResponse(String partialResponse) {}
    default void onPartialResponse(PartialResponse partialResponse, PartialResponseContext context) {}

    default void onPartialThinking(PartialThinking partialThinking) {}
    default void onPartialThinking(PartialThinking partialThinking, PartialThinkingContext context) {}

    default void onPartialToolCall(PartialToolCall partialToolCall) {}
    default void onPartialToolCall(PartialToolCall partialToolCall, PartialToolCallContext context) {}

    default void onCompleteToolCall(CompleteToolCall completeToolCall) {}

    default void onUnmappedRawEvent(Object rawEvent) {}

    void onCompleteResponse(ChatResponse completeResponse);

    void onError(Throwable error);
}
```

By implementing `StreamingChatResponseHandler`, you can define actions for the following events:
- When the next partial textual response is generated: either `onPartialResponse(String)`
or `onPartialResponse(PartialResponse, PartialResponseContext)` is invoked (you can implement either of these methods).
Depending on the LLM provider, partial response text can consist of a single or more tokens.
For instance, you can send the token directly to the UI as soon as it becomes available.
- When the next partial thinking/reasoning text is generated: either `onPartialThinking(PartialThinking)`
or `onPartialThinking(PartialThinking, PartialThinkingContext)` is invoked (you can implement either of these methods).
Depending on the LLM provider, partial thinking text can consist of a single or more tokens.
- When the next [partial tool call](tools.md#using-streamingchatmodel) is generated: either `onPartialToolCall(PartialToolCall)`
or `onPartialToolCall(PartialToolCall, PartialToolCallContext)` is invoked (you can implement either of these methods).
- When the LLM has completed streaming for a single tool call: `onCompleteToolCall(CompleteToolCall)` is invoked.
- When the provider emits a raw streaming event that is not already exposed through one of the typed callbacks
above: `onUnmappedRawEvent(Object)` is invoked. See [Unmapped Raw Events](#unmapped-raw-events) below.
- When the LLM has completed generation: `onCompleteResponse(ChatResponse)` is invoked.
The `ChatResponse` object contains the complete response (`AiMessage`) as well as `ChatResponseMetadata`.
- When an error occurs: `onError(Throwable error)` is invoked.
`onError` is also invoked when one of your own handler methods (for example `onPartialResponse`) throws,
so it can be invoked more than once, and before or after `onCompleteResponse`: do not treat it as the end of the stream.

`chat(...)` does not throw: every failure, including an invalid request (for example no messages,
or a parameter the model does not support), is passed to `onError`.
There are two exceptions:
- The handler must not be `null`: `chat(...)` rejects a `null` handler with an `IllegalArgumentException`.
- If `onError` throws while it is called on the calling thread, before `chat(...)` returns,
that exception is thrown from `chat(...)`.
If `onError` throws on another thread, or after `chat(...)` returned, the exception is logged.

`onError` can be called on the calling thread, before `chat(...)` returns,
so prepare anything that `onError` uses before you call `chat(...)`.
With a model that calls the handler on the calling thread (for example an in-process model or a test double),
an exception thrown by your own `onPartialResponse` or `onCompleteResponse` is passed to `onError` as well,
so in a test, make `onError` fail the test.

To wait until the stream has ended, complete one `CompletableFuture` from both `onCompleteResponse` and `onError`.
Only the first completion counts, so a later call of `onError` does not change the result:

```java
CompletableFuture<ChatResponse> futureResponse = new CompletableFuture<>();

model.chat("Tell me a joke", new StreamingChatResponseHandler() {

    @Override
    public void onPartialResponse(String partialResponse) {
        System.out.print(partialResponse);
    }

    @Override
    public void onCompleteResponse(ChatResponse completeResponse) {
        futureResponse.complete(completeResponse);
    }

    @Override
    public void onError(Throwable error) {
        futureResponse.completeExceptionally(error);
    }
});

ChatResponse response = futureResponse.join(); // throws a CompletionException if the stream failed
```

Below is an example of how to implement streaming with `StreamingChatModel`:
```java
StreamingChatModel model = OpenAiStreamingChatModel.builder()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .modelName(GPT_4_O_MINI)
    .build();

String userMessage = "Tell me a joke";

model.chat(userMessage, new StreamingChatResponseHandler() {

    @Override
    public void onPartialResponse(String partialResponse) {
        System.out.println("onPartialResponse: " + partialResponse);
    }

    @Override
    public void onPartialThinking(PartialThinking partialThinking) {
        System.out.println("onPartialThinking: " + partialThinking);
    }

    @Override
    public void onPartialToolCall(PartialToolCall partialToolCall) {
        System.out.println("onPartialToolCall: " + partialToolCall);
    }

    @Override
    public void onCompleteToolCall(CompleteToolCall completeToolCall) {
        System.out.println("onCompleteToolCall: " + completeToolCall);
    }

    @Override
    public void onCompleteResponse(ChatResponse completeResponse) {
        System.out.println("onCompleteResponse: " + completeResponse);
    }

    @Override
    public void onError(Throwable error) {
        error.printStackTrace();
    }
});
```

A more compact way to stream the response is to use the `LambdaStreamingResponseHandler` class.
This utility class provides static methods to create a `StreamingChatResponseHandler` using lambda expressions.
The way to use lambdas to stream the response is quite simple. 
You just call the `onPartialResponse()` static method with a lambda expression that defines what to do with the partial response:

```java
import static dev.langchain4j.model.LambdaStreamingResponseHandler.onPartialResponse;

model.chat("Tell me a joke", onPartialResponse(System.out::print));
```

This handler has no error handler of its own: an invalid request is thrown from `chat(...)`,
and a failure that the model reports on another thread while the response streams in is only logged.
To handle failures, use `onPartialResponseAndError(...)`.

The `onPartialResponseAndError()` method allows you to define actions for both
the `onPartialResponse()` and `onError()` events:

```java
import static dev.langchain4j.model.LambdaStreamingResponseHandler.onPartialResponseAndError;

model.chat("Tell me a joke", onPartialResponseAndError(System.out::print, Throwable::printStackTrace));
```

## Reactive API

:::note
Experimental. The API is annotated `@Experimental` and may change in future releases.
:::

Besides the handler-based API above, `StreamingChatModel` can hand you the same response as a
`Flow.Publisher` of events, without blocking the calling thread:

```java
Flow.Publisher<ChatModelStreamingEvent> publisher = model.chat(chatRequest);
```

The stream emits `PartialThinking`, `PartialResponse`, `PartialToolCall` and `CompleteToolCall` events as they
arrive, interleaved with any `RawStreamingEvent`s (see [Unmapped Raw Events](#unmapped-raw-events) below), then a
single terminal `CompleteResponse` carrying the assembled `ChatResponse`. A convenience overload
emits just the text:

```java
Flow.Publisher<String> textOnly = model.chat("Tell me a joke");
```

The publisher is **cold**: nothing happens until you subscribe, and each subscription sends a new request.
Cancelling the subscription makes a best-effort attempt to abort the in-flight HTTP call.

New event types may be added over time, so handle unrecognized ones gracefully rather than writing an exhaustive
type switch without a default branch.

:::note
Events are delivered on the model's own thread - for HTTP models, the transport's I/O worker that reads the
response. Do not block or do heavy work in `onNext`: it stalls the stream and, under concurrency, degrades
throughput for every in-flight call. Offload such work to your own executor.

An LLM response cannot meaningfully be throttled, so implementations consume it eagerly and relay events through a
bounded buffer instead of propagating your demand to the model. Request liberally
(for example `Long.MAX_VALUE`); a subscriber that requests less may exhaust the buffer and terminate with an error.
:::

For the AI Service level equivalent - which also surfaces tool executions and RAG content - see
[Non-blocking and Reactive](non-blocking.md).

## Unmapped Raw Events

:::note
This feature is intended for advanced use cases. Raw events have the format of the provider, which can change at any time.
The events that you receive can also change between LangChain4j releases, when more of them get a typed callback.
:::

Most applications only need the typed callbacks described above. However, some LLM providers emit
additional streaming events that LangChain4j does not (yet) map to a dedicated callback - for example,
the lifecycle events of OpenAI server-side tools such as `web_search`
(`response.web_search_call.in_progress`, `response.web_search_call.searching`,
`response.web_search_call.completed`).

The `onUnmappedRawEvent(Object rawEvent)` callback gives you access to such events. It is invoked
**only** for events that are **not** already exposed through one of the typed callbacks
(`onPartialResponse`, `onPartialThinking`, `onPartialToolCall`, `onCompleteToolCall`, `onCompleteResponse`).
This is decided for each event separately, so another event can still contain data that a typed callback
has already delivered. For example, OpenAI sends the complete text and the complete tool call once more at the end.
If you consume both, select the raw events that you need by their type.

:::caution
Raw events are unfiltered provider data. They can contain thinking that the model is configured not to return.
With [AI Services](ai-services.md#streaming), they are delivered immediately, so they can also contain text
that the [output guardrails](guardrails.md) have not checked yet. Take care when you log them or show them to users.
:::

These integrations deliver raw events. The concrete type of `rawEvent` depends on the integration:

| Provider | Raw event type |
|----------|----------------|
| OpenAI, Anthropic, Google AI Gemini, Mistral, Ollama | `dev.langchain4j.http.client.sse.ServerSentEvent` |
| OpenAI (official) - Responses API | `com.openai.models.responses.ResponseStreamEvent` |
| OpenAI (official) - Chat Completions API | `com.openai.models.chat.completions.ChatCompletionChunk` |
| Amazon Bedrock | `software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamOutput` |
| Google GenAI | `com.google.genai.types.GenerateContentResponse` |

Because the event type is provider-specific, you typically inspect it with `instanceof` and cast:
```java
model.chat(userMessage, new StreamingChatResponseHandler() {

    @Override
    public void onPartialResponse(String partialResponse) {
        System.out.println("onPartialResponse: " + partialResponse);
    }

    @Override
    public void onUnmappedRawEvent(Object rawEvent) {
        if (rawEvent instanceof ServerSentEvent sse) {
            System.out.println("Raw SSE event: " + sse.event());
        }
    }

    @Override
    public void onCompleteResponse(ChatResponse completeResponse) {
        System.out.println("onCompleteResponse: " + completeResponse);
    }

    @Override
    public void onError(Throwable error) {
        error.printStackTrace();
    }
});
```

When using [AI Services](ai-services.md#streaming), the same events are available via the
`TokenStream.onUnmappedRawEvent(Consumer<Object>)` callback.

## Streaming Cancellation

If you wish to cancel the streaming, you can do so from one of the following methods:
- `onPartialResponse(PartialResponse, PartialResponseContext)`
- `onPartialThinking(PartialThinking, PartialThinkingContext)`
- `onPartialToolCall(PartialToolCall, PartialToolCallContext)`

The context object contains the `StreamingHandle`, which can be used to cancel the streaming:
```java
model.chat(userMessage, new StreamingChatResponseHandler() {

    @Override
    public void onPartialResponse(PartialResponse partialResponse, PartialResponseContext context) {
        process(partialResponse);
        if (shouldCancel()) {
            context.streamingHandle().cancel();
        }
    }

    @Override
    public void onCompleteResponse(ChatResponse completeResponse) {
        System.out.println("onCompleteResponse: " + completeResponse);
    }

    @Override
    public void onError(Throwable error) {
        error.printStackTrace();
    }
});
```

When `StreamingHandle.cancel()` is called, LangChain4j will close the connection and stop the streaming.
Once `StreamingHandle.cancel()` has been called, `StreamingChatResponseHandler` will not receive any further callbacks.

To cancel a streaming [AI Service](ai-services.md), call `cancel()` on its `TokenStream`
(see [Streaming Cancellation](ai-services.md#streaming-cancellation)).

## Retries

A streaming request can fail before the model sends anything, for example with a rate limit (HTTP 429),
an overloaded server (HTTP 5xx) or a dropped connection.
Set `maxRetries` on the model builder to retry such requests automatically:
```java
StreamingChatModel model = OpenAiStreamingChatModel.builder()
        .apiKey(System.getenv("OPENAI_API_KEY"))
        .modelName("gpt-4o-mini")
        .maxRetries(2)
        .build();
```

A failed request is retried only while nothing has been delivered to the `StreamingChatResponseHandler`:
- If the request fails before `onPartialResponse`, `onPartialThinking`, `onPartialToolCall`, `onCompleteToolCall`
  or `onCompleteResponse` was called, it is retried. The handler sees nothing from the failed attempt.
- If any of these callbacks was already called, the request is not retried and `onError` is called as usual,
  because the user may already have seen part of the response, or a tool may already be running.
- Errors that retrying cannot fix, such as `AuthenticationException` or `InvalidRequestException`
  (all subclasses of `NonRetriableException`), are not retried.

Notes:
- Retries are disabled by default (`maxRetries` is `0`), unlike the non-streaming models, which retry twice by default.
- `onUnmappedRawEvent` does not prevent a retry, because some providers send raw events before any content.
  So the handler may receive raw events from a failed attempt.
- Retries are spaced with an exponential backoff (500 ms, 750 ms, 1125 ms, ... plus jitter) and do not block a thread.
  A retried request runs on the default executor (see `ExecutorProvider`), not on the thread that called `chat(...)`.
- `ChatModelListener`s are notified once per `chat(...)` call, not once per attempt.
- Retries apply to `chat(..., StreamingChatResponseHandler)`; the [reactive API](#reactive-api) does not retry.
- `maxRetries` is currently available on `OpenAiStreamingChatModel`, `AnthropicStreamingChatModel`,
  `GoogleAiGeminiStreamingChatModel` and `OllamaStreamingChatModel`.
  `OpenAiOfficialStreamingChatModel` and `AzureOpenAiStreamingChatModel` already retry failed HTTP requests
  inside their SDKs, configured with their own `maxRetries`.
