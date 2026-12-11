---
name: langchain4j-agentic
description: Build multi-agent workflows with langchain4j-agentic — AgenticServices, @Agent, sequence/parallel/loop/conditional/supervisor builders, and AgenticScope. Use when composing agentic systems beyond a single AiServices interface.
---

# LangChain4j agentic

Docs: https://docs.langchain4j.dev/tutorials/agents.md

Artifact: `dev.langchain4j:langchain4j-agentic` (beta line in the BOM, e.g. `1.24.1-beta34`). Related: `langchain4j-agentic-a2a`, `langchain4j-agentic-mcp`, `langchain4j-agentic-patterns`.

Entry point: `dev.langchain4j.agentic.AgenticServices`. Agent methods use `dev.langchain4j.agentic.Agent` (`name`, `value`/`description`, `outputKey`, `typedOutputKey`, …).

## Single agent

```java
import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

public interface Assistant {
    @UserMessage("{{request}}")
    @Agent(outputKey = "answer", description = "Answers the user request")
    String answer(@V("request") String request);
}

Assistant assistant = AgenticServices.agentBuilder(Assistant.class)
        .chatModel(chatModel)
        .tools(/* optional */)
        .build();
```

You can also declare `outputKey` / description only on `@Agent` and omit some builder calls. Shared results flow through an `AgenticScope`.

## Workflow builders

| Builder | Role |
|---|---|
| `AgenticServices.sequenceBuilder()` | Run sub-agents in order |
| `AgenticServices.parallelBuilder()` | Run sub-agents in parallel |
| `AgenticServices.parallelMapperBuilder()` | Map items across workers |
| `AgenticServices.loopBuilder()` | Loop until exit condition |
| `AgenticServices.conditionalBuilder()` | Branch on conditions |
| `AgenticServices.supervisorBuilder()` | Supervisor picks/calls experts |
| `AgenticServices.plannerBuilder()` | Planner-based orchestration |
| `AgenticServices.decisionAgentBuilder(Class)` | Decision-model agent |
| `AgenticServices.humanInTheLoopBuilder()` | Human-in-the-loop step |
| `AgenticServices.a2aBuilder(url)` | A2A remote agent client |

Typed variants take `Class<T>` for a typed agent service interface. Declarative annotations exist too (`@SequenceAgent`, `@LoopAgent`, `@ParallelAgent`, `@ConditionalAgent`, `@McpClientAgent`, …) with `AgenticServices.createAgenticSystem(...)`.

Sequence example from the agents tutorial (sub-agents already built):

```java
import dev.langchain4j.agentic.UntypedAgent;

UntypedAgent novelCreator = AgenticServices
        .sequenceBuilder()
        .subAgents(creativeWriter, audienceEditor, styleEditor)
        .build();
```

`sequenceBuilder()` without a typed interface returns an `UntypedAgent` invoked with an input map. Typed workflow interfaces are supported via `sequenceBuilder(Class)`.

Supervisor and other patterns use the same `.subAgents(...)` style on `supervisorBuilder()`, `parallelBuilder()`, `loopBuilder()`, and `conditionalBuilder()`. Read the agents tutorial for invocation, `AgenticScope`, and async flags before inventing orchestration.

## Tools on agents

`.tools(...)` and `.toolProvider(...)` work on `agentBuilder`, including MCP via `McpToolProvider`. Optional tool search: `.toolSearchStrategy(...)` (e.g. `SimpleToolSearchStrategy`) so the model discovers tools instead of receiving every specification upfront.

## Notes

- Agentic APIs are still evolving under `-beta` versions; stay on the BOM.
- Prefer documented `AgenticServices` factories over hand-rolled multi-prompt loops when the user asked for LangChain4j agents.
- For a single conversational assistant with tools, skill `langchain4j-ai-services` is enough — use this skill when composing **multiple** agents or workflow patterns.
