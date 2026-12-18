---
sidebar_position: 6
description: "AI Services in LangChain4j: declare a plain Java interface and let LangChain4j implement it with an LLM, including chat memory, tools, RAG and structured outputs."
---

# AI Services

LangChain4j offers low-level components such as `ChatModel`, `ChatMessage` and `ChatMemory`.
Working at this level is very flexible and gives you total freedom, but it also forces you to write a lot of boilerplate code.
Since LLM-powered applications usually require not just a single component but multiple components working together
(e.g., prompt templates, chat memory, LLMs, output parsers, RAG components: embedding models and stores)
and often involve multiple interactions, orchestrating them all becomes even more cumbersome.

We want you to focus on business logic, not on low-level implementation details.
AI Services, the high-level API of LangChain4j, help with that.
The older [Chains](#chains-legacy) are described at the end of this page.

## AI Services

AI Services are tailored for Java.
The idea is to hide the complexities of interacting with LLMs and other components behind a simple API.

This approach is very similar to Spring Data JPA or Retrofit: you declaratively define an interface with the desired API,
and LangChain4j provides an object (proxy) that implements this interface.
You can think of AI Service as a component of the service layer in your application.
It provides _AI_ services. Hence the name.

AI Services handle the most common operations:
- Formatting inputs for the LLM
- Parsing outputs from the LLM

They also support more advanced features:
- Chat memory
- Tools
- RAG

AI Services can be used to build stateful chatbots that facilitate back-and-forth interactions,
as well as to automate processes where each call to the LLM is isolated.

Let's take a look at the simplest possible AI Service. After that, we will explore more complex examples.

## Simplest AI Service

First, we define an interface with a single method, `chat`, which takes a `String` as input and returns a `String`.
```java
interface Assistant {

    String chat(String userMessage);
}
```

Then, we create our low-level components. These components will be used under the hood of our AI Service.
In this case, we just need the `ChatModel`:
```java
ChatModel model = OpenAiChatModel.builder()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .modelName(GPT_4_O_MINI)
    .build();
```

Finally, we can use the `AiServices` class to create an instance of our AI Service:
```java
Assistant assistant = AiServices.create(Assistant.class, model);
```
:::note
In [Quarkus](https://docs.quarkiverse.io/quarkus-langchain4j/dev/ai-services.html)
and [Spring Boot](/tutorials/spring-boot-integration#spring-boot-starter-for-declarative-ai-services) applications,
the autoconfiguration handles creating an `Assistant` bean.
This means you do not need to call `AiServices.create(...)`, you can simply inject/autowire the `Assistant` wherever it is needed.
:::

Now we can use `Assistant`:
```java
String answer = assistant.chat("Hello");
System.out.println(answer); // Hello, how can I help you?
```

## How does it work?

You provide the `Class` of your interface to `AiServices` along with the low-level components,
and `AiServices` creates a proxy object implementing this interface.
Currently, it uses reflection, but we are considering alternatives as well.
This proxy object handles all the conversions for inputs and outputs.
In this case, the input is a single `String`, but we are using a `ChatModel` which takes `ChatMessage` as input.
So, `AiService` will automatically convert it into a `UserMessage` and invoke `ChatModel`.
Since the output type of the `chat` method is a `String`, after `ChatModel` returns `AiMessage`,
it will be converted into a `String` before being returned from the `chat` method.

## AI Services in Quarkus Application
[LangChain4j Quarkus extension](https://docs.quarkiverse.io/quarkus-langchain4j/dev/index.html)
greatly simplifies using AI Services in Quarkus applications.

More information can be found [here](https://docs.quarkiverse.io/quarkus-langchain4j/dev/ai-services.html).

## AI Services in Spring Boot Application
[LangChain4j Spring Boot starter](/tutorials/spring-boot-integration/#spring-boot-starter-for-declarative-ai-services)
greatly simplifies using AI Services in Spring Boot applications.

## @SystemMessage

Now, let's look at a more complicated example.
We'll force the LLM reply using slang 😉

This is usually achieved by providing instructions in the `SystemMessage`.

```java
interface Friend {

    @SystemMessage("You are a good friend of mine. Answer using slang.")
    String chat(String userMessage);
}

Friend friend = AiServices.create(Friend.class, model);

String answer = friend.chat("Hello"); // Hey! What's up?
```

In this example, we have added the `@SystemMessage` annotation with a system prompt template we want to use.
This will be converted into a `SystemMessage` behind the scenes and sent to the LLM along with the `UserMessage`.

`@SystemMessage` can also load a prompt template from resources:
`@SystemMessage(fromResource = "my-prompt-template.txt")`

`@SystemMessage` can also be declared on the AI Service interface,
in which case it applies to all methods exposed by that AI Service, including inherited ones:

```java
@SystemMessage("You are a good friend of mine. Answer using slang.")
interface Friend {

    String chat(String userMessage);

    String chatAgain(String userMessage);
}
```

A `@SystemMessage` declared on a method takes precedence over one declared on the interface.
A `@SystemMessage` declared only on a parent interface is not inherited by a child AI Service interface.

### System Message Provider
System messages can also be defined dynamically with the system message provider:
```java
Friend friend = AiServices.builder(Friend.class)
    .chatModel(model)
    .systemMessageProvider(chatMemoryId -> "You are a good friend of mine. Answer using slang.")
    .build();
```
As you can see, you can provide different system messages based on a chat memory ID (user or conversation).

### System Message Transformer

A system message transformer allows you to dynamically modify the system message on every invocation,
after it has been resolved from `@SystemMessage` or `systemMessageProvider`, but before the
[`chatRequestTransformer`](#programmatic-chatrequest-rewriting) runs.
This is useful when you need to append or prepend content to the system message regardless of how it was originally configured.

```java
Friend friend = AiServices.builder(Friend.class)
    .chatModel(model)
    .systemMessageProvider(chatMemoryId -> "You are a good friend of mine. Answer using slang.")
    .systemMessageTransformer(systemMessage -> systemMessage + " Today's date is " + LocalDate.now() + ".")
    .build();
```

If no system message was configured, the transformer receives `null`.

When you also need access to the invocation context (e.g., the method name or its arguments),
use the two-argument overload that accepts an `InvocationContext`:

```java
Friend friend = AiServices.builder(Friend.class)
    .chatModel(model)
    .systemMessageProvider(chatMemoryId -> "You are a good friend of mine. Answer using slang.")
    .systemMessageTransformer((systemMessage, context) ->
            systemMessage + " Tenant: " + context.invocationParameters().get("tenant") + ".")
    .build();
```

## @UserMessage

Now, let's assume the model we use does not support system messages,
or maybe we just want to use `UserMessage` for that purpose.
```java
interface Friend {

    @UserMessage("You are a good friend of mine. Answer using slang. {{it}}")
    String chat(String userMessage);
}

Friend friend = AiServices.create(Friend.class, model);

String answer = friend.chat("Hello"); // Hey! What's shakin'?
```
We have replaced the `@SystemMessage` annotation with `@UserMessage`
and specified a prompt template containing the variable `it` that refers to the only method argument.

It's also possible to annotate the `String userMessage` with `@V`
and assign a custom name to the prompt template variable:
```java
interface Friend {

    @UserMessage("You are a good friend of mine. Answer using slang. {{message}}")
    String chat(@V("message") String userMessage);
}
```

:::note
Please note that using `@V` is not necessary when using LangChain4j with Quarkus or Spring Boot.
This annotation is necessary only when the `-parameters` option is *not* enabled during Java compilation.
:::

`@UserMessage` can also load a prompt template from resources:
`@UserMessage(fromResource = "my-prompt-template.txt")`

## Programmatic ChatRequest rewriting

In some circumstances it can be useful to modify the `ChatRequest` before it is sent to the LLM. For instance, it may be necessary to append some additional context to the user message or modify the system message based on some external conditions.

It is possible to do so by configuring the AI Service with a `UnaryOperator<ChatRequest>` implementing the transformation that be applied to the `ChatRequest`:

```java
Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(model)
    .chatRequestTransformer(transformingFunction)  // Configures the transformation function to be applied to the ChatRequest
    .build();
```

In case it is needed to also access the `ChatMemory` to implement the required `ChatRequest` transformation, it is also possible to configure the `chatRequestTransformer` method with a `BiFunction<ChatRequest, Object, ChatRequest>`, where the second parameter passed to this function is the memory ID.

## ChatRequestParameters

Another degree of freedom is the possibility to configure parameters (e.g., temperature, toolsChoice, maximum tokens, etc.) on a per-call basis. For example, you might want some requests to be more “creative” (higher temperature) and others to be more deterministic (lower temperature).

To achieve this, you can create an AI Service method that also accepts an argument of type `ChatRequestParameters` (or any provider-specific type like `OpenAiChatRequestParameters`). This tells LangChain4j to accept and merge these parameters during each invocation.

:::note
Note that `toolSpecifications` and `responseFormat` specified in the `ChatRequestParameters` will override those generated by AI Service.
:::

Define your interface with a second parameter:

```java
interface AssistantWithChatParams {

    String chat(@UserMessage String userMessage, ChatRequestParameters params);
}
```

Build the AI Service:

```java
AssistantWithChatParams assistant = AiServices.builder(AssistantWithChatParams.class)
    .chatModel(openAiChatModel)  // or whichever model
    .build();
```

Call it with any per-call parameters:

```java
ChatRequestParameters customParams = ChatRequestParameters.builder()
    .temperature(0.85)
    .build();

String answer = assistant.chat("Hi there!", customParams);
```

The `ChatRequestParameters` passed as an argument to the AI Service method is also propagated to the `chatRequestTransformer` discussed in the former section, so it can be also accessed and modified there if necessary.

## Examples of valid AI Service methods

Below are some examples of valid AI service methods.

<details>
<summary>`UserMessage`</summary>

```java
String chat(String userMessage);

String chat(@UserMessage String userMessage);

String chat(@UserMessage String userMessage, ChatRequestParameters parameters);

String chat(@UserMessage String userMessage, @V("country") String country); // userMessage contains "{{country}}" template variable

String chat(@UserMessage String userMessage, @UserMessage Content content); // content can be one of: TextContent, ImageContent, AudioContent, VideoContent, PdfFileContent

String chat(@UserMessage String userMessage, @UserMessage ImageContent image); // second argument can be one of: TextContent, ImageContent, AudioContent, VideoContent, PdfFileContent

String chat(@UserMessage String userMessage, @UserMessage List<Content> contents);

String chat(@UserMessage String userMessage, @UserMessage List<ImageContent> images);

@UserMessage("What is the capital of Germany?")
String chat();

@UserMessage("What is the capital of {{it}}?")
String chat(String country);

@UserMessage("What is the capital of {{country}}?")
String chat(@V("country") String country);

@UserMessage("What is the {{something}} of {{country}}?")
String chat(@V("something") String something, @V("country") String country);

@UserMessage("What is the capital of {{country}}?")
String chat(String country); // this works only in Quarkus and Spring Boot applications
```
</details>

<details>
<summary>`SystemMessage` and `UserMessage`</summary>

```java
@SystemMessage("Given a name of a country, answer with a name of it's capital")
String chat(String userMessage);

@SystemMessage("Given a name of a country, answer with a name of it's capital")
String chat(@UserMessage String userMessage);

@SystemMessage("Given a name of a country, {{answerInstructions}}")
String chat(@V("answerInstructions") String answerInstructions, @UserMessage String userMessage);

@SystemMessage("Given a name of a country, answer with a name of it's capital")
String chat(@UserMessage String userMessage, @V("country") String country); // userMessage contains "{{country}}" template variable

@SystemMessage("Given a name of a country, {{answerInstructions}}")
String chat(@V("answerInstructions") String answerInstructions, @UserMessage String userMessage, @V("country") String country); // userMessage contains "{{country}}" template variable

@SystemMessage("Given a name of a country, answer with a name of it's capital")
@UserMessage("Germany")
String chat();

@SystemMessage("Given a name of a country, {{answerInstructions}}")
@UserMessage("Germany")
String chat(@V("answerInstructions") String answerInstructions);

@SystemMessage("Given a name of a country, answer with a name of it's capital")
@UserMessage("{{it}}")
String chat(String country);

@SystemMessage("Given a name of a country, answer with a name of it's capital")
@UserMessage("{{country}}")
String chat(@V("country") String country);

@SystemMessage("Given a name of a country, {{answerInstructions}}")
@UserMessage("{{country}}")
String chat(@V("answerInstructions") String answerInstructions, @V("country") String country);
```
</details>

## Multimodality

Additionally to, or instead of, text content,
AI Service method can accept one or multiple `Content` or `List<Content>` arguments:

```java
String chat(@UserMessage String userMessage, @UserMessage Content content);

String chat(@UserMessage String userMessage, @UserMessage ImageContent image);

String chat(@UserMessage String userMessage, @UserMessage ImageContent image, @UserMessage AudioContent audio);

String chat(@UserMessage String userMessage, @UserMessage List<Content> contents);

String chat(@UserMessage String userMessage, @UserMessage List<ImageContent> images);

String chat(Content content);

String chat(AudioContent content);

String chat(List<Content> contents);

String chat(List<AudioContent> contents);

String chat(@UserMessage Content content1, @UserMessage Content content2);

String chat(@UserMessage AudioContent audio, @UserMessage ImageContent image);
```

AI Service will put all contents into the final `UserMessage` in the order of parameter declaration.

Please check [Content API](/tutorials/chat-and-language-models#multimodality)
for more details on the available content types.


## Return Types

AI Service method can return one of the following types:
- `String` - in this case LLM-generated output is returned without any processing/parsing
- `AiMessage` or `ChatResponse` - in this case the LLM response is returned as-is, without any processing/parsing.
`ChatResponse` also carries metadata, such as `TokenUsage` and `FinishReason`.
If AI service did multiple calls to the LLM (e.g., because tools were executed), the `TokenUsage` is the sum of all calls
- Any type supported by [Structured Outputs](/tutorials/structured-outputs#supported-types) - in this case
AI service will parse LLM-generated output into a desired type before returning
- `TokenStream` - to receive the response [as it is generated](/tutorials/ai-services#streaming)
- `CompletableFuture<T>` / `CompletionStage<T>` or `Flow.Publisher<...>` - to run the interaction
[without blocking the calling thread](/tutorials/non-blocking) (experimental)

Any type can be additionally wrapped into a `Result<T>` to get extra metadata about AI Service invocation:
- `TokenUsage` - total number of tokens used during AI service invocation. If AI service did multiple calls to
the LLM (e.g., because tools were executed), it will sum token usages of all calls.
- Sources - `Content`s retrieved during [RAG](/tutorials/ai-services#rag) retrieval
- All [tools](/tutorials/ai-services#tools-function-calling) executed during AI Service invocation (both requests and results)
- `FinishReason` of the final chat response
- All intermediate `ChatResponse`s
- The final `ChatResponse`
- The tool calls that wait for approval, when the invocation was suspended for [tool approval](/tutorials/tool-approval)

An example:
```java
interface Assistant {
    
    @UserMessage("Generate an outline for the article on the following topic: {{it}}")
    Result<List<String>> generateOutlineFor(String topic);
}

Result<List<String>> result = assistant.generateOutlineFor("Java");

List<String> outline = result.content();
TokenUsage tokenUsage = result.tokenUsage();
List<Content> sources = result.sources();
List<ToolExecution> toolExecutions = result.toolExecutions();
FinishReason finishReason = result.finishReason();
```

:::note
`T` in `Result<T>` is the content the LLM produces, so it has to be a type the LLM can actually generate:
a `String`, an enum, a POJO, a collection of those, etc.
LangChain4j's own types, such as `ChatResponse`, `ChatMessage`, `TextSegment`, `Embedding` or `TokenUsage`,
cannot be used as `T` (nor as an element of a `List<T>`/`Set<T>` return type):
the AI Service will fail with an `IllegalConfigurationException` when it is created.
Everything the final `ChatResponse` carries is already available on `Result<T>` itself, for example:
```java
ChatResponse chatResponse = result.finalResponse();
```
:::

## Structured Outputs

If you want to receive a structured output (e.g., a complex Java object,
as opposed to an unstructured text inside the `String`) from the LLM,
you can change the return type of your AI Service method from `String` to some other type.

:::note
More info on Structured Outputs can be found [here](/tutorials/structured-outputs).
:::

A few examples:

### `boolean` as return type

```java
interface SentimentAnalyzer {

    @UserMessage("Does {{it}} has a positive sentiment?")
    boolean isPositive(String text);

}

SentimentAnalyzer sentimentAnalyzer = AiServices.create(SentimentAnalyzer.class, model);

boolean positive = sentimentAnalyzer.isPositive("It's wonderful!");
// true
```

### `Enum` as return type
```java
enum Priority {
    CRITICAL, HIGH, LOW
}

interface PriorityAnalyzer {
    
    @UserMessage("Analyze the priority of the following issue: {{it}}")
    Priority analyzePriority(String issueDescription);
}

PriorityAnalyzer priorityAnalyzer = AiServices.create(PriorityAnalyzer.class, model);

Priority priority = priorityAnalyzer.analyzePriority("The main payment gateway is down, and customers cannot process transactions.");
// CRITICAL
```

:::tip
For yes/no questions and choices between fixed options (like the examples above), you can also consider
[Decision Services](/tutorials/decision-services), which use a [decision model](/tutorials/decision-models)
instead of a chat model: they can return a probability for each answer and, with dedicated decision models,
are typically faster and cheaper.
:::

### POJO as a return type
```java
class Person {

    @Description("first name of a person") // you can add an optional description to help an LLM have a better understanding
    String firstName;
    String lastName;
    LocalDate birthDate;
    Address address;
}

@Description("an address") // you can add an optional description to help an LLM have a better understanding
class Address {
    String street;
    Integer streetNumber;
    String city;
}

interface PersonExtractor {

    @UserMessage("Extract information about a person from {{it}}")
    Person extractPersonFrom(String text);
}

PersonExtractor personExtractor = AiServices.create(PersonExtractor.class, model);

String text = """
            In 1968, amidst the fading echoes of Independence Day,
            a child named John arrived under the calm evening sky.
            This newborn, bearing the surname Doe, marked the start of a new journey.
            He was welcomed into the world at 345 Whispering Pines Avenue
            a quaint street nestled in the heart of Springfield
            an abode that echoed with the gentle hum of suburban dreams and aspirations.
            """;

Person person = personExtractor.extractPersonFrom(text);

System.out.println(person); // Person { firstName = "John", lastName = "Doe", birthDate = 1968-07-04, address = Address { ... } }
```

## JSON mode

When extracting custom POJOs (actually JSON, which is then parsed into the POJO),
it is recommended to enable a "JSON mode" in the model configuration.
This way, the LLM will be forced to respond with a valid JSON.

:::note
Please note that JSON mode and tools/function calling are similar features
but have different APIs and are used for distinct purposes.

JSON mode is useful when you _always_ need a response from the LLM in a structured format (valid JSON).
Additionally, there is usually no state/memory required, so each interaction with the LLM is independent of others.
For instance, you might want to extract information from a text, such as the list of people mentioned in this text
or convert a free-form product review into a structured form with fields like
`String productName`, `Sentiment sentiment`, `List<String> claimedProblems`, etc.

On the other hand, tools/functions are useful when LLM should be able to perform some action(s)
(e.g. lookup the database, search the web, cancel user's booking, etc.)
In this case, a list of tools with their expected JSON schemas is provided to the LLM, and it autonomously decides
whether to call any of them to satisfy user request.

Earlier, function calling was often used for structured data extraction,
but now we have the JSON mode feature, which is more suitable for this purpose.
:::

Here is how to enable JSON mode:

- For OpenAI:
  - For newer models that support [Structured Outputs](https://openai.com/index/introducing-structured-outputs-in-the-api/) (e.g., `gpt-6-luna`):
    ```java
    OpenAiChatModel.builder()
        ...
        .supportedCapabilities(RESPONSE_FORMAT_JSON_SCHEMA)
        .strictJsonSchema(true)
        .build();
    ```
    See more details [here](/integrations/language-models/open-ai#structured-outputs).
  - For older models without Structured Outputs support:
    ```java
    OpenAiChatModel.builder()
        ...
        .responseFormat("json_object")
        .build();
    ```

- For Azure OpenAI:
```java
AzureOpenAiChatModel.builder()
    ...
    .responseFormat(new ChatCompletionsJsonResponseFormat())
    .build();
```

- For Vertex AI Gemini:
```java
VertexAiGeminiChatModel.builder()
    ...
    .responseMimeType("application/json")
    .build();
```

Or by specifying an explicit schema from a Java class:

```java
VertexAiGeminiChatModel.builder()
    ...
    .responseSchema(SchemaHelper.fromClass(Person.class))
    .build();
```

From a JSON schema:

```java
VertexAiGeminiChatModel.builder()
    ...
    .responseSchema(Schema.builder()...build())
    .build();
```

- For Google AI Gemini:
```java
GoogleAiGeminiChatModel.builder()
    ...
    .responseFormat(ResponseFormat.JSON)
    .build();
```

Or by specifying an explicit schema from a Java class:

```java
GoogleAiGeminiChatModel.builder()
    ...
    .responseFormat(ResponseFormat.builder()
        .type(JSON)
        .jsonSchema(JsonSchemas.jsonSchemaFrom(Person.class).get())
        .build())
    .build();
```

From a JSON schema:

```java
GoogleAiGeminiChatModel.builder()
    ...
    .responseFormat(ResponseFormat.builder()
        .type(JSON)
        .jsonSchema(JsonSchema.builder()...build())
        .build())
    .build();
```

- For Mistral AI:
```java
MistralAiChatModel.builder()
    ...
    .supportedCapabilities(RESPONSE_FORMAT_JSON_SCHEMA)
    .strictJsonSchema(true)
    .build();
```

- For Ollama:
```java
OllamaChatModel.builder()
    ...
    .responseFormat(JSON)
    .build();
```

- For other model providers: if the underlying model provider does not support JSON mode,
prompt engineering is your best bet. Also, try lowering the `temperature` for more determinism.

[More examples](https://github.com/langchain4j/langchain4j-examples/blob/main/other-examples/src/main/java/OtherServiceExamples.java)


## Streaming

The AI Service can [stream response](/tutorials/response-streaming) token-by-token
when using the `TokenStream` return type.
A `Flow.Publisher` return type streams the same interaction without blocking the calling thread -
see [Non-blocking and Reactive](/tutorials/non-blocking).

```java
interface Assistant {

    TokenStream chat(String message);
}

StreamingChatModel model = OpenAiStreamingChatModel.builder()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .modelName(GPT_4_O_MINI)
    .build();

Assistant assistant = AiServices.create(Assistant.class, model);

TokenStream tokenStream = assistant.chat("Tell me a joke");

CompletableFuture<ChatResponse> futureResponse = new CompletableFuture<>();

tokenStream
    .onPartialResponse((String partialResponse) -> System.out.println(partialResponse))
    .onPartialThinking((PartialThinking partialThinking) -> System.out.println(partialThinking))
    .onRetrieved((List<Content> contents) -> System.out.println(contents))
    .onIntermediateResponse((ChatResponse intermediateResponse) -> System.out.println(intermediateResponse))
     // This will be invoked every time a new partial tool call (usually containing a single token of the tool's arguments) is available.
    .onPartialToolCall((PartialToolCall partialToolCall) -> System.out.println(partialToolCall))
     // This will be invoked right before a tool is executed. BeforeToolExecution contains ToolExecutionRequest (e.g. tool name, tool arguments, etc.)
    .beforeToolExecution((BeforeToolExecution beforeToolExecution) -> System.out.println(beforeToolExecution))
     // This will be invoked right after a tool is executed. ToolExecution contains ToolExecutionRequest and tool execution result.
    .onToolExecuted((ToolExecution toolExecution) -> System.out.println(toolExecution))
     // This will be invoked for raw provider streaming events that are not already exposed via the typed callbacks above (e.g. server-tool lifecycle events). See the "Unmapped Raw Events" section of Response Streaming.
    .onUnmappedRawEvent((Object rawEvent) -> System.out.println(rawEvent))
    .onCompleteResponse((ChatResponse response) -> futureResponse.complete(response))
    .onError((Throwable error) -> futureResponse.completeExceptionally(error))
    .start();

futureResponse.join(); // Blocks the main thread until the streaming process (running in another thread) is complete
```

With `onError(...)`, a failure is not thrown from the AI Service method or from `start()`:
it is passed to `onError`, possibly before `start()` returns.
This includes a failure of the model call (also an invalid request), and a failure that happens before the model is
called: for example a failed input guardrail, a failure of the content retriever, a configuration error of the AI
Service method, or an exception thrown by your `onRetrieved` callback or by the chat request transformer of the AI Service.
So a `try`/`catch` around the call does not see these failures: handle them in `onError`.
If you send the response to a client (for example through a server-sent events emitter or a reactive sink),
forward the failure to it in `onError`, otherwise the client waits until it times out.
If your `onError` callback throws an exception on the thread that called `start()`, before `start()` returns,
the exception comes out of `start()`. If it throws later, or on another thread, the exception is logged.
A `VirtualMachineError` from a terminal callback propagates on the delivering thread when possible.
If a future would otherwise hide it, LangChain4j logs it once at ERROR. The invocation has already
ended, so there is no second terminal callback, error event, or rollback.
A fatal failure of the response executor that a framework supplies stops processing immediately. LangChain4j
cannot guarantee that stored calls have results or that compensation runs after such a failure.
If that executor accepts the final delivery task and then throws a nonfatal exception, only one outcome
reaches your callbacks. If delivery has started, it continues and LangChain4j logs the exception at WARN.
Otherwise the queued task skips validation and callbacks, and the error follows the usual `onError` rules.

If you call `ignoreErrors()` instead of `onError(...)`, failures during streaming are only logged,
and after a failure of the model call no other callback is called,
so code that waits for `onCompleteResponse` (like the `futureResponse.join()` above) would wait forever.
With `ignoreErrors()`, `start()` throws preparation failures, including a tool provider failure on an ordinary
call or a stale approval detected by the preliminary check. Once a resume starts resolving tools,
`ignoreErrors()` logs provider and model failures at WARN and `start()` returns normally.
With `onError(...)`, the callback receives those failures.
Both rules apply whether the model throws from `chat()` or reports the failure through its handler.

In both cases, `start()` throws an `IllegalConfigurationException` if the `TokenStream` itself is not configured
correctly, for example if neither or both of `onError(...)` and `ignoreErrors()` are called.

When tool calls can wait for [tool approval](/tutorials/tool-approval), also register `onToolApprovalRequested(...)`:
it is called instead of `onCompleteResponse(...)` when the invocation suspends. See
[Streaming and asynchronous AI Services](/tutorials/tool-approval#streaming-and-asynchronous-ai-services).

### Streaming Cancellation

If you wish to cancel the streaming, call `cancel()` on the `TokenStream`, from any thread:
```java
TokenStream tokenStream = assistant.chat("Tell me a joke");
tokenStream
    .onPartialResponse((String partialResponse) -> process(partialResponse))
    .onCompleteResponse((ChatResponse response) -> futureResponse.complete(response))
    .onCancelled(() -> futureResponse.cancel(false))
    .onError((Throwable error) -> futureResponse.completeExceptionally(error))
    .start();

// later, for example when the user presses "Stop":
tokenStream.cancel();
```

You can also cancel from one of the following callbacks, with the `StreamingHandle` of their context:
- `onPartialResponseWithContext(BiConsumer<PartialResponse, PartialResponseContext>)`
- `onPartialThinkingWithContext(BiConsumer<PartialThinking, PartialThinkingContext>)`

For example:
```java
tokenStream
    .onPartialResponseWithContext((PartialResponse partialResponse, PartialResponseContext context) -> {
        process(partialResponse);
        if (shouldCancel()) {
            context.streamingHandle().cancel();
        }
    })
    .onCompleteResponse((ChatResponse response) -> futureResponse.complete(response))
    .onCancelled(() -> futureResponse.cancel(false))
    .onError((Throwable error) -> futureResponse.completeExceptionally(error))
    .start();
```

The `TokenStream` of an AI Service always supports cancellation. A `TokenStream` that you implement yourself does not
support it unless it overrides `cancel()` and `onCancelled(...)`: by default, both throw an
`UnsupportedFeatureException`.

Both cancel the whole call of the AI Service, not only the response that is being streamed: a `StreamingHandle`
that you kept from an earlier response of the LLM still cancels the call when the LLM is streaming its next
response, after the tools ran. `TokenStream.cancel()` needs no callback, so it also works before the first partial
response, between two requests to the LLM, and with a model that gives no `StreamingHandle`. Such a model cannot be
stopped: it generates its response to the end, and what it streams is dropped.

When the call is cancelled, LangChain4j will close the connection and stop the streaming, call `onCancelled`, and
invoke no callback any more: no further partial responses, no `onCompleteResponse`, and no `onError` either, also
when something fails after the cancellation. So register `onCancelled` to end what waits for `onCompleteResponse` or
`onError` (like the `futureResponse.join()` above).
Only work that is already under way still reports through its callbacks:
- a tool call that is already running calls `onToolExecuted` when it finishes;
- a response with tool calls that had fully arrived and is being processed when you cancel can still call
  `onIntermediateResponse`.

A call ends once, either as completed or as cancelled. If you cancel while the final answer is being processed,
for example while its output guardrails run, it is not delivered: `onCompleteResponse` is not called, `onCancelled`
is, and listeners get an `AiServiceCancelledEvent`. Once `onCompleteResponse` is called, the call has completed, and
cancelling does nothing: `onCancelled` is not called. The same holds for `onToolApprovalRequested`.
The code that calls `cancel()` cannot tell which of the two happened, because the response can complete on another
thread at the same moment. That is why it should not end what waits for the response itself, and leave that to
`onCancelled`.

`onCancelled` is called on the thread that cancels, before `cancel()` returns, when the cancellation takes effect: a
tool call that is running still finishes after it, and the rollback of the tool calls can still be running.

A tool call that has not started when you cancel does not start: its tool does not run, and it calls neither
`beforeToolExecution` nor `onToolExecuted`. This holds for a call that is still waiting for a thread of the tool
executor of `executeToolsConcurrently(..)`, and for the calls that come after the one that is running when the
tool calls are executed one after the other (the default). A stored call keeps any result already recorded.
If the executor never ran and the call has no result, LangChain4j stores a cancellation message.
When an eager tool has started and the `TokenStream` is already notifying listeners of the complete
response, canceling still lets the service store the response and report the tool's execution.
Calls waiting in the executor queue stay skipped. These writes and any rollback can finish after
`cancel()` returns.

Cancellation during input validation prevents the tool from running, even if a callback has already run.
No further request is sent to the LLM. With `.compensateOnToolErrors(true)`, cancellation triggers
[rollback of successful compensable calls](/tutorials/tools#compensating-tool-actions).
If you cancel while an output guardrail validates the answer from a completed reprompt,
the reprompt's tool effects can remain in place.

### Flux
You can also use `Flux<String>` instead of `TokenStream`.
(`Flow.Publisher<String>` gives you the same stream without an extra module -
see [Non-blocking and Reactive](/tutorials/non-blocking).)
For this, please import `langchain4j-reactor` module:
```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-reactor</artifactId>
    <version>1.25.0-beta35</version>
</dependency>
```
```java
interface Assistant {

  Flux<String> chat(String message);
}
```

`Flux<String>` is backed by `TokenStream`, so it works with every provider. The same module also carries the
Reactor bindings for the [non-blocking modes](/tutorials/non-blocking) — `Mono<T>` and
`Flux<AiServiceStreamingEvent>` — which work only with providers that have implemented them.

[Streaming example](https://github.com/langchain4j/langchain4j-examples/blob/main/other-examples/src/main/java/ServiceWithStreamingExample.java)


## Chat Memory

The AI Service can use [chat memory](/tutorials/chat-memory) in order to "remember" previous interactions:
```java
Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(model)
    .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
    .build();
```
In this scenario, the same `ChatMemory` instance will be used for all invocations of the AI Service.
However, this approach will not work if you have multiple users,
as each user would require their own instance of `ChatMemory` to maintain their individual conversation.

The solution to this issue is to use `ChatMemoryProvider`:
```java
interface Assistant  {
    String chat(@MemoryId int memoryId, @UserMessage String message);
}

Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(model)
    .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(10))
    .build();

String answerToKlaus = assistant.chat(1, "Hello, my name is Klaus");
String answerToFrancine = assistant.chat(2, "Hello, my name is Francine");
```
In this scenario, two distinct instances of `ChatMemory` will be provided by `ChatMemoryProvider`, one for each memory ID.

When using `ChatMemory` in this way it's also important to evict the memory of a no longer needed conversations in order to avoid memory leaks. To make the chat memories internally used by an AI service accessible it's enough that the interface defining it extends the `ChatMemoryAccess` one.
```java
interface Assistant extends ChatMemoryAccess {
    String chat(@MemoryId int memoryId, @UserMessage String message);
}
```

This makes it possible to both access the `ChatMemory` instance of a single conversation and to get rid of it when the conversation is terminated.
```java
String answerToKlaus = assistant.chat(1, "Hello, my name is Klaus");
String answerToFrancine = assistant.chat(2, "Hello, my name is Francine");

List<ChatMessage> messagesWithKlaus = assistant.getChatMemory(1).messages();
boolean chatMemoryWithFrancineEvicted = assistant.evictChatMemory(2);
```

Only the chat memories created by a `ChatMemoryProvider` can be evicted. When an AI Service is configured with a single `ChatMemory`, shared by all its invocations, `evictChatMemory` throws an `UnsupportedOperationException`.

:::note
Please note that if an AI Service method does not have a parameter annotated with `@MemoryId`,
the value of `memoryId` in `ChatMemoryProvider` will default to a string `"default"`.
:::

:::note
Please note that AI Service should not be called concurrently for the same `@MemoryId`,
as it can lead to corrupted `ChatMemory`.
Currently, AI Service does not implement any mechanism to prevent concurrent calls for the same `@MemoryId`.
:::

- [Example with a single ChatMemory](https://github.com/langchain4j/langchain4j-examples/blob/main/other-examples/src/main/java/ServiceWithMemoryExample.java)
- [Example with ChatMemory for each user](https://github.com/langchain4j/langchain4j-examples/blob/main/other-examples/src/main/java/ServiceWithMemoryForEachUserExample.java)
- [Example with a single persistent ChatMemory](https://github.com/langchain4j/langchain4j-examples/blob/main/other-examples/src/main/java/ServiceWithPersistentMemoryExample.java)
- [Example with persistent ChatMemory for each user](https://github.com/langchain4j/langchain4j-examples/blob/main/other-examples/src/main/java/ServiceWithPersistentMemoryForEachUserExample.java)


## Tools (Function Calling)

AI Service can be configured with tools that LLM can use:
```java
class Tools {
    
    @Tool
    int add(int a, int b) {
        return a + b;
    }

    @Tool
    int multiply(int a, int b) {
        return a * b;
    }
}

Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(model)
    .tools(new Tools())
    .build();

String answer = assistant.chat("What is 1+2 and 3*4?");
```
In this scenario, the LLM will request to execute the `add(1, 2)` and `multiply(3, 4)` methods
before providing a final answer.
LangChain4j will execute these methods automatically.

More details about tools can be found [here](/tutorials/tools#high-level-tool-api).

`AiServices.maxToolCallingRoundTrips(...)` (default: 100) limits how many LLM responses that contain tool calls one
tool loop accepts. A response requesting several tools counts once. A final answer without tool calls is
accepted even after the last allowed round. Each [approval resume](/tutorials/tool-approval) and each
[output guardrail](/tutorials/guardrails) retry or reprompt that requests tools gets a fresh budget.
A negative value removes the limit.


## RAG

AI Service can be configured with a `ContentRetriever` in order to enable [naive RAG](/tutorials/rag#naive-rag):
```java
EmbeddingStore embeddingStore  = ...
EmbeddingModel embeddingModel = ...

ContentRetriever contentRetriever = new EmbeddingStoreContentRetriever(embeddingStore, embeddingModel);

Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(model)
    .contentRetriever(contentRetriever)
    .build();
```

Configuring a `RetrievalAugmentor` provides even more flexibility,
enabling [advanced RAG](/tutorials/rag#advanced-rag) capabilities such as query transformation, re-ranking, etc:
```java
RetrievalAugmentor retrievalAugmentor = DefaultRetrievalAugmentor.builder()
        .queryTransformer(...)
        .queryRouter(...)
        .contentAggregator(...)
        .contentInjector(...)
        .executor(...)
        .build();

Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(model)
    .retrievalAugmentor(retrievalAugmentor)
    .build();
```

### RAG as a Tool 

By default, content retrieval is executed for every user query.
Alternatively, retrieval can be treated as a tool-like capability that is invoked only when the model determines that additional context is required.
With this approach, retrieval remains part of the RAG pipeline but is executed conditionally, avoiding unnecessary searches for simple queries.

To implement this, you can encapsulate a `ContentRetriever` within a `@Tool` and register it with AiServices. This allows the LLM to autonomously decide whether to trigger retrieval based on the tool's description.

#### 1. Define the Retrieval Tool

Create a class that wraps your `ContentRetriever`.  
The `@Tool` description is crucial, as it informs the LLM when to invoke the search.

```java
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;

import java.util.stream.Collectors;

static class SearchTool {

    private final ContentRetriever contentRetriever;

    SearchTool(ContentRetriever contentRetriever) {
        this.contentRetriever = contentRetriever;
    }

    @Tool("Search for technical information about LangChain4j and RAG configurations")
    public String search(String query) {
        // This logic is only executed when the LLM determines retrieval is necessary
        return contentRetriever.retrieve(new Query(query)).stream()
                .map(content -> content.textSegment().text())
                .collect(Collectors.joining("\n\n"));
    }
}
```

#### 2. Register the Tool with AiServices

Instead of using a global RetrievalAugmentor, register the retrieval logic as a tool.

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(model)
        .tools(new SearchTool(contentRetriever))
        .build();
```

#### 3. Expected Behavior

The LLM evaluates the user's intent against the tool's description to decide whether to perform a search.

**Scenario A — General conversation**

- **Input:**  
  `Hello, how are you today?`

- **Behavior:**  
  The LLM responds directly from its internal knowledge without invoking the tool.


**Scenario B — Technical question**

- **Input:**  
  `How do I configure a ContentRetriever?`

- **Behavior:**  
  The LLM identifies the technical intent, invokes `search()`, and generates a response based on the retrieved documentation.

This approach allows retrieval to function as an **on-demand capability**, similar to a tool, rather than a mandatory step for every query.

More details about RAG can be found [here](/tutorials/rag).

More RAG examples can be found [here](https://github.com/langchain4j/langchain4j-examples/tree/main/rag-examples/src/main/java).


## Auto-Moderation

AI Services can automatically perform content moderation. When inappropriate content is detected, a `ModerationException` is thrown, which contains the original `Moderation` object.
This object includes information about the flagged content, such as the specific text that was flagged.

Auto-moderation can be configured when building the AI Service:

```java
Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(model)
    .moderationModel(moderationModel)  // Configures moderation  model
    .build();
```


[Example](https://github.com/langchain4j/langchain4j-examples/blob/main/other-examples/src/main/java/ServiceWithAutoModerationExample.java)

## Chaining multiple AI Services
The more complex the logic of your LLM-powered application becomes,
the more crucial it is to break it down into smaller parts, as is common practice in software development.

For instance, stuffing lots of instructions into the system prompt to account for all possible scenarios
is prone to errors and inefficiency. If there are too many instructions, LLMs may overlook some.
Additionally, the sequence in which instructions are presented matters, making the process even more challenging.

This principle also applies to tools, RAG, and model parameters such as `temperature`, `maxTokens`, etc.

Your chatbot likely doesn't need to be aware of every tool you have at all times.
For example, when a user simply greets the chatbot or says goodbye,
it is costly and sometimes even dangerous to give the LLM access to the dozens or hundreds of tools
(each tool included in the LLM call consumes a significant number of tokens)
and might lead to unintended results (LLMs can hallucinate or be manipulated to invoke a tool with unintended inputs).

Regarding RAG: similarly, there are times when it's necessary to provide some context to the LLM,
but not always, as it incurs additional costs (more context = more tokens)
and increases response times (more context = higher latency).

Concerning model parameters: in certain situations, you may need LLM to be highly deterministic,
so you would set a low `temperature`. In other cases, you might opt for a higher `temperature`, and so on.

The point is, smaller and more specific components are easier and cheaper to develop, test, maintain, and understand.

Another aspect to consider involves two extremes:
- Do you prefer your application to be highly deterministic,
where the application controls the flow and the LLM is just one of the components?
- Or do you want the LLM to have complete autonomy and drive your application?

Or perhaps a mix of both, depending on the situation?
All these options are possible when you decompose your application into smaller, more manageable parts.

AI Services can be used as and combined with regular (deterministic) software components:
- You can call one AI Service after another (aka chaining).
- You can use deterministic and LLM-powered `if`/`else` statements (AI Services can return a `boolean`).
- You can use deterministic and LLM-powered `switch` statements (AI Services can return an `enum`).
- You can use deterministic and LLM-powered `for`/`while` loops (AI Services can return `int` and other numerical types).
- You can mock an AI Service (since it is an interface) in your unit tests.
- You can integration test each AI Service in isolation.
- You can evaluate and find the optimal parameters for each AI Service separately.
- etc

Let's consider a simple example.
I want to build a chatbot for my company.
If a user greets the chatbot,
I want it to respond with the pre-defined greeting without relying on an LLM to generate the greeting.
If a user asks a question, I want the LLM to generate the response using internal knowledge base of the company (aka RAG).

Here is how this task can be decomposed into 2 separate AI Services:
```java
interface GreetingExpert {

    @UserMessage("Is the following text a greeting? Text: {{it}}")
    boolean isGreeting(String text);
}

interface ChatBot {

    @SystemMessage("You are a polite chatbot of a company called Miles of Smiles.")
    String reply(String userMessage);
}

class MilesOfSmiles {

    private final GreetingExpert greetingExpert;
    private final ChatBot chatBot;
    
    ...
    
    public String handle(String userMessage) {
        if (greetingExpert.isGreeting(userMessage)) {
            return "Greetings from Miles of Smiles! How can I make your day better?";
        } else {
            return chatBot.reply(userMessage);
        }
    }
}

GreetingExpert greetingExpert = AiServices.create(GreetingExpert.class, llama2);

ChatBot chatBot = AiServices.builder(ChatBot.class)
    .chatModel(gpt4)
    .contentRetriever(milesOfSmilesContentRetriever)
    .build();

MilesOfSmiles milesOfSmiles = new MilesOfSmiles(greetingExpert, chatBot);

String greeting = milesOfSmiles.handle("Hello");
System.out.println(greeting); // Greetings from Miles of Smiles! How can I make your day better?

String answer = milesOfSmiles.handle("Which services do you provide?");
System.out.println(answer); // At Miles of Smiles, we provide a wide range of services ...
```

Notice how we used the cheaper Llama2 for the simple task of identifying whether the text is a greeting or not,
and the more expensive GPT-4 with a content retriever (RAG) for a more complex task.

This is a very simple and somewhat naive example, but hopefully, it demonstrates the idea.

Now, I can mock both `GreetingExpert` and `ChatBot` and test `MilesOfSmiles` in isolation
Also, I can integration test `GreetingExpert` and `ChatBot` separately.
I can evaluate both of them separately and find the most optimal parameters for each subtask,
or, in the long run, even fine-tune a small specialized model for each specific subtask.


## Testing

- [Testing](/tutorials/testing): how to test AI Services, with model mocks, checks of what they did and model judges


## Chains (legacy)

The idea of Chains is to have a `Chain` for each common use case, like a chatbot, RAG, etc.
Chains combine multiple low-level components and orchestrate interactions between them.
The main problem with them is that they are too rigid if you need to customize something.
LangChain4j has only two Chains implemented (`ConversationalChain` and `ConversationalRetrievalChain`),
and we do not plan to add more at this moment.


## Related Tutorials
- [LangChain4j AiServices Tutorial](https://www.sivalabs.in/langchain4j-ai-services-tutorial/) by [Siva](https://www.sivalabs.in/)
