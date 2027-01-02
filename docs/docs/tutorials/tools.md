---
sidebar_position: 7
title: "Tools and Function Calling in Java"
sidebar_label: "Tools (Function Calling)"
description: "Tool calling (function calling) in Java: let the LLM call your Java methods with @Tool, use tools in AI Services, and control how tool calls run."
---

# Tools (Function Calling)

Some LLMs, in addition to generating text, can also trigger actions.

:::note
All LLMs supporting tools can be found [here](../integrations/language-models/index.md) (see the "Tools" column).
:::

:::note
Not all LLMs support tools equally well.
The ability to understand, select, and correctly use tools depends heavily on the specific model and its capabilities.
Some models may not support tools at all, while others might require careful prompt engineering
or additional system instructions.
:::

There is a concept known as "tools," or "function calling".
It allows the LLM to call, when necessary, one or more available tools, usually defined by the developer.
A tool can be anything: a web search, a call to an external API, or the execution of a specific piece of code, etc.
LLMs cannot actually call the tool themselves; instead, they express the intent
to call a specific tool in their response (instead of responding in plain text).
We, as developers, should then execute this tool with the provided arguments and report back
the results of the tool execution.

For example, we know that LLMs themselves are not very good at math.
If your use case involves occasional math calculations, you might want to provide the LLM with a "math tool."
By declaring one or multiple tools in the request to the LLM,
it can then decide to call one of them if it deems it appropriate.
Given a math question along with a set of math tools, the LLM might decide that to properly answer the question,
it should first call one of the provided math tools.

Let's see how this works in practice (with and without tools):

An example of a message exchange without tools:
```
Request:
- messages:
    - UserMessage:
        - text: What is the square root of 475695037565?

Response:
- AiMessage:
    - text: The square root of 475695037565 is approximately 689710.
```
Close, but not correct.

An example of a message exchange with the following tools:
```java
@Tool("Sums 2 given numbers")
double sum(double a, double b) {
    return a + b;
}

@Tool("Returns a square root of a given number")
double squareRoot(double x) {
    return Math.sqrt(x);
}
```

```
Request 1:
- messages:
    - UserMessage:
        - text: What is the square root of 475695037565?
- tools:
    - sum(double a, double b): Sums 2 given numbers
    - squareRoot(double x): Returns a square root of a given number

Response 1:
- AiMessage:
    - toolExecutionRequests:
        - squareRoot(475695037565)


... here we are executing the squareRoot method with the "475695037565" argument and getting "689706.486532" as a result ...


Request 2:
- messages:
    - UserMessage:
        - text: What is the square root of 475695037565?
    - AiMessage:
        - toolExecutionRequests:
            - squareRoot(475695037565)
    - ToolExecutionResultMessage:
        - text: 689706.486532

Response 2:
- AiMessage:
    - text: The square root of 475695037565 is 689706.486532.
```

As you can see, when an LLM has access to tools, it can decide to call one of them when appropriate.

This is a very powerful feature.
In this simple example, we gave the LLM primitive math tools,
but imagine if we gave it, for example, `googleSearch` and `sendEmail` tools
and a query like "My friend wants to know recent news in the AI field. Send the short summary to friend@email.com,"
then it could find recent news using the `googleSearch` tool,
then summarize it and send the summary via email using the `sendEmail` tool.

:::note
To increase the chances of the LLM calling the right tool with the right arguments,
we should provide a clear and unambiguous:
- name of the tool
- description of what the tool does and when it should be used
- description of every tool parameter

A good rule of thumb: if a human can understand the purpose of a tool and how to use it,
chances are that the LLM can too.
:::

LLMs are specifically fine-tuned to detect when to call tools and how to call them.
Some models can even call multiple tools at once, for example,
[OpenAI](https://platform.openai.com/docs/guides/function-calling/parallel-function-calling).

:::note
Please note that not all models support tools.
To see which models support tools, refer to the "Tools" column on [this](../integrations/language-models/index.md) page.
:::

:::note
Please note that tools/function calling is not the same as [JSON mode](ai-services.md#json-mode).
:::

# 2 levels of abstraction

LangChain4j provides two levels of abstraction for using tools:
- Low-level, using the `ChatModel` and `ToolSpecification` APIs
- High-level, using [AI Services](ai-services.md) and `@Tool`-annotated Java methods

## Low Level Tool API

At the low level, you can use the `chat(ChatRequest)` method
of the `ChatModel`. A similar method is also present in the `StreamingChatModel`.

You can specify one or more `ToolSpecification`s when creating the `ChatRequest`.

`ToolSpecification` is an object that contains all the information about the tool:
- The `name` of the tool
- The `description` of the tool
- The `parameters` of the tool and their descriptions
- The `metadata` of the tool.
By default, it is not sent to the LLM provider, you must explicitly specify which metadata keys should be sent
when creating a `ChatModel`.
Currently, tool metadata is supported only by the `langchain4j-anthropic` module.
When tools are provided by the [McpToolProvider](mcp.md#mcp-tool-provider),
`metadata` can contain MCP-specific entries.

It is recommended to provide as much information about the tool as possible:
a clear name, a comprehensive description, and a description for each parameter, etc.

### Creating Tool Specification

There are two ways to create a `ToolSpecification`:

1. Manually
```java
ToolSpecification toolSpecification = ToolSpecification.builder()
    .name("getWeather")
    .description("Returns the weather forecast for a given city")
    .parameters(JsonObjectSchema.builder()
        .addStringProperty("city", "The city for which the weather forecast should be returned")
        .addEnumProperty("temperatureUnit", List.of("CELSIUS", "FAHRENHEIT"))
        .required("city") // the required properties should be specified explicitly
        .build())
    .build();
```

You can find more information on `JsonObjectSchema` [here](structured-outputs.md#jsonobjectschema).

2. Using helper methods:
- `ToolSpecifications.toolSpecificationsFrom(Class)`
- `ToolSpecifications.toolSpecificationsFrom(Object)`
- `ToolSpecifications.toolSpecificationFrom(Method)`

```java
class WeatherTools { 
  
    @Tool("Returns the weather forecast for a given city")
    String getWeather(
            @P("The city for which the weather forecast should be returned") String city,
            TemperatureUnit temperatureUnit
    ) {
        ...
    }
}

List<ToolSpecification> toolSpecifications = ToolSpecifications.toolSpecificationsFrom(WeatherTools.class);
```

### JSON Serialization

`ToolSpecification` can be serialized to JSON and deserialized back using `toJson()` and `fromJson()` methods.
This can be useful, for example, when you want to store tool specifications in a database or transfer them over the network.

```java
String json = toolSpecification.toJson();

ToolSpecification deserialized = ToolSpecification.fromJson(json);
```

By default, a dedicated Jackson `ObjectMapper` is used for the JSON conversion.
You can provide your own implementation of `ToolSpecificationJsonCodec` via SPI
by implementing `ToolSpecificationJsonCodecFactory` and registering it
in `META-INF/services/dev.langchain4j.spi.agent.tool.ToolSpecificationJsonCodecFactory`.

### Using `ChatModel`

Once you have a `List<ToolSpecification>`, you can call the model:
```java
ChatRequest request = ChatRequest.builder()
    .messages(UserMessage.from("What will the weather be like in London tomorrow?"))
    .toolSpecifications(toolSpecifications)
    .build();
ChatResponse response = model.chat(request);
AiMessage aiMessage = response.aiMessage();
```

If the LLM decides to call the tool, the returned `AiMessage` will contain data
in the `toolExecutionRequests` field.
In this case, `AiMessage.hasToolExecutionRequests()` will return `true`.
Depending on the LLM, it can contain one or multiple `ToolExecutionRequest` objects
(some LLMs support calling multiple tools in parallel).

Each `ToolExecutionRequest` should contain:
- The `id` of the tool call. Please note that some LLM providers (e.g., Google, Ollama) may omit this ID.
- The `name` of the tool to be called, for example: `getWeather`
- The `arguments`, for example: `{ "city": "London", "temperatureUnit": "CELSIUS" }`

You'll need to manually execute the tool(s) using information from the `ToolExecutionRequest`(s).

If you want to send the result of the tool execution back to the LLM,
you need to create a `ToolExecutionResultMessage` (one for each `ToolExecutionRequest`)
and send it along with all previous messages:
```java

String result = "It is expected to rain in London tomorrow.";
ToolExecutionResultMessage toolExecutionResultMessage = ToolExecutionResultMessage.from(toolExecutionRequest, result);
ChatRequest request2 = ChatRequest.builder()
        .messages(List.of(userMessage, aiMessage, toolExecutionResultMessage))
        .toolSpecifications(toolSpecifications)
        .build();
ChatResponse response2 = model.chat(request2);
```

#### Multimodal Tool Results
`ToolExecutionResultMessage` can also carry non-text content such as images.
Instead of using `text()`, you can use the builder with `contents()`:

```java
ToolExecutionResultMessage toolExecutionResultMessage = ToolExecutionResultMessage.builder()
        .id(toolExecutionRequest.id())
        .toolName(toolExecutionRequest.name())
        .contents(
                TextContent.from("Here is the photo"),
                ImageContent.from(Image.builder()
                        .base64Data(base64Data)
                        .mimeType("image/png")
                        .build())
        )
        .build();
```

:::note
Not all LLM providers support multimodal tool results.
See [Returning Images and Multimodal Content](tools.md#returning-images-and-multimodal-content) for details on provider support.
:::

### Using `StreamingChatModel`

Once you have a `List<ToolSpecification>`, you can call the model:
```java
ChatRequest request = ChatRequest.builder()
    .messages(UserMessage.from("What will the weather be like in London tomorrow?"))
    .toolSpecifications(toolSpecifications)
    .build();

model.chat(request, new StreamingChatResponseHandler() {

    @Override
    public void onPartialResponse(String partialResponse) {
        System.out.println("onPartialResponse: " + partialResponse);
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

If the LLM decides to call the tool, the `onPartialToolCall(PartialToolCall)` callback
will typically be called multiple times before an `onCompleteToolCall(CompleteToolCall)` callback
is eventually called, indicating that streaming for that tool call is finished.

:::note
Please note that not all LLM providers stream partial tool calls.
Some providers (e.g., Bedrock, Google, Mistral, Ollama) return only complete tool calls.
In those cases, `onPartialToolCall` callback won't be invoked - only `onCompleteToolCall` will be called.
:::

Here's an example of what streaming of a single tool call might look like:
```
onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = "{\"")
onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = "city")
onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = ""\":\"")
onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = "London")
onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = "\"}")
onCompleteToolCall(index = 0, id = "call_abc", name = "get_weather", arguments = "{\"city\":\"London\"}")
```

If the LLM initiates multiple tool calls, the `index` will increment, allowing you to correlate
the different `PartialToolCall`s with each other and with the final `CompleteToolCall`.

When complete response streaming is over and `onCompleteResponse(ChatResponse)` is invoked,
the `AiMessage` inside the `ChatResponse` will contain all the tool calls that occurred during streaming.

## High Level Tool API
At a high level of abstraction, you can annotate any Java method with the `@Tool` annotation
and specify them when creating [AI Service](ai-services.md#tools-function-calling).

AI Service will automatically convert such methods into `ToolSpecification`s
and include them in the request for each interaction with the LLM.
When the LLM decides to call the tool, the AI Service will automatically execute the appropriate method,
and the return value of the method (if any) will be sent back to the LLM.
You can find implementation details in `DefaultToolExecutor`.

A few tool examples:
```java
@Tool("Searches Google for relevant URLs, given the query")
public List<String> searchGoogle(@P("search query") String query) {
    return googleSearchService.search(query);
}

@Tool("Returns the content of a web page, given the URL")
public String getWebPageContent(@P("URL of the page") String url) {
    Document jsoupDocument = Jsoup.connect(url).get();
    return jsoupDocument.body().text();
}
```

### Tool Method Limitations
Methods annotated with `@Tool`:
- can be either static or non-static
- can have any visibility (public, private, etc.).

### Tool Method Parameters
Methods annotated with `@Tool` can accept any number of parameters of various types:
- Primitive types: `int`, `double`, etc
- Object types: `String`, `Integer`, `Double`, etc
- Custom POJOs (can contain nested POJOs)
- `enum`s
- Polymorphic types (sealed interfaces/classes or types annotated with Jackson
  `@JsonSubTypes` / `@JsonTypeInfo`) — see [Polymorphic Tool Parameters](#polymorphic-tool-parameters)
- `List<T>`/`Set<T>` where `T` is one of the above-mentioned types
- `Map<K,V>` (you need to manually specify the types of `K` and `V` in the parameter description with `@P`)

Methods without parameters are supported as well.

#### Parameter Name

By default, if the `name` attribute of `@P` is not specified, the parameter name is obtained via reflection.
However, without the `-parameters` javac option, reflection returns generic names like `arg0`, `arg1`, etc.
The semantic meaning of the parameter is lost, which may confuse the LLM.

Setting `name` in `@P` is useful in two cases:

1. **Missing `-parameters` javac option** — to avoid generic `arg0`/`arg1` names that the LLM would otherwise see.
   Note that frameworks like Quarkus and Spring enable `-parameters` by default,
   so the actual method parameter names are preserved and you typically do not need to set `name` when using those frameworks.
2. **Custom name for the LLM** — when you want the LLM to see a different parameter name than the one in the source code
   (for example, to match a specific API contract or to provide a more descriptive name).

**Example:**

```java
@Tool
void getTemperature(
        @P("Temperature value") double value,
        @P("Unit of temperature") Optional<String> unit) {
    ...
}
```

#### Required and Optional

By default, all tool method parameters are considered **_required_**.
This means the parameter is listed in the JSON schema's `required` array sent to the LLM,
instructing it to produce a value.
A parameter can be made optional by annotating it with `@P(required = false)`:
```java
@Tool
String getTemperature(String location, @P(required = false) Unit unit) {
    ...
}
```

Alternatively, you can declare the parameter as `Optional<T>`:
```java
@Tool
String getTemperature(String location, Optional<Unit> unit) {
    ...
}
```

Fields and sub-fields of complex parameters are also considered **_required_** by default.
You can make a field optional by annotating it with `@JsonProperty(required = false)`:
```java
record User(String name, @JsonProperty(required = false) String email) {}

@Tool
void add(User user) {
    ...
}
```

:::note
Please note that when used with [structured outputs](structured-outputs.md),
all fields and sub-fields are considered **_optional_** by default.
:::

:::caution Required is advisory: the LLM can still omit arguments
The `required` flag controls the JSON schema sent to the LLM (required parameters are listed
in the schema's `required` array). The LLM is expected to honor this, but in practice it can
disregard the schema and omit an argument anyway.

In LangChain4j 1.x, this is detected only for **primitive** parameters (`int`, `long`, `boolean`, …) — a
missing primitive triggers the `ToolArgumentsErrorHandler` (see [Error Handling](#handling-tool-arguments-errors)
below). **Missing object parameters are not validated**: `null` is passed to the
`@Tool`-annotated method even though the schema marked the parameter as required.

We are planning to remove this asymmetry in LangChain4j 2.0 so that all required arguments are
validated uniformly. If this planned change would affect your use case, please
[open an issue](https://github.com/langchain4j/langchain4j/issues) so we can hear your feedback before it lands.

If you want a real fallback instead of `null` (or instead of an error for primitive parameters), use
[`@P(defaultValue = ...)`](#default-parameter-values).
:::

#### Default Parameter Values

`@P(defaultValue = "...")` declares a value that LangChain4j substitutes when the LLM
omits the argument. It's the simplest way to make a parameter optional and supply a
sensible fallback that your tool method receives.

```java
enum SortBy { RELEVANCE, DATE, RATING }

@Tool
List<Article> searchArticles(
    String query,
    @P(defaultValue = "10") int limit,
    @P(defaultValue = "[\"en\"]") List<String> languages,
    @P(defaultValue = "RELEVANCE") SortBy sortBy
) {
    // When the LLM omits them:
    //   'limit'     -> 10
    //   'languages' -> ["en"]
    //   'sortBy'    -> SortBy.RELEVANCE
}
```

**Setting `defaultValue` implies optional in the JSON schema** — the parameter is *not*
listed in the schema's `required` array, regardless of `@P(required)`. The LLM is told
it may omit the argument; if it does, LangChain4j fills in the default before invoking
your method.

**Supported types:**

| Type                         | Format                   | Example                                  |
|------------------------------|--------------------------|------------------------------------------|
| `String`                     | used verbatim            | `defaultValue = "USD"`                   |
| Primitive / boxed primitive  | type-specific conversion | `"10"`, `"3.14"`, `"true"`               |
| `enum`                       | enum constant name       | `defaultValue = "EUR"`                   |
| `UUID`                       | `UUID.fromString`        | `"550e8400-e29b-41d4-a716-446655440000"` |
| `BigDecimal`, `BigInteger`   | numeric literal          | `"1.5"`, `"100"`                         |
| `List<T>` / `Set<T>` / array | JSON array               | `"[\"a\",\"b\"]"`, `"[1,2,3]"`           |
| `Map<K,V>`                   | JSON object              | `"{\"a\":1,\"b\":2}"`                    |
| POJOs (including nested)     | JSON object              | `"{\"name\":\"Klaus\",\"age\":42}"`      |

The default value string is parsed at AI Service registration time. If it cannot be
converted into the parameter's type, AI Service construction fails immediately with
`IllegalConfigurationException`, naming the offending parameter — typos are caught at
startup rather than on the first LLM call.

**Defaults only apply to absence, not to wrong values.** If the LLM provides an argument
that fails type coercion (e.g. `"banana"` for an `int`), the coercion error propagates as
usual — the default is *not* used as a fallback.

**Defaults are re-parsed on every invocation,** so a tool that mutates a defaulted
`List`/`Map`/POJO does not contaminate later calls:

```java
@Tool
void process(@P(defaultValue = "[\"a\",\"b\"]") List<String> tags) {
    tags.add("processed"); // safe — next invocation still receives ["a","b"]
}
```

**Restrictions** (rejected with `IllegalConfigurationException` at registration time):

- `defaultValue` cannot be combined with `Optional<T>` — `Optional` already encodes
  "absent"; pick one mechanism.
- `defaultValue` cannot be set on LangChain4j-injected parameters (`@ToolMemoryId`,
  `InvocationContext`, etc.) — they don't come from the LLM.

#### Polymorphic Tool Parameters

A tool parameter can be a polymorphic type — a base type whose concrete subtype is decided
by the LLM at call time. Sealed interfaces and sealed classes work without annotations;
plain abstract classes and interfaces must declare their subtypes with Jackson's
`@JsonSubTypes`.
The schema sent to the LLM contains an `anyOf` over the permitted subtypes, each with a
discriminator property (defaulting to `"type"`) so the LLM can communicate which concrete
type it produced; LangChain4j deserializes the LLM's argument into the right subtype
before invoking your tool method.

This works for the polymorphic type as a parameter, for `List<T>` / `Set<T>` of polymorphic
types, and for polymorphic types nested inside another POJO parameter.

**Sealed interfaces and classes — no annotations needed:**

```java
sealed interface Animal permits Dog, Cat {}

record Dog(String name, String breed) implements Animal {}

record Cat(String name, boolean indoor) implements Animal {}

class AnimalRegistry {

    @Tool("Registers a single animal")
    void registerAnimal(Animal animal) { /* dispatched to Dog or Cat */ }

    @Tool("Registers a batch of animals")
    void registerAnimals(List<Animal> animals) { /* mixed Dog / Cat */ }

    @Tool("Registers an owner with their pet")
    void registerOwner(Owner owner) { /* Owner.pet is dispatched */ }
}

record Owner(String name, Animal pet) {}
```

**Jackson `@JsonSubTypes` / `@JsonTypeInfo`** are also supported and let you decouple wire
names from Java class names:

```java
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes({
    @JsonSubTypes.Type(value = Square.class, name = "square"),
    @JsonSubTypes.Type(value = Circle.class, name = "circle")
})
interface Shape {}

class ShapeRegistry {

    @Tool("Registers a shape")
    void registerShape(Shape shape) { /* dispatched to Square or Circle */ }
}
```

The set of supported `@JsonTypeInfo` options, the discriminator-name resolution order,
`defaultImpl` behavior, the `visible` flag, and field-collision detection are described in
detail in [Polymorphic Types](structured-outputs.md#polymorphic-types) under
Structured Outputs — they apply identically to tool parameters.

#### Recursive Parameters

Recursive parameters (e.g., a `Person` class having a `Set<Person> children` field)
are currently supported only by OpenAI.

### Tool Method Return Types
Methods annotated with `@Tool` can return any type, including `void`.
If the method has a `void` return type, "Success" string is sent to the LLM if the method returns successfully.

If the method has a `String` return type, the returned value is sent to the LLM as is, without any conversions.

For other return types, the returned value is converted into a JSON string before being sent to the LLM.

#### Returning Images and Multimodal Content

Tools can also return images and other non-text content. When a tool returns one of the following types,
the result is sent to the LLM as multimodal content (e.g., image) instead of being serialized to JSON text:

- `Image` — sent as a single image
- `ImageContent` — sent as a single image content
- `Content` — sent as a single content element (e.g., `TextContent`, `ImageContent`)
- `List<Content>` — sent as multiple content elements
- `Content[]` — sent as multiple content elements

For example, a tool that takes a photo and returns an image:
```java
@Tool("Takes a photo and returns it")
Image takePhoto() {
    byte[] imageBytes = camera.capture();
    return Image.builder()
            .base64Data(Base64.getEncoder().encodeToString(imageBytes))
            .mimeType("image/png")
            .build();
}
```

Or a tool that returns both text and an image:
```java
@Tool("Takes a photo and returns it with a description")
List<Content> takePhoto() {
    Image image = camera.capture();
    return List.of(
            TextContent.from("Photo taken at " + LocalDateTime.now()),
            ImageContent.from(image)
    );
}
```

:::note
Not all LLM providers support multimodal tool results.
Integrations that currently support images in tool results include Anthropic, Amazon Bedrock, Google AI Gemini,
Google GenAI, and OpenAI with the Responses API (not with the Chat Completions API).
Other integrations typically throw an `UnsupportedFeatureException` if a tool returns non-text content.
:::

### AI services as tools for other AI services

AI services can also be used as tools for other AI services. This can be useful in many agentic use cases, where one AI service can ask the help of another, more specialized, AI service to perform a specific task. For instance, having defined the following AI services:

```java
    interface RouterAgent {

        @dev.langchain4j.service.UserMessage("""
            Analyze the following user request and categorize it as 'legal', 'medical' or 'technical',
            then forward the request as it is to the corresponding expert provided as a tool.
            Finally return the answer that you received from the expert without any modification.

            The user request is: '{{it}}'.
            """)
        String askToExpert(String request);
    }

    interface MedicalExpert {

        @dev.langchain4j.service.UserMessage("""
            You are a medical expert.
            Analyze the following user request under a medical point of view and provide the best possible answer.
            The user request is {{it}}.
            """)
        @Tool("A medical expert")
        String medicalRequest(String request);
    }

    interface LegalExpert {

        @dev.langchain4j.service.UserMessage("""
            You are a legal expert.
            Analyze the following user request under a legal point of view and provide the best possible answer.
            The user request is {{it}}.
            """)
        @Tool("A legal expert")
        String legalRequest(String request);
    }

    interface TechnicalExpert {

        @dev.langchain4j.service.UserMessage("""
            You are a technical expert.
            Analyze the following user request under a technical point of view and provide the best possible answer.
            The user request is {{it}}.
            """)
        @Tool("A technical expert")
        String technicalRequest(String request);
    }
```

The `RouterAgent` can be configured to use as tools the 3 other AI services, experts in specific fields, routing the user request to one of them.

```java
MedicalExpert medicalExpert = AiServices.builder(MedicalExpert.class)
        .chatModel(model)
        .build();
LegalExpert legalExpert = AiServices.builder(LegalExpert.class)
        .chatModel(model)
        .build();
TechnicalExpert technicalExpert = AiServices.builder(TechnicalExpert.class)
        .chatModel(model)
        .build();

RouterAgent routerAgent = AiServices.builder(RouterAgent.class)
        .chatModel(model)
        .tools(medicalExpert, legalExpert, technicalExpert)
        .build();

routerAgent.askToExpert("I broke my leg what should I do");
```

:::note
Using AI services as tools for other AI services is a powerful feature that enables to build complex agentic systems. However, this approach also comes with a few relevant drawbacks that are important to be aware of:
- This implementation requires the LLM to copy-paste the user request without modifications as a tool call and this could be an error-prone operation.
- The LLM calling the other LLM as a tool has to reprocess its response, as it happens for any other tool invocation, and this could be a wasteful computation in terms of both time and consumed tokens.
- The agent-tool, being a totally separated AI service, has no access to the chat memory of the agent calling it, so it cannot use the chat memory to provide a more informed answer.
:::


### `@Tool`
Any Java method annotated with `@Tool`
and _explicitly_ specified during the build of an AI Service can be executed by the LLM:
```java
interface MathGenius {
    
    String ask(String question);
}

class Calculator {
    
    @Tool
    double add(int a, int b) {
        return a + b;
    }

    @Tool
    double squareRoot(double x) {
        return Math.sqrt(x);
    }
}

MathGenius mathGenius = AiServices.builder(MathGenius.class)
    .chatModel(model)
    .tools(new Calculator())
    .build();

String answer = mathGenius.ask("What is the square root of 475695037565?");

System.out.println(answer); // The square root of 475695037565 is 689706.486532.
```

When the `ask` method is called, 2 interactions with the LLM occur, as described in the earlier section.
In between those interactions, the `squareRoot` method is called automatically.

The `@Tool` annotation has these fields:
- `name`: the tool's name. If this is not provided, the method's name will serve as the tool's name.
- `description`: the tool's description.
- `value`: alias of `description`, convenient for the shorthand form `@Tool("...")`.
  Use one or the other, but not both: setting both causes an `IllegalArgumentException` at AI Service creation time.
- `returnBehavior`: see [this](tools.md#returning-immediately-the-result-of-a-tool-execution-request) for more details
- `requiresApproval`: when `true`, each call of the tool must be approved, for example by the user, before it runs;
see [Tool Approval](tool-approval.md). In Quarkus, verify that the installed extension supports
approval for your tool before relying on it. Older versions can run such tools without approval.
- `hints`: safe claims about what the tool does, as constants of `ToolHint`: `READ_ONLY` (the tool only reads),
`NON_DESTRUCTIVE` (it only adds data) and `CLOSED_WORLD` (it does not reach the outside world).
A [tool call policy](tool-approval.md#approval-by-what-a-tool-does-tool-hints) such as
`ToolCallPolicy.requireApprovalForSideEffects()` uses them to decide which calls run without approval. A tool without
hints is treated as the worst case. This is the other way round from `requiresApproval`: `requiresApproval` marks
the tools that must be approved, and hints mark the tools that are safe. Without such a policy, the hints change
nothing. The hints are not sent to the LLM.
- `metadata`: a valid JSON string that contains LLM-provider-specific tool metadata entries.
By default, it is not sent to the LLM provider, you must explicitly specify which metadata keys should be sent
when creating a `ChatModel`.
Currently, tool metadata is supported only by the `langchain4j-anthropic` module.

Depending on the tool, the LLM might understand it well even without any description
(for example, `add(a, b)` is obvious),
but it is usually better to provide clear and meaningful names and descriptions.
This way, the LLM has more information to decide whether or not to call the given tool, and how to do so.

### Inheritance and tool discovery

When you pass a tool object to an AI Service, LangChain4j discovers `@Tool` methods from the object's class, all of its superclasses (up to, but excluding, `Object`), and `default` and `static` methods from implemented interfaces.

```java
class BaseMathTools {

    @Tool("Calculates the sum of two numbers")
    int sum(int a, int b) {
        return a + b;
    }
}

class AdvancedMathTools extends BaseMathTools {

    @Tool("Calculates the product of two numbers")
    int multiply(int a, int b) {
        return a * b;
    }
}

Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(model)
    .tools(new AdvancedMathTools()) // both "sum" and "multiply" are available
    .build();
```

A subclass can override a `@Tool` method from its parent. In that case, only the subclass version is used — including its `@Tool` annotation:

```java
class ParentTools {

    @Tool("Returns the greeting")
    String greet(String name) {
        return "Hello, " + name;
    }
}

class ChildTools extends ParentTools {

    @Override
    @Tool(name = "greet_formal", description = "Returns a formal greeting")
    String greet(String name) {
        return "Good day, " + name;
    }
}
```

Here the LLM will see a single tool named `greet_formal` with description "Returns a formal greeting".

A method is a tool also when it overrides or implements a `@Tool`-annotated method without repeating the annotation.
This is handy when the tools are declared in an interface and implemented elsewhere:

```java
interface WeatherTools {

    @Tool("Returns the weather in the given city")
    String weather(String city);
}

class OpenMeteoWeatherTools implements WeatherTools {

    @Override
    public String weather(String city) {
        return ...;
    }
}

Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(model)
    .tools(new OpenMeteoWeatherTools()) // "weather" is available, described as declared in the interface
    .build();
```

The LLM sees the `@Tool` annotation of the overridden method, unless the overriding method declares its own.

This is also what makes tools work when the tool object is wrapped in a proxy,
for example a Spring bean to which an `@Aspect`, `@Transactional` or `@Async` has been applied.
Such a proxy is a generated subclass that overrides the tool methods, and Java does not copy method annotations
into overriding methods, so the annotations are looked up on the class being proxied.
Tools are invoked through the proxy, so interceptors and aspects still run.

If a subclass declares a method with the same name as a parent method but with different parameters (an overload, not an override), both methods are discovered. Since tool names must be unique and default to the method name, you must give at least one of them an explicit name:

```java
class ParentTools {

    @Tool(name = "process_text", description = "Processes a text input")
    String process(String input) {
        return input.toUpperCase();
    }
}

class ChildTools extends ParentTools {

    @Tool(name = "process_number", description = "Processes a numeric input")
    int process(int input) {
        return input * 2;
    }
}
```

If both methods resolve to the same tool name, an `IllegalArgumentException` is thrown at AI Service creation time.

### `@P`
Method parameters can optionally be annotated with `@P`.

The `@P` annotation has the following optional fields:

- `name`: name of the parameter as seen by the LLM. If not specified, the actual method parameter name is used.
- `description`: description of the parameter (alias of `value`). Empty by default.
- `value`: description of the parameter (alias of `description`). Empty by default.
- `required`: whether the parameter is required, default is `true`.

#### Parameter Name

The `name` attribute overrides the parameter name that the LLM will see.
Setting `name` is useful in two cases:

1. **Missing `-parameters` javac option.**
   Without the `-parameters` javac option, Java reflection returns generic names such as `arg0`, `arg1`, etc.
   The semantic meaning of the parameter is lost, which may confuse the LLM.
   Setting `name` restores a meaningful name.
   Note that frameworks like Quarkus and Spring enable `-parameters` by default,
   so the actual method parameter names are preserved and you typically do not need to set `name` when using those frameworks.

2. **Custom name for the LLM.**
   When you want the LLM to see a different parameter name than the one the developer uses in the source code
   (for example, to match a specific API contract or to provide a more descriptive name).


#### Parameter Description

`description` and `value` are interchangeable — they both set the parameter's description that the LLM will see.
When only a description is needed, use the shorthand `value` form:
```java
@Tool
void getWeather(@P("The city name") String city) { ... }
```

When both a name and a description are needed, use named attributes:
```java
@Tool
void getWeather(@P(name = "city", description = "The city name") String city) { ... }
```

### `@Description`
The description of classes and fields can be specified using the `@Description` annotation:

```java
@Description("Query to execute")
class Query {

  @Description("Fields to select")
  private List<String> select;

  @Description("Conditions to filter on")
  private List<Condition> where;
}

@Tool
Result executeQuery(Query query) {
  ...
}
```

:::note
Please note that `@Description` placed on an `enum` value has **_no effect_** and **_is not_** included
in the generated JSON schema:
```java
enum Priority {

    @Description("Critical issues such as payment gateway failures or security breaches.") // this is ignored
    CRITICAL,
    
    @Description("High-priority issues like major feature malfunctions or widespread outages.") // this is ignored
    HIGH,
    
    @Description("Low-priority issues such as minor bugs or cosmetic problems.") // this is ignored
    LOW
}
```
:::

### `InvocationParameters`
If you wish to pass extra data into the tool when invoking AI Service, you can do it with
`InvocationParameters`:
```java

interface Assistant {
    String chat(@UserMessage String userMessage, InvocationParameters parameters);
}

class Tools {
    @Tool
    String getWeather(String city, InvocationParameters parameters) {
        String userId = parameters.get("userId");
        UserPreferences preferences = getUserPreferences(userId);
        return weatherService.getWeather(city, preferences.temperatureUnits());
    }
}

InvocationParameters parameters = InvocationParameters.from(Map.of("userId", "12345"));
String response = assistant.chat("What is the weather in London?", parameters);
```

In this case, the LLM is not aware of these parameters;
they are only visible to LangChain4j and user code.

`InvocationParameters` can also be accessed within other AI Service components, such as:
- [`ToolProvider`](tools.md#specifying-tools-dynamically): inside the `ToolProviderRequest`
- [`ToolArgumentsErrorHandler`](tools.md#handling-tool-arguments-errors)
and [`ToolExecutionErrorHandler`](#handling-tool-execution-errors):
inside the `ToolErrorContext`
- [RAG components](rag.md): inside the `Query` -> `Metadata`

Parameters are stored in a mutable, thread safe `Map`.

Data can be passed between AI Service components inside the `InvocationParameters`
(for example, from one tool to another or from a RAG component to a tool)
during a single invocation of the AI Service.

### `InvocationContext`

Similarly to `InvocationParameters`, `@Tool`-annotated methods
can accept `InvocationContext` parameter to get access to the information
about AI Service invocation.

```java
class Tools {
    @Tool
    String getWeather(String city, InvocationContext context) {
        UUID invocationId = context.invocationId();
        String aiServiceInterfaceName = context.interfaceName();
        ...
    }
}
```

In this case, the LLM is not aware of these parameters;
they are only visible to LangChain4j and user code.

If a tool calls another AI Service, the `InvocationContext` of that inner invocation
returns the `invocationId` of the calling invocation from `parentInvocationId()`,
see [Linking nested invocations](observability.md#linking-nested-invocations).

### `@ToolMemoryId`
If your AI Service method has a parameter annotated with `@MemoryId`,
you can also annotate a parameter of a `@Tool` method with `@ToolMemoryId`:

```java
interface Assistant{
    String chat(@UserMessage String userMessage, @MemoryId memoryId);
}

class Tools {
    @Tool
    String addCalendarEvent(CalendarEvent event, @ToolMemoryId memoryId) {
        ...
    }
}

String answer = assistant.chat("Tomorrow I will have a meeting with Klaus at 14:00", "12345");
```

The value provided to the AI Service method will be automatically passed to the `@Tool` method.
This feature is useful if you have multiple users and/or multiple chats/memories per user
and wish to distinguish between them inside the `@Tool` method.

### Executing Tools Concurrently

By default, when the LLM calls **_multiple_** tools at once (also known as parallel tool calling),
the AI Service executes them sequentially. If you want the tools to be executed concurrently,
you can call `executeToolsConcurrently()` or `executeToolsConcurrently(Executor)` when building the AI Service.
If you enable one of these options, the tools will be executed concurrently (with one exception - see below),
using either the default or the specified `Executor`.

#### When using `ChatModel`:
- When the LLM calls multiple tools, they are executed concurrently in separate threads
using the `Executor`.
- When the LLM calls a single tool, it is executed in the same (caller) thread,
the `Executor` is **_not_** used to avoid wasting resources.

#### When using `StreamingChatModel`:
- When the LLM calls multiple tools, they are executed concurrently in separate threads
using the `Executor`.
An eligible tool can start when the model announces the next distinct call through
`StreamingChatResponseHandler.onCompleteToolCall(CompleteToolCall)`.
The last tool call waits for the complete response because the output token limit can still cut it off
(see [Responses Cut Off by the Output Token Limit](#responses-cut-off-by-the-output-token-limit)).
A tool call policy defers all calls until the full response arrives.
A call that would exceed `maxToolCallingRoundTrips` never starts.
The response can add calls that were never announced. If a provider announces only some calls,
use their [zero-based positions in the final list](non-blocking.md#tool-concurrency).
- When the LLM calls a single tool, it is executed in a separate thread using the `Executor`.
It waits for the complete response.
- Tools that start this way still count against `maxToolCallingRoundTrips`. When a response would exceed the
limit, its tool calls do not start, and the AI Service fails once the response is complete.
Every tool call of the last allowed response can start.

If the `Executor` rejects a tool call (it throws a `RejectedExecutionException`, for example because its queue
is full or it has been shut down), the rejected tool call counts as a tool call that failed.
The other tool calls of the same response still run, also the ones that the LLM requested after the rejected one.
The AI Service waits for all of them, fires a `ToolExecutedEvent`
(see [Observability](observability.md)) for each of them and for the rejected one,
and then fails with the `RejectedExecutionException`.
If a tool call that the LLM requested before the rejected one failed with an error that ends the call,
the AI Service fails with that error instead.
With [compensating tool actions](#compensating-tool-actions) enabled,
the tool calls that succeeded, also the ones that ran after the rejected one, are rolled back before the AI Service fails.

### Accessing Executed Tools
If you wish to access tools executed during the invocation of an AI Service,
you can easily do so by wrapping the return type in the `Result` class:
```java
interface Assistant {

    Result<String> chat(String userMessage);
}

Result<String> result = assistant.chat("Cancel my booking 123-456");

String answer = result.content();
List<ToolExecution> toolExecutions = result.toolExecutions();

ToolExecution toolExecution = toolExecutions.get(0);
ToolExecutionRequest request = toolExecution.request();
List<Content> resultContents = toolExecution.resultContents(); // tool execution result as content list (may include images)
String resultText = toolExecution.result(); // tool execution result as text, fails if the result is not a single text
Object resultObject = toolExecution.resultObject(); // actual value returned by the tool
Map<String, Object> attributes = toolExecution.attributes(); // attributes of the tool execution result, see below
```

In streaming mode, you can do so by specifying `onToolExecuted` callback:
```java
interface Assistant {

    TokenStream chat(String message);
}

TokenStream tokenStream = assistant.chat("Cancel my booking");

tokenStream
    .onToolExecuted((ToolExecution toolExecution) -> System.out.println(toolExecution))
    .onPartialResponse(...)
    .onCompleteResponse(...)
    .onError(...)
    .start();
```

### Tool Result Attributes

A tool execution result can carry attributes: a `Map<String, Object>` that is **not** part of the content sent to the LLM.
(Some model integrations read the attributes they document, for example to configure prompt caching.)
Attributes are useful for data that only your application needs, for example the ID of a record
that the tool has created, or a widget that your UI should render.

Attributes can be set by a custom `ToolExecutor`:
```java
ToolExecutor toolExecutor = new ToolExecutor() {

    @Override
    public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
        return ToolExecutionResult.builder()
                .resultText("Sunny, 22 degrees") // sent to the LLM
                .attributes(Map.of("widget", weatherWidget)) // not sent to the LLM
                .build();
    }

    @Override
    public String execute(ToolExecutionRequest request, Object memoryId) {
        return "Sunny, 22 degrees"; // not called by AI Services when executeWithContext is overridden
    }
};
```
For [MCP](mcp.md) tools, they originate from the `_meta` field of the tool call response.
For those, the tool provider needs to be configured with
[`returnToolResultAttributes(true)`](mcp.md#mcp-tool-result-metadata).

Attributes can be read from the `ToolExecution` (see [Accessing Executed Tools](#accessing-executed-tools) above).
They are also propagated into `ToolExecutionResultMessage.attributes()`,
so they are stored in the [`ChatMemory`](chat-memory.md) together with the message.

A [tool output guardrail](tool-guardrails.md#tool-output-guardrails) that rewrites the result of a tool keeps the attributes, and drops the raw `ToolExecution.resultObject()`, which belongs to the original result. `ToolExecution.isResultReplaced()` then returns `true`, which tells a dropped object from a tool that returned `null`.

:::note
If you use a `ChatMemoryStore` that persists messages, they are serialized to JSON.
Make sure that all attribute values can be serialized to JSON and are useful once deserialized:
- A value that cannot be serialized (for example an `InputStream`) will fail the whole store operation.
- Values are deserialized as plain JSON types, so a custom object stored as an attribute
comes back as a `Map` and can no longer be cast to its original type.

Attributes are also stored for every message, so avoid putting large values there
if the conversation is persisted.
:::

### Guarding Tools

[Tool guardrails](tool-guardrails.md) validate or rewrite the arguments of a tool call before the tool runs
(`ToolInputGuardrail`), and the result of a tool before the LLM sees it (`ToolOutputGuardrail`). They protect
against [indirect prompt injection](https://genai.owasp.org/llmrisk/llm01-prompt-injection/) through tool results,
and they apply to `@Tool` methods, programmatic tools, `ToolProvider` tools and [MCP](mcp.md#guarding-mcp-tools)
tools alike:

```java
class WebTools {

    @Tool(name = "fetch_page", description = "Fetches a web page")
    @ToolOutputGuardrails(InjectionOutputGuardrail.class)
    String fetchPage(@P(name = "url", description = "The URL of the page") String url) {
        return "<html>...</html>"; // fetch the page here
    }
}
```

### Approving Tool Calls

[Tool approval](tool-approval.md) lets your application decide, before a tool call runs, whether it may run,
must not run, or must first be approved, for example by the user. Mark a tool with `@Tool(requiresApproval = true)`,
or configure a `ToolCallPolicy`. When a call must be approved, an automatic tool call approver (`ToolCallApprover`), if
the AI Service has one, can approve or reject it first. For the calls left to your application, the AI Service suspends
and returns the calls to approve, and your application resumes it with the answers.

### Specifying Tools Programmatically

When using AI Services, tools can also be specified programmatically.
This approach offers a lot of flexibility, as tools can be loaded
from external sources such as databases and configuration files.

Tool names, descriptions, parameter names, and descriptions
can all be configured using `ToolSpecification`:
```java
ToolSpecification toolSpecification = ToolSpecification.builder()
        .name("get_booking_details")
        .description("Returns booking details")
        .parameters(JsonObjectSchema.builder()
                .properties(Map.of(
                        "bookingNumber", JsonStringSchema.builder()
                                .description("Booking number in B-12345 format")
                                .build()
                ))
                .build())
        .build();
```

For each `ToolSpecification`, one needs to provide a `ToolExecutor` implementation
that will be handling tool execution requests generated by the LLM:
```java
ToolExecutor toolExecutor = (toolExecutionRequest, memoryId) -> {
    Map<String, Object> arguments = fromJson(toolExecutionRequest.arguments());
    String bookingNumber = arguments.get("bookingNumber").toString();
    Booking booking = getBooking(bookingNumber);
    return booking.toString();
};
```

LangChain4j also provides the `DefaultToolExecutor`, which can automatically invoke methods on Java objects and handle
parameter mapping:
```java
class BookingTools {
    String getBookingDetails(String bookingNumber) {
        Booking booking = loadBookingFromDatabase(bookingNumber);
        return booking.toString();
    }
}

BookingTools tools = new BookingTools();
Method method = BookingTools.class.getMethod("getBookingDetails", String.class);
ToolExecutor toolExecutor = new DefaultToolExecutor(tools, method);
```

Once we have one or multiple (`ToolSpecification`, `ToolExecutor`) pairs,
we wrap each pair in an `AiServiceTool` and pass the list to the AI Service:
```java
AiServiceTool tool = AiServiceTool.builder()
        .toolSpecification(toolSpecification)
        .toolExecutor(toolExecutor)
        .build();

List<AiServiceTool> aiServiceTools = List.of(tool);

Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(chatModel)
    .tools(aiServiceTools)
    .build();
```

Declare the list as a `List<AiServiceTool>` before you pass it, as above. Written directly in the call,
`.tools(List.of(tool))` does not compile: the call is ambiguous, because `tools(...)` also accepts a collection of
objects with `@Tool` methods.

To guard a programmatic tool, set its [tool guardrails](tool-guardrails.md#aiservicetool) on the
`AiServiceTool` builder:

```java
AiServiceTool tool = AiServiceTool.builder()
        .toolSpecification(toolSpecification)
        .toolExecutor(toolExecutor)
        .toolOutputGuardrails(new InjectionOutputGuardrail())
        .build();
```

When each call of a programmatic tool must be approved before it runs, for example by the user, mark it with
`requiresApproval(true)` on the `AiServiceTool` builder, the same as `@Tool(requiresApproval = true)` (see
[Tool Approval](tool-approval.md)):

```java
AiServiceTool tool = AiServiceTool.builder()
        .toolSpecification(toolSpecification)
        .toolExecutor(toolExecutor)
        .requiresApproval(true)
        .build();
```

The [hints](tool-approval.md#approval-by-what-a-tool-does-tool-hints) of a programmatic tool, the same as
`@Tool(hints = ...)`, are set with `hints(...)` on the builder, for example `hints(READ_ONLY)`.

When no source is set, the [`ToolSource`](tool-guardrails.md#telling-the-tools-apart-toolsource) of a
programmatic tool depends on its executor. A tool whose executor is a `DefaultToolExecutor` gets
`ToolSource.local(...)`, with the tool method of your class (the `originalMethod()` of the executor). Any other
programmatic tool gets `ToolSource.programmatic()`, the same for all of them, so a global guardrail tells such tools
apart by `toolName()`. When a programmatic tool runs a local method or calls an MCP server, you can set the matching
source (`ToolSource.local(...)` or `ToolSource.mcp(...)`) with `toolSource(...)` on the `AiServiceTool` builder. Your
application can also define a kind of source of its own, for example `record A2aToolSource(String agentUrl) implements
ToolSource {}`, and set it the same way (see
[Telling the tools apart](tool-guardrails.md#telling-the-tools-apart-toolsource)).

#### Configuring Immediate Return for Programmatic Tools

In case you need to specify
[immediate return behavior](tools.md#returning-immediately-the-result-of-a-tool-execution-request)
for a tool, set its `ReturnBehavior` on the `AiServiceTool` builder:

```java
AiServiceTool bookingTool = AiServiceTool.builder()
        .toolSpecification(bookingToolSpec)
        .toolExecutor(bookingExecutor)
        .returnBehavior(IMMEDIATE)
        .build();

AiServiceTool closeTool = AiServiceTool.builder()
        .toolSpecification(closeToolSpec)
        .toolExecutor(closeExecutor)
        .returnBehavior(IMMEDIATE_IF_LAST)
        .build();

AiServiceTool weatherTool = AiServiceTool.builder()
        .toolSpecification(weatherToolSpec)
        .toolExecutor(weatherExecutor)
        // ReturnBehavior.TO_LLM by default
        .build();

List<AiServiceTool> aiServiceTools = List.of(bookingTool, closeTool, weatherTool);

Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(chatModel)
    .tools(aiServiceTools)
    .build();
```

### Specifying Tools Dynamically

A `ToolProvider` supplies tools for each AI Service invocation.
For a `TokenStream`, the provider runs on the thread that calls `start()`, once for each call of `start()`.
For a `Flow.Publisher`, the initial provider lookup runs after preparation for each accepted subscription.
It runs on the subscribing thread when preparation finishes inline. Otherwise it can run on the worker
that completes retrieval, input validation, or a memory operation.
If a provider throws a `CompletionException` with a cause, `TokenStream` delivers the wrapper to
`onError` and the publisher delivers the underlying cause.
The `ToolProvider` accepts a `ToolProviderRequest`
(that contains the `UserMessage`, chat memory ID and [`InvocationParameters`](tools.md#invocationparameters))
and returns a `ToolProviderResult` that contains tools for the current AI Service invocation.

Here is an example of how to add the `get_booking_details` tool only when the user's message contains the word "booking":
```java
ToolProvider toolProvider = (toolProviderRequest) -> {
    if (toolProviderRequest.userMessage().singleText().contains("booking")) {
        ToolSpecification toolSpecification = ToolSpecification.builder()
            .name("get_booking_details")
            .description("Returns booking details")
            .parameters(JsonObjectSchema.builder()
                .addStringProperty("bookingNumber")
                .build())
            .build();
        return ToolProviderResult.builder()
            .add(toolSpecification, toolExecutor)
            .build();
    } else {
        return null;
    }
};

Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(model)
    .toolProvider(toolProvider)
    .build();
```

It is possible to mix statically (both `@Tool`-annotated methods and tools configured programmatically)
and dynamically specified tools in the same AI Service invocation.
In this case all static and dynamic tools are merged together.

#### Approving Calls of Dynamic Tools

To make each call of a dynamic tool wait for approval (see [Tool Approval](tool-approval.md)), wrap it in an
`AiServiceTool` marked with `requiresApproval(true)`, and add it to the `ToolProviderResult`:

```java
ToolProvider toolProvider = (toolProviderRequest) -> {
    AiServiceTool sendEmailTool = AiServiceTool.builder()
            .toolSpecification(sendEmailSpec)
            .toolExecutor(sendEmailExecutor)
            .requiresApproval(true)
            .build();
    return ToolProviderResult.builder()
            .add(sendEmailTool)
            .build();
};

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(model)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .toolProvider(toolProvider)
        .toolCallPolicy(ToolCallPolicy.forEachToolCall((call, request) -> ToolCallPolicyDecision.allow()))
        .build();
```

The AI Service needs everything that tool approval needs, such as a chat memory and a resume method in the
`Assistant` interface (see [Requirements and limitations](tool-approval.md#requirements-and-limitations)).
Since the tools of a tool provider are known only when the AI Service runs, the AI Service is built for tool approval
only when something it has when it is built can require approval: a tool call policy that can require approval, an
automatic tool call approver, or a tool of its own that requires approval. Otherwise, the invocation fails with an
`IllegalConfigurationException` as soon as the tool provider gives a tool that requires approval. The policy above
allows every call, so only the calls of marked tools wait for approval. When you know the names of these tools, you
can name them instead: `ToolCallPolicy.requireApprovalFor("sendEmail")`.

#### Configuring Immediate Return for Dynamic Tools

When building `ToolProviderResult`, you can mark tools for
[immediate return](tools.md#returning-immediately-the-result-of-a-tool-execution-request)
using `ToolProviderResult.builder()`. The `add(ToolSpecification, ToolExecutor, ReturnBehavior)` overload
accepts any of `TO_LLM`, `IMMEDIATE`, or `IMMEDIATE_IF_LAST`:

```java
ToolProvider toolProvider = (toolProviderRequest) -> {
    return ToolProviderResult.builder()
        .add(bookingToolSpec, bookingExecutor, ReturnBehavior.IMMEDIATE)
        .add(closeToolSpec, closeExecutor, ReturnBehavior.IMMEDIATE_IF_LAST)
        .add(weatherToolSpec, weatherExecutor) // ReturnBehavior.TO_LLM by default
        .build();
};
```

### Tool Search

When working with a large number of tools,
sending all tools on every request can significantly increase token usage and reduce model performance.
To address this, LangChain4j provides a tool search mechanism
that allows tools to be discovered dynamically by the LLM itself,
instead of being exposed upfront.

The core idea is simple:
- Initially, the LLM is exposed to one or more special tool-search tools
- The LLM can call these tools to search for relevant tools
- Once relevant tools are found, they are included in subsequent requests to the LLM

This enables scalable, token-efficient, and model-driven tool discovery.

#### How Tool Search Works

A tool search flow typically looks like this:
1. Initial request:
   - The LLM sees only tool-search tools (not the full tool set)
2. Tool search
   - The LLM calls a tool-search tool, describing what kind of tool it needs
   - The tool-search strategy matches the request against available tools
4. Tool exposure
   - Matching tools are added to the next request to the LLM
5. Tool execution
   - The LLM can now call the found tools normally

Previously found tools are accumulated across multiple tool-search calls.
Each time the LLM invokes the tool-search tool,
the newly matched tools are added to the existing set of tools visible to the LLM (they are merged, not replaced).
This means the list of tools visible to the LLM can grow over time.
Found tools remain visible to the LLM until their corresponding `ToolExecutionResultMessage`
is evicted from the `ChatMemory`, and at least until the end of the AI Service invocation.

If `ChatMemory` is not configured, the found tools remain visible to the LLM
only until the end of the AI service invocation.

#### ToolSearchStrategy

Tool search is implemented via the `ToolSearchStrategy` interface:

```java
@Experimental
public interface ToolSearchStrategy {

    List<ToolSpecification> getToolSearchTools(InvocationContext invocationContext);

    ToolSearchResult search(ToolSearchRequest toolSearchRequest);
}
```

A `ToolSearchStrategy` is responsible for:
- Exposing tool-search tools to the LLM
- Executing tool search requests generated by the LLM
- Returning matching tool names, which will then be resolved and exposed

LangChain4j currently provides 3 out-of-the-box implementations:
- `SimpleToolSearchStrategy` – keyword-based matching
- `VectorToolSearchStrategy` – semantic search using embeddings
- `DecisionModelToolSearchStrategy` – a [decision model](decision-models.md#selecting-tools) decides which tools match the search

See Javadoc of these classes for more details.

You can also implement custom strategies.

For AI Services returning a `CompletableFuture` or `Flow.Publisher`, the built-in search tool runs
`ToolSearchStrategy.search` on the configured tool executor or the default executor.
The search occupies that thread until it returns. If you supply an executor, use one that
dispatches work off the model response thread.

#### Configuring Tool Search in AI Services

Tool search is configured at the AI Service level:

```java
Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(chatModel)
    .chatMemory(chatMemory)
    .tools(tools) // tool search works for static tools
    .toolProvider(mcpToolProvider) // tool search works for tools provided dynamically (e.g., MCP)
    .toolSearchStrategy(new SimpleToolSearchStrategy())
    .build();
```

Once configured:
- The LLM no longer sees all tools upfront
- Tool discovery becomes an explicit, model-driven step
- Token usage is reduced, especially with large tool sets

#### When to Use Tool Search

Tool search is especially useful when:
- You have many tools (dozens or hundreds)
- Tools are domain-specific or rarely used
- Tool availability depends on context, user, or permissions
- You want the LLM to reason about which tools it needs, instead of guessing from a long list

If you have only a small number of tools, or all tools are always relevant,
using regular approach may be simpler.

#### Always Visible Tools

When tool search is enabled, tools are normally hidden from the LLM until they are discovered via a tool-search call.
However, in some cases you may want certain tools to always be visible to the LLM.

Typical use cases:
- Core tools that should always be accessible
- Frequently used tools where search overhead is unnecessary
- Utility tools

LangChain4j supports this via the `ALWAYS_VISIBLE` tool search behavior.

##### How It Works

When a tool is marked as `ALWAYS_VISIBLE`:
- It is exposed to the LLM in the very first request
- It does not require discovery via tool search
- It remains visible throughout the AI Service invocation
- It is not included in searchable tool candidates

All other tools continue to follow the normal tool-search flow.

##### Using `@Tool` Annotation

You can mark a tool as always visible via the @Tool annotation:
```java
@Tool(searchBehavior = ALWAYS_VISIBLE)
String getWeather(String city) {
    return weatherService.getWeather(city);
}
```

##### Using `McpToolProvider`

When using MCP tools (via `McpToolProvider`), always-visible tools can be configured via `alwaysVisibleToolNames`:

```java
McpToolProvider.builder()
    .mcpClients(mcpClient)
    .alwaysVisibleToolNames("getWeather")
    .build();
```

##### Using `ToolSpecification`

If you configure tools programmatically, you can mark them as always visible using `metadata`:
```java
ToolSpecification toolSpecification = ToolSpecification.builder()
    .name("getWeather")
    .parameters(JsonObjectSchema.builder()
        .addStringProperty("city")
        .required("city")
        .build())
    .metadata(Map.of(ToolSpecification.METADATA_SEARCH_BEHAVIOR, SearchBehavior.ALWAYS_VISIBLE))
    .build();
```

#### Notes and Limitations

:::note
Tool search relies on the LLM’s ability to understand when and how to search for tools.
The effectiveness of this feature depends heavily on the chosen model.
:::

:::note
Tool search is currently marked as experimental and may evolve in future releases.
:::

:::note
[Tool guardrails](tool-guardrails.md#which-tools-are-guarded) check the calls and the results of the tool search
tool, like those of any other tool. They do not check the specifications of the tools it finds, which are added to the
tools the LLM sees.
:::

### Returning immediately the result of a tool execution request

By default, the result of a tool execution request is sent back to the LLM
that uses this result and further reprocesses it. However, in some circumstances,
the result produced by that tool execution request already represents the expected result
of the AI service invocation. In this case it is possible to configure the tool to
immediately/directly return its result, skipping a wasteful and resource consuming
reprocessing by the LLM. This can be done by configuring the `returnBehavior` field of the
`@Tool` annotation as in the following example:

```java
class CalculatorWithImmediateReturn {
    
    @Tool(returnBehavior = ReturnBehavior.IMMEDIATE)
    double add(int a, int b) {
        return a + b;
    }
}
```

In this way, an `Assistant` service like the following

```java
interface Assistant {
    Result<String> chat(String userMessage);
}
```

configured to use the above `CalculatorWithImmediateReturn` tool

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(model)
        .tools(new CalculatorWithImmediateReturn())
        .build();
```

will return a response directly from the tool invocation. For instance, prompting the assistant with

```java
Result<String> result = assistant.chat("How much is 37 plus 87?");
```

will produce a `Result` with a `Result.content() == null`,
while the actual response of `124` will have to be retrieved from the `result.toolExecutions()`.
Without the immediate return, the LLM would have to reprocess the result of the `add` tool execution request,
thus returning a response like: `The result of adding 37 and 87 is 124.`

If the AI Service has a `ChatMemory`, the tool execution request and its result are stored in it, as for any other
tool, whatever the return type of the AI Service method. No final `AiMessage` is stored, because the LLM is not called
again. The stored result is sent to the LLM on later calls that use the same memory, so it counts towards the tokens
of those calls, and an immediate return does not keep sensitive data away from the LLM.

Output guardrails (`@OutputGuardrails`) do not run on an immediate return, because the LLM has not produced a final answer to check. [Tool guardrails](tool-guardrails.md) do run: the guarded result is what the `Result` holds, and a call that a tool input or output guardrail rejects does not return immediately (the LLM gets the failure message instead).

:::note
A tool choice of `ToolChoice.REQUIRED`, set in the default request parameters of the model or in the
`ChatRequestParameters` of the AI Service method, applies to every request of an AI Service invocation, also to the
requests that follow the tool calls. The LLM is then forced to call a tool again after each tool call, until the
invocation fails because `maxToolCallingRoundTrips` is exceeded. Such an AI Service needs a tool that returns
immediately, which ends the invocation without another request, or a
[`chatRequestTransformer`](ai-services.md#programmatic-chatrequest-rewriting) that sets the tool choice to
`AUTO` once the request has tool results.
:::

#### Non-`Result` AI Service method Return Types

If your AI Service method signatures do not return a `Result` type, then your
chat method calls may or may not succeed when there are immediate tool calls based on the following rules:

* If an AI Service method return type is void, the request will succeed.
* If there are any non-immediate tool calls (a `TO_LLM` tool before a last `IMMEDIATE_IF_LAST` tool), the request will fail with a `IllegalConfigurationException` exception.
* If all tool executions have a null (or void) result and the return type is not a primitive, the request will succeed and the return value will be `null`.
* If there is one and only one non-null tool execution result, and the result can be resolved to the return type, then the request will succeed and return that tool result.
* If there are multiple non-null tool execution results, the request will fail with a `IllegalConfigurationException` exception.
* If there is one tool execution result and it cannot be resolved to the return type, the request will fail with a `IllegalConfigurationException` exception.

These rules are about the tool calls of the LLM response that ended the loop, which is the response the
[immediate-return rule](#immediate-return-rule-with-multiple-tool-calls-in-a-single-response) was applied to. The tool
calls of the earlier LLM responses, whose results were sent to the LLM, do not count: the LLM can look something up
with an ordinary tool, then call an immediate tool whose value the method returns. A `Result` lists the tool
executions of every LLM response.

Whether a request fails under these rules depends on the tools the LLM chose to call in that response, and it is
only known once they ran: a tool that fails makes the LLM process the results instead of returning immediately. The
tools have run by then, and their results are in the `ChatMemory`, so the conversation can go on. If the LLM can call
a tool with `IMMEDIATE_IF_LAST` together with ordinary tools, or several immediate tools that return a value, use
`Result` as the return type, which has no such limits.

The tool execution result in these rules is the Java object that a `@Tool` method returned
(`ToolExecution.resultObject()`), not the text the LLM would see. A programmatic `ToolExecutor` or an MCP tool usually
has no such object, so its result counts as `null`. A
[tool output guardrail](tool-guardrails.md#tool-output-guardrails) that rewrote the result drops the object:
a `String` method then gets the text of the rewritten result, and any other return type fails with an
`IllegalConfigurationException`. Return a `Result` to get the text or contents of such a result.

#### Immediate-return rule with multiple tool calls in a single response

When the LLM returns multiple tool calls in a single response,
the loop returns immediately (without sending the results back to the LLM) only when **both** of the following hold:

1. **No tool errored.** Any error in any tool call forces reprocessing so the LLM can react to the error on the next turn.
2. **Either** every tool in the response is `IMMEDIATE` (no `TO_LLM` tools mixed in) **or** the last tool is `IMMEDIATE_IF_LAST` (see next section).

Examples (tools listed in the order returned by the LLM in a single response;
`(err)` marks a tool whose execution errored):

| Tool calls in the response                     | Outcome            | Why                                                          |
|------------------------------------------------|--------------------|--------------------------------------------------------------|
| `[IMMEDIATE]`                                  | return immediately | only tool is `IMMEDIATE`                                     |
| `[IMMEDIATE, IMMEDIATE]`                       | return immediately | every tool is `IMMEDIATE`/`IMMEDIATE_IF_LAST`                |
| `[IMMEDIATE, TO_LLM]`                          | reprocess          | `TO_LLM` disqualifies the all-immediate rule                 |
| `[IMMEDIATE_IF_LAST]`                          | return immediately | last tool is `IMMEDIATE_IF_LAST`                             |
| `[TO_LLM, IMMEDIATE_IF_LAST]`                  | return immediately | last tool is `IMMEDIATE_IF_LAST`                             |
| `[IMMEDIATE_IF_LAST, TO_LLM]`                  | reprocess          | not last, and `TO_LLM` disqualifies the all-immediate rule   |
| `[IMMEDIATE, IMMEDIATE_IF_LAST]`               | return immediately | last tool is `IMMEDIATE_IF_LAST`                             |
| `[IMMEDIATE_IF_LAST, IMMEDIATE]`               | return immediately | every tool is `IMMEDIATE`/`IMMEDIATE_IF_LAST`                |
| `[TO_LLM, IMMEDIATE_IF_LAST, IMMEDIATE]`       | reprocess          | not last, and `TO_LLM` disqualifies the all-immediate rule   |
| `[IMMEDIATE_IF_LAST(err)]`                     | reprocess          | any error disables immediate return                          |
| `[TO_LLM(err), IMMEDIATE_IF_LAST]`             | reprocess          | any error disables immediate return                          |

See the Javadoc of `ReturnBehavior` for the full immediate-return-vs-reprocess matrix.

#### `IMMEDIATE_IF_LAST` for tools that explicitly close an action sequence

`ReturnBehavior.IMMEDIATE_IF_LAST` is meant for tools the LLM uses to explicitly signal
the end of a multi-step action — for example, an `endExecutionAndGetFinalResult` tool
the LLM appendsafter a sequence of clicks, navigations, etc.

Without `IMMEDIATE_IF_LAST`, the LLM would typically need two turns to close out execution:
one turn that mixes work tools (`TO_LLM`) with the closing tool,
and a second turn where the LLM, after seeing all the results,
calls the closing tool alone. The loop only returns immediately on the second turn.

With `IMMEDIATE_IF_LAST`, the loop returns immediately as soon as the LLM places the tool last
in its response — saving one full LLM round trip per invocation.

```java
class ScreenAutomation {

    @Tool
    String leftMouseClick(int x, int y) { /* ... */ }

    @Tool
    String typeText(String text) { /* ... */ }

    @Tool(returnBehavior = ReturnBehavior.IMMEDIATE_IF_LAST)
    String endExecutionAndGetFinalResult(String summary) { return summary; }
}
```

For an LLM response of `[leftMouseClick, typeText, endExecutionAndGetFinalResult]`,
the loop returns immediately after executing all three tools.
If the LLM puts the closing tool anywhere other than last
(e.g. `[endExecutionAndGetFinalResult, leftMouseClick]`),
the loop continues and sends all results back to the LLM.

`IMMEDIATE_IF_LAST` also counts toward the all-immediate rule of `IMMEDIATE`:
a response made up only of `IMMEDIATE` and/or `IMMEDIATE_IF_LAST` tools returns immediately
regardless of which one is last (still subject to the no-errors rule).

Like `IMMEDIATE`, `IMMEDIATE_IF_LAST` is only allowed on AI services with a `Result<T>` return type.

### Error Handling

:::note
The defaults below apply to the synchronous and `TokenStream` modes. The asynchronous and reactive modes
already behave the way the defaults are planned to behave: a tool *execution* error fails the invocation
unless the exception says what the LLM may be told, and a tool *argument-parse* error is sent to the LLM
instead of failing the invocation. A handler you configure explicitly is used by every mode.
See [Non-blocking and Reactive](non-blocking.md#tool-errors).
:::

#### Ready-Made Handlers

Both handler interfaces come with ready-made implementations for the most common cases,
so for those you do not have to write a handler yourself:

| Handler | What happens when a tool fails |
|---------|--------------------------------|
| `ToolArgumentsErrorHandler.sendExceptionMessageToLlm()` | The message of the error is sent to the LLM, so that it can correct the arguments and try again. The AI Service invocation continues. ⚠️ See the warning below. |
| `ToolArgumentsErrorHandler.failInvocation()` | The error is rethrown: the AI Service invocation fails, and nothing from the error is sent to the LLM (the tool call gets a generic result in the `ChatMemory`, see [When a Tool Error Ends the Call](#when-a-tool-error-ends-the-call)). |
| `ToolExecutionErrorHandler.sendExceptionMessageToLlm()` | The message of the exception thrown by the tool is sent to the LLM (or the text from `messageForLlm()`, if the exception implements `ToolErrorVisibleToLlm`), so that it can react to it. The AI Service invocation continues. ⚠️ See the warning below. |
| `ToolExecutionErrorHandler.failInvocationUnlessVisibleToLlm()` | Only exceptions implementing `ToolErrorVisibleToLlm` are shown to the LLM, using the text they provide. Every other exception fails the AI Service invocation. See [Deciding per exception what the LLM sees](#deciding-per-exception-what-the-llm-sees). |
| `ToolExecutionErrorHandler.sendGenericMessageToLlmUnlessVisibleToLlm(String)` | Exceptions implementing `ToolErrorVisibleToLlm` are shown to the LLM, using the text they provide. For every other exception, the given generic message is sent to the LLM, and the exception is logged at WARN level. The AI Service invocation continues. |
| `ToolExecutionErrorHandler.failInvocation()` | The exception is rethrown: the AI Service invocation fails, and nothing from the exception is sent to the LLM (the tool call gets a generic result in the `ChatMemory`, see [When a Tool Error Ends the Call](#when-a-tool-error-ends-the-call)). |

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .tools(tools)
        .toolArgumentsErrorHandler(ToolArgumentsErrorHandler.sendExceptionMessageToLlm())
        .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
        .build();
```

For anything else - sanitizing the error before the LLM sees it, or deciding based on the type of the error -
write the handler yourself, as described in the sections below.

:::warning Sending exception messages to the LLM can expose sensitive data
The message of an exception is usually written for developers, not for the LLM: it can contain internal
application details such as file paths, SQL, credentials embedded in error strings, responses of downstream
services or personal data. Everything sent to the LLM reaches the LLM provider, is stored in the chat memory
and can end up in the answer the user reads, in logs and in observability pipelines.

Use `sendExceptionMessageToLlm()` only when you know that the exception messages of all your tools are
written with that in mind. Otherwise send a generic or sanitized description of the failure to the LLM,
and keep the details in your logs.
:::

:::note
When an AI Service is configured with tools, but the error handlers are not configured explicitly,
LangChain4j logs a warning once per JVM. Configuring the handlers explicitly (with any of the options
on this page) removes that warning and makes your application immune to the planned change of the defaults.
The warning can also be turned off by setting the log level of the
`dev.langchain4j.service.ToolErrorHandlingNotice` logger to `OFF`.
:::

##### Configuring the handlers in Quarkus

The examples on this page use `AiServices.builder(...)`. In Quarkus, an AI Service is declared with
`@RegisterAiService`, and the handlers are configured with static methods on the interface:

```java
@RegisterAiService
public interface Assistant {

    String chat(String userMessage);

    @HandleToolExecutionError
    static ToolErrorHandlerResult onToolError(Throwable error, ToolErrorContext context) {
        return ToolExecutionErrorHandler.failInvocationUnlessVisibleToLlm().handle(error, context);
    }
}
```

For the whole application, declare a class implementing `ToolExecutionErrorHandler` and annotate it with
`@DefaultToolExecutionErrorHandler` (the qualifier goes on a type, not on a producer method).

Note that Quarkus builds its AI Services itself, so the warning described above is not logged there.
Quarkus also uses a default tool execution error handler of its own, which sends the message of the exception
to the LLM and does not look at `ToolErrorVisibleToLlm`. To have that interface honored, configure
`failInvocationUnlessVisibleToLlm()` or `sendExceptionMessageToLlm()` explicitly, as shown above.

##### Configuring the handlers in Spring Boot

With the Spring Boot starter, an AI Service is declared with `@AiService`, and the handlers are declared as beans:

```java
@Configuration
class ToolErrorHandlingConfig {

    @Bean
    ToolExecutionErrorHandler toolExecutionErrorHandler() {
        return ToolExecutionErrorHandler.failInvocationUnlessVisibleToLlm();
    }

    @Bean
    ToolArgumentsErrorHandler toolArgumentsErrorHandler() {
        return ToolArgumentsErrorHandler.sendExceptionMessageToLlm();
    }
}
```

In the default (automatic) wiring mode, these beans are used by every `@AiService`.
In the explicit wiring mode, each AI Service names the beans it uses:

```java
@AiService(
        wiringMode = EXPLICIT,
        chatModel = "openAiChatModel",
        tools = "bookingTools",
        toolExecutionErrorHandler = "toolExecutionErrorHandler",
        toolArgumentsErrorHandler = "toolArgumentsErrorHandler")
interface Assistant {

    String chat(String userMessage);
}
```

See [Spring Boot Integration](spring-boot-integration.md#explicit-component-wiring) for more details
on the wiring modes.


#### Handling Tool Name Errors

It may happen that an LLM hallucinates on tools invocation,
or in other words that it asks to use a tool with a name that doesn't exist.
In this case by default LangChain4j will throw an exception reporting the problem,
but it is possible to configure a different behavior providing the AI service
with a strategy to be used in this situation.

This strategy is an implementation of a `Function<ToolExecutionRequest, ToolExecutionResultMessage>` defining which `ToolExecutionResultMessage` should be produced as the result for a `ToolExecutionRequest` containing the request to invoke a tool that is not available. For instance, it could be possible to configure the AI service with a strategy that returns to the LLM a response that hopefully will push it to retry a different tool invocation, knowing that the formerly required tool doesn't exist, as in the following example:

```java
AssistantHallucinatedTool assistant = AiServices.builder(AssistantHallucinatedTool.class)
        .chatModel(chatModel)
        .tools(new HelloWorld())
        .hallucinatedToolNameStrategy(toolExecutionRequest -> ToolExecutionResultMessage.from(
                toolExecutionRequest, "Error: there is no tool called " + toolExecutionRequest.name()))
        .build();
```

#### Handling Tool Arguments Errors

By default, when something is wrong with tool arguments (e.g., the LLM generates an invalid JSON
or omits a required parameter), the AI Service will not be able to execute the tool, so it will
fail with an exception.

:::caution Recommended: feed argument errors back to the LLM
The current default (throw) is rarely what you want.
Argument errors usually come from the LLM, and LLMs can typically self-correct when given a clear
error message. Configure a `ToolArgumentsErrorHandler` that returns the error text so the LLM can
retry with corrected arguments.

We are planning to change the default to this behaviour in an upcoming release. If this planned
change would affect your use case, please [open an issue](https://github.com/langchain4j/langchain4j/issues)
so we can hear your feedback before it lands.
:::

You can customize this behaviour by configuring a `ToolArgumentsErrorHandler` on the AI Service:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .tools(tools)
        .toolArgumentsErrorHandler((error, errorContext) -> ...)
        .build();
```

Currently, there are two ways to handle errors inside the `ToolArgumentsErrorHandler`:

- Return a text message (e.g., an error description) that will be sent back to the LLM,
  allowing it to respond appropriately (for example, by correcting the error and retrying).
- Throw an exception: this will stop the AI service flow.

**Recommended (let the LLM retry):**

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .tools(tools)
        .toolArgumentsErrorHandler(ToolArgumentsErrorHandler.sendExceptionMessageToLlm())
        .build();
```

**Strict (stop the flow on any argument error):**

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .tools(tools)
        .toolArgumentsErrorHandler(ToolArgumentsErrorHandler.failInvocation())
        .build();
```

If you want the AI Service to fail with an exception of your own type, throw it from the handler:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .tools(tools)
        .toolArgumentsErrorHandler((error, errorContext) -> { throw MyCustomException(error); })
        .build();

try {
    assistant.chat(...);
} catch (MyCustomException e) {
    // handle e
}
```

##### Accessing raw exception

When a tool throws an exception that wraps another (e.g. `ToolGuardrailException` wrapping `SecurityException`),
LangChain4j extracts the inner cause via `getCause()` and passes it as the `error` argument.
Use `errorContext.rawError()` to access the outer exception as originally thrown — useful when the
wrapper type (not the cause) determines how the error should be handled.

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .tools(tools)
        .toolArgumentsErrorHandler((error, errorContext) -> {
            if (errorContext.rawError() instanceof MyCriticalException) {
                throw (MyCriticalException) errorContext.rawError();
            }
            return ToolErrorHandlerResult.text(error.getMessage());
        })
        .build();
```

#### Handling Tool Execution Errors

By default, when a method annotated with `@Tool` throws an `Exception`,
the message of the `Exception` (`e.getMessage()`) will be sent to the LLM as the result of tool's execution.
This allows the LLM to correct its mistake and retry, if it considers it necessary.

:::warning Recommended: do not send raw exception messages to the LLM in production
The current default sends the raw exception message back to the LLM. In production this can leak
internal application data: stack traces, file paths, credentials embedded in error strings,
downstream API responses, PII from error messages, etc.
Once fed to the LLM, this content can flow into responses, chat history, observability pipelines,
and the LLM provider's logs.

Configure a `ToolExecutionErrorHandler` that returns either a generic message or a curated/sanitized
description of the failure, and rely on your own logs and observability events for the underlying detail.
Note that once you configure a handler, LangChain4j stops logging tool failures for you - that log exists
only to warn you about the default behaviour.

We are planning to change the default in an upcoming release, to
[`failInvocationUnlessVisibleToLlm()`](#deciding-per-exception-what-the-llm-sees): the AI Service invocation fails,
unless the exception itself says what the LLM may be told. If this planned change would affect your use
case, please [open an issue](https://github.com/langchain4j/langchain4j/issues) so we can hear your
feedback before it lands.
:::

You can customize this behaviour by configuring a `ToolExecutionErrorHandler` on the AI Service.

**Recommended (let each exception decide, see [below](#deciding-per-exception-what-the-llm-sees)):**

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .tools(tools)
        .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocationUnlessVisibleToLlm())
        .build();
```

**Strict (stop the call, and the LLM never sees the exception):**

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .tools(tools)
        .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
        .build();
```

**Let the LLM react to the failure, but without exposing the exception message:**

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .tools(tools)
        .toolExecutionErrorHandler((error, errorContext) -> ToolErrorHandlerResult.text("Tool execution failed."))
        .build();
```

**Current default (send the message of the exception to the LLM) - ⚠️ see the warning above about exposing sensitive data:**

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .tools(tools)
        .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm())
        .build();
```

As with the `ToolArgumentsErrorHandler`, there are two ways to handle errors in `ToolExecutionErrorHandler`:
return a text message or throw an exception. You can use `errorContext.rawError()` to inspect
the raw error before cause-unwrapping when deciding how to handle it.

##### Deciding per exception what the LLM sees

Sending every exception to the LLM is risky, and failing on every exception takes away the LLM's
ability to recover from failures it could work around. Usually you want something in between:
the LLM should learn that there is no order with the ID it invented, but it should not learn
that your database is called `ORDERS_V2` and rejected the query.

To express that, let your exception implement `ToolErrorVisibleToLlm` and write, in
`messageForLlm()`, exactly what the LLM should be told:

```java
public class OrderNotFoundException extends RuntimeException implements ToolErrorVisibleToLlm {

    private final String orderId;

    public OrderNotFoundException(String orderId) {
        super("Order " + orderId + " not found");
        this.orderId = orderId;
    }

    @Override
    public String messageForLlm() {
        return "There is no order with ID " + orderId + ". Ask the user to check the order number.";
    }
}
```

If you do not want to declare an exception class, throw a ready-made one instead.
Log the original error yourself if you need it: it is kept as the cause, but it is not sent to the LLM.

```java
@Tool("Returns the status of an order")
String orderStatus(String orderId) {
    try {
        return orderService.status(orderId);
    } catch (SQLException e) {
        // the LLM is told only what it needs to know; the cause is not sent to it
        log.warn("Could not read the order database", e);
        throw ToolErrorVisibleToLlm.from("The order database is temporarily unavailable.", e);
    }
}
```

Then configure the handler that honors it:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .tools(tools)
        .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocationUnlessVisibleToLlm())
        .build();
```

Now `OrderNotFoundException` reaches the LLM as "There is no order with ID ...", while a
`NullPointerException` or a failing database connection fails the AI Service invocation,
so you find out about it instead of the LLM quietly apologizing to your user.

The tools that LangChain4j provides, such as [skills](skills.md), tool search and
[MCP](mcp.md) tools, report the errors the LLM can do something about (for example, a missing
argument or an unknown skill name) with `LlmVisibleToolExecutionException`, which implements
`ToolErrorVisibleToLlm`, so the LLM keeps seeing them with this handler too.

For exceptions you cannot change - typically those thrown by a library - write the handler yourself and
decide there what the LLM is told:

```java
.toolExecutionErrorHandler((error, errorContext) -> {
    if (error instanceof EntityNotFoundException) {
        return ToolErrorHandlerResult.text("That record does not exist.");
    }
    throw new RuntimeException(error);
})
```

:::warning
Do not pass the message of a library exception to the LLM unchanged: it is written for developers and may
contain internal details, exactly like the message of your own exceptions.
:::

:::note
`failInvocationUnlessVisibleToLlm()` is the behavior we are planning to make the default in an upcoming
release. Configuring it explicitly today means the change will not affect your application.
:::

#### When a Tool Error Ends the Call

A tool error ends the AI Service call when its error handler rethrows it: with `failInvocation()`, and also by default,
for argument errors in the synchronous and `TokenStream` modes, and for execution errors (unless the exception
implements `ToolErrorVisibleToLlm`) in the `CompletableFuture` and `Flow.Publisher` modes
(see [Tool errors](non-blocking.md#tool-errors)). The call also ends when the LLM calls a tool that does not
exist and the strategy set with `hallucinatedToolNameStrategy(...)` throws, which it does by default
(see [Handling Tool Name Errors](#handling-tool-name-errors)), when the executor set with
`.executeToolsConcurrently(executor)` rejects a tool call, and when a tool guardrail fails the call with `fatal(..)`
(see [Fatal failures](tool-guardrails.md#fatal-failures)).

In these cases, the tool calls the LLM asked for do not get their usual results. Most LLM providers reject a
conversation in which a tool call has no result, so before the error reaches your code, LangChain4j saves a result
for every tool call of that LLM response in the `ChatMemory`:
- a tool that ran keeps its result, including an error message that its error handler chose to send to the LLM
  (or a message saying that it was rolled back, when [compensation](#compensating-tool-actions) is enabled);
- a call that a [tool call policy or approver](tool-approval.md) denied or rejected keeps the result it got
  for that;
- each tool that failed, or that a tool guardrail stopped with `fatal(..)`, gets a message like
  _"Tool 'chargeCard' failed, so the request was stopped"_.
  The error itself is not included, so nothing from the exception reaches the LLM;
- a call to a tool that does not exist gets a message like
  _"Tool 'multiply' does not exist, so the request was stopped"_;
- a tool that did not run because another tool failed first gets a message like
  _"Tool 'sendReceipt' was not executed because tool 'chargeCard' failed"_
  (or _"... because tool 'multiply' does not exist"_).

This way, the next call in the same conversation sends a valid history. A tool that "failed" may still have run
before it failed, for example when a tool output guardrail stops it with `fatal(..)`, so the LLM cannot tell from
that message whether the tool had any effect.
When the call ends before the LLM response is stored in the `ChatMemory` (for example when a
[tool call policy](tool-approval.md) fails while it decides about the calls), neither that response nor any
result is stored.
If saving these results fails, the error from the `ChatMemory` is added as a suppressed exception to the tool error,
and some or all of these tool calls are left without a result, so the LLM provider can reject the next call in that
conversation.

If a `TokenStream` tool fails and a framework-supplied response executor rejects the task that would handle
its result, `onError` receives the tool failure. Its `getSuppressed()` array includes the rejection.

#### Responses Cut Off by the Output Token Limit

If the response of the LLM is cut off by the output token limit (finish reason `LENGTH`) while it requests tool calls,
the arguments of those calls can be missing or incomplete, and calls the LLM meant to make can be missing.
The AI Service does not execute the tool calls of such a response.
It fails with a `ResponseTruncatedException` instead, and the tool calls are not added to the chat memory.
The exception carries the cut-off response, which you get with `chatResponse()`.
To avoid it, give the chat model a higher output token limit (for example, `maxOutputTokens`).

In the reactive mode, and in the `TokenStream` mode with `executeToolsConcurrently()`, tools start
while the response is still streaming, before the finish reason is known.
The AI Service holds back the latest tool call until the LLM completes the next one or the response is complete,
so a tool call that was cut off is never executed.
But tool calls that the LLM completed before the response was cut off can already have run.
In this case, the message of the exception says so, and the AI Service waits for these tools to end before it fails.
If [compensation on tool errors](#compensating-tool-actions) is enabled, the AI Service also rolls back
the ones that succeeded and declare a compensating action, with the reason `RESPONSE_TRUNCATED`.
The tools of the earlier tool-calling rounds are kept.
If one of these tools failed, the rollback works as for any other tool error.

### Compensating Tool Actions

When an AI Service uses multiple tools to accomplish a task, a failure in one tool
can leave the system in an inconsistent state — some tools have already executed
successfully while others have not. For example, in a bank transfer the LLM might
credit the recipient's account first and then fail to withdraw from the sender's
account due to insufficient funds, leaving the recipient with extra money.

To handle this, you can enable **compensation on tool errors**. When enabled,
if a tool call fails or the call to the AI Service is cancelled, all the tool calls of that AI Service call
that succeeded and declare a compensating action are automatically undone in reverse order.
Tools that ran for a response that was cut off by the output token limit are undone too
(see [Responses Cut Off by the Output Token Limit](#responses-cut-off-by-the-output-token-limit)).

#### Declaring Compensating Actions with `@CompensateFor`

Use the `@CompensateFor` annotation on a method to declare it as the compensating
action for a `@Tool`. The `value` must match the name of the tool as exposed to the LLM —
its `@Tool(name = ...)` attribute when set, otherwise the `@Tool` method name (used as the
tool name by default).
The compensating method must either have the same parameter types as the tool,
or accept a single `ToolExecution` parameter.

**Option 1: Same parameter types** — the compensating method receives the same
arguments that were passed to the original tool:

```java
class BankAccountService {

    @Tool("credits money to a bank account")
    void credit(String name, double amount) {
        accounts.merge(name, amount, Double::sum);
    }

    @CompensateFor("credit")
    void uncredit(String name, double amount) {
        accounts.merge(name, -amount, Double::sum);
    }

    @Tool("withdraws money from a bank account")
    void withdraw(String name, double amount) {
        if (accounts.getOrDefault(name, 0.0) < amount) {
            throw new RuntimeException("Insufficient funds");
        }
        accounts.merge(name, -amount, Double::sum);
    }

    @CompensateFor("withdraw")
    void unwithdraw(String name, double amount) {
        accounts.merge(name, amount, Double::sum);
    }
}
```

**Option 2: `ToolExecution` parameter** — the compensating method receives the full
`ToolExecution`, giving access to both the original arguments and the tool's
**return value**. This is useful when undoing an action requires information
produced by the original execution (e.g. a transaction ID):

```java
class BankAccountService {

    @Tool("credits money to a bank account")
    String credit(String name, double amount) {
        accounts.merge(name, amount, Double::sum);
        return createTransactionRecord(name, amount); // e.g. "TX-42"
    }

    @CompensateFor("credit")
    void uncredit(ToolExecution toolExecution) {
        String transactionId = toolExecution.result(); // "TX-42"
        reverseTransaction(transactionId);
    }
}
```

A compensating method usually returns `void`. It can also return the result of an asynchronous action:
a `CompletableFuture`, a `CompletionStage`, or another asynchronous type that AI Services support
for `@Tool` methods through an adapter (for example a Reactor `Mono`, with the `langchain4j-reactor` module).
The rollback then waits until that result completes before it runs the next compensating action,
and a result that completes with an error counts as a failed compensating action (see the notes below).

After a tool error, compensation starts on the thread processing the round, which can be the thread
that finishes the last tool call. Compensation after a tool error does not restore the context captured by
`ExecutorProvider.captureContext()`. Cancellation cleanup runs separately, as described below.
For a `CompletableFuture` or `Flow.Publisher`, a compensating action that performs blocking I/O should
use its own executor and return a `CompletableFuture`. For a plain value or a `TokenStream`, the thread
performing the rollback waits for each action to finish.

The executor that starts cancellation cleanup restores the context captured by
[`ExecutorProvider.captureContext()`](non-blocking.md#controlling-the-executor-and-propagating-context).
An action that continues on another thread, such as the thread completing the previous action's
future, only has the context available on that thread.

#### Compensating Actions of Programmatically Defined Tools

`@CompensateFor` applies to `@Tool`-annotated methods. A tool that is configured with a `ToolSpecification` and a
`ToolExecutor` gets its compensating action from its `AiServiceTool`: set a `ToolCompensatingAction` that undoes an
execution of the tool, and register the tool with `tools(List<AiServiceTool>)`:

```java
class CreditToolExecutor implements ToolExecutor {

    @Override
    public String execute(ToolExecutionRequest request, Object memoryId) {
        return credit(request.arguments()); // application method returning a transaction id, e.g. "TX-42"
    }
}

AiServiceTool creditTool = AiServiceTool.builder()
        .toolSpecification(creditToolSpecification)
        .toolExecutor(new CreditToolExecutor())
        .compensatingAction(ToolCompensatingAction.from(toolExecution -> {
            String transactionId = toolExecution.result(); // "TX-42"
            reverseTransaction(transactionId); // application method
        }))
        .build();

// a List<AiServiceTool> variable: tools(List.of(creditTool)) does not compile, as it matches two tools(...) methods
List<AiServiceTool> tools = List.of(creditTool);

Bank bank = AiServices.builder(Bank.class)
        .chatModel(chatModel)
        .tools(tools)
        .compensateOnToolErrors(true)
        .build();
```

The action gets the `ToolExecution` to undo, with the request the tool was executed with, the result of the tool and
the `InvocationContext` of the call to the AI Service (`toolExecution.invocationContext()`).

`ToolCompensatingAction.from(...)` runs the code on the thread of the rollback and blocks it until the code returns,
like a `void` `@CompensateFor` method. If the code throws, the compensating action fails (see the notes below).
The action is done when the code returns, so the code must not start asynchronous work: the rollback would not wait
for it. LangChain4j does not move the action to another thread: after a tool error the thread of the rollback is the
thread that processes the round, and after a cancellation it is a thread of the tool executor, as described above for
`@CompensateFor` methods. So an action that does blocking I/O in the `CompletableFuture` and `Flow.Publisher` modes
should implement `ToolCompensatingAction` directly and return a `CompletableFuture`.
The rollback waits until that future completes before it runs the next compensating action.
A failed future, a thrown exception and a `null` future all count as a failed compensating action:

```java
.compensatingAction(toolExecution -> bankClient.reverseTransactionAsync(toolExecution.result())) // a CompletableFuture<Void>
```

The rollback has no timeout. If a compensating action can hang, for example on a remote call, give it its own timeout
(for example with `CompletableFuture.orTimeout(...)`).
Compensating actions of different calls to the AI Service can run at the same time, so an action must be thread-safe.

A registered `@CompensateFor` method takes precedence over a programmatic action on an `AiServiceTool`.
When a framework supplies prepared tools to the loop, the registered method still wins if the current
context has an executor for that name, even if the framework omitted the descriptor or supplied another
action. The annotation does not replace the descriptor required for policy checks. Without an executor,
a successful unknown-tool response does not register the original tool's undo method.

A tool registered with `tools(Map<ToolSpecification, ToolExecutor>)` has no compensating action, so it is never undone.
A `ToolProvider` can return `AiServiceTool`s with a compensating action in its `ToolProviderResult`.
This also works for MCP tools (see [MCP](mcp.md)). For example, this tool provider takes the tools of an
`McpToolProvider` and sets a compensating action on the tool that creates a ticket:

```java
McpToolProvider mcpToolProvider = McpToolProvider.builder()
        .mcpClients(mcpClient)
        .build();

ToolProvider toolProvider = request -> {
    ToolProviderResult.Builder result = ToolProviderResult.builder();
    for (AiServiceTool tool : mcpToolProvider.provideTools(request).aiServiceTools()) {
        if (tool.name().equals("create_ticket")) {
            tool = tool.toBuilder()
                    .compensatingAction(ToolCompensatingAction.from(toolExecution -> {
                        String ticketId = toolExecution.result(); // the result of "create_ticket"
                        deleteTicket(ticketId); // application method
                    }))
                    .build();
        }
        result.add(tool);
    }
    return result.build();
};

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .toolProvider(toolProvider)
        .compensateOnToolErrors(true)
        .build();
```

Everything else in this section applies to these compensating actions as it does to `@CompensateFor` methods.

#### Enabling Compensation

Call `.compensateOnToolErrors(true)` when building the AI Service:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(model)
        .tools(new BankAccountService())
        .compensateOnToolErrors(true)
        .build();
```

With this configuration, if the LLM calls `credit("Dmytro", 100)` and then
`withdraw("Mario", 100)` which fails, the framework will automatically call
`uncredit("Dmytro", 100)` to undo the credit. When the error of `withdraw` is sent to the LLM
(the default when the AI Service method returns a plain value or a `TokenStream`, see below),
the AI Service does not throw an exception: the framework sends informative result messages back to the LLM
for each tool:
rolled-back tools get a message like _"Tool 'credit' was executed successfully but
was rolled back because tool 'withdraw' failed"_, and the failed tool gets its
normal error message. This keeps the `ChatMemory` consistent and lets the LLM
decide what to do next — retry, inform the user, or take a different approach.

Whether a tool error is sent to the LLM or ends the call is decided by the error handlers
(see [Error Handling](#error-handling)), and their defaults depend on the return type of the AI Service method:
- for a plain value and `TokenStream`, an error thrown by a tool is sent to the LLM,
  and an error in the tool arguments ends the call;
- for `CompletableFuture` and `Flow.Publisher`, an error in the tool arguments is sent to the LLM,
  and an error thrown by a tool ends the call, unless the exception implements `ToolErrorVisibleToLlm`
  (see [Tool errors](non-blocking.md#tool-errors)).

So in the example above, the error of `withdraw` is sent to the LLM when the method returns a plain value
or a `TokenStream`, and it ends the call when the method returns a `CompletableFuture` or a `Flow.Publisher`.
When a tool error ends the call, every successful tool call that has a compensating action is undone first,
and then the AI Service fails with the tool error. Before it fails, a result for every tool call of that LLM
response is saved in the `ChatMemory` (see [When a Tool Error Ends the Call](#when-a-tool-error-ends-the-call)).
The same happens when the LLM calls a tool that does not exist, which ends the call by default
(see [Handling Tool Name Errors](#handling-tool-name-errors)), when the executor set with
`.executeToolsConcurrently(executor)` rejects a tool call, and when a tool guardrail fails the call with `fatal(..)`
(see [Compensation and tool guardrails](#compensation-and-tool-guardrails)).

:::tip
To let the LLM correct wrong tool arguments instead of ending the call, configure
`.toolArgumentsErrorHandler(ToolArgumentsErrorHandler.sendExceptionMessageToLlm())`
(see the warning in [Error Handling](#error-handling) about what this sends to the LLM).
:::

The rollback also happens when you cancel the call: when you cancel the returned `CompletableFuture`,
cancel the subscription to the `Flow.Publisher`, or call `cancel()` on the `TokenStream` or on the
`StreamingHandle` that a `TokenStream` callback receives in its context, for example in
`onPartialResponseWithContext`
(see [Streaming Cancellation](ai-services.md#streaming-cancellation)).
Stopping the final answer while it streams can also trigger rollback. Running tools finish first.
Cleanup then attempts to undo successful compensable calls and can finish after cancellation returns.
Calls still queued for execution and later calls in a sequential round do not start.
If cancellation occurs during input validation, the tool does not run, even though a callback or
guardrail may already have run.
Cancellation cleanup uses the tool executor. A `TokenStream` that a framework gave its own response executor
uses that executor instead. If the selected executor rejects the work or runs it inline, LangChain4j hands
it to the default executor. Use executors that signal rejection. Silently discarding a task can prevent
cleanup from running.

For tool calls already in chat memory, cancellation cleanup saves the results even when compensation
is disabled. When compensation is enabled, cleanup saves the results before rollback. A policy denial,
an approver rejection or an unknown-tool result keeps its text. If a tool ran but cancellation interrupted
asynchronous output validation, the stored result and compensation event explain the interruption without
revealing the unvalidated output. Only the compensating action receives the raw output.

If a write fails during cancellation, cleanup checks whether the AI message reached memory and
saves only its missing results. A rolling window can discard earlier messages, even when the store
returns copies, as long as the retained history uniquely identifies the current turn and its reply.
Cleanup first looks for the original message objects and verifies the reply. If the store returns
copies, an identical turn at a later position than the original cannot be the target. If two
positions could both match after eviction, cleanup leaves both turns unchanged. A store that replaces
the entire turn with an identical copy at the same position can make the replacement indistinguishable
from the original.
If eviction or ambiguity prevents identifying the canceled turn,
cleanup logs a warning and leaves memory unchanged. Enabled compensation still runs. If a later
turn is already in memory, cleanup inserts those results in the canceled turn by writing the whole
conversation back to the memory. Avoid concurrent writes to the same memory during cleanup, since that write can
overwrite a message added after cleanup read the conversation.

If you cancel a `TokenStream` during output validation, it drops the answer. A guardrail reprompt
has its own list of compensating actions. If the reprompt has already finished and its answer is
being validated, cancellation can leave that reprompt's tool effects in place.
Once `onCompleteResponse` receives the answer, cancellation has no effect.
If the rollback fails, the error is logged at WARN level (see also the notes below).
To find out when a tool call has been rolled back,
listen for the `ToolCompensatedEvent` (see [Observability](observability.md)):
its `compensationError()` returns the error of the compensating action when the rollback failed, and `null` otherwise.
For example, to find out about tool calls that could not be undone:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(model)
        .tools(new BankAccountService())
        .compensateOnToolErrors(true)
        .registerListener((ToolCompensatedEventListener) event -> {
            if (event.compensationError() != null) {
                // the tool call event.request() could not be undone: its effects may still be in place
            }
        })
        .build();
```

Without `.compensateOnToolErrors(true)`, nothing is rolled back, even if the tools have `@CompensateFor` methods or
compensating actions on their `AiServiceTool`s: tool errors are handled by the error handlers as usual, and a
cancellation only stops the call. (In `langchain4j-agentic`,
[cross-agent compensation](agents.md#cross-agent-compensation) can still undo the tools of an agent.)

A `beforeToolExecution` or `afterToolExecution` callback that throws fails the invocation like a tool that throws, in
every mode of the AI Service. When `afterToolExecution` throws, its tool has already run, so that call ended as a
failure: its `ToolExecutedEvent` is an error with the message of the callback's exception, and the tool is rolled back
together with the other compensable tools that ran.

#### Compensation and tool guardrails

[Tool guardrails](tool-guardrails.md) follow the same rule as tool errors: **an error result that the LLM
sees means a failed step**, whatever produced it.

- A tool **input** guardrail that rejects a call (`failure(..)`) is a failed step. The rejected tool never ran, so
  it is not rolled back, but the other compensable tools are.
- A tool **output** guardrail that turns a successful result into an error result (`failure(..)`, or a rewrite
  with `isError == true`) is a failed step too. The tool did run, so it is rolled back **together with** the
  other compensable tools, with its original result (the one before the guardrail).
- A rewrite that keeps `isError == false`, such as `successWith(String)`, sanitizes the result **without** any
  rollback.
- A **fatal** rejection (`fatal(..)`) ends the call like a tool error that ends the call: the compensable tools are
  undone first, with the rules above, and then the AI Service fails with the guardrail's exception.

A failure rolls back every compensable tool of the **whole invocation**, not only the ones of the current
tool-calling round, and, with [cross-agent compensation](agents.md#cross-agent-compensation), also the
compensable tools that other agents ran earlier. The LLM sees the message of the guardrail verbatim for the rejected
tool (after an input rewrite, with the note about the changed arguments in front of it), and the usual rolled-back
text for the others. The events carry the `CompensationReason` constants
`TOOL_INPUT_GUARDRAIL_FAILED` and `TOOL_OUTPUT_GUARDRAIL_FAILED`. A guardrail on a read-only tool that only wants to
sanitize should use `successWith(..)`, which does not roll back. The table of all the cases is in
[Tool Guardrails](tool-guardrails.md#compensation).

#### Validation

When `.compensateOnToolErrors(true)` is enabled, each `@CompensateFor` is validated:
- The referenced tool must exist (by name) on the same object.
- The compensating method must have exactly the same parameter types as the tool,
  or accept a single `ToolExecution` parameter.

If either check fails, an `IllegalConfigurationException` is thrown immediately,
so misconfigurations are caught at startup rather than at runtime.
If `.compensateOnToolErrors(true)` is not enabled, `@CompensateFor` annotations
are silently ignored and no validation is performed.

#### Notes and Limitations

:::note
Only a tool error or a cancellation starts the rollback. If the call fails for another reason after a tool call
has succeeded (for example, the call to the LLM fails, or `maxToolCallingRoundTrips` is exceeded),
nothing is undone.
:::

:::note
Compensation is best-effort: if a compensating action itself fails (it throws an exception, or its asynchronous
result completes with an error), the failure is logged at WARN level and the remaining compensating actions continue
to execute.
The result of that tool call in the `ChatMemory` then says that the rollback failed and that the effects of the
tool call may still be in place, so the LLM does not tell the user that it was undone.
When a tool error ends the call, the exception of the compensating action is also added as a suppressed exception
to the tool error that the AI Service fails with.
The `ToolCompensatedEvent` of that tool call returns the exception from `compensationError()`.
:::

:::note
`@CompensateFor` methods are not exposed to the LLM — they are internal compensation
infrastructure and do not appear in tool specifications.
:::

:::note
Compensating actions always run sequentially in reverse order, even when tool
execution is configured to run in parallel via `.executeToolsConcurrently()`.
:::

:::note
`@CompensateFor` methods can be inherited from superclasses, consistent with how
`@Tool` methods are discovered.
:::

:::note
`@CompensateFor` only works with `@Tool`-annotated methods. A programmatically or
dynamically defined tool (e.g. a tool registered via `ToolSpecification`) has a compensating action
when its `AiServiceTool` has one
(see [Compensating Actions of Programmatically Defined Tools](#compensating-actions-of-programmatically-defined-tools)).
This also applies to MCP tools provided as `AiServiceTool`s.
:::

:::note
Compensating tool actions are currently marked as experimental and may evolve
in future releases.
:::

## Model Context Protocol (MCP)

You can also import [tools from MCP server](https://modelcontextprotocol.io/docs/concepts/tools).
More information on this can be found [here](mcp.md#creating-an-mcp-tool-provider).

:::note
In the asynchronous and reactive AI Service modes, tools behave differently: they always run on an `Executor`
and therefore **execute concurrently by default** (pass a single-threaded `Executor` to
`executeToolsConcurrently(Executor)` to serialize them), a tool **execution** error fails the invocation while a
tool **argument-parse** error is sent back to the LLM, and a hand-written `ToolExecutor` should implement
`executeAsync(...)` or it will fail loudly rather than block a thread.
See [Non-blocking and Reactive](non-blocking.md).
:::

## Related Tutorials

- [Great guide on Tools](https://www.youtube.com/watch?v=cjI_6Siry-s)
  by [Tales from the jar side (Ken Kousen)](https://www.youtube.com/@talesfromthejarside)

## Examples

- [Example with Tools](https://github.com/langchain4j/langchain4j-examples/blob/main/other-examples/src/main/java/ServiceWithToolsExample.java)
- [Example with dynamic Tools](https://github.com/langchain4j/langchain4j-examples/blob/main/other-examples/src/main/java/ServiceWithDynamicToolsExample.java)
@
