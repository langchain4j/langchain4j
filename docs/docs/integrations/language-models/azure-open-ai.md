---
sidebar_position: 3
---

# Azure OpenAI

:::note

This is the documentation for the `Azure OpenAI` integration, that uses the Azure SDK from Microsoft, and works best if you are using the Microsoft Java stack, including advanced Azure authentication mechanisms.

LangChain4j provides 3 different integrations with OpenAI for using chat models, and this is #3 :

- [OpenAI](/integrations/language-models/open-ai) uses a custom Java implementation of the OpenAI REST API, that works best with Quarkus (as it uses the Quarkus REST client) and Spring (as it uses Spring's RestClient).
- [OpenAI Official SDK](/integrations/language-models/open-ai-official) uses the official OpenAI Java SDK.
- [Azure OpenAI](/integrations/language-models/azure-open-ai) uses the Azure SDK from Microsoft, and works best if you are using the Microsoft Java stack, including advanced Azure authentication mechanisms.

:::

Azure OpenAI provides language models from OpenAI (`gpt-6-luna`, `gpt-6-sol`, etc.) hosted on Azure, using the [Azure OpenAI Java SDK](https://learn.microsoft.com/en-us/java/api/overview/azure/ai-openai-readme).

## Azure OpenAI Documentation

- [Azure OpenAI Documentation](https://learn.microsoft.com/en-us/azure/ai-services/openai/)

## Maven Dependencies

### Plain Java

The `langchain4j-azure-open-ai` library is available on Maven Central.

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-azure-open-ai</artifactId>
    <version>1.25.0</version>
</dependency>
```

### Spring Boot

A Spring Boot starter is available to configure the `langchain4j-azure-open-ai` library more easily.

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-azure-open-ai-spring-boot4-starter</artifactId>
    <version>1.25.0-beta35</version>
</dependency>
```

:::note
This starter requires **Spring Boot 4**. On **Spring Boot 3**, use `langchain4j-azure-open-ai-spring-boot-starter` instead.
See [Spring Boot Integration](/tutorials/spring-boot-integration#supported-versions) for details.
:::

:::note
Before using any of the Azure OpenAI models, you need to [deploy](https://learn.microsoft.com/en-us/azure/ai-services/openai/how-to/create-resource?pivots=web-portal) them.
:::

## Creating `AzureOpenAiChatModel` with an API Key

### Plain Java

```java
ChatModel model = AzureOpenAiChatModel.builder()
        .endpoint(System.getenv("AZURE_OPENAI_URL"))
        .apiKey(System.getenv("AZURE_OPENAI_KEY"))
        .deploymentName("gpt-6-luna")
        ...
        .build();
```

This will create an instance of `AzureOpenAiChatModel` with the specified endpoint, API key and deployment name.
Other parameters can be customized by providing values in the builder.

### Spring Boot

Add to the `application.properties`:
```properties
langchain4j.azure-open-ai.chat-model.endpoint=${AZURE_OPENAI_URL}
langchain4j.azure-open-ai.chat-model.service-version=...
langchain4j.azure-open-ai.chat-model.api-key=${AZURE_OPENAI_KEY}
langchain4j.azure-open-ai.chat-model.non-azure-api-key=${OPENAI_API_KEY}
langchain4j.azure-open-ai.chat-model.deployment-name=gpt-6-luna
langchain4j.azure-open-ai.chat-model.max-completion-tokens=...
langchain4j.azure-open-ai.chat-model.max-tokens=...
langchain4j.azure-open-ai.chat-model.temperature=...
langchain4j.azure-open-ai.chat-model.top-p=
langchain4j.azure-open-ai.chat-model.logit-bias=...
langchain4j.azure-open-ai.chat-model.user=
langchain4j.azure-open-ai.chat-model.stop=...
langchain4j.azure-open-ai.chat-model.presence-penalty=...
langchain4j.azure-open-ai.chat-model.frequency-penalty=...
langchain4j.azure-open-ai.chat-model.seed=...
langchain4j.azure-open-ai.chat-model.strict-json-schema=...
langchain4j.azure-open-ai.chat-model.timeout=...
langchain4j.azure-open-ai.chat-model.max-retries=...
langchain4j.azure-open-ai.chat-model.log-requests-and-responses=...
langchain4j.azure-open-ai.chat-model.user-agent-suffix=
langchain4j.azure-open-ai.chat-model.custom-headers=...
langchain4j.azure-open-ai.chat-model.reasoningEffort=...
```
See the description of some of the parameters above [here](https://learn.microsoft.com/en-us/azure/ai-services/openai/reference#completions).

This configuration will create an `AzureOpenAiChatModel` bean (with default model parameters),
which can be either used by an [AI Service](/tutorials/spring-boot-integration/#spring-boot-starter-for-declarative-ai-services)
or autowired where needed, for example:

```java
@RestController
class ChatModelController {

    ChatModel chatModel;

    ChatModelController(ChatModel chatModel) {
        this.chatModel = chatModel;
    }

    @GetMapping("/model")
    public String model(@RequestParam(value = "message", defaultValue = "Hello") String message) {
        return chatModel.chat(message);
    }
}
```

## Creating `AzureOpenAiChatModel` with Azure Credentials

API key can have a few security issues (can be committed, can be passed around, etc.).
If you want to improve security, it is recommended to use Azure Credentials instead.
For that, it is necessary to add the `azure-identity` dependency to the project.

```xml
<dependency>
    <groupId>com.azure</groupId>
    <artifactId>azure-identity</artifactId>
    <scope>compile</scope>
</dependency>
```

Then, you can create an `AzureOpenAiChatModel` using the [DefaultAzureCredentialBuilder](https://learn.microsoft.com/en-us/java/api/com.azure.identity.defaultazurecredentialbuilder?view=azure-java-stable) API:  

```java
ChatModel model = AzureOpenAiChatModel.builder()
        .deploymentName("gpt-6-luna")
        .endpoint(System.getenv("AZURE_OPENAI_URL"))
        .tokenCredential(new DefaultAzureCredentialBuilder().build())
        .build();
```

:::note
Notice that you need to deploy your model using Managed Identities. Check the [Azure CLI deployment script](https://github.com/langchain4j/langchain4j-examples/blob/main/azure-open-ai-examples/src/main/script/deploy-azure-openai-security.sh) for more information.
:::

## Tools

Tools, also known as "Function Calling", is supported an allows the model to call methods within your Java code, including parallel tools calling.
"Function Calling" is described in the OpenAI documentation [here](https://platform.openai.com/docs/guides/function-calling).

:::note
There is a complete tutorial on how to use "Function Calling" in LangChain4j [here](/tutorials/tools/).
:::

Functions can be specified using the `ToolSpecification` class, or more easily using the `@Tool` annotation, like in the following example:

```java
class StockPriceService {

    private Logger log = Logger.getLogger(StockPriceService.class.getName());

    @Tool("Get the stock price of a company by its ticker")
    public double getStockPrice(@P("Company ticker") String ticker) {
        log.info("Getting stock price for " + ticker);
        if (Objects.equals(ticker, "MSFT")) {
            return 400.0;
        } else {
            return 0.0;
        }
    }
}
```

Then, you can use the `StockPriceService` in an AI `Assistant` like this:

```java

interface Assistant {
    String chat(String userMessage);
}

public class Demo {
    String functionCalling(Model model) {
        String question = "Is the current Microsoft stock higher than $450?";
        StockPriceService stockPriceService = new StockPriceService();

        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(stockPriceService)
                .build();

        String answer = assistant.chat(question);

        model.addAttribute("answer", answer);
        return "demo";
    }
}
```

## Structured Outputs

Structured Outputs ensure that a model's responses adhere to a JSON schema.

:::note
The documentation for using Structured Outputs in LangChain4j is available [here](/tutorials/structured-outputs), and in the section below you will find Azure OpenAI-specific information.
:::

The model needs to be configured with the `strictJsonSchema` parameter set to `true` in order to force the adherence to a JSON Schema:

```java
ChatModel model = AzureOpenAiChatModel.builder()
        .endpoint(System.getenv("AZURE_OPENAI_URL"))
        .apiKey(System.getenv("AZURE_OPENAI_KEY"))
        .deploymentName("gpt-6-luna")
        .strictJsonSchema(true)
        .supportedCapabilities(Set.of(RESPONSE_FORMAT_JSON_SCHEMA))
        .build();
```

:::note
If `strictJsonSchema` is set to `false` and you provide a JSON Schema, the model will still try to generate a response that adheres to the schema, but it will not fail if the response does not adhere to the schema. One reason to do this is for better performance.
:::

You can then use this model either with the high level `Assistant` API or the low level `ChatModel` API, as detailed below.
When using it with the high level `Assistant` API, configure `supportedCapabilities(Set.of(RESPONSE_FORMAT_JSON_SCHEMA))` to enable structured outputs with a JSON schema.

### Using the high level `Assistant` API

Like for Tools in the previous section, Structured Output can be automatically used with an AI `Assistant`:

```java

interface PersonAssistant {
    Person extractPerson(String message);
}

class Person {
    private final String name;
    private final List<String> favouriteColors;

    public Person(String name, List<String> favouriteColors) {
        this.name = name;
        this.favouriteColors = favouriteColors;
    }

    public String getName() {
        return name;
    }

    public List<String> getFavouriteColors() {
        return favouriteColors;
    }
}
```

This `Assistant` will make sure that the response adheres to a JSON schema corresponding in the `Person` class, like in the following example:

```java
String question = "Julien likes the colors blue, white and red";

PersonAssistant assistant = AiServices.builder(PersonAssistant.class)
                .chatModel(chatModel)
                .build();

Person person = assistant.extractPerson(question);
```

### Using the low level `ChatModel` API

This is a similar process to the high level API, but this time the JSON schema needs to be configured manually, as well as mapping the JSON response to a Java object.

Once the model is configured, the JSON Schema has to be specified in the `ChatRequest` object for each request.
The model will then generate a response that adheres to the schema, like in this example:

```java
ChatRequest chatRequest = ChatRequest.builder()
    .messages(UserMessage.from("Julien likes the colors blue, white and red"))
    .responseFormat(ResponseFormat.builder()
        .type(JSON)
        .jsonSchema(JsonSchema.builder()
            .name("Person")
            .rootElement(JsonObjectSchema.builder()
                .addStringProperty("name")
                .addProperty("favouriteColors", JsonArraySchema.builder()
                    .items(new JsonStringSchema())
                    .build())
                .required("name", "favouriteColors")
                .build())
            .build())
        .build())
    .build();

String answer = chatModel.chat(chatRequest).aiMessage().text();
```

In this example, the `answer` will be:
```json
{
  "name": "Julien",
  "favouriteColors": ["blue", "white", "red"]
}
```

This JSON response will then typically be deserialized into a Java object, using a library like Jackson.

## Creating `AzureOpenAiStreamingChatModel` to stream results

This implementation is similar to the `AzureOpenAiChatModel` above, but it streams the response token by token.

### Plain Java
```java
StreamingChatModel model = AzureOpenAiStreamingChatModel.builder()
        .endpoint(System.getenv("AZURE_OPENAI_URL"))
        .apiKey(System.getenv("AZURE_OPENAI_KEY"))
        .deploymentName("gpt-6-luna")
        ...
        .build();
```

### Spring Boot
Add to the `application.properties`:
```properties
langchain4j.azure-open-ai.streaming-chat-model.endpoint=${AZURE_OPENAI_URL}
langchain4j.azure-open-ai.streaming-chat-model.service-version=...
langchain4j.azure-open-ai.streaming-chat-model.api-key=${AZURE_OPENAI_KEY}
langchain4j.azure-open-ai.streaming-chat-model.deployment-name=gpt-6-luna
langchain4j.azure-open-ai.streaming-chat-model.max-completion-tokens=...
langchain4j.azure-open-ai.streaming-chat-model.max-tokens=...
langchain4j.azure-open-ai.streaming-chat-model.temperature=...
langchain4j.azure-open-ai.streaming-chat-model.top-p=...
langchain4j.azure-open-ai.streaming-chat-model.logit-bias=...
langchain4j.azure-open-ai.streaming-chat-model.user=...
langchain4j.azure-open-ai.streaming-chat-model.stop=...
langchain4j.azure-open-ai.streaming-chat-model.presence-penalty=...
langchain4j.azure-open-ai.streaming-chat-model.frequency-penalty=...
langchain4j.azure-open-ai.streaming-chat-model.seed=...
langchain4j.azure-open-ai.streaming-chat-model.timeout=...
langchain4j.azure-open-ai.streaming-chat-model.max-retries=...
langchain4j.azure-open-ai.streaming-chat-model.log-requests-and-responses=...
langchain4j.azure-open-ai.streaming-chat-model.user-agent-suffix=...
langchain4j.azure-open-ai.streaming-chat-model.customHeaders=...
langchain4j.azure-open-ai.streaming-chat-model.reasoningEffort=...
```


## Azure OpenAI Responses API

:::note
This feature is experimental and may change in future releases.
:::

Azure OpenAI also supports the [Responses API](https://learn.microsoft.com/azure/ai-foundry/openai/how-to/responses),
an alternative to the Chat Completions API. LangChain4j provides `AzureOpenAiResponsesChatModel` and
`AzureOpenAiResponsesStreamingChatModel` for it.

These models are built on top of the OpenAI Responses API integration (see
[OpenAI Responses API](/integrations/language-models/open-ai#openai-responses-api)),
so most of the features described there (request parameters, server tools, reasoning, response metadata)
work the same way. They use the Azure OpenAI v1 API
(`https://{resource}.openai.azure.com/openai/v1/responses`), which does not require a service version.

The mandatory parameters are `endpoint`, `deploymentName` and either `apiKey` or `tokenCredential`.

### Creating `AzureOpenAiResponsesChatModel`

```java
ChatModel model = AzureOpenAiResponsesChatModel.builder()
        .endpoint(System.getenv("AZURE_OPENAI_ENDPOINT"))
        .apiKey(System.getenv("AZURE_OPENAI_KEY"))
        .deploymentName("gpt-6-luna")
        .build();

String answer = model.chat("What is the capital of Germany?");
```

### Creating `AzureOpenAiResponsesStreamingChatModel`

```java
StreamingChatModel model = AzureOpenAiResponsesStreamingChatModel.builder()
        .endpoint(System.getenv("AZURE_OPENAI_ENDPOINT"))
        .apiKey(System.getenv("AZURE_OPENAI_KEY"))
        .deploymentName("gpt-6-luna")
        .build();

model.chat("Tell me a joke", new StreamingChatResponseHandler() {

    @Override
    public void onPartialResponse(String partialResponse) {
        System.out.print(partialResponse);
    }

    @Override
    public void onCompleteResponse(ChatResponse completeResponse) {
        System.out.println("
Done");
    }

    @Override
    public void onError(Throwable error) {
        error.printStackTrace();
    }
});
```

### Authentication with Microsoft Entra ID

Instead of an API key, you can use Azure credentials. This requires the `azure-identity` dependency
(see [above](#creating-azureopenaichatmodel-with-azure-credentials)):

```java
ChatModel model = AzureOpenAiResponsesChatModel.builder()
        .endpoint(System.getenv("AZURE_OPENAI_ENDPOINT"))
        .deploymentName("gpt-5-mini")
        .tokenCredential(new DefaultAzureCredentialBuilder().build())
        .build();
```

### Request parameters

Responses API-specific parameters such as `previousResponseId`, `maxToolCalls`, `parallelToolCalls`,
`topLogprobs`, `truncation`, `include`, `serviceTier`, `safetyIdentifier`, `promptCacheKey`,
`promptCacheRetention`, `reasoningEffort`, `reasoningSummary`, `textVerbosity`, `store`, `strictTools`
and `strictJsonSchema` can be set directly on the builder
(`AzureOpenAiResponsesStreamingChatModel` also supports `streamIncludeObfuscation`).
Built-in tools can be configured through `serverTools`, see
[Configuring built-in / server tools](/integrations/language-models/open-ai#configuring-built-in--server-tools)
(available built-in tools depend on what Azure OpenAI supports for your deployment).

They can also be passed per request using `OpenAiResponsesChatRequestParameters`,
which overrides the defaults of the model:

```java
ChatRequest chatRequest = ChatRequest.builder()
        .messages(UserMessage.from("Hello"))
        .parameters(OpenAiResponsesChatRequestParameters.builder()
                .reasoningEffort("low")
                .store(true)
                .build())
        .build();

ChatResponse response = model.chat(chatRequest);
```

### Thinking / Reasoning

For reasoning models, set `reasoningEffort` and `reasoningSummary` to control and expose the model's reasoning:

```java
ChatModel model = AzureOpenAiResponsesChatModel.builder()
        .endpoint(System.getenv("AZURE_OPENAI_ENDPOINT"))
        .apiKey(System.getenv("AZURE_OPENAI_KEY"))
        .deploymentName("gpt-5-mini")
        .reasoningEffort("low")
        .reasoningSummary("auto")
        .build();

ChatResponse response = model.chat(UserMessage.from("What is the capital of Germany?"));
response.aiMessage().thinking(); // reasoning summary text
```

To keep the reasoning context between turns (for example between tool calls) when `store` is `false`,
add `"reasoning.encrypted_content"` to `include`. See
[Encrypted Reasoning](/integrations/language-models/open-ai#encrypted-reasoning-keeping-reasoning-in-context).

:::note
Reasoning tokens count towards `maxOutputTokens`. With a small limit, a reasoning model can spend
all the tokens on reasoning and return no text (with `FinishReason.LENGTH`).
:::

### Response metadata

`chatResponse.metadata()` returns an `OpenAiResponsesChatResponseMetadata` (and `tokenUsage()` returns an
`OpenAiTokenUsage`), see [OpenAiResponsesChatResponseMetadata](/integrations/language-models/open-ai#openairesponseschatresponsemetadata).

### Other settings

`timeout`, `maxRetries` (non-streaming model only), `logRequests`, `logResponses`, `logRequestsAndResponses`,
`customHeaders`, `userAgentSuffix`, `httpClientBuilder`, `listeners` and `defaultRequestParameters`
are available on the builders as well.

## Audio Transcription

Azure OpenAI now supports audio transcription, enabling you to convert spoken language from audio files into text using state-of-the-art models hosted on Azure.

### Maven Dependency

The audio transcription feature is included in the main `langchain4j-azure-open-ai` package:

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-azure-open-ai</artifactId>
    <version>1.25.0</version>
</dependency>
```

### Plain Java Usage

You can transcribe audio files with the `AzureOpenAiAudioTranscriptionModel`:

```java
import dev.langchain4j.data.audio.Audio;
import dev.langchain4j.model.audio.AudioTranscriptionRequest;
import dev.langchain4j.model.audio.AudioTranscriptionResponse;
import java.io.File;
import java.nio.file.Files;

AzureOpenAiAudioTranscriptionModel model = AzureOpenAiAudioTranscriptionModel.builder()
    .endpoint(System.getenv("AZURE_OPENAI_URL"))
    .apiKey(System.getenv("AZURE_OPENAI_KEY"))
    .deploymentName("your-audio-model-deployment-name") // e.g., "whisper"
    .build();

// Read audio file as binary data
File audioFile = new File("path/to/audio-file.wav");
byte[] audioData = Files.readAllBytes(audioFile.toPath());

// Create Audio object with binary data
Audio audio = Audio.builder()
    .binaryData(audioData)
    .build();

// Create transcription request
AudioTranscriptionRequest request = AudioTranscriptionRequest.builder()
    .audio(audio)
    .prompt("This is an audio file containing ...") // optional
    .language("en") // optional
    .temperature(0.0) // optional
    .build();

// Transcribe audio
AudioTranscriptionResponse response = model.transcribe(request);
String transcript = response.text();
System.out.println(transcript);
```

### Notes

- **Deployment**: You must deploy an audio transcription model (such as Whisper) in your Azure OpenAI resource. See the [Azure OpenAI documentation](https://learn.microsoft.com/en-us/azure/ai-services/openai/) for details.
- **Supported Formats**: Common audio formats such as WAV, MP3, and FLAC are supported.
- **Quotas and Pricing**: Audio transcription consumes resources from your Azure subscription. Review the applicable quotas and pricing in your Azure portal.


## Examples

- [Azure OpenAI Examples](https://github.com/langchain4j/langchain4j-examples/tree/main/azure-open-ai-examples/src/main/java)
- [AzureOpenAiSecurityExamples](https://github.com/langchain4j/langchain4j-examples/blob/main/azure-open-ai-examples/src/main/java/AzureOpenAiSecurityExamples.java) with its [Azure CLI deployment script](https://github.com/langchain4j/langchain4j-examples/blob/main/azure-open-ai-examples/src/main/script/deploy-azure-openai-security.sh)
