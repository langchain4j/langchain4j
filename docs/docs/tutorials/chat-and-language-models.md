---
sidebar_position: 2
description: "The low-level ChatModel API: send messages to an LLM, read the response, and use text, images, audio, video and PDF as input."
---

# Chat and Language Models

:::note
This page describes a low-level LLM API.
See [AI Services](/tutorials/ai-services) for a high-level LLM API.
:::

:::note
All supported LLMs can be found [here](/integrations/language-models).
:::

LLMs are currently available in two API types:
- `LanguageModel`s. Their API is very simple - they accept a `String` as input and return a `String` as output.
This API is now becoming obsolete in favor of chat API (second API type).
- `ChatModel`s. These accept multiple `ChatMessage`s as input and return a single `AiMessage` as output.
`ChatMessage` usually contains text, but some LLMs also support other modalities (e.g., images, audio, etc.).
Examples of such chat models include OpenAI's `gpt-6-luna` and Google's `gemini-3.8-flash`.

Support for `LanguageModel`s will no longer be expanded in LangChain4j,
so in all new features, we will use a `ChatModel` API.

`ChatModel` is the low-level API to interact with LLMs in LangChain4j, offering the most power and flexibility.
There is also a high-level API ([AI Services](/tutorials/ai-services)) that we will cover later, after we go over the basics.

Apart from `ChatModel` and `LanguageModel`, LangChain4j supports the following types of models:
- `EmbeddingModel` - This model can translate text into an `Embedding`.
- `ImageModel` - This model can generate and edit `Image`s.
- `ModerationModel` - This model can check if the text contains harmful content.
- `ScoringModel` - This model can score (or rank) multiple pieces of text against a query,
essentially determining how relevant each piece of text is to the query. This is useful for [RAG](/tutorials/rag).
These will be covered later.

Now, let's take a closer look at the `ChatModel` API.

```java
public interface ChatModel {

    String chat(String userMessage);
    
    ...
}
```
As you can see, there is a simple `chat` method that takes a `String` as input and returns a `String` as output, similar to `LanguageModel`.
This is just a convenience method so you can play around quickly and easily without needing to wrap the `String` in a `UserMessage`.

Here are other chat API methods:
```java
    ...
    
    ChatResponse chat(ChatMessage... messages);

    ChatResponse chat(List<ChatMessage> messages);
        
    ...
```

These versions of the `chat` methods take one or multiple `ChatMessage`s as input.
`ChatMessage` is a base interface that represents a chat message.
The next section will provide more details about chat messages.

If you wish to customize the request (e.g., specify model name, temperature, tools, JSON schema, etc.),
you can use the `chat(ChatRequest)` method:
```java
    ...
    
    ChatResponse chat(ChatRequest chatRequest);
        
    ...
```

```java
ChatRequest chatRequest = ChatRequest.builder()
    .messages(...)
    .modelName(...)
    .temperature(...)
    .topP(...)
    .topK(...)
    .frequencyPenalty(...)
    .presencePenalty(...)
    .maxOutputTokens(...)
    .stopSequences(...)
    .toolSpecifications(...)
    .toolChoice(...)
    .responseFormat(...)
    .customHeaders(...) // HTTP headers for this request only, see below
    .parameters(...) // you can also set common or provider-specific parameters all at once
    .build();

ChatResponse chatResponse = chatModel.chat(chatRequest);
```

### Per-request HTTP headers

:::note
Experimental. The API is annotated `@Experimental` and may change in future releases.
:::

Sometimes a single call needs extra HTTP headers, for example a correlation ID for tracing,
or a tenant ID that a gateway in front of the LLM provider uses for routing or billing.
You can set them on the `ChatRequest`:
```java
String correlationId = UUID.randomUUID().toString();

ChatRequest chatRequest = ChatRequest.builder()
        .messages(UserMessage.from("Hello"))
        .customHeaders(Map.of("X-Correlation-Id", correlationId))
        .build();

ChatResponse chatResponse = chatModel.chat(chatRequest);
```

These headers are sent with this request only, in addition to the headers that the model sends anyway.
When a header with the same name (ignoring case) is set somewhere else too, for example with the
`customHeaders(...)` option of the model builder, the value from the request wins.
The exception is `User-Agent`: it holds a list of product tokens (for example `my-app/1.0`),
so a per-request `User-Agent` is added after the one the model sends, separated by a space.
A few integrations have more exceptions, listed below.
Headers that are the same for every request are better set once, on the model builder.

Header names must not be blank and can contain only letters, digits and the characters ``!#$%&'*+-.^_`|~``.
Values must not be `null` and must not contain control characters such as line breaks (a tab is allowed).
A name must not appear twice with different letter case.
Otherwise, building the `HttpParameters` (or the `ChatRequest`, when you use `customHeaders(...)` on it)
fails with an `IllegalArgumentException`.
Its message names the header, but never shows its value, as the value may be a secret.

`customHeaders(...)` is a shortcut for `HttpParameters` (in the `dev.langchain4j.http` package)
in `ChatRequestParameters`, so you can also set them together with other parameters:
```java
ChatRequestParameters parameters = ChatRequestParameters.builder()
        .temperature(0.3)
        .httpParameters(HttpParameters.builder()
                .customHeaders(Map.of("X-Correlation-Id", correlationId))
                .build())
        .build();

ChatRequest chatRequest = ChatRequest.builder()
        .messages(UserMessage.from("Hello"))
        .parameters(parameters)
        .build();
```

Headers can also be set in the `defaultRequestParameters(...)` of the model builder.
They are combined with the headers of the request in two steps:
1. The headers of the request and of the `defaultRequestParameters(...)` are merged by name (ignoring case).
   The value from the request wins, also for `User-Agent`.
2. The result is applied on top of the headers that the model sends anyway, as described above:
   it wins, except `User-Agent`, which is added after the model's value.

For example, with `User-Agent: tool-a/1.0` in the `defaultRequestParameters(...)` and `User-Agent: tool-b/2.0`
in the request, the model sends its own `User-Agent` followed by `tool-b/2.0`.

With [AI Services](/tutorials/ai-services), pass them in a
[`ChatRequestParameters` method argument](/tutorials/ai-services#chatrequestparameters).
They are then sent with every request of that call, including the requests after tool calls.
Note that the `@UserMessage` annotation of AI Services is `dev.langchain4j.service.UserMessage`,
not the `dev.langchain4j.data.message.UserMessage` class used above:
```java
import dev.langchain4j.service.UserMessage;

interface Assistant {

    String chat(@UserMessage String userMessage, ChatRequestParameters parameters);
}

Assistant assistant = AiServices.create(Assistant.class, chatModel);

String answer = assistant.chat("Hello", ChatRequestParameters.builder()
        .httpParameters(HttpParameters.builder()
                .customHeaders(Map.of("X-Correlation-Id", correlationId))
                .build())
        .build());
```

You can also add headers with a `chatRequestTransformer`:
```java
String clientVersion = "2.4.1";

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatRequestTransformer(chatRequest -> chatRequest.toBuilder()
                .customHeaders(Map.of("X-Client-Version", clientVersion))
                .build())
        .build();
```
The transformer runs before the first request of an AI Service call and before each request after a tool call.
When an output guardrail asks the model again (a reprompt), the request is not transformed again:
it keeps the headers of the request it replaces.
With streaming and asynchronous AI Services,
the transformer can run on another thread than the one that called the AI Service,
so do not read values from thread-bound state (for example MDC) inside it:
use a `ChatRequestParameters` method argument for values that change from call to call.
Model calls made by other components with their own model (for example a query transformer in RAG)
do not go through the transformer.

These model integrations send per-request headers with their chat models, including the streaming ones:
[OpenAI](/integrations/language-models/open-ai),
[OpenAI Official SDK](/integrations/language-models/open-ai-official),
[Azure OpenAI](/integrations/language-models/azure-open-ai),
[Anthropic](/integrations/language-models/anthropic),
[Google AI Gemini](/integrations/language-models/google-ai-gemini),
[Google GenAI](/integrations/language-models/google-genai),
[Mistral AI](/integrations/language-models/mistral-ai),
[Ollama](/integrations/language-models/ollama) and
[Amazon Bedrock](/integrations/language-models/amazon-bedrock).
The other model integrations in the main LangChain4j repository fail the call with an `UnsupportedFeatureException`.
So do batch chat models, as the requests of a batch are not sent as separate HTTP calls.

Exceptions in some integrations:
- Google AI Gemini and Google GenAI also add a per-request `x-goog-api-client` after the value already sent.
- Google GenAI always sets the authentication header itself, so a per-request one has no effect.
  With Google Cloud credentials that have a quota project, it also sets `x-goog-user-project` itself.
- Amazon Bedrock signs every request itself, so a per-request `Authorization` header fails the call
  with an `UnsupportedFeatureException`. Each token of a per-request `User-Agent` must have the form `name/version`.
- When you pass your own provider client to the model builder, that client's own headers can behave differently:
  with Azure OpenAI (`openAIClient(...)`, `openAIAsyncClient(...)`), the client's own headers with the same name win;
  with Google GenAI (`client(...)`), use the same letter case for header names as the client does;
  with Amazon Bedrock (`client(...)`), a header set on the client and a per-request header with the same name are both sent;
  with the OpenAI Official SDK (`openAIClient(...)`), if your client has no `User-Agent` header of its own,
  a per-request `User-Agent` replaces the SDK's default one instead of being added after it.

See the page of each integration for details.

:::note
Some `ChatModel` implementations may not know about per-request headers yet and ignore them:
the community integrations, model classes of a framework integration (for example Quarkus),
and implementations from other projects. Check their documentation.
Keep this in mind before you rely on a per-request header for authentication:
if it is ignored, the request is sent with the credentials configured on the model.
:::

### Types of `ChatMessage`
There are currently five types of chat messages, one for each "source" of the message:

- `UserMessage`: This is a message from the user.
  The user can be either an end user of your application (a human) or your application itself.
  It can contain:
    - `contents()`: the contents of the message. Depending on the modalities supported by the LLM,
      it can contain either just a single text (`String)`,
      or [other modalities](/tutorials/chat-and-language-models#multimodality).
    - `name()`: the name of the user. Not all model providers support it.
    - `attributes()`: additional attributes: These attributes are not sent to the model,
      but they are stored in the [`ChatMemory`](/tutorials/chat-memory).
- `AiMessage`: This is a message that was generated by the AI, in response to the sent message(s).
  It can contain:
    - `text()`: textual content
    - `thinking()`: thinking/reasoning content
    - `toolExecutionRequests()`: requests to execute tools. We will explore
      tools [in another section](/tutorials/tools).
    - `attributes()`: additional attributes, typically provider-specific
- `ToolExecutionResultMessage`: This is the result of the `ToolExecutionRequest`.
- `SystemMessage`: This is a message from the system.
Usually, you, as a developer, should define the content of this message.
Normally, you would write here instructions on what the LLM's role is in this conversation,
how it should behave, in what style to answer, etc.
LLMs are trained to pay more attention to `SystemMessage` than to other types of messages,
so be careful, and it's better not to give an end user free access to define or inject some input into a `SystemMessage`.
Usually, it is located at the start of the conversation.
It can contain:
    - `text()`: the message text.
    - `attributes()`: additional attributes: These attributes are not sent to the model,
      but they are stored in the [`ChatMemory`](/tutorials/chat-memory).
- `CustomMessage`: This is a custom message that can contain arbitrary attributes. This message type can only be used by
`ChatModel` implementations that support it (currently only Ollama).

Now that we know all types of `ChatMessage`, let's see how we can combine them in the conversation.

In the simplest scenario we can provide a single instance of a `UserMessage` into the `chat` method.
This is similar to the first version of the `chat` method, which takes a `String` as input.
The major difference here is that it now returns not a `String`, but a `ChatResponse`.
In addition to `AiMessage`, `ChatResponse` also contains `ChatResponseMetadata`.
`ChatResponseMetadata` contains `TokenUsage`, which contains stats about how many tokens the input
(all the `ChatMessages` that you provided to the generate method) contained,
how many tokens were generated as output (in the `AiMessage`), and the total (input + output).
You will need this information to calculate how much a given call to the LLM costs.
Then, `ChatResponseMetadata` also contains `FinishReason`,
which is an enum with various reasons why generation has stopped.
Usually, it will be `FinishReason.STOP`, if the LLM decided to stop generation itself.

There are multiple ways to create a `UserMessage`, depending on the contents.
The simplest one is `new UserMessage("Hi")` or `UserMessage.from("Hi")`.

### Multiple `ChatMessage`s
Now, why do you need to provide multiple `ChatMessage`s as input, instead of just one?
This is because LLMs are stateless by nature, meaning they do not maintain the state of the conversation.
So, if you want to support multi-turn conversations, you should take care of managing the state of the conversation.

Let's say you want to build a chatbot. Imagine a simple multi-turn conversation between a user and a chatbot (AI):
- User: Hello, my name is Klaus
- AI: Hi Klaus, how can I help you?
- User: What is my name?
- AI: Klaus

This is what interactions with `ChatModel` will look like:
```java
UserMessage firstUserMessage = UserMessage.from("Hello, my name is Klaus");
AiMessage firstAiMessage = model.chat(firstUserMessage).aiMessage(); // Hi Klaus, how can I help you?
UserMessage secondUserMessage = UserMessage.from("What is my name?");
AiMessage secondAiMessage = model.chat(firstUserMessage, firstAiMessage, secondUserMessage).aiMessage(); // Klaus
```
As you can see, in the second call of the `chat` method, we provide not just a single `secondUserMessage`,
but also previous messages in the conversation.

Maintaining and managing these messages manually is cumbersome.
Therefore, the concept of `ChatMemory` exists, which we will explore in the [next section](/tutorials/chat-memory).

### Multimodality

`UserMessage` can contain not only text, but other types of content as well.
`UserMessage` contains a `List<Content> contents`.
`Content` is an interface and has the following implementations:
- `TextContent`
- `ImageContent`
- `AudioContent`
- `VideoContent`
- `PdfFileContent`

You can see which LLM providers support which modalities in the comparison table [here](/integrations/language-models).

Here is an example of sending both text and an image to the LLM:
```java
UserMessage userMessage = UserMessage.from(
    TextContent.from("Describe the following image"),
    ImageContent.from("https://example.com/cat.jpg")
);
ChatResponse response = model.chat(userMessage);
```

#### Text Content
`TextContent` is the simplest form of `Content` that represents plain text and wraps a single `String`.
`UserMessage.from(TextContent.from("Hello!"))` is equivalent to `UserMessage.from("Hello!")`.

One can provide one or multiple `TextContent`s inside the `UserMessage`:
```java
UserMessage userMessage = UserMessage.from(
    TextContent.from("Hello!"),
    TextContent.from("How are you?")
);
```

#### Image Content
Depending on the LLM provider, `ImageContent` can be created either from the URL of the **remote** image (see an example above),
or from the Base64-encoded binary data, for example of an image packaged with your application:
```java
byte[] imageBytes;
try (InputStream inputStream = MyApp.class.getResourceAsStream("/images/cat.jpg")) {
    imageBytes = inputStream.readAllBytes();
}
String base64Data = Base64.getEncoder().encodeToString(imageBytes);
ImageContent imageContent = ImageContent.from(base64Data, "image/jpeg");
```

To send an image stored in a local file, create the `ImageContent` from the file's path: the file is read
when the content is created, and its Base64-encoded data is sent.
```java
ImageContent imageContent = ImageContent.from(Path.of("/home/me/cat.jpg"), "image/jpeg");
UserMessage userMessage = UserMessage.from(imageContent);
```

Some integrations cannot use an image given by URL, see [Media given by URL](#media-given-by-url).

One can also specify `DetailLevel` enum (with `LOW`/`HIGH`/`AUTO` options) to control how the model processes the image.
See more details [here](https://platform.openai.com/docs/guides/vision#low-or-high-fidelity-image-understanding).

#### Audio Content
`AudioContent` is similar to the `ImageContent`, but represents audio content.

#### Video Content
`VideoContent` is similar to the `ImageContent`, but represents video content.

#### PDF File Content
`PdfFileContent` is similar to the `ImageContent`, but represents binary contents of a PDF file.

#### Media given by URL
Most integrations send an image, audio, video or PDF file given by URL to the LLM provider as the URL itself, and the
provider downloads it. LangChain4j never downloads media given by URL, and never reads a local file given by URL
(a `file:` URL or a file path). When a provider cannot use a URL, the integration needs the content of the media
instead. For example, these integrations pass on only the kinds of URL in the table, and fail with an
`UnsupportedFeatureException` for any other URL:

| Integration | URLs passed on to the provider | Needs the content of |
|---|---|---|
| [Amazon Bedrock](/integrations/language-models/amazon-bedrock) | none | images and PDF files |
| [Ollama](/integrations/language-models/ollama) chat models and the [Ollama decision model](/integrations/decision-models/ollama) | none | images |
| [Cloudflare Workers AI](/integrations/image-models/workers-ai) image editing | none | images |
| [Google GenAI](/integrations/language-models/google-genai) chat models | `gs://`, `http://` and `https://` | media given by other URLs, such as `file:` URLs |
| [Google Vertex AI Gemini](/integrations/language-models/google-vertex-ai-gemini) | `gs://`, `http://` and `https://` | media given by other URLs, such as `file:` URLs |

Other integrations can also need the content of some kinds of media: see the page of each integration.

To send such media, create the content from a file or from its bytes (`imageBytes` as in the
[Image Content](#image-content) example):
```java
ImageContent image = ImageContent.from(Path.of("/home/me/cat.jpg"), "image/jpeg");
PdfFileContent pdf = PdfFileContent.from(Path.of("/home/me/report.pdf"));
AudioContent audio = AudioContent.from(Path.of("/home/me/speech.mp3"), "audio/mpeg");
VideoContent video = VideoContent.from(Path.of("/home/me/clip.mp4"), "video/mp4");
ImageContent imageFromBytes = ImageContent.from(Base64.getEncoder().encodeToString(imageBytes), "image/png");
```

A [persistent chat memory](/tutorials/chat-memory#persistence) sends the stored messages again with every request. Store media
that such an integration needs as content, not as a URL.

If the media is on a server that you trust, download it in your own code, for example with the JDK `HttpClient`, and
create the content from its bytes. Download only URLs that you trust: a URL that comes from an end user, a model or
retrieved content can point to any server that your application can reach, including internal ones.
```java
HttpClient httpClient = HttpClient.newHttpClient();
HttpRequest request = HttpRequest.newBuilder(URI.create("https://images.example.com/cat.jpg"))
        .timeout(Duration.ofSeconds(30))
        .build();
HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
if (response.statusCode() != 200) {
    throw new IOException("Cannot download the image: HTTP " + response.statusCode());
}
ImageContent image = ImageContent.from(Base64.getEncoder().encodeToString(response.body()), "image/jpeg");
```

### Non-blocking calls

:::note
Experimental. The API is annotated `@Experimental` and may change in future releases.
:::

`ChatModel` can also answer without blocking the calling thread:

```java
CompletableFuture<ChatResponse> future = model.chatAsync(chatRequest);
```

There are the same convenience overloads as for `chat(...)`, for example
`CompletableFuture<String> chatAsync(String userMessage)`.

Cancelling the future releases the caller and makes a best-effort attempt to abort the in-flight HTTP call.
The future is completed on the model's transport thread, so a continuation attached without an explicit executor
runs there - keep it non-blocking, or use `thenApplyAsync(fn, executor)`.

A provider that has not implemented the non-blocking path fails loudly with an `AsyncNotSupportedException`
carried by the returned future, rather than silently blocking a thread.

`chatAsync(...)` never throws: every failure, including an invalid request (for example no messages), completes
the returned future exceptionally.

See [Non-blocking and Reactive](/tutorials/non-blocking) for the full picture, including streaming and AI Services.

### Kotlin Extensions

:::warning
**Breaking change for Kotlin users.** `ChatModel` now declares a Java member
`chatAsync(ChatRequest): CompletableFuture<ChatResponse>`. In Kotlin a same-signature member wins over an
extension, so a bare single-argument call that previously resolved to the `suspend` extension (returning
`ChatResponse`) now resolves to the member (returning `CompletableFuture<ChatResponse>`):

```kotlin
// Before - resolved to the suspend extension, returned ChatResponse:
val response: ChatResponse = model.chatAsync(request)

// After - the bare single-arg call resolves to the Java member (a CompletableFuture):
val future: CompletableFuture<ChatResponse> = model.chatAsync(request)

// Migration - await the future...
val response: ChatResponse = model.chatAsync(request).await()
// ...or supply a coroutineContext, which still selects the suspend extension:
val response: ChatResponse = model.chatAsync(request, Dispatchers.IO)
```
:::


The `ChatModel` [Kotlin extensions](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-kotlin/src/main/kotlin/dev/langchain4j/kotlin/model/chat/ChatModelExtensions.kt) provide asynchronous methods for handling chat interactions with a language model, utilizing Kotlin's [coroutine](https://kotlinlang.org/docs/coroutines-guide.html) capabilities. The `chatAsync` methods allow non-blocking processing of `ChatRequest` or `ChatRequest.Builder` configurations, returning `ChatResponse` with the model's reply. Similarly, `generateAsync` handles the asynchronous generation of responses from chat messages. These extensions simplify building chat requests and handling conversations efficiently in Kotlin applications. Note that these methods are marked as experimental and may evolve over time.

**`ChatModel.chatAsync(request: ChatRequest)`**: Designed for Kotlin coroutines, this *asynchronous* extension function wraps the synchronous `chat` method within a coroutine scope using `Dispatchers.IO`. This enables non-blocking operations, crucial for maintaining application responsiveness.  It's named `chatAsync` specifically to avoid conflicts with the existing synchronous `chat`. Its function signature is: `suspend fun ChatModel.chatAsync(request: ChatRequest): ChatResponse`. The keyword `suspend` designates it as a coroutine function.

**`ChatModel.chat(block: ChatRequestBuilder.() -> Unit)`**: This variant of `chat` offers a more streamlined approach by using Kotlin's type-safe builder DSL. It simplifies constructing `ChatRequest` objects while internally using `chatAsync` for asynchronous execution. This version offers both conciseness and non-blocking behavior through coroutines.
