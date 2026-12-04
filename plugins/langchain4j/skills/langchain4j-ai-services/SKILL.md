---
name: langchain4j-ai-services
description: Build LangChain4j AiServices with @Tool methods, chat memory, structured outputs, and guardrails. Use when wiring tools, MessageWindowChatMemory, @MemoryId, JSON schema / typed returns, or input/output guardrails on an AI Service.
---

# LangChain4j AI Services, tools, and memory

Docs: https://docs.langchain4j.dev/tutorials/ai-services.md · Tools: https://docs.langchain4j.dev/tutorials/tools.md · Memory: https://docs.langchain4j.dev/tutorials/chat-memory.md · Structured outputs: https://docs.langchain4j.dev/tutorials/structured-outputs.md · Guardrails: https://docs.langchain4j.dev/tutorials/guardrails.md

`AiServices` implements a Java interface you declare. Use `AiServices.builder(Class)` to attach a model, tools, memory, RAG, MCP tool providers, and guardrails.

## Tools

Annotation: `dev.langchain4j.agent.tool.Tool` on **methods**. Parameter help: `dev.langchain4j.agent.tool.P`.

```java
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.SystemMessage;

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

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(model)
        .tools(new OrderTools())
        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
        .build();
```

Rules grounded in the library:

- Set either `@Tool` `value` or `description`, **not both** (building the tool specification fails if both are set). Same for `@P`.
- Compile with javac **`-parameters`**, or set `@P(name = "...")`, so the model sees `orderId` instead of `arg0`.
- Treat tool arguments like user input (authorize before side effects).
- Default return path is back to the LLM (`ReturnBehavior.TO_LLM`). Prefer documented APIs over inventing tool-loop code.

Wire MCP server tools with `McpToolProvider` and `.toolProvider(...)` — see skill `langchain4j-mcp`.

## Chat memory

- `MessageWindowChatMemory.withMaxMessages(n)` / `.builder().maxMessages(n).build()`
- `TokenWindowChatMemory` when limiting by tokens
- A single shared memory on one AI Service instance = **one** conversation for everyone. Multi-user: `@MemoryId` on a method parameter plus `.chatMemoryProvider(...)`.

## Structured outputs

For typed AI Service return types (classes/records), the model must advertise JSON schema support:

```java
import static dev.langchain4j.model.chat.Capability.RESPONSE_FORMAT_JSON_SCHEMA;

ChatModel model = OpenAiChatModel.builder()
        .apiKey(System.getenv("OPENAI_API_KEY"))
        .modelName("gpt-6-luna")
        .supportedCapabilities(RESPONSE_FORMAT_JSON_SCHEMA)
        .strictJsonSchema(true)
        .build();
```

Low-level: `ResponseFormat` / `JsonSchema` on `ChatRequest`. See the structured-outputs tutorial for provider differences.

## Guardrails

- Interfaces: `InputGuardrail`, `OutputGuardrail`
- Builder: `.inputGuardrails(...)`, `.outputGuardrails(...)` (and config variants)
- Declarative: `@InputGuardrails` / `@OutputGuardrails` on the AI Service
- Extra implementations live in artifact `langchain4j-guardrails` (beta line in the BOM)

Tool-level guardrails are separate: https://docs.langchain4j.dev/tutorials/tool-guardrails.md

## Streaming

Use `StreamingChatModel` and `.streamingChatModel(...)` on `AiServices` when you need token streaming. Prefer current `chat(...)` APIs; do not revive `generate(...)`.
