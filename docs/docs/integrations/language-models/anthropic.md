---
sidebar_position: 2
description: "Use Anthropic Claude models in Java with LangChain4j: chat and streaming, tools and server tools, thinking, prompt caching, PDF input, batches, Quarkus and Spring Boot."
---

# Anthropic

- [Anthropic Documentation](https://docs.anthropic.com/en/home)
- [Anthropic API Reference](https://docs.anthropic.com/en/api/overview)

## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-anthropic</artifactId>
    <version>1.25.0</version>
</dependency>
```

## AnthropicChatModel

```java
AnthropicChatModel model = AnthropicChatModel.builder()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .modelName(CLAUDE_3_5_SONNET_20240620)
    .build();
String answer = model.chat("Say 'Hello World'");
System.out.println(answer);
```

### Customizing AnthropicChatModel
```java
AnthropicChatModel model = AnthropicChatModel.builder()
    .httpClientBuilder(...)
    .baseUrl(...)
    .apiKey(...)
    .version(...)
    .beta(...)
    .modelName(...)
    .temperature(...)
    .topP(...)
    .topK(...)
    .maxTokens(...)
    .stopSequences(...)
    .toolSpecifications(...)
    .toolChoice(...)
    .toolChoiceName(...)
    .disableParallelToolUse(...)
    .serverTools(...)
    .returnServerToolResults(...)
    .toolMetadataKeysToSend(...)
    .cacheSystemMessages(...)
    .cacheTools(...)
    .cacheAutomatically(...)
    .cacheTtl(...)
    .returnCacheDiagnostics(...)
    .thinkingType(...)
    .thinkingBudgetTokens(...)
    .thinkingDisplay(...)
    .returnThinking(...)
    .sendThinking(...)
    .midConversationSystemMessages(...)
    .timeout(...)
    .maxRetries(...)
    .logRequests(...)
    .logResponses(...)
    .listeners(...)
    // You can also specify default chat request parameters using ChatRequestParameters or AnthropicChatRequestParameters
    .defaultRequestParameters(...)
    .userId(...)
    .customParameters(...)
    .build();
```
See the description of some of the parameters above [here](https://docs.anthropic.com/en/api/messages).

### Per-Request Parameters

The Anthropic-specific options shown above (`cacheSystemMessages`, `cacheTools`, `cacheAutomatically`,
`cacheTtl`, `returnCacheDiagnostics`,
`thinkingType`, `thinkingBudgetTokens`, `sendThinking`, `returnThinking`, `midConversationSystemMessages`,
`toolChoiceName`, `disableParallelToolUse` and `userId`), as well as `previousMessageId` (request-only, see
[Cache Diagnostics](#cache-diagnostics)),
can also be set per request via `AnthropicChatRequestParameters`, overriding the values configured on the model
builder. This lets a single shared model instance vary these options from one call to the next — for example,
enabling prompt caching for a long-running agent loop while skipping it for a cheap one-shot completion, without
building a second model:

```java
AnthropicChatModel model = AnthropicChatModel.builder()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .modelName(CLAUDE_3_5_SONNET_20240620)
    .build();

AnthropicChatRequestParameters parameters = AnthropicChatRequestParameters.builder()
    .cacheSystemMessages(true)
    .cacheTools(true)
    .build();

ChatRequest chatRequest = ChatRequest.builder()
    .messages(systemMessage, userMessage)
    .parameters(parameters)
    .build();

ChatResponse chatResponse = model.chat(chatRequest);
```

Any parameter not set on the request falls back to the value configured on the model builder.

## AnthropicStreamingChatModel
```java
AnthropicStreamingChatModel model = AnthropicStreamingChatModel.builder()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .modelName(CLAUDE_3_5_SONNET_20240620)
    .build();

model.chat("Say 'Hello World'", new StreamingChatResponseHandler() {

    @Override
    public void onPartialResponse(String partialResponse) {
        // this method is called when a new partial response is available. It can consist of one or more tokens.
    }

    @Override
    public void onCompleteResponse(ChatResponse completeResponse) {
        // this method is called when the model has completed responding
    }

    @Override
    public void onError(Throwable error) {
        // this method is called when an error occurs
    }
});
```

### Customizing AnthropicStreamingChatModel

Identical to the `AnthropicChatModel`, see above.

## Batch API

The [Message Batches API](https://docs.anthropic.com/en/api/creating-message-batches) processes many chat requests
asynchronously at 50% of the standard per-token price. `AnthropicBatchChatModel` implements the core `BatchChatModel`
interface (`submit`, `retrieve`, `cancel`, `list`). Each request is submitted with the same parameters an
`AnthropicChatModel` call would use.

```java
AnthropicBatchChatModel model = AnthropicBatchChatModel.builder()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .modelName("claude-sonnet-4-6")
    .maxTokens(1024)
    .build();

// Submit a batch of requests
BatchResponse<ChatResponse> submitted = model.submit(new BatchRequest<>(List.of(
    ChatRequest.builder().messages(UserMessage.from("What is the capital of France?")).build(),
    ChatRequest.builder().messages(UserMessage.from("What is the capital of Germany?")).build())));

String batchId = submitted.batchId();

// Poll until the batch reaches a terminal state (typically well under an hour)
BatchResponse<ChatResponse> batch = model.retrieve(batchId);
while (!batch.state().isTerminal()) {
    TimeUnit.SECONDS.sleep(30); // throws InterruptedException
    batch = model.retrieve(batchId);
}

// Read the per-request results, in submission order
for (BatchItemResult<ChatResponse> result : batch.results()) {
    if (result.isSuccess()) {
        System.out.println(result.response().aiMessage().text());
    } else {
        System.out.println("Failed: " + result.error().message());
    }
}
```

Use `model.list(...)` to page through recent batches and `model.cancel(batchId)` to cancel one that is still processing.
A batch that you cancel also finishes in the `ended` state on Anthropic's side, and is reported as `BatchState.CANCELLED`;
it may still contain results for the requests that completed before the cancellation took effect.

Anthropic-specific options such as thinking or prompt caching are configured through `defaultRequestParameters(...)`,
exactly as for `AnthropicChatModel`, and can be overridden per request:

```java
AnthropicBatchChatModel model = AnthropicBatchChatModel.builder()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .modelName("claude-sonnet-4-6")
    .maxTokens(4096)
    .defaultRequestParameters(AnthropicChatRequestParameters.builder()
        .thinkingType("enabled")
        .thinkingBudgetTokens(2000)
        .cacheSystemMessages(true)
        .cacheTtl("1h") // batches can take longer than the default 5-minute cache TTL
        .build())
    .returnThinking(true) // store the returned thinking in AiMessage.thinking()
    .build();
```

## Tools

Anthropic supports [tools](/tutorials/tools) in both streaming and non-streaming mode.

Anthropic documentation on tools can be found [here](https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/overview).


## Tool Choice

Anthropic's [tool choice](https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/implement-tool-use#forcing-tool-use)
feature is available for both streaming and non-streaming interactions:

- `toolChoice(ToolChoice.REQUIRED)` forces the model to call one of the available tools instead of answering with text.
- `toolChoiceName("get_weather")` forces the model to call one specific tool. It can be used on its own,
  and when `toolChoice(ToolChoice)` is set as well, the named tool takes precedence over it.

## Parallel Tool Use

By default, Anthropic Claude may use multiple tools to answer a user query,
but you can disable [parallel tool](https://docs.anthropic.com/en/docs/agents-and-tools/tool-use/implement-tool-use#parallel-tool-use) by setting `disableParallelToolUse(true)`.

## Server Tools

Anthropic's [server tools](https://platform.claude.com/docs/en/agents-and-tools/tool-use/overview#server-tools)
are supported via `serverTools` parameter, here is an example of using a [web search tool](https://platform.claude.com/docs/en/agents-and-tools/tool-use/web-search-tool):
```java
AnthropicServerTool webSearchTool = AnthropicServerTool.builder()
        .type("web_search_20250305")
        .name("web_search")
        .addAttribute("max_uses", 5)
        .addAttribute("allowed_domains", List.of("accuweather.com"))
        .build();

ChatModel model = AnthropicChatModel.builder()
        .apiKey(System.getenv("ANTHROPIC_API_KEY"))
        .modelName("claude-sonnet-4-6")
        .serverTools(webSearchTool)
        .logRequests(true)
        .logResponses(true)
        .build();

String answer = model.chat("What is the weather in Munich?");
```

Tools specified via `serverTools` will be included in every request to the Anthropic API.

### Retrieving Server Tool Results

To access the raw results from server tools (e.g., web search results, code execution output,
fileIds from generated files), enable `returnServerToolResults(true)`.
The results will be available in `AiMessage.attributes()` under the key `"server_tool_results"`:

```java
ChatModel model = AnthropicChatModel.builder()
        .apiKey(System.getenv("ANTHROPIC_API_KEY"))
        .modelName("claude-sonnet-4-6")
        .serverTools(webSearchTool)
        .returnServerToolResults(true)
        .build();

ChatResponse response = model.chat("What is the weather in Munich?");
AiMessage aiMessage = response.aiMessage();

List<AnthropicServerToolResult> results = aiMessage.attribute("server_tool_results", List.class);
for (AnthropicServerToolResult result : results) {
    System.out.println("Type: " + result.type());
    System.out.println("Tool Use ID: " + result.toolUseId());
    System.out.println("Content: " + result.content());
}
```

This is disabled by default to avoid storing potentially large data in ChatMemory.
Please note that with `returnThinking` enabled, a response with thinking also stores its server tool results
in the `"content_blocks"` attribute, because they are needed to send the thinking back (see [Thinking](#thinking)).

## Skills

Anthropic's [Agent Skills](https://docs.anthropic.com/en/docs/agents-and-tools/agent-skills/overview)
let Claude generate real downloadable documents (`.xlsx`, `.pptx`, `.docx`, `.pdf`) by running pre-built
skills inside the code execution container. Enable them via the typed `skills` parameter:

```java
AnthropicChatModel model = AnthropicChatModel.builder()
        .apiKey(System.getenv("ANTHROPIC_API_KEY"))
        .modelName("claude-opus-4-8")
        .maxTokens(4096)
        .beta("code-execution-2025-08-25,skills-2025-10-02,files-api-2025-04-14")
        .skills(AnthropicSkill.XLSX, AnthropicSkill.PPTX)
        .returnServerToolResults(true)
        .build();

ChatResponse response = model.chat("Create an Excel spreadsheet with the numbers 1 to 5 in column A");
```

Enabling skills automatically:

- adds the `container.skills` block to the request,
- adds the required `code_execution` server tool (unless one is already configured via `serverTools(...)`).

You must opt into the required beta features yourself via `beta(...)`, as shown above. These are beta
headers and their values change over time, so they are not injected for you — check the
[Agent Skills documentation](https://docs.anthropic.com/en/docs/agents-and-tools/agent-skills/overview)
for the current set.

Combine with `returnServerToolResults(true)` to surface the generated file ids under the
`"server_tool_results"` key of `AiMessage.attributes()` (see [Retrieving Server Tool
Results](#retrieving-server-tool-results) above); the files are downloadable for 24 hours through
Anthropic's Files API.

Skills are supported on Claude Sonnet 4 / 4.5, Opus 4 and later. At most 8 skills may be enabled per
request. The same `skills(...)` parameter is available on `AnthropicStreamingChatModel`.

## Tool Search Tool

Anthropic's [tool search tool](https://platform.claude.com/docs/en/agents-and-tools/tool-use/tool-search-tool)
is supported via `serverTools`, tool `metadata` and `toolMetadataKeysToSend` parameters.

Here is an example when using high-level AI Service and `@Tool` APIs:

```java
AnthropicServerTool toolSearchTool = AnthropicServerTool.builder()
        .type("tool_search_tool_regex_20251119")
        .name("tool_search_tool_regex")
        .build();

class Tools {

    @Tool(metadata = "{\"defer_loading\": true}")
    String getWeather(String location) {
        return "sunny";
    }

    @Tool
    String getTime(String location) {
        return "12:34:56";
    }
}

ChatModel chatModel = AnthropicChatModel.builder()
        .apiKey(System.getenv("ANTHROPIC_API_KEY"))
        .modelName(CLAUDE_SONNET_4_6)
        .beta("advanced-tool-use-2025-11-20")
        .serverTools(toolSearchTool)
        .toolMetadataKeysToSend("defer_loading") // need to specify it explicitly
        .logRequests(true)
        .logResponses(true)
        .build();

interface Assistant {

    @SystemMessage("Use tool search if needed")
    String chat(String userMessage);
}

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .tools(new Tools())
        .build();

assistant.chat("What is the weather in Munich?");
```

Here is an example when using low-level `ChatModel` and `ToolSpecification` APIs:
```java
AnthropicServerTool toolSearchTool = AnthropicServerTool.builder()
        .type("tool_search_tool_regex_20251119")
        .name("tool_search_tool_regex")
        .build();

Map<String, Object> toolMetadata = Map.of("defer_loading", true);

ToolSpecification weatherTool = ToolSpecification.builder()
        .name("get_weather")
        .parameters(JsonObjectSchema.builder()
                .addStringProperty("location")
                .required("location")
                .build())
        .metadata(toolMetadata)
        .build();

ToolSpecification timeTool = ToolSpecification.builder()
        .name("get_time")
        .parameters(JsonObjectSchema.builder()
                .addStringProperty("location")
                .required("location")
                .build())
        .build();

ChatModel model = AnthropicChatModel.builder()
        .apiKey(System.getenv("ANTHROPIC_API_KEY"))
        .modelName(CLAUDE_SONNET_4_6)
        .beta("advanced-tool-use-2025-11-20")
        .serverTools(toolSearchTool)
        .toolMetadataKeysToSend(toolMetadata.keySet()) // need to specify it explicitly
        .logRequests(true)
        .logResponses(true)
        .build();

ChatRequest chatRequest = ChatRequest.builder()
        .messages(UserMessage.from("What is the weather in Munich? Use tool search if needed."))
        .toolSpecifications(weatherTool, timeTool)
        .build();

ChatResponse chatResponse = model.chat(chatRequest);
```

### Programmatic Tool Calling

Anthropic's [programmatic tool calling](https://www.anthropic.com/engineering/advanced-tool-use)
is supported via `serverTools`, tool `metadata` and `toolMetadataKeysToSend` parameters.

Here is an example when using high-level AI Service and `@Tool` APIs:

```java
AnthropicServerTool codeExecutionTool = AnthropicServerTool.builder()
        .type("code_execution_20250825")
        .name("code_execution")
        .build();

class Tools {

    static final String TOOL_METADATA = "{\"allowed_callers\": [\"code_execution_20250825\"]}";
    static final String TOOL_DESCRIPTION = """
            Returns daily minimum and maximum temperatures recorded
            for a specified city for a specified number of previous days.
            Response format: [{"min":0.0,"max":10.0},{"min":0.0,"max":20.0},{"min":0.0,"max":30.0}]
            """;

    record TemperatureRange(double min, double max) {}

    @Tool(description = TOOL_DESCRIPTION, metadata = TOOL_METADATA)
    List<TemperatureRange> getDailyTemperatures(String city, int days) {
        if ("Munich".equals(city) && days == 5) {
            return List.of(
                    new TemperatureRange(0.0, 1.0),
                    new TemperatureRange(0.0, 2.0),
                    new TemperatureRange(0.0, 3.0),
                    new TemperatureRange(0.0, 4.0),
                    new TemperatureRange(0.0, 5.0)
            );
        }

        throw new IllegalArgumentException("Unknown city: " + city + " or days: " + days);
    }

    @Tool(description = "Calculates the average of the specified list of numbers", metadata = TOOL_METADATA)
    Double average(List<Double> numbers) {
        return numbers.stream()
                .mapToDouble(Double::doubleValue)
                .average()
                .orElseThrow();
    }
}

ChatModel chatModel = AnthropicChatModel.builder()
        .apiKey(System.getenv("ANTHROPIC_API_KEY"))
        .modelName(CLAUDE_SONNET_4_6)
        .beta("advanced-tool-use-2025-11-20")
        .serverTools(codeExecutionTool)
        .toolMetadataKeysToSend("allowed_callers") // need to specify it explicitly
        .logRequests(true)
        .logResponses(true)
        .build();

interface Assistant {

    String chat(String userMessage);
}

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .tools(new Tools())
        .build();

assistant.chat("What was the average max temperature in Munich in the last 5 days?");
```

Check [Tool Search Tool](/integrations/language-models/anthropic#tool-search-tool) section
to see an example of specifying tool `metadata` in the low-level `ToolSpecification` API.

### Tool Use Examples

Anthropic's [tool use examples](https://www.anthropic.com/engineering/advanced-tool-use)
are supported via tool `metadata` and `toolMetadataKeysToSend` parameters.

Here is an example when using high-level AI Service and `@Tool` APIs:

```java
enum Unit {
    CELSIUS, FAHRENHEIT
}

class Tools {

    // NOTE: if javac "-parameters" option is not enabled, you need to change "location" to "arg0"
    // and "unit" to "arg1" inside the TOOL_METADATA to make it work.
    public static final String TOOL_METADATA = """
            {
                "input_examples": [
                    {
                        "location": "San Francisco, CA",
                        "unit": "FAHRENHEIT"
                    },
                    {
                        "location": "Tokyo, Japan",
                        "unit": "CELSIUS"
                    },
                    {
                        "location": "New York, NY"
                    }
                ]
            }
            """;

    @Tool(metadata = TOOL_METADATA)
    String getWeather(String location, @P(description = "temperature unit", required = false) Unit unit) {
        return "sunny";
    }
}

ChatModel chatModel = AnthropicChatModel.builder()
        .apiKey(System.getenv("ANTHROPIC_API_KEY"))
        .modelName(CLAUDE_SONNET_4_6)
        .beta("advanced-tool-use-2025-11-20")
        .toolMetadataKeysToSend("input_examples") // need to specify it explicitly
        .logRequests(true)
        .logResponses(true)
        .build();

interface Assistant {

    String chat(String userMessage);
}

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .tools(new Tools())
        .build();

assistant.chat("What is the weather in Munich in Fahrenheit?");
```

Check [Tool Search Tool](/integrations/language-models/anthropic#tool-search-tool) section
to see an example of specifying tool `metadata` in the low-level `ToolSpecification` API.

## Caching

Anthropic can cache the beginning of a prompt (tools, system messages and earlier messages) so that the next request
starting with the same content reads it from the cache instead of processing it again. Reading from the cache is much
cheaper and faster than processing the same tokens again, while writing to the cache costs a bit more than regular
input tokens. Caching therefore pays off when the same prompt prefix is sent more than once, which is the case for
multi-turn conversations, AI Services that call tools, and agents.

Caching is disabled by default. It is enabled per part of the prompt with the options described below.
Anthropic matches the cached content exactly, in the order tools → system messages → messages,
so anything that changes between requests (for example, the current time in a system message or a different set of
tools) prevents a cache hit for everything that comes after it. Prompts shorter than a
[model-specific minimum](https://platform.claude.com/docs/en/build-with-claude/prompt-caching)
(between 512 and 4,096 tokens) are not cached.

Which options to use:

- Enable `cacheSystemMessages` and `cacheTools` (see [below](#caching-system-messages-and-tools)) whenever the system
  messages and tools stay the same between requests. They pay off for any kind of usage, including independent calls
  without chat memory.
- Additionally enable `cacheAutomatically` (see [Automatic Caching](#automatic-caching)) when the conversation history
  is kept and grows from one request to the next, for example when an AI Service or an agent calls tools in a loop.
  Do not enable it when the beginning of the conversation changes on every request, for example when the chat memory
  evicts old messages on every turn (a full `MessageWindowChatMemory` or `TokenWindowChatMemory`), or for independent
  calls without chat memory: it then costs more than it saves.

Anthropic allows at most 4 cache breakpoints per request. `cacheSystemMessages`, `cacheTools` and
`cacheAutomatically` use one each, and so does every message marked with the `cache_control` attribute.
A request with more breakpoints is rejected by Anthropic.

Cached content is stored by Anthropic for the duration of the [cache TTL](#cache-ttl) and is not shared with other
organizations. See the [prompt caching docs](https://platform.claude.com/docs/en/build-with-claude/prompt-caching)
for details.

`AnthropicChatModel` and `AnthropicStreamingChatModel` return `AnthropicTokenUsage` in the response,
which contains `cacheCreationInputTokens` (tokens written to the cache) and `cacheReadInputTokens`
(tokens read from the cache).

More info on caching can be found [here](https://platform.claude.com/docs/en/build-with-claude/prompt-caching).

### Caching System Messages and Tools

`cacheSystemMessages` marks the last system message with `cache_control`, and `cacheTools` marks the last tool.
Since tools come before system messages, the system message breakpoint caches both of them.
The tool breakpoint additionally keeps the tools cached when the system messages change between requests.

These breakpoints stay at the same position in every request, so they pay off whenever the system messages and tools
stay the same, also for independent calls without chat memory:

```java
ChatModel model = AnthropicChatModel.builder()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .modelName("claude-opus-5-5")
    .cacheSystemMessages(true)
    .cacheTools(true)
    .build();
```

### Automatic Caching

When `cacheAutomatically` is enabled, Anthropic places the cache breakpoint on the last block of each request and
moves it forward as the conversation grows, so that each request reads everything sent before it from the cache.
No message needs to be marked for caching by hand, which also makes it work for [AI Services](/tutorials/ai-services)
and [agents](/tutorials/agents), where messages are created by LangChain4j.

It only pays off when each request starts with everything the previous request sent
(see [which options to use](#caching)). Otherwise, each request pays the cache write price for the whole prompt and
nothing is read back, which costs more than not caching at all.
When using it, enable `cacheSystemMessages` and `cacheTools` as well, to keep system messages and tools cached even
when the beginning of the conversation changes.

In the following example, each tool call within one `assistant.chat(...)` call adds to the conversation,
so the following requests of the same tool loop read the earlier ones from the cache:

```java
ChatModel model = AnthropicChatModel.builder()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .modelName("claude-opus-5-5")
    .cacheSystemMessages(true)
    .cacheTools(true)
    .cacheAutomatically(true)
    .build();

Assistant assistant = AiServices.builder(Assistant.class)
    .chatModel(model)
    .tools(new MyTools())
    .build();
```

Automatic caching is sent as a top-level `cache_control` field of the request. Anthropic-compatible gateways and
proxies that do not support this field may reject the request or ignore the field. In that case, cache system messages,
tools and [individual messages](#caching-individual-messages) instead.

### Caching Individual Messages

`UserMessage`, `AiMessage`, and `ToolExecutionResultMessage` can each be marked for caching by setting
the `cache_control` attribute to `ephemeral`. The cache control marker is automatically applied to the
last content block of the message (for `ToolExecutionResultMessage`, this is the `tool_result` block
itself). For an `AiMessage`, it is applied to the last text or tool call block,
so it is not applied when the message has neither.

`UserMessage` exposes a mutable attributes map:

```java
UserMessage userMessage = UserMessage.from("Hello cached world");
userMessage.attributes().put("cache_control", "ephemeral");
```

`AiMessage` and `ToolExecutionResultMessage` carry an immutable attributes map, so set it via
`toBuilder()`. Copy the existing attributes of an `AiMessage`, because they can hold the
[thinking blocks](#thinking) that must be sent back. To cache a conversation that grows on every turn, such as an agentic tool-execution loop,
[automatic caching](#automatic-caching) is simpler, because no message needs to be marked.
Marking individual messages is useful when you need control over where the cache breakpoints are.

```java
Map<String, Object> attributes = new HashMap<>(someAiMessage.attributes());
attributes.put("cache_control", "ephemeral");
AiMessage aiMessage = someAiMessage.toBuilder()
        .attributes(attributes)
        .build();

ToolExecutionResultMessage toolExecutionResultMessage = someToolExecutionResultMessage.toBuilder()
        .attributes(Map.of("cache_control", "ephemeral"))
        .build();
```

### Cache TTL

Cached content is kept for 5 minutes by default, and every cache hit refreshes this time.
If requests that share the same prompt prefix are usually more than 5 minutes apart (for example, a user replying
after 20 minutes, or [batch processing](#batch-api)), the cache can be kept for 1 hour instead:

```java
ChatModel model = AnthropicChatModel.builder()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .modelName("claude-opus-5-5")
    .cacheAutomatically(true)
    .cacheTtl("1h") // "5m" by default
    .build();
```

Both values are also available as the constants `AnthropicChatRequestParameters.CACHE_TTL_5M` and
`AnthropicChatRequestParameters.CACHE_TTL_1H`.

The TTL applies to all cached content: system messages, tools, automatically cached messages and messages marked
with the `cache_control` attribute. It has no effect unless at least one of them is cached.
Writing to the 1-hour cache costs 2 times the base input token price, compared to 1.25 times for the 5-minute cache,
so it pays off only when the cached content is read at least a few times within the hour.

### Cache Diagnostics

Anthropic's (beta) [cache diagnostics](https://docs.anthropic.com/en/docs/build-with-claude/cache-diagnostics)
feature reports *why* a prompt-cache hit was missed (model, system prompt, tools or message history changed),
instead of only showing `cacheReadInputTokens` drop to zero.

It requires the `cache-diagnosis-2026-04-07` beta header and is enabled via `returnCacheDiagnostics`. Pass
`previousMessageId` as `null` on the first turn of a conversation to opt in, and the `id` of the previous
response on every subsequent turn:

```java
AnthropicChatModel model = AnthropicChatModel.builder()
        .apiKey(System.getenv("ANTHROPIC_API_KEY"))
        .beta("cache-diagnosis-2026-04-07")
        .returnCacheDiagnostics(true)
        .build();

ChatResponse response1 = model.chat(ChatRequest.builder()
        .messages(UserMessage.from("Summarize section 1."))
        .build());
String previousMessageId = ((AnthropicChatResponseMetadata) response1.metadata()).id();

ChatResponse response2 = model.chat(ChatRequest.builder()
        .messages(UserMessage.from("Summarize section 1."), UserMessage.from("Now summarize section 2."))
        .parameters(AnthropicChatRequestParameters.builder()
                // returnCacheDiagnostics is already enabled on the model above, so on subsequent turns
                // you only need to supply the previousMessageId (it changes every turn).
                .previousMessageId(previousMessageId)
                .build())
        .build());

AnthropicCacheDiagnostics diagnostics = ((AnthropicChatResponseMetadata) response2.metadata()).cacheDiagnostics();
if (diagnostics != null && diagnostics.cacheMissReasonType() != null) {
    // e.g. "model_changed", "system_changed", "tools_changed", "messages_changed",
    // "previous_message_not_found" or "unavailable"
    System.out.println(diagnostics.cacheMissReasonType());
}
```

`cacheDiagnostics()` is `null` when diagnostics weren't requested or no divergence was found.

## Thinking

Both `AnthropicChatModel` and `AnthropicStreamingChatModel` support
[extended thinking](https://docs.anthropic.com/en/docs/build-with-claude/extended-thinking)
and [adaptive thinking](https://platform.claude.com/docs/en/build-with-claude/adaptive-thinking) features.

It is controlled by the following parameters:
- `thinkingType` and `thinkingBudgetTokens`: enable thinking,
  see more details [here](https://docs.anthropic.com/en/docs/build-with-claude/extended-thinking).
- `thinkingDisplay`: controls whether the API returns readable thinking text next to the thinking signature.
  Valid values are `"summarized"` (thinking blocks contain a readable summary of the reasoning)
  and `"omitted"` (thinking blocks contain an empty thinking text, only the encrypted signature is returned).
  When it is not set, the API picks a default that depends on the model: recent Claude models default to `"omitted"`,
  older ones to `"summarized"`, see [Anthropic documentation](https://platform.claude.com/docs/en/build-with-claude/thinking).
  Set it to `"summarized"` whenever the thinking text itself is needed, for example in order to show it to the end user.
  The model thinks and is billed the same way in both cases; only the visibility of the thinking text changes.
- `returnThinking`: controls whether to return thinking (if available) inside `AiMessage.thinking()`
  and whether to invoke `StreamingChatResponseHandler.onPartialThinking()` and `TokenStream.onPartialThinking()`
  callbacks when using `AnthropicStreamingChatModel`.
  Disabled by default. If enabled, the content blocks needed to send the thinking back are also stored inside `AiMessage.attributes()` (see below).
  Please note that `AiMessage.thinking()` stays empty when the API returns no thinking text, see `thinkingDisplay` above.
- `sendThinking`: controls whether to send thinking and signatures stored in `AiMessage` to the LLM in follow-up requests.
Enabled by default.

A response can contain several thinking blocks, for example one before and one after a web search.
The Anthropic API requires each assistant message with thinking to be sent back exactly as it was returned:
the same blocks, in the same order, with the same content.
When `returnThinking` is enabled and the response contains thinking, all blocks of the response are stored in
`AiMessage.attributes()` under the `"content_blocks"` key, as a list of plain maps, so that they survive
chat memory serialization. This includes thinking blocks with their signatures, redacted thinking blocks
with their encrypted data, text blocks with their citations, tool calls, and server tool calls with their results
(for example, a web search).
Because of this, such messages take more space in chat memory, especially when they contain web search results.
Server tool results are stored there even when `returnServerToolResults` is disabled,
because they are needed to send the thinking back.

With `sendThinking` enabled, a message with the `"content_blocks"` attribute is sent back exactly as stored,
as long as its text, thinking and tool calls were not changed.
If one of them was changed after the response was received (for example, the text was rewritten before it was stored),
the message is sent with its current text and tool calls, but without its thinking and without server tool blocks.
The same happens when a stored thinking block has no signature.
For a message without the `"content_blocks"` attribute (for example, one that comes from another provider),
`AiMessage.thinking()` is sent only together with the signature from the `"thinking_signature"` attribute,
because the Anthropic API rejects thinking without a signature.

Each thinking signature also covers everything that came before it in the conversation:
the system message, the tools and all earlier messages.
If an earlier message is changed or removed, the thinking of the later messages is no longer valid.
Depending on the model, the API then returns an HTTP 400 error, or it accepts the request but ignores the mismatch.
See [Anthropic documentation](https://platform.claude.com/docs/en/build-with-claude/preserved-thinking/prefix-checks) for details.

To remove the thinking from a message completely (for example, before storing it),
create the message without `thinking`, and without the `"content_blocks"`, `"thinking_signature"`
and `"redacted_thinking"` attributes.

When a response contains several text blocks (for example, an answer split around citations),
`AiMessage.text()` joins text blocks that follow each other without a separator,
and text blocks with another block between them (for example, thinking or a web search) with a line break.

In order to configure `effort` parameter, set `customParameters` when building the model:
```java
ChatModel model = AnthropicChatModel.builder()
        .apiKey(System.getenv("ANTHROPIC_API_KEY"))
        .modelName("claude-sonnet-5")
        .customParameters(Map.of("output_config", Map.of("effort", "max")))
        ...
        .build();
```

Here is an example of how to configure thinking:
```java
ChatModel model = AnthropicChatModel.builder()
        .apiKey(System.getenv("ANTHROPIC_API_KEY"))
        .modelName("claude-sonnet-4-6")
        .thinkingType("enabled")
        .thinkingBudgetTokens(1024)
        .maxTokens(1024 + 100)
        .returnThinking(true)
        .sendThinking(true)
        .build();
```

Recent Claude models return no thinking text unless `thinkingDisplay` asks for it,
so `AiMessage.thinking()` is empty when it is not set:
```java
ChatModel model = AnthropicChatModel.builder()
        .apiKey(System.getenv("ANTHROPIC_API_KEY"))
        .modelName("claude-sonnet-5")
        .thinkingType("adaptive")
        .thinkingDisplay("summarized")
        .maxTokens(16000)
        .returnThinking(true)
        .sendThinking(true)
        .build();
```

## Mid-Conversation System Messages

By default, every `SystemMessage` is folded into the top-level `system` prompt regardless of where it appears
in the message list. This matches how Anthropic has always worked and is unchanged.

Claude Opus 4.8 additionally supports
[mid-conversation system messages](https://platform.claude.com/docs/en/build-with-claude/mid-conversation-system-messages):
a `SystemMessage` that appears *after* the conversation has started can be sent inline as a `system` entry in the
`messages` array, so it takes effect from that point in the conversation onward (for example, to change the
assistant's instructions partway through a session). Enable this with `midConversationSystemMessages(true)`:

```java
AnthropicChatModel model = AnthropicChatModel.builder()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .modelName("claude-opus-4-8")
    .midConversationSystemMessages(true)
    .build();

ChatResponse response = model.chat(ChatRequest.builder()
    .messages(
        SystemMessage.from("You are a helpful assistant."), // leading -> top-level "system" prompt
        UserMessage.from("Hello"),
        AiMessage.from("Hi! How can I help?"),
        SystemMessage.from("From now on, answer only in French."), // mid-conversation -> inline
        UserMessage.from("What is the capital of Spain?"))
    .build());
```

When enabled, **leading** `SystemMessage`s (those before the first user/assistant message) still populate the
top-level `system` prompt; only those appearing after the conversation has started are sent inline. This is not
just a convention — Anthropic requires it: a `system` message cannot be the first entry in the `messages` array,
and the base system prompt belongs in the stable, cacheable prefix anyway. With the option disabled (the
default), behaviour is unchanged and all `SystemMessage`s go to the top-level `system` prompt.

It can also be set per request via `AnthropicChatRequestParameters` (see [Per-Request Parameters](#per-request-parameters)).

:::note
Anthropic constrains where a mid-conversation system message may be placed: it must immediately follow a `user`
turn (including a `user` turn carrying tool results), must precede an `assistant` turn or end the array, and must
not sit between a `tool_use` block and its `tool_result`. Consecutive `system` messages are also not allowed.
Note that, with the option disabled, langchain4j merges multiple `SystemMessage`s into the top-level `system`
field; with it enabled, two adjacent mid-conversation `SystemMessage`s would be sent as consecutive inline
`system` entries and rejected. langchain4j does not reorder or merge inline messages — it sends them at the
position you provide — so an unsupported model or an invalid placement results in a `400` from the Anthropic API.
:::

## PDF Support

Anthropic Claude supports processing PDF documents. You can send PDFs either via URL or base64-encoded data.

### Sending PDF via URL
```java
UserMessage message = UserMessage.from(
    PdfFileContent.from(URI.create("https://example.com/document.pdf")),
    TextContent.from("What are the key findings in this document?")
);

ChatResponse response = model.chat(message);
```

### Sending PDF via Base64
```java
String base64Data = Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of("document.pdf")));

UserMessage message = UserMessage.from(
    PdfFileContent.from(base64Data, "application/pdf"),
    TextContent.from("Summarize this document.")
);

ChatResponse response = model.chat(message);
```

More info on PDF support can be found [here](https://docs.anthropic.com/en/docs/build-with-claude/pdf-support).

## Setting custom chat request parameters

When building `AnthropicChatModel` and `AnthropicStreamingChatModel`,
you can configure custom parameters for the chat request within the HTTP request's JSON body.
Here is an example of how to enable [context editing](https://docs.claude.com/en/docs/build-with-claude/context-editing):
```java
record Edit(String type) {}
record ContextManagement(List<Edit> edits) { }
Map<String, Object> customParameters = Map.of("context_management", new ContextManagement(List.of(new Edit("clear_tool_uses_20250919"))));

ChatModel model = AnthropicChatModel.builder()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .modelName(CLAUDE_SONNET_4_6)
    .beta("context-management-2025-06-27")
    .customParameters(customParameters)
    .logRequests(true)
    .logResponses(true)
    .build();

String answer = model.chat("Hi");
```

This will produce an HTTP request with the following body:
```json
{
    "model" : "claude-sonnet-4-6",
    "messages" : [ {
        "role" : "user",
        "content" : [ {
            "type" : "text",
            "text" : "Hi"
        } ]
    } ],
    "context_management" : {
        "edits" : [ {
            "type" : "clear_tool_uses_20250919"
        } ]
    }
}
```

Alternatively, custom parameters can also be specified as a structure of nested maps:
```java
Map<String, Object> customParameters = Map.of(
        "context_management",
        Map.of("edits", List.of(Map.of("type", "clear_tool_uses_20250919")))
);
```

## Accessing raw HTTP responses and Server-Sent Events (SSE)

When using `AnthropicChatModel`, you can access the raw HTTP response:
```java
SuccessfulHttpResponse rawHttpResponse = ((AnthropicChatResponseMetadata) chatResponse.metadata()).rawHttpResponse();
System.out.println(rawHttpResponse.body());
System.out.println(rawHttpResponse.headers());
System.out.println(rawHttpResponse.statusCode());
```

When using `AnthropicStreamingChatModel`, you can access the raw HTTP response (see above) and raw Server-Sent Events:
```java
List<ServerSentEvent> rawServerSentEvents = ((AnthropicChatResponseMetadata) chatResponse.metadata()).rawServerSentEvents();
System.out.println(rawServerSentEvents.get(0).data());
System.out.println(rawServerSentEvents.get(0).event());
```

## AnthropicTokenCountEstimator

```java
TokenCountEstimator tokenCountEstimator = AnthropicTokenCountEstimator.builder()
        .modelName(CLAUDE_3_OPUS_20240229)
        .apiKey(System.getenv("ANTHROPIC_API_KEY"))
        .logRequests(true)
        .logResponses(true)
        .build();

List<ChatMessage> messages = List.of(...);

int tokenCount = tokenCountEstimator.estimateTokenCountInMessages(messages);
```

An `AiMessage` with [thinking](#thinking) is counted the way the chat models send it with the default
`sendThinking(true)`: with its stored thinking blocks and, for example, web search results.
For a chat model with `sendThinking(false)`, the estimate is therefore higher than what is sent.

## AnthropicModelCatalog

`AnthropicModelCatalog` lists the available models:

```java
AnthropicModelCatalog catalog = AnthropicModelCatalog.builder()
    .apiKey(System.getenv("ANTHROPIC_API_KEY"))
    .build();

List<ModelDescription> models = catalog.listModels();
```

`describeModel` describes a single model, including the capabilities Anthropic reports for it.
Use it, for example, to find out which thinking types and effort levels a model accepts:

```java
AnthropicModelDescription model = catalog.describeModel("claude-opus-5-5");

Integer maxInputTokens = model.modelDescription().maxInputTokens();

AnthropicModelCapabilities capabilities = model.capabilities();
Set<String> thinkingTypes = capabilities.supportedThinkingTypes();
Set<String> effortLevels = capabilities.supportedEffortLevels();
boolean adaptiveThinking = capabilities.isSupported("thinking", "types", "adaptive");
```

`isSupported` reads any capability by its path in the response of the
[Models API](https://platform.claude.com/docs/en/api/models/retrieve).
`capabilities()` is `null` when the API does not report any, for example with an Anthropic-compatible endpoint.

`describeModel` is experimental and may change in a future release.

## Quarkus

See more details [here](https://docs.quarkiverse.io/quarkus-langchain4j/dev/anthropic.html).

## Spring Boot

Import Spring Boot starter for Anthropic:
```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-anthropic-spring-boot4-starter</artifactId>
    <version>1.25.0-beta35</version>
</dependency>
```

:::note
This starter requires **Spring Boot 4**. On **Spring Boot 3**, use `langchain4j-anthropic-spring-boot-starter` instead.
See [Spring Boot Integration](/tutorials/spring-boot-integration#supported-versions) for details.
:::

Configure `AnthropicChatModel` bean:
```
langchain4j.anthropic.chat-model.api-key = ${ANTHROPIC_API_KEY}
```

Configure `AnthropicStreamingChatModel` bean:
```
langchain4j.anthropic.streaming-chat-model.api-key = ${ANTHROPIC_API_KEY}
```


## Examples

- [AnthropicChatModelTest](https://github.com/langchain4j/langchain4j-examples/blob/main/anthropic-examples/src/main/java/AnthropicChatModelTest.java)
- [AnthropicStreamingChatModelTest](https://github.com/langchain4j/langchain4j-examples/blob/main/anthropic-examples/src/main/java/AnthropicStreamingChatModelTest.java)
- [AnthropicToolsTest](https://github.com/langchain4j/langchain4j-examples/blob/main/anthropic-examples/src/main/java/AnthropicToolsTest.java)
