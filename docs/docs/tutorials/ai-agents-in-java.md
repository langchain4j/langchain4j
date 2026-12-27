---
sidebar_position: 6.5
title: AI Agents in Java
description: "Build AI agents in Java with LangChain4j: agents with tools, workflows, supervisor agents, more agentic patterns, A2A and MCP, with persistence, human-in-the-loop steps and observability for production."
---

# AI Agents in Java

This page is an overview of how to build AI agents in Java with LangChain4j: what an agent is, the ways to build one,
how to run agents in production, and which dependency to add for what.
The full guide, with every option and many more examples, is [Agents and Agentic AI](/tutorials/agents).

## What is an AI agent?

An AI agent is a program that uses a large language model (LLM) to work towards a goal in several steps.
At each step, the model decides what to do next: call a tool (a method of your code, or a remote service),
ask another agent, or give its final answer.

Agentic systems usually combine two styles:

- **Workflows**: your code decides the order of the steps (for example: write a draft, then review it, then
  translate it). Each step can still use a model. Workflows are predictable and easy to test.
- **Autonomous agents**: the model decides which step comes next, in a loop, until the task is done. They are
  flexible, but less predictable, and they usually need more model calls.

LangChain4j supports both, and lets you mix them: a workflow can contain an autonomous agent, and an autonomous agent
can call a workflow.

## Ways to build an agent with LangChain4j

### An AI Service with tools

An [AI Service](/tutorials/ai-services) with [tools](/tutorials/tools) is already a simple agent.
You describe it as a Java interface, and give it your Java methods as tools:

```java
interface SupportAgent {

    @SystemMessage("You are a support agent of an online shop. Use the tools to look up and cancel orders.")
    String chat(String userMessage);
}

class OrderTools {

    @Tool("Returns the delivery status of an order")
    String getOrderStatus(String orderId) {
        return "Order " + orderId + ": shipped, arrives tomorrow";
    }

    @Tool("Cancels an order that has not been shipped yet")
    String cancelOrder(String orderId) {
        return "Order " + orderId + " cannot be cancelled: it has already been shipped";
    }
}

SupportAgent agent = AiServices.builder(SupportAgent.class)
        .chatModel(model)
        .tools(new OrderTools())
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .build();

String answer = agent.chat("Please cancel order 12345 if it has not been shipped yet.");
```

LangChain4j runs the loop for you: it sends the message to the model, runs the tools that the model asks for, sends
their results back to the model, and repeats until the model gives its final answer.
The tools can also come from [MCP](/tutorials/mcp) (Model Context Protocol) servers.
This is often all you need: start here.

### Workflows

When a task has several steps, each with its own instructions, the `langchain4j-agentic` module lets you define each
step as an agent and combine them into a [workflow](/tutorials/agents#workflow-patterns):

- **Sequence**: run agents one after the other.
- **Loop**: repeat agents until a condition holds, for example until a reviewer is satisfied.
- **Parallel**: run independent agents at the same time, or one agent for each item of a list.
- **Conditional**: run an agent only when a condition holds, for example to route a request to the right expert.

Workflows can be nested: a step of a workflow can be another workflow.
You can define them with builders, as in the example below, or with annotations
(the [declarative API](/tutorials/agents#declarative-api)).

### A supervisor agent

A [supervisor agent](/tutorials/agents#pure-agentic-ai) gets a request and a set of agents.
It asks a model which agent to call next, calls it, and repeats until the request is done.
Use it when the steps cannot be known in advance.

### More agentic patterns

The `langchain4j-agentic-patterns` module provides further ways to coordinate agents:
goal-oriented planning (GOAP), peer-to-peer, blackboard, voting, debate, belief-desire-intention (BDI),
decision router, confidence cascade and decision scheduler.
See [Custom agentic patterns](/tutorials/agents#custom-agentic-patterns).
All patterns, the built-in workflows included, are written against the same `Planner` interface, which you can
implement to write your own.

### Remote agents and tools: A2A and MCP

- The `langchain4j-agentic-a2a` module calls agents that run in other services over the
  [A2A (Agent2Agent) protocol](/tutorials/agents#a2a-integration), and uses them like local agents.
- The `langchain4j-agentic-mcp` module turns a single tool of an MCP server into an
  [agent of a workflow](/tutorials/agents#mcp-based-tool-agents).

## A small example

Here are two agents: one writes a short story, the other rewrites it for an audience.
An agent is an interface, like an AI Service, with an `@Agent` annotation that describes it and names its
`outputKey`: the variable where its result is stored for the next agents.

```java
public interface CreativeWriter {

    @UserMessage("Write a story of at most 3 sentences about {{topic}}. Return only the story.")
    @Agent(description = "Writes a short story about a topic", outputKey = "story")
    String writeStory(@V("topic") String topic);
}

public interface AudienceEditor {

    @UserMessage("Rewrite this story for {{audience}}. Return only the story. The story: {{story}}")
    @Agent(description = "Rewrites a story for an audience", outputKey = "story")
    String editStory(@V("story") String story, @V("audience") String audience);
}

public interface StoryCreator {

    @Agent
    String createStory(@V("topic") String topic, @V("audience") String audience);
}
```

A sequence workflow runs them one after the other.
The `audience` argument and the `story` written by the first agent reach the second agent through
the `AgenticScope`, the shared state of the run:

```java
CreativeWriter writer = AgenticServices.agentBuilder(CreativeWriter.class)
        .chatModel(model)
        .build();

AudienceEditor editor = AgenticServices.agentBuilder(AudienceEditor.class)
        .chatModel(model)
        .build();

StoryCreator storyCreator = AgenticServices.sequenceBuilder(StoryCreator.class)
        .subAgents(writer, editor)
        .outputKey("story")
        .build();

String story = storyCreator.createStory("a dragon who is afraid of fire", "children");
```

To let a model decide which agent to call instead, give the same agents to a supervisor:

```java
SupervisorAgent supervisor = AgenticServices.supervisorBuilder()
        .chatModel(model)
        .subAgents(writer, editor)
        .build();

String result = supervisor.invoke("Write a story about a dragon who is afraid of fire, for children");
```

## Running agents in production

The agent toolbox of LangChain4j is built for production. Agents in production often run for a long time,
wait for people, fail halfway, and need to be observed. These are the parts that handle it:

- **Durable state.** By default, the state of a run lives in memory. Implement the `AgenticScopeStore` interface to
  keep it in your own database or file system, without any framework.
  See [persistence](/tutorials/agents#agenticscope-registry-and-persistence).
- **Checkpoints and recovery.** With a store configured, the state of a run that has an ID (a `@MemoryId`
  argument) is saved after each step, together with the position of the workflow. After a crash or a restart, the
  run continues from where it stopped instead of starting over.
  See [recoverability](/tutorials/agents#agenticscope-and-agentic-systems-recoverability).
- **Human-in-the-loop.** A step can ask a person for input or approval.
  For an answer that comes in seconds, the run waits. For one that takes hours or days, the run is suspended:
  its state is saved, the thread is released, and you resume the run later with the answer.
  See [human-in-the-loop](/tutorials/agents#human-in-the-loop).
- **Error handling and compensation.** An error handler can retry a failed agent or replace its result.
  When a run fails partway, the tool calls that already changed something can be undone in reverse order.
  See [error handling](/tutorials/agents#error-handling) and
  [cross-agent compensation](/tutorials/agents#cross-agent-compensation).
- **Observability.** Agent listeners see every agent call, result, error and suspension.
  The built-in `AgentMonitor` records the calls of a run, and `HtmlReportGenerator` turns them into an HTML report.
  The model calls inside agents can also be observed with model listeners and
  [Micrometer metrics](/tutorials/observability).
  See [observability](/tutorials/agents#observability).
- **Guardrails.** Each agent can check its input and its output with
  [guardrails](/tutorials/guardrails), like any AI Service.
- **Concurrency and streaming.** Independent agents can run in parallel or asynchronously, and an agent can stream
  its answer token by token. See [asynchronous agents](/tutorials/agents#asynchronous-agents) and
  [streaming agents](/tutorials/agents#streaming-agents).
- **Typed inputs and outputs.** Agents and workflows can be typed Java interfaces with typed state keys, so a
  misspelled key or a wrong type shows up at compile time.
  See [strongly typed inputs and outputs](/tutorials/agents#strongly-typed-inputs-and-outputs).
- **Tests.** Agents take any `ChatModel`, so you can test them with the mock models of `langchain4j-test`,
  without calling a real model. See [Testing](/tutorials/testing).

## Which dependency to add

| What you need | Artifact |
|---|---|
| An AI Service with tools (a single agent) | `langchain4j`, plus the integration of your model provider |
| Workflows, supervisor agents, human-in-the-loop steps, persistence, your own patterns | `langchain4j-agentic` |
| GOAP, peer-to-peer, blackboard, voting, debate, BDI, decision router, confidence cascade, decision scheduler | `langchain4j-agentic-patterns` |
| Agents in other services, called over A2A | `langchain4j-agentic-a2a` |
| A tool of an MCP server as an agent of a workflow | `langchain4j-agentic-mcp` |
| The tools of MCP servers for an AI Service or an agent | `langchain4j-mcp` |

Each artifact also brings the ones it builds on: `langchain4j-agentic-patterns`, `langchain4j-agentic-a2a` and
`langchain4j-agentic-mcp` bring `langchain4j-agentic`, which brings `langchain4j`.
The decision router, confidence cascade and decision scheduler patterns also need a
[decision model](/tutorials/decision-models) integration.

For example, for workflows and the additional patterns with OpenAI models:

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-agentic-patterns</artifactId>
    <version>1.25.0-beta35</version>
</dependency>
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-open-ai</artifactId>
    <version>1.25.0</version>
</dependency>
```

The agentic modules have a `-beta` version: their API can still change in a future release.
To keep the versions of all modules in line, use the `langchain4j-bom`, as shown in [Get Started](/get-started).

## Next steps

- [Agents and Agentic AI](/tutorials/agents): the full guide.
- [When to Use What](/when-to-use-what): AI Services, agents or the low-level API.
- [Tools](/tutorials/tools) and [MCP](/tutorials/mcp): give agents the means to act.
- [Examples](https://github.com/langchain4j/langchain4j-examples): complete applications.
