---
sidebar_position: 7
title: "Agents and Agentic AI in Java"
sidebar_label: "Agents and Agentic AI"
description: "Build AI agents in Java with the langchain4j-agentic module: sequential, parallel and loop workflows, supervisor agents, human-in-the-loop, A2A and MCP."
---

# Agents and Agentic AI

:::note
This section describes how to build agentic AI applications using the `langchain4j-agentic` module. Like most LangChain4j integration modules, the agentic modules have a `-beta` version: their API can still change in a future release.
:::

## Agentic systems

Although there is no universally agreed definition of an AI agent, several emerging patterns demonstrate how to coordinate and combine the capabilities of multiple AI services to create AI-infused applications that can accomplish more complex tasks. These patterns are often referred to as "agentic systems" or "agentic AI". They typically involve the use of large language models (LLMs) to orchestrate the execution of tasks, manage tool usage, and maintain context across interactions.

According to a [recent article published by Anthropic researchers](https://www.anthropic.com/research/building-effective-agents), these Agentic System architectures can be grouped into two main categories: workflows and pure agents.

![Workflows and agents: in a workflow your code defines the path; an agent lets the LLM decide in a loop which tool or sub-agent to call until it is done](/img/workflow-vs-agents.svg)

The `langchain4j-agentic` module, discussed in this tutorial, provides a set of abstractions and utilities to help you build workflow and pure agentic AI applications. It allows you to define workflows, manage tool usage, and maintain context across interactions with different LLMs.

## Agents in LangChain4j

An agent in LangChain4j performs a specific task or set of tasks using an LLM. An agent can be defined with an interface with a single method, in a similar way to a normal AI service, just adding the `@Agent` annotation to it.

```java
public interface CreativeWriter {

    @UserMessage("""
            You are a creative writer.
            Generate a draft of a story no more than
            3 sentences long around the given topic.
            Return only the story and nothing else.
            The topic is {{topic}}.
            """)
    @Agent("Generates a story based on the given topic")
    String generateStory(@V("topic") String topic);
}
```

It is a good practice to also provide with that annotation a short description of the agent's purpose, especially if it is intended to be used in pure agentic patterns, where other agents need to know the capabilities of this agent to make an informed decision on how and when to use it. This description can be also provided programmatically when building the agent, using the `description` method of the agent builder.

Agents must also have a name uniquely identifying them inside the agentic system. This name can be specified either in the `@Agent` annotation or programmatically using the `name` method of the agent builder. If not specified, the name is taken from the name of the method annotated with `@Agent`.

It is now possible to build an instance of this agent using the `AgenticServices.agentBuilder()` method, specifying the interface and the chat model to use. 

```java
CreativeWriter creativeWriter = AgenticServices
        .agentBuilder(CreativeWriter.class)
        .chatModel(myChatModel)
        .outputKey("story")
        .build();
```

In essence agents are plain AI services, providing the same features, but with the ability to be combined with other agents to create more complex workflows and agentic systems. 

The other main difference with an AI service is the presence of the `outputKey` parameter that is used to specify the name of the shared variable where the result of the agent invocation will be stored in order to make it available for other agents in the same agentic system. Alternatively, the output name can be also declared directly in the `@Agent` annotation instead of programmatically like in this example, so that it could be omitted in the code and added here.

```java
@Agent(outputKey = "story", description = "Generates a story based on the given topic")
```

The `AgenticServices` class provides a set of static factory methods to create and define all kinds of agents made available by the `langchain4j-agentic` framework.

### Tool search

An agent with many tools can use [tool search](tools.md#tool-search) so that the LLM discovers the tools
it needs instead of receiving every tool specification upfront. Set the same `ToolSearchStrategy` that AI Services
use on the agent builder:

```java
Assistant assistant = AgenticServices.agentBuilder(Assistant.class)
        .chatModel(chatModel)
        .tools(new BookingTools(), new WeatherTools())
        .toolSearchStrategy(new SimpleToolSearchStrategy())
        .build();
```

The LLM initially sees only the tool search tool and the tools marked with `SearchBehavior.ALWAYS_VISIBLE`. The tools
it finds stay available for the rest of the invocation and, if the agent has a chat memory, until the search result
is evicted from it. This works with `.tools(...)` and `.toolProvider(...)`, for blocking and streaming agents, and
with any `ToolSearchStrategy`, such as `SimpleToolSearchStrategy`, `VectorToolSearchStrategy` or
`DecisionModelToolSearchStrategy`.

A declarative agent can supply its strategy with `@ToolSearchStrategySupplier`, next to `@ToolsSupplier` or
`@ToolProviderSupplier`:

```java
public interface Assistant {
    @UserMessage("{{request}}")
    @Agent(outputKey = "answer")
    String answer(@V("request") String request);

    @ToolsSupplier
    static Object[] tools() {
        return new Object[] { new BookingTools(), new WeatherTools() };
    }

    @ToolSearchStrategySupplier
    static ToolSearchStrategy toolSearchStrategy() {
        return new SimpleToolSearchStrategy();
    }
}
```

A strategy set with `.toolSearchStrategy(...)` on the builder takes precedence over the annotated one. The strategy
applies only to the agent it is set on; like tools, it is not passed from a workflow to its subagents.

## Introducing the AgenticScope

The langchain4j-agentic module introduces the concept of an `AgenticScope`, which is a collection of data shared among the agents participating in an agentic system. The `AgenticScope` is used to store shared variables, which can be written by an agent to communicate the results it produced and read by another agent to put together the information that it needs to perform its task. This allows agents to collaborate effectively, sharing information and results as needed.

The `AgenticScope` also automatically registers other relevant information like the sequence of invocations of all agents with their responses. It is automatically created when the main agent of the agentic system is invoked and programmatically provided through callbacks when necessary. The different possible usages of the `AgenticScope` will be clarified with practical examples when discussing the agentic patterns implemented by `langchain4j-agentic`.

## Workflow patterns

The `langchain4j-agentic` module provides a set of abstractions to programmatically orchestrate multiple agents and create agentic workflow patterns. These patterns can be combined to create more complex workflows. 

### Sequential workflow

A sequential workflow is the simplest possible pattern where multiple agents are invoked one after the other, with each agent's output being passed as input to the next agent. This pattern is useful when you have a series of tasks that need to be performed in a specific order.

For example, it would be a good idea to complement the `CreativeWriter` agent defined before, with an `AudienceEditor` agent that can edit the generated story to better fit a specific audience

```java
public interface AudienceEditor {

    @UserMessage("""
        You are a professional editor.
        Analyze and rewrite the following story to better align
        with the target audience of {{audience}}.
        Return only the story and nothing else.
        The story is "{{story}}".
        """)
    @Agent("Edits a story to better fit a given audience")
    String editStory(@V("story") String story, @V("audience") String audience);
}
```

and with a very similar `StyleEditor` doing the same job but for a specific style.

```java
public interface StyleEditor {

    @UserMessage("""
        You are a professional editor.
        Analyze and rewrite the following story to better fit and be more coherent with the {{style}} style.
        Return only the story and nothing else.
        The story is "{{story}}".
        """)
    @Agent("Edits a story to better fit a given style")
    String editStory(@V("story") String story, @V("style") String style);
}
```

Note that the input arguments of this agent are annotated with a variable name. In fact the values of the arguments to be passed to the agent are not provided directly, but rather taken from the `AgenticScope` shared variables having those names. This allows the agent to access the output of previous agents in the workflow. If the agent class is compiled with the `-parameters` option enabled, thus retaining at runtime the names of the method parameters, the `@V` annotation can be omitted, and the variable names will be automatically inferred from the parameter names.

At this point it is possible to create a sequential workflow that combines these three agents, where the output of the `CreativeWriter` is passed as input to both the `AudienceEditor` and `StyleEditor`, and the final output is the edited story.

```java
CreativeWriter creativeWriter = AgenticServices
        .agentBuilder(CreativeWriter.class)
        .chatModel(BASE_MODEL)
        .outputKey("story")
        .build();

AudienceEditor audienceEditor = AgenticServices
        .agentBuilder(AudienceEditor.class)
        .chatModel(BASE_MODEL)
        .outputKey("story")
        .build();

StyleEditor styleEditor = AgenticServices
        .agentBuilder(StyleEditor.class)
        .chatModel(BASE_MODEL)
        .outputKey("story")
        .build();

UntypedAgent novelCreator = AgenticServices
        .sequenceBuilder()
        .subAgents(creativeWriter, audienceEditor, styleEditor)
        .outputKey("story")
        .build();

Map<String, Object> input = Map.of(
        "topic", "a family bakery that opens an online shop",
        "style", "humorous",
        "audience", "young adults"
);

String story = (String) novelCreator.invoke(input);
```

Here the `novelCreator` agent is actually an agentic system implementing a sequential workflow that combines the three subagents calling them one after the other. Since the definition of this agent hasn't been provided with a typed interface, the sequence agent builder returns an `UntypedAgent` instance, which is a generic agent that can be invoked with an input map. 

```java
public interface UntypedAgent {
    @Agent
    Object invoke(Map<String, Object> input);
}
```

The values in that input map are copied into the `AgenticScope` shared variables, so that they can be accessed by the subagents. The output of the `novelCreator` agent is also taken from the `AgenticScope` shared variable named "story", which has been formerly rewritten by all other agents during the novel creation and editing workflow execution. The input map is also how an untyped agent is given a memory ID, as explained in [Memory ID of an untyped agent](#memory-id-of-an-untyped-agent).

Note that also single agents can be defined as `UntypedAgent` instances, without the need of providing a typed interface. For example, the `CreativeWriter` agent could have been defined as follows:

```java
UntypedAgent creativeWriter = AgenticServices.agentBuilder()
        .chatModel(BASE_MODEL)
        .description("Generate a story based on the given topic")
        .userMessage("""
                You are a creative writer.
                Generate a draft of a story no more than
                3 sentences long around the given topic.
                Return only the story and nothing else.
                The topic is {{topic}}.
                """)
        .inputKey(String.class, "topic")
        .returnType(String.class) // String is the default return type for untyped agents
        .outputKey("story")
        .build();
```

On the other side, even the workflow agent can optionally be provided with a typed interface, so that it can be invoked with a strongly typed input and output. In this case, the `UntypedAgent` interface can be replaced with a more specific one, like:

```java
public interface NovelCreator {

    @Agent
    String createNovel(@V("topic") String topic, @V("audience") String audience, @V("style") String style);
}
```

so that the `novelCreator` agent can be created and used as follows:

```java
NovelCreator novelCreator = AgenticServices
        .sequenceBuilder(NovelCreator.class)
        .subAgents(creativeWriter, audienceEditor, styleEditor)
        .outputKey("story")
        .build();

String story = novelCreator.createNovel("a family bakery that opens an online shop", "young adults", "humorous");
```

### Loop workflow

A common way to better leverage the capabilities of LLMs is to use them to iteratively refine a piece of text, like a story, by repeatedly invoking an agent that can edit or improve it. This can be achieved by using a loop workflow pattern, where an agent is invoked multiple times until a certain condition is met.

A `StyleScorer` agent can be used to generate a score based on how well the style aligns with what's required.

```java
public interface StyleScorer {

    @UserMessage("""
            You are a critical reviewer.
            Give a review score between 0.0 and 1.0 for the following
            story based on how well it aligns with the style '{{style}}'.
            Return only the score and nothing else.
            
            The story is: "{{story}}"
            """)
    @Agent("Scores a story based on how well it aligns with a given style")
    double scoreStyle(@V("story") String story, @V("style") String style);
}
```

Then it is possible to use this agent in a loop with the `StyleEditor` one to iteratively improve the story until the score reaches a certain threshold, like 0.8, or until a maximum number of iterations is reached.

```java
StyleEditor styleEditor = AgenticServices
        .agentBuilder(StyleEditor.class)
        .chatModel(BASE_MODEL)
        .outputKey("story")
        .build();

StyleScorer styleScorer = AgenticServices
        .agentBuilder(StyleScorer.class)
        .chatModel(BASE_MODEL)
        .outputKey("score")
        .build();

UntypedAgent styleReviewLoop = AgenticServices
        .loopBuilder()
        .subAgents(styleScorer, styleEditor)
        .maxIterations(5)
        .exitCondition( agenticScope -> agenticScope.readState("score", 0.0) >= 0.8)
        .build();
```

Here the `styleScorer` agent writes its output to the `AgenticScope` shared variable named "score", and the same variable is accessed and evaluated in the exit condition of the loop.

The `exitCondition` method takes as argument a `Predicate<AgenticScope>` that by default is evaluated after each and every agent invocation, making the loop to exit as soon as the condition is satisfied, in order to reduce as much as possible the number of agent invocations. However, it is also possible to check the exit condition only at the end of a loop, thus forcing all agents to be invoked before testing that condition, by configuring the loop builder with the `testExitAtLoopEnd(true)` method. Alternatively, the `exitCondition` method can also take as argument a `BiPredicate<AgenticScope, Integer>` that receives as second argument the counter of the current loop iteration. For example, the following loop definition:

```java
UntypedAgent styleReviewLoop = AgenticServices
        .loopBuilder()
        .subAgents(styleScorer, styleEditor)
        .maxIterations(5)
        .testExitAtLoopEnd(true)
        .exitCondition( (agenticScope, loopCounter) -> {
            double score = agenticScope.readState("score", 0.0);
            return loopCounter <= 3 ? score >= 0.8 : score >= 0.6;
        })
        .build();
```

will make the loop to exit if the score is at least 0.8 in the first 3 iterations, otherwise it will lower the quality expectations, terminating the loop with a score of at least 0.6, also forcing the invocation of the `styleEditor` agent one last time even after the exit condition has been satisfied.

After having configured this `styleReviewLoop`, it can be seen as a single agent and put in a sequence with the `CreativeWriter` agent to create a `StyledWriter` agent

```java
public interface StyledWriter {

    @Agent
    String writeStoryWithStyle(@V("topic") String topic, @V("style") String style);
}
```

implementing a more complex workflow that combines the story generation and style review process.

```java
CreativeWriter creativeWriter = AgenticServices
        .agentBuilder(CreativeWriter.class)
        .chatModel(BASE_MODEL)
        .outputKey("story")
        .build();

StyledWriter styledWriter = AgenticServices
        .sequenceBuilder(StyledWriter.class)
        .subAgents(creativeWriter, styleReviewLoop)
        .outputKey("story")
        .build();

String story = styledWriter.writeStoryWithStyle("a family bakery that opens an online shop", "comedy");
```

### Parallel workflow

Sometimes it is useful to invoke multiple agents in parallel, especially when they can work independently on the same input. This can be achieved by using a parallel workflow pattern, where multiple agents are invoked simultaneously, and their outputs are combined into a single result.

For example, let's use movie and food experts to generate a few plans for a lovely evening with a specific mood, combining a movie and a meal that matches that mood.

```java
public interface FoodExpert {

    @UserMessage("""
        You are a great evening planner.
        Propose a list of 3 meals matching the given mood.
        The mood is {{mood}}.
        For each meal, just give the name of the meal.
        Provide a list with the 3 items and nothing else.
        """)
    @Agent
    List<String> findMeal(@V("mood") String mood);
}

public interface MovieExpert {

    @UserMessage("""
        You are a great evening planner.
        Propose a list of 3 movies matching the given mood.
        The mood is {mood}.
        Provide a list with the 3 items and nothing else.
        """)
    @Agent
    List<String> findMovie(@V("mood") String mood);
}
```

Since the work of the two experts is independent, it is possible to invoke them in parallel using the `AgenticServices.parallelBuilder()` method, as follows:

```java
FoodExpert foodExpert = AgenticServices
        .agentBuilder(FoodExpert.class)
        .chatModel(BASE_MODEL)
        .outputKey("meals")
        .build();

MovieExpert movieExpert = AgenticServices
        .agentBuilder(MovieExpert.class)
        .chatModel(BASE_MODEL)
        .outputKey("movies")
        .build();

EveningPlannerAgent eveningPlannerAgent = AgenticServices
        .parallelBuilder(EveningPlannerAgent.class)
        .subAgents(foodExpert, movieExpert)
        .executor(Executors.newFixedThreadPool(2))
        .outputKey("plans")
        .output(agenticScope -> {
            List<String> movies = agenticScope.readState("movies", List.of());
            List<String> meals = agenticScope.readState("meals", List.of());

            List<EveningPlan> moviesAndMeals = new ArrayList<>();
            for (int i = 0; i < movies.size(); i++) {
                if (i >= meals.size()) {
                    break;
                }
                moviesAndMeals.add(new EveningPlan(movies.get(i), meals.get(i)));
            }
            return moviesAndMeals;
        })
        .build();

List<EveningPlan> plans = eveningPlannerAgent.plan("romantic");
```

Here the `output` function of the `AgenticScope` defined in the `EveningPlannerAgent` allows you to assemble the outputs of the two subagents, creating a list of `EveningPlan` objects that combine a movie and a meal matching the given mood. The `output` method, even if especially relevant for parallel workflows, can be actually used in any workflow pattern to define how to combine the outputs of the subagents into a single result, instead of simply returning a value from the `AgenticScope`. The `executor` method also allows you to optionally provide an `Executor` that will be used to execute the subagents in parallel, otherwise an internal cached thread pool will be used by default.

The subagents running in parallel all work on the same `AgenticScope`. This is also the case of a nested workflow: its input is not a private copy for its agents, which read the values that the `AgenticScope` holds when they are invoked. So when another subagent writes one of those values again in the meantime, the agents of the nested workflow find the new one, and it is still there when the nested workflow completes.

### Parallel mapper workflow

The parallel mapper workflow is a variation of the parallel workflow where the same sub-agent is executed multiple times in parallel, once for each item in a collection. In other words, it maps all the items of a list, processing each of them independently invoking the same sub-agent multiple times. This is useful when you need to apply the same operation to a batch of inputs concurrently.

For example, let's create an agent that generates personalized horoscopes for a list of people:

```java
public interface PersonAstrologyAgent {

    @SystemMessage("""
        You are an astrologist that generates horoscopes based on the user's name and zodiac sign.
        """)
    @UserMessage("""
        Generate the horoscope for {{person}}.
        The person has a name and a zodiac sign. Use both to create a personalized horoscope.
        """)
    @Agent(description = "An astrologist that generates horoscopes for a person", outputKey = "horoscope")
    String horoscope(@V("person") Person person);
}
```

Using `AgenticServices.parallelMapperBuilder()`, you can create a workflow that fans out this agent over a collection, automatically creating one instance per item:

```java
PersonAstrologyAgent personAstrologyAgent = AgenticServices
        .agentBuilder(PersonAstrologyAgent.class)
        .chatModel(BASE_MODEL)
        .outputKey("horoscope")
        .build();

BatchHoroscopeAgent agent = AgenticServices
        .parallelMapperBuilder(BatchHoroscopeAgent.class)
        .subAgents(personAstrologyAgent)
        .itemsProvider("persons")
        .executor(Executors.newFixedThreadPool(3))
        .build();

List<Person> persons = List.of(
        new Person("Mario", "aries"),
        new Person("Luigi", "pisces"),
        new Person("Peach", "leo"));

List<String> horoscopes = agent.generateHoroscopes(persons);
```

where the `BatchHoroscopeAgent` is defined as follows:

```java
public interface BatchHoroscopeAgent extends AgentInstance {

    @Agent
    List<String> generateHoroscopes(@V("persons") List<Person> persons);
}
```

The `itemsProvider` specifies which argument contains the collection to iterate over. However, if there are no ambiguities and there is only one argument that can be iterated (a Collection or an array), as in this example, it can be safely omitted. Each instance of the sub-agent receives one item from the collection, and once all instances complete, their individual results are automatically aggregated into a list and returned as the workflow result. As with the parallel workflow, an `Executor` can be optionally provided.

Note that, since the same agent is invoked indepently to perform repeatdly the same task with different arguments, it doesn't make sense to hold any `ChatMemory` for it. For this reason LangChain4j throws an exception, in case the parallel mapper workflow tries to use a sub-agent configured to use a `ChatMemory`.

### Conditional workflow

Another frequent need is to invoke a certain agent only if a specific condition is satisfied. For example, it could be useful to categorize a user request before processing it, so that the processing can be done by different agents depending on the category of the request. This can be achieved by using the following `CategoryRouter`

```java
public interface CategoryRouter {

    @UserMessage("""
        Analyze the following user request and categorize it as 'legal', 'medical' or 'technical'.
        In case the request doesn't belong to any of those categories categorize it as 'unknown'.
        Reply with only one of those words and nothing else.
        The user request is: '{{request}}'.
        """)
    @Agent("Categorizes a user request")
    RequestCategory classify(@V("request") String request);
}
```

that returns a `RequestCategory` enum value.

```java
public enum RequestCategory {
    LEGAL, MEDICAL, TECHNICAL, UNKNOWN
}
```

In this way, having defined a `MedicalExpert` agent like:

```java
public interface MedicalExpert {

    @UserMessage("""
        You are a medical expert.
        Analyze the following user request under a medical point of view and provide the best possible answer.
        The user request is {{request}}.
        """)
    @Agent("A medical expert")
    String medical(@V("request") String request);
}
```
and similar `LegalExpert` and `TechnicalExpert` agents, it is possible to create a `ExpertRouterAgent`

```java
public interface ExpertRouterAgent {

    @Agent
    String ask(@V("request") String request);
}
```

implementing a conditional workflow that invokes the appropriate agent based on the category of the user request.

```java
CategoryRouter routerAgent = AgenticServices
        .agentBuilder(CategoryRouter.class)
        .chatModel(BASE_MODEL)
        .outputKey("category")
        .build();

MedicalExpert medicalExpert = AgenticServices
        .agentBuilder(MedicalExpert.class)
        .chatModel(BASE_MODEL)
        .outputKey("response")
        .build();
LegalExpert legalExpert = AgenticServices
        .agentBuilder(LegalExpert.class)
        .chatModel(BASE_MODEL)
        .outputKey("response")
        .build();
TechnicalExpert technicalExpert = AgenticServices
        .agentBuilder(TechnicalExpert.class)
        .chatModel(BASE_MODEL)
        .outputKey("response")
        .build();

UntypedAgent expertsAgent = AgenticServices.conditionalBuilder()
        .subAgents( agenticScope -> agenticScope.readState("category", RequestCategory.UNKNOWN) == RequestCategory.MEDICAL, medicalExpert)
        .subAgents( agenticScope -> agenticScope.readState("category", RequestCategory.UNKNOWN) == RequestCategory.LEGAL, legalExpert)
        .subAgents( agenticScope -> agenticScope.readState("category", RequestCategory.UNKNOWN) == RequestCategory.TECHNICAL, technicalExpert)
        .build();

ExpertRouterAgent expertRouterAgent = AgenticServices
        .sequenceBuilder(ExpertRouterAgent.class)
        .subAgents(routerAgent, expertsAgent)
        .outputKey("response")
        .build();

String response = expertRouterAgent.ask("I broke my leg what should I do");
```

A conditional workflow is the right tool to choose among alternatives, like in this example. When instead its only purpose would be to decide whether to invoke a single agent, it is simpler to give that agent an [activation condition](#activation-conditions).

## Optional agents

In some cases a sub-agent in a workflow may not be required to execute if its input arguments are not available in the `AgenticScope`. By default, when an agent cannot find one of its required arguments, the entire agentic system fails with a `MissingArgumentException`. However, it is possible to mark an agent as optional, so that its execution is skipped when any of its arguments is missing, instead of making the whole workflow fail.

This can be done by using the `optional` method of the agent builder. For example, considering the sequential workflow defined above, it is possible to make the `AudienceEditor` agent optional, so that the story is still generated and style-edited even when no audience is provided in the input.

```java
CreativeWriter creativeWriter = AgenticServices
        .agentBuilder(CreativeWriter.class)
        .chatModel(BASE_MODEL)
        .outputKey("story")
        .build();

AudienceEditor audienceEditor = AgenticServices
        .agentBuilder(AudienceEditor.class)
        .chatModel(BASE_MODEL)
        .optional(true)
        .outputKey("story")
        .build();

StyleEditor styleEditor = AgenticServices
        .agentBuilder(StyleEditor.class)
        .chatModel(BASE_MODEL)
        .outputKey("story")
        .build();

UntypedAgent novelCreator = AgenticServices
        .sequenceBuilder()
        .subAgents(creativeWriter, audienceEditor, styleEditor)
        .outputKey("story")
        .build();

// No "audience" key is provided, so the audienceEditor will be skipped
Map<String, Object> input = Map.of(
        "topic", "a family bakery that opens an online shop",
        "style", "humorous"
);

String story = (String) novelCreator.invoke(input);
```

Here the `audienceEditor` agent is configured as optional. Since the input map does not contain the "audience" key required by the `AudienceEditor`, its invocation is skipped and the workflow proceeds directly with the `StyleEditor`. The same agent can also be marked as optional declaratively using the `@Agent` annotation attribute `@Agent(optional = true)`.

## Activation conditions

An optional agent is skipped only when one of its arguments is missing. More generally, any agent can declare an activation condition, a predicate on the `AgenticScope` deciding whether it runs: when the agent is invoked as a subagent of an agentic system and its condition is false, it is skipped. This avoids wrapping an agent into a [conditional workflow](#conditional-workflow) only to decide whether to invoke it.

For instance, considering again the sequential workflow defined above, the `AudienceEditor` can be configured to edit the story only when it is meant for a specific audience.

```java
AudienceEditor audienceEditor = AgenticServices
        .agentBuilder(AudienceEditor.class)
        .chatModel(BASE_MODEL)
        .outputKey("story")
        .activationCondition("the story targets a specific audience",
                agenticScope -> !agenticScope.readState("audience", "everyone").equals("everyone"))
        .build();
```

The description of the condition is optional, defaults to `<unknown>`, and is shown in the logs, by the `AgentMonitor` and in the HTML reports discussed in the [monitoring](#monitoring) section. When a subagent of a [supervisor](#supervisor-design-and-customization) is skipped, the description is also sent to the supervisor's model, as the reason of the skip, so it shouldn't contain anything that mustn't reach the model. The `activationCondition` method is available on the builders of all kinds of agents: AI agents, all the workflows and planners, including the supervisor, non-AI agents created with `nonAiAgentBuilder`, human-in-the-loop agents, and A2A and MCP client agents.

The same condition can also be declared on the agent interface, with a static method returning a `boolean` and annotated with `@ActivationCondition` without any value.

```java
public interface AudienceEditor {

    @UserMessage("""
        You are a professional editor.
        Analyze and rewrite the following story to better align
        with the target audience of {{audience}}.
        Return only the story and nothing else.
        The story is "{{story}}".
        """)
    @Agent("Edits a story to better fit a given audience")
    String editStory(@V("story") String story, @V("audience") String audience);

    @ActivationCondition(description = "the story targets a specific audience")
    static boolean hasSpecificAudience(AgenticScope agenticScope) {
        return !agenticScope.readState("audience", "everyone").equals("everyone");
    }
}
```

Here the method receives the `AgenticScope` itself, which is preferable when a key may be absent. As for the other annotated static methods, it can instead declare arguments read from the `AgenticScope`, like `@V("audience") String audience`, but then a missing argument makes the condition fail, and with it the invocation of the agent. A condition can be declared in this way on any kind of agent: AI agents, classes with a static `@Agent` method, workflows and planners defined through the [declarative API](#declarative-api), and agents annotated with `@HumanInTheLoop`, `@A2AClientAgent` or `@McpClientAgent`. It is not supported on a `@RegistryAgent`, whose agent is taken already built from the [agents registry](#agents-registry). An `@ActivationCondition` with a value is instead only allowed on a `@ConditionalAgent`, where it selects the subagents to activate, and using it on any other class is a configuration error.

When an agent is skipped:

- it isn't invoked and writes nothing to the `AgenticScope`, and its result, as seen by the planner of its parent, is the current value of its output key, or `null` when that key is absent or the agent has no output key;
- its condition is evaluated before its arguments are read, so a skipped agent never fails because of a missing argument;
- an asynchronous agent is skipped synchronously, without being started;
- `AgentListener`s are notified through their `onAgentSkipped` method, and the planner of its parent receives an `AgentInvocation` whose `skipped()` method returns `true`, while its invocation is not registered in the `AgenticScope`.

The condition is evaluated each time the agent is about to be invoked as a subagent, so inside a loop it is evaluated at every iteration, and in a parallel mapper the condition of the mapped agent is evaluated once per item, with a skipped item producing a `null` at its position in the result. Conversely, it is ignored when the agent is invoked directly, as the root of an agentic system, so that the same agent can be used in both ways.

A condition can also be evaluated more than once for a single invocation: some planners, like the [supervisor](#pure-agentic-ai) and the [peer-to-peer](#peer-to-peer-agentic-pattern), [blackboard](#blackboard-agentic-pattern), [goal oriented](#goal-oriented-agentic-pattern), [decision router](#decision-router-agentic-pattern), [confidence cascade](#confidence-cascade-agentic-pattern) and [decision scheduler](#decision-scheduler-agentic-pattern) ones, evaluate it while selecting their next agents, and it is evaluated again when the agent is invoked. For this reason a condition must be cheap and free of side effects. In particular the arguments of a condition declared with `@ActivationCondition` are only read from the `AgenticScope`: unlike what happens for the arguments of an agent, the values converted to their declared types are not written back to the scope.

A condition throwing an exception is handled as a failure of the agent: the exception is wrapped in an `AgentInvocationException` and passed to the [error handler](#error-handling) of the parent, so that, for instance, retrying the agent evaluates the condition again. A condition that reads the answer of a [human-in-the-loop](#human-in-the-loop) step before it is there is the exception: the `AgenticSystemSuspendedException` thrown by `readState` suspends the agentic system instead, without reaching the error handler, and the condition is evaluated again when the system is resumed.

The condition of a workflow or of a planner gates all its subagents together: when it is false, none of them is invoked. Once its condition holds, a composite agent is considered activated until it completes, so that, when it is resumed after a suspension, for instance waiting for a human, or recovered after a crash, it continues where it stopped even if its own subagents made the condition false in the meantime.

Activation conditions and optional agents can be combined: the condition is evaluated first, and an activated optional agent is still skipped if one of its arguments is missing. In both cases listeners and planners are notified in the same way.

Finally, an activation condition gates a single agent, while a conditional workflow remains the way to choose among alternatives, like routing a request to the right expert. When a subagent of a conditional workflow has its own activation condition, it runs only if both the condition of its branch and its own condition hold.

## Asynchronous agents

By default, all agents invocations are performed in the same thread that invoked the root agent of the agentic system, and therefore they are synchronous, meaning that the execution of the agentic system waits for the completion of each agent before proceeding to the next one. However, in many cases this is not necessary, and it could be useful to invoke an agent in an asynchronous way, allowing the execution of the agentic system to proceed without waiting for the completion of that agent.

For this reason it is possible to flag an agent as asynchronous using the `async` method of the agent builder. When doing so, the invocation of that agent is performed in a separate thread, and the execution of the agentic system will proceed without waiting for the completion of that agent. The result of the asynchronous agent will be available in the `AgenticScope` as soon as it is completed, and the `AgenticScope` will be blocked waiting for that result only when it is required as an input for a subsequent invocation of a different agent.

For instance, since they are independent of each other, flagging the `FoodExpert` and `MovieExpert` agents, discussed in the parallel workflow section, as asynchronous with `.async(true)` on each sub-agent, will make them to be executed at the same time even when used in a sequential workflow. Unlike `parallelBuilder()`, `sequenceBuilder()` has no `executor()` method; the optional `executor()` belongs on parallel workflows only.

```java
FoodExpert foodExpert = AgenticServices
        .agentBuilder(FoodExpert.class)
        .chatModel(BASE_MODEL)
        .async(true)
        .outputKey("meals")
        .build();

MovieExpert movieExpert = AgenticServices
        .agentBuilder(MovieExpert.class)
        .chatModel(BASE_MODEL)
        .async(true)
        .outputKey("movies")
        .build();

EveningPlannerAgent eveningPlannerAgent = AgenticServices
        .sequenceBuilder(EveningPlannerAgent.class)
        .subAgents(foodExpert, movieExpert)
        .outputKey("plans")
        .output(agenticScope -> {
            List<String> movies = agenticScope.readState("movies", List.of());
            List<String> meals = agenticScope.readState("meals", List.of());

            List<EveningPlan> moviesAndMeals = new ArrayList<>();
            for (int i = 0; i < movies.size(); i++) {
                if (i >= meals.size()) {
                    break;
                }
                moviesAndMeals.add(new EveningPlan(movies.get(i), meals.get(i)));
            }
            return moviesAndMeals;
        })
        .build();

List<EveningPlan> plans = eveningPlannerAgent.plan("romantic");
```

The root call of the agentic system does not wait either for an asynchronous agent whose result nobody reads: it returns as soon as the other agents are done, while that agent is still running, and the `AgenticScope` is ended at that point as for any other root call, without waiting for it. This makes it possible to delegate a long side task to the last agent of a workflow, like a fix delegated to a remote coding agent that takes minutes, while the workflow returns its own result in seconds:

```java
RemediationAgent remediation = AgenticServices
        .a2aBuilder(REMEDIATION_SERVER_URL, RemediationAgent.class)
        .async(true)
        .outputKey("fix")
        .listener(new AgentListener() {
            @Override
            public void afterAgentInvocation(AgentResponse response) {
                // called when the remediation completes, after analyze(...) returned
                notifyTeam(response.output());
            }
        })
        .build();

RolloutAnalysis analysis = AgenticServices
        .sequenceBuilder(RolloutAnalysis.class)
        .subAgents(dataCollector, scorer, remediation)
        .outputKey("decision")
        .build();

String decision = analysis.analyze(rollout); // returns while the remediation is still running
```

The result of such an agent reaches you in two ways:

- the `afterAgentInvocation` of its `AgentListener` is called when the agent completes. This is the way to consume it, which is why the listener is registered on the agent itself in the example above.
- the result is written to the `AgenticScope` under the output key of the agent, where a later root call on the same memory id can read it.

To wait for such an agent anyway, for example in a test, call the agentic system through a method returning a `ResultWithAgenticScope` and read the output key of the agent: `readState` waits until the agent completes.

```java
public interface RolloutAnalysisWithScope {

    @Agent
    ResultWithAgenticScope<String> analyze(@V("rollout") String rollout);
}

RolloutAnalysisWithScope analysis = AgenticServices
        .sequenceBuilder(RolloutAnalysisWithScope.class)
        .subAgents(dataCollector, scorer, remediation)
        .outputKey("decision")
        .build();

ResultWithAgenticScope<String> result = analysis.analyze(rollout); // returns while the remediation is still running
String fix = result.agenticScope().readState("fix", ""); // waits for the remediation to complete
```

When such an agent fails:

- the error handler of the agentic system handles the failure, on the thread of the agent, and the `onAgentInvocationError` of its listener is notified. The root call has already returned its result, so no compensation runs for it.
- an `AgentMonitor` records the execution as failed, unless the error handler recovered the failure.
- reading the result of the failed agent throws its failure, until the next root call on the same memory id starts and drops it. A saved copy of the `AgenticScope` never contains it.

When such an agent suspends the agentic system, like an A2A client agent whose remote task needs more input:

- its pending response is left in the `AgenticScope`, as for a synchronous agent, and an agent reading its result suspends the agentic system as usual.
- when the root call returns without noticing the suspension, it cannot throw the `AgenticSystemSuspendedException` to its caller, so the `onAgenticSystemSuspended` of the listener of the agentic system is notified instead. The next root call on the same memory id resumes from the pending response once it is completed, or suspends again otherwise. The listener is notified before that agent is over, usually on its thread, so it must not call the agentic system on the same memory id itself, as explained below: make that call after the listener has returned, without waiting for it in the listener.

An asynchronous agent can also return the pending response as its result, like a [human-in-the-loop](#human-in-the-loop) step declared `async` whose response provider returns a `SuspendedResponse`. The agentic system then suspends once that response is in the `AgenticScope`, and at the latest where the result of the agent is read, so the agents that do not read it can still be invoked before. In this case the listener is not notified when the root call has already returned: the pending response is found with `pendingResponseIds()`, and the next root call on the same memory id suspends until it is completed.

An asynchronous agent can also read from the `AgenticScope` a response that another agent left and that is still to be completed, like the answer of a human. The `AgenticSystemSuspendedException` thrown by `readState` interrupts it, as it does for any other agent, also when the root call has already returned. Such an agent has not done its work, so its invocation stays recorded, and the next root call on the same memory id invokes it again with the same arguments, as it does for an asynchronous agent [lost with the JVM](#agenticscope-and-agentic-systems-recoverability): it completes if the response was completed in the meantime, and is interrupted again otherwise. As for any agent that can be invoked again, its side effects should be idempotent.

The `AgenticScope` and the later root calls behave as follows:

- an ephemeral `AgenticScope` is destroyed at the end of the root call as usual, so `beforeAgenticScopeDestroyed` is notified before the events of the asynchronous agents of that scope still running. These agents keep writing their results to it, where the caller can read them through a `ResultWithAgenticScope`.
- a persistent `AgenticScope` is saved at the end of the root call without the pending results, and again when each of them completes.
- a later root call on the same memory id waits for the asynchronous agents of the previous call still running before it starts, so that only one root call at a time runs on an `AgenticScope`. A caller invoking the same memory id again right after the previous call returned may therefore block until they complete. For the same reason an asynchronous agent must never call the agentic system on its own memory id: the call would wait for the agent making it. It is refused with an `IllegalStateException` when the agent makes it on the thread it runs on, but what the agent runs on another thread, like the agents of a parallel workflow that it calls, is not recognized as part of it, and the call then waits forever.

Also note that:

- asynchronous agents run on the default executor of LangChain4j, so their pending work is lost when the JVM exits. With a persistent `AgenticScope` it is done again: the scope records each asynchronous agent for as long as it runs, wherever it is in the agentic system, and the next root call on a scope loaded from the store invokes again the ones that had not completed, as described in the section on [recoverability](#agenticscope-and-agentic-systems-recoverability).
- an untyped agent, or a nested workflow without an interface of its own, receives the whole state as its input map. The result of an asynchronous agent that is still running is not in that map, unless the untyped agent declares it among its inputs: it is then awaited, as for a typed agent.
- when the root call ends while some asynchronous agents are still running, the `AgenticScope` logs their output keys at debug level. This tells whether the root call was blocked by an asynchronous agent or returned without waiting for it.
- the `output` function or the output key of the root agent reads the `AgenticScope` like any other agent does: an asynchronous agent whose result they read is awaited before the root call returns, as in the evening planner example above.
- whoever reads the result of an asynchronous agent that is still running waits for it, on its own thread: an agent taking that result as an argument, the `output` function, and also a planner that needs it to decide, like the [supervisor](#pure-agentic-ai), which waits for the response of the agent it invoked, and the [voting](#voting-agentic-pattern) one, which waits for the votes. That thread must not be one that the asynchronous agent needs in order to run. The default executor of LangChain4j starts a virtual thread for each task, so this cannot happen with it. With an executor of a limited number of threads [in its place](./non-blocking.md#controlling-the-executor-and-propagating-context), like a single-thread one, an agentic system that also runs on that executor can wait forever for an asynchronous agent queued behind it: this is the case of the agents of a parallel workflow without an executor of its own. Give such an executor more threads than can be waiting at once, or the parallel workflow its own executor.

## Streaming agents

In order to support streaming, it is also possible to create an agent that returns a `TokenStream` 

```java
public interface StreamingCreativeWriter {

    @UserMessage("""
            You are a creative writer.
            Generate a draft of a story no more than
            3 sentences long around the given topic.
            Return only the story and nothing else.
            The topic is {{topic}}.
            """)
    @Agent("Generates a story based on the given topic")
    TokenStream generateStory(@V("topic") String topic);
}
```

and then configure it to use a `StreamingChatModel`, so that the result can be consumed as it is being generated, instead of waiting for the completion of the agent invocation.

```java
StreamingCreativeWriter creativeWriter = AgenticServices.agentBuilder(StreamingCreativeWriter.class)
        .streamingChatModel(streamingBaseModel())
        .outputKey("story")
        .build();

TokenStream tokenStream = creativeWriter.generateStory("a family bakery that opens an online shop");
```

When used inside an agentic system, a streaming agent can propagate its streaming response to the whole system only if it is the last agent to be invoked. In all other cases it behaves like an asynchronous agent, so that the subsequent agents would need to wait for the completion of its streaming response to get and use its result.

For example, the following `StreamingReviewedWriter` agent 

```java
public interface StreamingReviewedWriter {
    @Agent
    TokenStream writeStory(@V("topic") String topic, @V("audience") String audience, @V("style") String style);
}
```

is implemented with a sequence of 3 streaming agents

```java
StreamingCreativeWriter creativeWriter = AgenticServices.agentBuilder(StreamingCreativeWriter.class)
        .streamingChatModel(streamingBaseModel())
        .outputKey("story")
        .build();

StreamingAudienceEditor audienceEditor = AgenticServices.agentBuilder(StreamingAudienceEditor.class)
        .streamingChatModel(streamingBaseModel())
        .outputKey("story")
        .build();

StreamingStyleEditor styleEditor = AgenticServices.agentBuilder(StreamingStyleEditor.class)
        .streamingChatModel(streamingBaseModel())
        .outputKey("story")
        .build();

StreamingReviewedWriter novelCreator = AgenticServices.sequenceBuilder(StreamingReviewedWriter.class)
        .subAgents(creativeWriter, audienceEditor, styleEditor)
        .outputKey("story")
        .build();
```

When this `novelCreator` agent is invoked

```java
TokenStream tokenStream = novelCreator.writeStory("a family bakery that opens an online shop", "young adults", "humorous");
```

the streaming responses of the first two agents are internally fully consumed before the invocation of the subsequent agents can start, and only the streaming response of the last `StyleEditor` agent is propagated as the streaming response of the whole `novelCreator` agent.

## Dynamic chat model selection

By default, an agent is bound to a single `ChatModel` at build time. However, there are scenarios where you may want to dynamically select which model to use at each invocation based on the current state of the agentic system. For example, you might want to use a cheaper, faster model for routine work and switch to a more capable one when quality thresholds demand it.

The `chatModel` method on `AgentBuilder` has an overload that accepts a `Function<AgenticScope, ChatModel>`:

```java
StoryEditor storyEditor = AgenticServices.agentBuilder(StoryEditor.class)
        .chatModel(scope -> {
            CritiqueResult critique = (CritiqueResult) scope.readState("critique");
            return critique != null && critique.score() > 7.8 ? enhancedModel() : baseModel();
        })
        .outputKey("story")
        .build();
```

The function receives the current `AgenticScope` and returns the `ChatModel` to use for the current invocation. In this example, a `StoryEditor` agent uses `baseModel()` by default, when the story to be edited has a critique score below 7.8 and there is still a lot to improve. It switches to `enhancedModel()` when the score exceeds that threshold and a better model could be necessary for the final refinements. The function is evaluated before every invocation, so the model can change across different invocations of the same agent.

The same dynamic selection is also possible for the `streamingChatModel` method.

## Error handling

In a complex agentic system, many things can go wrong, such as an agent failing to produce a result, an external tool not being available, or an unexpected error occurring during the execution of an agent.

For this reason, the `errorHandler` method allows you to provide the agentic system with an error handler that is a function transforming an `ErrorContext` defined as

```java
record ErrorContext(String agentName, AgenticScope agenticScope, AgentInvocationException exception) { }
```

into an `ErrorRecoveryResult` that can be any of 3 possibilities:

1. `ErrorRecoveryResult.throwException()` which is the default behavior and simply propagates the `Exception` causing the problem up to the root caller
2. `ErrorRecoveryResult.retry()` that retries the agent invocation, possibly after having taken some corrective actions. An agent that is itself an agentic system, like a nested workflow, is retried from its first subagent
3. `ErrorRecoveryResult.result(Object result)` that ignores the problems and returns the provided result as outcome of the failing agent.

For instance, if a necessary argument is omitted from the very first example of the sequential workflow

```java
UntypedAgent novelCreator = AgenticServices
        .sequenceBuilder()
        .subAgents(creativeWriter, audienceEditor, styleEditor)
        .outputKey("story")
        .build();

Map<String, Object> input = Map.of(
        // missing "topic" entry to trigger an error
        // "topic", "a family bakery that opens an online shop",
        "style", "humorous",
        "audience", "young adults"
);
```

the execution will fail with an exception like

```
dev.langchain4j.agentic.agent.MissingArgumentException: Missing argument: topic
```

To solve this problem, in this case it is possible to handle this error and recover from it configuring the agent with an appropriate `errorHandler` that provides the agenticScope with the missing argument as follows.

```java
UntypedAgent novelCreator = AgenticServices.sequenceBuilder()
        .subAgents(creativeWriter, audienceEditor, styleEditor)
        .errorHandler(errorContext -> {
            if (errorContext.agentName().equals("generateStory") &&
                    errorContext.exception() instanceof MissingArgumentException mEx && mEx.argumentName().equals("topic")) {
                errorContext.agenticScope().writeState("topic", "a family bakery that opens an online shop");
                errorRecoveryCalled.set(true);
                return ErrorRecoveryResult.retry();
            }
            return ErrorRecoveryResult.throwException();
        })
        .outputKey("story")
        .build();
```

The error handler is also invoked when an argument is available but cannot be converted to the declared type of the parameter of the agent, for instance when a supervisor passes a text where a number is expected, or an object that cannot be read as the declared record. In this case the exception of the `ErrorContext` is an `AgentInvocationException` whose message names the argument, like `Cannot read agent argument 'tags' as java.util.Set<com.example.Tag>`, and whose cause is the failure of the conversion. As for a missing argument, the handler can write a corrected value to the `AgenticScope` and retry, or return a result in place of the one of the failing agent.

## Cross-agent compensation

When an agentic system performs side effects through tools (e.g., database writes, API calls, financial transactions), a failure partway through the workflow can leave the system in an inconsistent state. Cross-agent compensation tries to solve, or at least mitigate, this problem: if any agent in the hierarchy fails, all previously successful tool invocations with a compensating action (a `@CompensateFor` method, or one set on the tool's `AiServiceTool`) are compensated in reverse order.

This builds on the per-agent tool compensation mechanism (see [Tools](tools.md#compensating-tool-actions)). While per-agent compensation handles tool errors within a single agent, cross-agent compensation handles agent-level failures across an entire hierarchy.

In order to enable this feature set `compensateOnError(true)` on the composed agent builder:

```java
UntypedAgent transferWorkflow = AgenticServices.sequenceBuilder()
        .subAgents(creditAgent, debitAgent, notificationAgent)
        .compensateOnError(true)
        .outputKey("result")
        .build();
```

If `notificationAgent` throws an exception, the tools invoked by `creditAgent` and `debitAgent` that have compensating actions will be compensated in reverse chronological order (last executed first).

The flag covers everything that the workflow invokes, also through the workflows nested in it, which do not need the flag themselves. A workflow that is invoked on its own compensates only if it has the flag itself.

An agent can be a subagent of several workflows. Its tools are compensated only when it runs inside a workflow built with `compensateOnError(true)`, directly or through an enclosing workflow, or when the agent itself is built with it. This is decided each time the agent is invoked: the same agent is compensated in the workflows that have the flag, and not in the others. The same holds for a workflow that is a subagent of several workflows.

An agent built with `compensateOnError(true)`, or declared with `@Agent(compensateOnError = true)`, compensates wherever it runs: when one of its own tools fails, the tool calls with a compensating action that it made before are rolled back, also in a workflow without the flag.

A failure starts the compensation only where it is enabled: when the agent or the tool that fails was invoked by a workflow that compensates, or when the tool that fails belongs to an agent built with the flag. So when a workflow without the flag contains a nested workflow with it, a failure inside the nested workflow is compensated, while a failure of another agent of the outer workflow, after the nested one completed, rolls nothing back.

A failing tool also starts the compensation, as soon as it fails: whether its error is sent to the LLM, or it fails the agent (for example with `ToolExecutionErrorHandler.failInvocation()`). This happens before the [error handler](#error-handling) of the agentic system decides how to go on, so the tools stay rolled back even if the error handler recovers with `ErrorRecoveryResult.retry()` or `ErrorRecoveryResult.result(...)`. When the error is sent to the LLM, no error handler runs: the agent and the agentic system go on, also to a successful end, with those tools rolled back. For example, if a tool of an agent fails, its error is sent to the LLM, and the LLM then calls that tool again with success, the tool calls with a compensating action that all agents (including this one) made before the failure are undone right away, and the workflow goes on. A retried agent runs again, but the agents that ran before it are not run again, so their tools are not called again.

Tools without a compensating action are simply skipped during compensation. A tool that is not a `@Tool`-annotated method, for example one configured with a `ToolSpecification` and a `ToolExecutor` or an MCP tool, has a compensating action when its `AiServiceTool` has one. The agent builder takes such tools only from a `ToolProvider` that returns them as `AiServiceTool`s: a tool given with `tools(Map<ToolSpecification, ToolExecutor>)` has no compensating action. [Tools](tools.md#compensating-actions-of-programmatically-defined-tools) shows such a tool provider. When a tool has both a `@CompensateFor` method and a compensating action on its `AiServiceTool`, the `@CompensateFor` method is used.

A rolled-back failure reaches every compensable tool of the hierarchy that ran before it, including the tools that **other agents** ran earlier, not only the ones of the failing agent. A [tool guardrail](tool-guardrails.md#compensation) that rejects a call or turns a tool result into an error result is a failure like a tool that throws. The tools of the failing agent are rolled back with the reason `TOOL_INPUT_GUARDRAIL_FAILED` or `TOOL_OUTPUT_GUARDRAIL_FAILED` in their `ToolCompensatedEvent`, and the tool whose output was rejected is compensated with its original result. The tools that other agents ran earlier are rolled back like for any other failure of the hierarchy: their compensating actions run, without a reason and without a `ToolCompensatedEvent`. A guardrail rewrite that keeps `isError == false` rolls nothing back.

Compensating actions can be set on the tool's `AiServiceTool` or defined on tool classes using `@CompensateFor`, as in per-agent tool compensation:

```java
public class AccountService {

    @Tool("Credits the given amount to the account")
    String credit(@P(name = "amount") int amount) {
        // perform the credit
        return "credited " + amount;
    }

    @CompensateFor("credit")
    void reverseCredit(int amount) {
        // reverse the credit
    }
}
```

Note that the compensating actions are executed with a best-effort policy: if one of them fails (it throws an exception, or its asynchronous result completes with an error), the error is logged and the remaining compensations continue. The rollback has no timeout, so a compensating action that can hang should apply its own.

## Tool guardrails

The builder of an AI agent has setters for [tool guardrails](tool-guardrails.md) that apply to every tool of
the agent: `toolInputGuardrails(...)`, `toolInputGuardrailClasses(...)`, `toolOutputGuardrails(...)` and
`toolOutputGuardrailClasses(...)`, which take varargs (unlike `AiServices`, there are no `List` variants), and
`toolInputGuardrailsConfig(...)` / `toolOutputGuardrailsConfig(...)`. They are passed to the `AiServices` of the
agent, and run together with the
`@ToolInputGuardrails` and `@ToolOutputGuardrails` annotations of the tool classes (all of them run, they do not
replace each other, unlike `inputGuardrails(...)` and `outputGuardrails(...)`):

```java
CreativeWriter creativeWriter = AgenticServices.agentBuilder(CreativeWriter.class)
        .chatModel(chatModel)
        .tools(new WebTools())
        .toolOutputGuardrails(new InjectionOutputGuardrail())
        .build();
```

Tool guardrails only run for the tools that an AI agent calls for its LLM. An
[MCP tool agent](#mcp-based-tool-agents) calls its MCP tool directly, so no tool guardrail checks what it returns: to
check that, add an [input guardrail](guardrails.md#input-guardrails) (`inputGuardrails(...)`) to the AI agent
that reads its output.

In a Quarkus application, the tool guardrail methods of the agent builder are not applied yet: the Quarkus LangChain4j
extension builds the AI Services of the agents, with its own tool loop and its own tool guardrails (see
[Tool Guardrails](tool-guardrails.md)).

## Observability

Tracking and logging the agents' invocations can be crucial for debugging and understanding the aggregate behavior of the whole agentic system in which those agents participate. For this reason, the `langchain4j-agentic` module allows you to register an `AgentListener` through the `listener` method of the agent builders, that is notified of all agents invocations and their results, and it is defined as follows:

```java
public interface AgentListener {

    default void beforeAgentInvocation(AgentRequest agentRequest) { }
    default void afterAgentInvocation(AgentResponse agentResponse) { }
    default void onAgentInvocationError(AgentInvocationError agentInvocationError) { }
    default void onAgentSkipped(AgentSkipped agentSkipped) { }

    default void afterAgenticScopeCreated(AgenticScope agenticScope) { }
    default void beforeAgenticScopeDestroyed(AgenticScope agenticScope) { }
    default void afterAgenticScopeRolledBack(AgenticScope agenticScope, AgenticScopeCheckpoint checkpoint) { }

    default void onAgenticSystemSuspended(AgenticScope agenticScope) { }

    default void beforeAgentToolExecution(BeforeAgentToolExecution beforeAgentToolExecution) { }
    default void afterAgentToolExecution(AfterAgentToolExecution afterAgentToolExecution) { }

    default void onAgentAiServiceEvent(AgentAiServiceEvent agentAiServiceEvent) { }
    default void onPlannerModelResponse(PlannerModelResponse plannerModelResponse) { }

    default boolean inheritedBySubagents() {
        return false;
    }
}
```

Note that all methods of this interface have a default empty implementation, so that it is possible to implement only the methods of interest. This will also allow you to add new methods in future releases without breaking existing implementations.

For instance the following configuration of the `CreativeWriter` agent will log to the console when it is invoked and what is the story it generated.

```java
CreativeWriter creativeWriter = AgenticServices.agentBuilder(CreativeWriter.class)
        .chatModel(baseModel())
        .outputKey("story")
        .listener(new AgentListener() {
            @Override
            public void beforeAgentInvocation(AgentRequest request) {
                System.out.println("Invoking CreativeWriter with topic: " + request.inputs().get("topic"));
            }
        
            @Override
            public void afterAgentInvocation(AgentResponse response) {
                System.out.println("CreativeWriter generated this story: " + response.output());
            }
        })
        .build();
```

These listener methods receive as argument respectively an `AgentRequest` and an `AgentResponse` that provide useful information about the agent invocation, like its name, the inputs it received and the output it produced, together with the instance of the `AgenticScope` used for that invocation. Note that these methods are invoked in the same thread used to also perform the agent invocation, so they are synchronous with it and should not perform long blocking operations.

For an AI agent, the `chatRequest()` and `chatResponse()` methods of the `AgentResponse` also return the last request that the agent sent to its chat model during that invocation and the response it received, with the token usage of all the model calls of the invocation, for instance when the agent called some tools. For a decision agent, the `decisionResponse()` method returns the response of its decision model. These methods return `null` for the other kinds of agents, and `chatRequest()` and `chatResponse()` also return `null` for an agent returning a `TokenStream`, whose model call completes only after its invocation has been reported.

When an agent is skipped, because its [activation condition](#activation-conditions) is false or because it is [optional](#optional-agents) and one of its arguments is missing, none of these methods is invoked for it, and the `onAgentSkipped` method receives instead an `AgentSkipped` with the skipped agent and the reason of the skip.

The `onAgentAiServiceEvent` method receives the [AI Service events](observability.md#ai-service-observability) of an LLM-based agent, like each request sent to the model, the response received from it, the tool executions and the final completion or error, wrapped in an `AgentAiServiceEvent` that also provides the agent that produced the event, from which its parent agents can be reached, and its `AgenticScope`. For instance, the following listener, registered on the root of an agentic system and inherited by all its subagents, logs the token usage of every model call of its AI agents together with the name of the agent that made it:

```java
UntypedAgent novelCreator = AgenticServices.sequenceBuilder()
        .subAgents(creativeWriter, audienceEditor, styleEditor)
        .outputKey("story")
        .listener(new AgentListener() {
            @Override
            public void onAgentAiServiceEvent(AgentAiServiceEvent event) {
                if (event.aiServiceEvent() instanceof AiServiceResponseReceivedEvent response) {
                    System.out.println(event.agentName() + " used " + response.response().tokenUsage());
                }
            }

            @Override
            public boolean inheritedBySubagents() {
                return true;
            }
        })
        .build();
```

These events are notified between the `beforeAgentInvocation` and the `afterAgentInvocation` or `onAgentInvocationError` of the agent, on the thread that produces them, which for a streaming or asynchronous agent can be different from the thread invoking the agent. The `AiServiceInvocationSummaryEvent` is not notified to `AgentListener`s, since it only aggregates other events.

Listeners already written for AI Services can be reused for agents through `AgentListener.forAiServiceListeners`, which creates an `AgentListener` notifying each of them of the events of its own event class, as an AI Service does. Its first argument tells whether the listener is also inherited by the subagents:

```java
UntypedAgent novelCreator = AgenticServices.sequenceBuilder()
        .subAgents(creativeWriter, audienceEditor, styleEditor)
        .outputKey("story")
        .listener(AgentListener.forAiServiceListeners(true, tokenUsageListener, toolExecutionListener))
        .build();
```

These listeners receive the AI Service events themselves; implement `onAgentAiServiceEvent` when you also need the agent that produced them.

Some agentic patterns also call a model themselves to decide what to do: the [supervisor](#supervisor-design-and-customization) asks its chat model which subagent to invoke next (and, depending on its configuration, to score its responses or to summarize its context), the [decision router](#decision-router-agentic-pattern), the [confidence cascade](#confidence-cascade-agentic-pattern) and the [decision scheduler](#decision-scheduler-agentic-pattern) ask a decision model, and the [peer-to-peer](#peer-to-peer-agentic-pattern) pattern can ask a chat model to extract the values of its variables from the request. These calls are not made by an AI agent, so they produce no AI Service event and are not part of any `AgentResponse`. They are notified instead to the `onPlannerModelResponse` method, which receives a `PlannerModelResponse` providing the agent running the pattern, its `AgenticScope` and the response of the model: `chatResponse()` returns the response of a chat model and `decisionResponse()` the one of a decision model, with its answers and their probabilities, each of them being `null` for the other kind of model, while `tokenUsage()` and `modelName()` work for both. For instance, adding this method to the former listener also logs the tokens that these patterns spend to orchestrate their subagents, when the agentic system contains any of them:

```java
@Override
public void onPlannerModelResponse(PlannerModelResponse response) {
    System.out.println(response.agentName() + " used " + response.tokenUsage() + " to decide what to do");
}
```

This method is invoked once for each model call, on the thread running the pattern, as soon as the model returns and before the pattern acts on its response, so it is also notified when the invocation of the pattern later fails. A [custom pattern](#custom-agentic-patterns) calling a model reports its responses in the same way.

`AgentListener`s have 2 important properties, they are:
- **composable**, meaning that you can register multiple listeners to the same agent, by invoking the `listener` method more than once. They nest like interceptors: `beforeAgentInvocation`, `beforeAgentToolExecution`, `afterAgenticScopeCreated` and `afterAgenticScopeRolledBack`, as well as the events notified between them and their counterparts, are notified to the listeners in the order they were registered, while `afterAgentInvocation`, `onAgentInvocationError`, `afterAgentToolExecution`, `beforeAgenticScopeDestroyed` and `onAgenticSystemSuspended` are notified in the reverse order. So a listener that makes some context current when an agent starts and restores the previous one when it ends gives the listeners registered after it that context in both callbacks. The listeners inherited from a parent agent count as registered before the agent's own;
- **optionally hierarchical**, meaning that by default they are only local to the agent where they are directly registered, but they can also be inherited by all its subagents, simply making its `inheritedBySubagents` method to return `true`. In that case a listener registered on a top level agent will also be notified of the invocations to all its subagents at any level and composed with all listeners that these subagents could have registered on their own.

### Monitoring

Leveraging the observability features provided by the `AgentListener` interface, the `langchain4j-agentic` module also provides a built-in implementation of this interface, configured to be inherited by all subagents, named `AgentMonitor`, having the goal of recording all agents invocations in an in-memory tree structure, allowing to inspect the sequence of invocations and their results during or after the execution of the agentic system. This monitor can be registered as a listener to the root agent of the agentic system using the `listener` method of the agent builder.

To provide a more comprehensive example, let's reconsider the loop workflow intended to generate and iteratively refine a story until it meets the required style quality, and register a few listeners on it, including an `AgentMonitor`.

```java
AgentMonitor monitor = new AgentMonitor();

CreativeWriter creativeWriter = AgenticServices.agentBuilder(CreativeWriter.class)
        .listener(new AgentListener() {
            @Override
            public void beforeAgentInvocation(AgentRequest request) {
                System.out.println("Invoking CreativeWriter with topic: " + request.inputs().get("topic"));
            }
        })
        .chatModel(baseModel())
        .outputKey("story")
        .build();

StyleEditor styleEditor = AgenticServices.agentBuilder(StyleEditor.class)
        .chatModel(baseModel())
        .outputKey("story")
        .build();

StyleScorer styleScorer = AgenticServices.agentBuilder(StyleScorer.class)
        .name("styleScorer")
        .chatModel(baseModel())
        .outputKey("score")
        .build();

UntypedAgent styleReviewLoop = AgenticServices.loopBuilder()
        .subAgents(styleScorer, styleEditor)
        .maxIterations(5)
        .exitCondition(agenticScope -> agenticScope.readState("score", 0.0) >= 0.8)
        .build();

UntypedAgent styledWriter = AgenticServices.sequenceBuilder()
        .subAgents(creativeWriter, styleReviewLoop)
        .listener(monitor)
        .listener(new AgentListener() {
            @Override
            public void afterAgentInvocation(AgentResponse response) {
                if (response.agentName().equals("styleScorer")) {
                    System.out.println("Current score: " + response.output());
                }
            }
        })
        .outputKey("story")
        .build();
```

Here a first listener is registered directly on the `creativeWriter` agent, so that it logs the request topic for the story to be generated only when that agent is invoked. A second listener is registered on the top level `styledWriter` agent, so that it will be also invoked for all subagents in the hierarchy of that agent at any level. That is why the `afterAgentInvocation` method of that listener checks if the agent being invoked is the `styleScorer`, and only in that case it logs the current score assigned to the style of the generated story.

Finally, the `AgentMonitor` instance is also registered, and automatically composed with the other 2 listeners, as a further listener to the `styledWriter` top level agent, so that it can track all agents invocations in the whole agentic system. 

When invoking the `styledWriter` agent as follows:

```java
Map<String, Object> input = Map.of(
        "topic", "a family bakery that opens an online shop",
        "style", "comedy");
String story = styledWriter.invoke(input);
```

the `AgentMonitor` records all agents invocations in a tree structure that also keeps track of the start time, finish time, duration, tokens, inputs and output of each agent invocation. For an AI agent, the `tokenUsage()` method of its `AgentInvocation` returns the total of all its LLM calls, for instance the calls of a tool loop, and `modelName()` returns the name of the model that answered them, as reported by the provider in the response metadata, so it is empty for workflow and non-AI agents, for providers not reporting it, and when the calls were answered by different models.

The patterns that call a model themselves, as discussed in the [observability](#observability) section, like the supervisor, the decision router, the confidence cascade, the decision scheduler and the peer-to-peer pattern, also report the tokens of those calls: the `tokenUsage()` and `totalTokenCount()` methods of their `AgentInvocation` return the total of the model calls made by the pattern itself, and `modelName()` returns the name of the model that answered them, or nothing when they were answered by different models. This is what the pattern spent to orchestrate its subagents and it does not include the tokens of the subagents, which are reported by their own invocations, so the invocation of a workflow that calls no model, like a sequence or a loop, still has no tokens. These three methods can be called at any time, and for a pattern they return what its model calls consumed so far: also while its invocation is still in progress or [suspended](#agenticscope-and-agentic-systems-recoverability), and after it failed, so the tokens that a pattern spent before failing are not lost. When a pattern is suspended and then resumed, the model calls made before the suspension are counted too. The tokens of an AI agent or of a decision agent are instead known only when its invocation completes: until then, and when it fails, these methods return nothing. The additional model call that summarizes the context of an AI agent configured with `summarizedContext` is not counted in the tokens of that agent.

At this point it is possible to retrieve the recorded executions from the monitor and for instance print it to the console for inspection.

```java
MonitoredExecution execution = monitor.successfulExecutions().get(0);
System.out.println(execution);
```

so it will reveal the nested sequence of agents invocations necessary to generate and refine the story, like it follows:

```
AgentInvocation{agent=Sequential, startTime=2026-03-18T17:27:28.099439515, finishTime=2026-03-18T17:27:38.683498783, duration=10584 ms, tokens=0, inputs={topic=a family bakery..., style=comedy}, output=When the Novak f...}
|=> AgentInvocation{agent=generateStory, startTime=2026-03-18T17:27:28.101252287, finishTime=2026-03-18T17:27:31.033561726, duration=2932 ms, tokens=127, inputs={topic=a family bakery...}, output=When the Novak f...}
|=> AgentInvocation{agent=reviewLoop, startTime=2026-03-18T17:27:31.035952285, finishTime=2026-03-18T17:27:38.683438433, duration=7647 ms, tokens=0, inputs={score=0.8, topic=a family bakery..., style=comedy, story=When the Novak f...}, output=null}
    |=> AgentInvocation{agent=scoreStyle, iteration=0, startTime=2026-03-18T17:27:31.036155107, finishTime=2026-03-18T17:27:31.671478699, duration=635 ms, tokens=152, inputs={style=comedy, story=When the Novak f...}, output=0.2}
    |=> AgentInvocation{agent=editStory, iteration=0, startTime=2026-03-18T17:27:31.671711250, finishTime=2026-03-18T17:27:38.182881941, duration=6511 ms, tokens=491, inputs={style=comedy, story=When the Novak f...}, output=When the Novak f...}
    |=> AgentInvocation{agent=scoreStyle, iteration=1, startTime=2026-03-18T17:27:38.183021641, finishTime=2026-03-18T17:27:38.683085876, duration=500 ms, tokens=439, inputs={style=comedy, story=When the Novak f...}, output=0.8}
```

Finally, using the static `generateReport` method exposed by `HtmlReportGenerator` class, it is also possible to generate a visual HTML report of the data collected by the `AgentMonitor` for both the topology of the agentic system and the recorded executions. For instance, generating this report for the former execution: 

```java
HtmlReportGenerator.generateReport(monitor, Path.of("review-loop.html"));
```

will produce a report file `review-loop.html` in the current working directory similar to this:

![HTML report generated from the AgentMonitor for the review loop: the topology of the agentic system and the execution of each agent, with timings, models and tokens](/img/agent-monitor.png)

It is also possible to generate the topology and execution sections independently. To generate only the topology of the agentic system, without any execution data:

```java
HtmlReportGenerator.generateTopology(styledWriter, Path.of("topology.html"));
```

Conversely, to generate only the execution history recorded by the monitor, without the topology section:

```java
HtmlReportGenerator.generateExecution(monitor, Path.of("execution.html"));
```

This last method also supports filtering by memory id, for instance `HtmlReportGenerator.generateExecution(monitor, memoryId, path)`, while all methods have overloads that return the HTML as a `String` instead of writing to a file.

In the execution history, the "Model" and "Tokens" columns of each row show the model and the tokens of that agent alone. For a pattern calling a model itself, like a supervisor, they are the ones of its own model calls, and not the total of the rows of its subagents listed below it. They are also shown for an execution that failed or is still in progress, with what the pattern spent until then.

An agent skipped because of its [activation condition](#activation-conditions), or because it is optional and an argument is missing, is recorded by the `AgentMonitor` as a finished invocation with no duration, placed under its parent where it would have run, and with the right iteration index inside a loop. Its `skipped()` method returns `true` and `skipReason()` tells why it was skipped. The HTML report shows it in the execution history with a "skipped" badge and the reason, without any timeline bar, while the topology labels each agent having an activation condition with "if:" followed by the description of the condition, in addition to the "when:" labels of the branches of a conditional workflow.

When the agentic system is [suspended](#agenticscope-and-agentic-systems-recoverability), for instance by a human-in-the-loop step returning a `SuspendedResponse`, its execution stays among the ongoing ones of the `AgentMonitor`, and the invocations of the root agent and of the workflows containing the suspended step stay in progress, marked as suspended: their `suspended()` method returns `true`, like the `suspended()` method of the `MonitoredExecution`. The invocation of the step waiting for the human is recorded as finished, and an agent still running in another branch of a parallel workflow is reported as suspended too, until it completes. Since the system is resumed by invoking the root agent again, those agents continue their recorded invocations instead of starting new ones, so once they finish their `duration()` spans the wait, which `suspendedDuration()` tells apart from the time spent running; a loop containing the step waiting for a human is suspended once per iteration. An invocation still in progress throws an `IllegalStateException` from `duration()` and `output()`, while `suspendedDuration()` can be called at any time. The HTML report labels a suspended execution as "suspended" instead of "running".

You can find out which sessions are waiting and for what:

```java
MonitoredExecution execution = monitor.ongoingExecutionFor("order-12345");
if (execution != null && execution.suspended()) {
    Set<String> waitingFor = execution.agenticScope().pendingResponseIds();
    Duration waited = execution.topLevelInvocations().suspendedDuration();
}
```

An invocation that the resumed run does not continue, like a branch of a router whose condition changed, stays unfinished, and the execution ends with its root agent. The same happens to an asynchronous agent that suspends the system after the root call returned: the execution is recorded as finished and the root call resuming it as a new one. A monitor created after the suspension, for instance after a crash and a restart, has no record of it and records the resumed call as a new execution. When a suspended `AgenticScope` is [rolled back](#checkpoints-rollback-and-fork) to one of its checkpoints, the monitor forgets its suspended execution, as it does when the scope is evicted: the scope is no longer waiting where that execution stopped, so the next root call on its memory id is recorded as a new execution.

By default, `AgentMonitor` retains up to 100 sessions (distinct memory IDs) per outcome (successful and failed, independently). When the limit is exceeded, the oldest sessions are evicted automatically. This makes it safe to attach a monitor to a long-lived singleton agent without risking unbounded memory growth from finished sessions. The limit does not apply to ongoing executions: an execution that stays suspended, because it is never resumed, is kept until its scope is evicted with `evictAgenticScope`, when the monitor drops it, since nothing can resume it anymore, and a later call on that memory id starts a new execution.

The retention limit can be changed at any time via `setMaxRetainedSessions`. If the new limit is lower than the current number of retained sessions, excess entries are evicted immediately:

```java
monitor.setMaxRetainedSessions(20);
```

Setting it to `0` disables retention entirely — listener callbacks still fire, but nothing is kept in memory. To explicitly remove all retained sessions, use the `clear()` method:

```java
monitor.clear();
```

Both operations leave ongoing (in-flight) executions unaffected.

Another alternative to manually creating an `AgentMonitor` and registering it as a listener, is making your agent service interface to extend the `MonitoredAgent` one. When doing so, the builder automatically creates and registers an `AgentMonitor` as a listener, and this monitor becomes accessible directly from the agent instance via the `agentMonitor()` method.

For example, the sequence agent defined in the previous examples can be turned into a typed and monitored agent by defining an interface `StyledWriter` that also extends the `MonitoredAgent` interface:

```java
public interface StyledWriter extends MonitoredAgent {
    @Agent("Write a creative story about the given topic")
    String generateStoryWithStyle(@V("topic") String topic, @V("style") String style);
}
```

When building this agent, there is no need to explicitly create or register an `AgentMonitor`:

```java
StyledWriter styledWriter = AgenticServices.sequenceBuilder(StyledWriter.class)
        .subAgents(creativeWriter, styleReviewLoop)
        .outputKey("story")
        .build();
```

The monitor is automatically registered and can be retrieved at any time from the agent itself:

```java
AgentMonitor monitor = styledWriter.agentMonitor();
```

## Declarative API

All the workflow patterns discussed so far can be defined using a declarative API, which allows you to define workflows in a more concise and readable way. The `langchain4j-agentic` module provides a set of annotations that can be used to define agents and their workflows in a more declarative style.

For instance the `EveningPlannerAgent` implementing the parallel workflow programmatically defined in the previous section can be rewritten using the declarative API as follows:

```java
public interface EveningPlannerAgent {

    @ParallelAgent( outputKey = "plans", 
            subAgents = { FoodExpert.class, MovieExpert.class })
    List<EveningPlan> plan(@V("mood") String mood);

    @ParallelExecutor
    static Executor executor() {
        return Executors.newFixedThreadPool(2);
    }

    @Output
    static List<EveningPlan> createPlans(@V("movies") List<String> movies, @V("meals") List<String> meals) {
        List<EveningPlan> moviesAndMeals = new ArrayList<>();
        for (int i = 0; i < movies.size(); i++) {
            if (i >= meals.size()) {
                break;
            }
            moviesAndMeals.add(new EveningPlan(movies.get(i), meals.get(i)));
        }
        return moviesAndMeals;
    }
}
```

In this case the static method annotated with `@Output` is used to define how to combine the outputs of the subagents into a single result, exactly in the same way how this has been done passing a function of the `AgenticScope` to the `output` method.

Once this interface is defined, it is possible to create an instance of the `EveningPlannerAgent` using the `AgenticServices.createAgenticSystem()` method, and then use it exactly as before.

```java
EveningPlannerAgent eveningPlannerAgent = AgenticServices
        .createAgenticSystem(EveningPlannerAgent.class, BASE_MODEL);
List<EveningPlan> plans = eveningPlannerAgent.plan("romantic");
```

Similarly to what demonstrated for the `@Output` annotation, annotating other `static` methods in the interface defining the agentic pattern with one of the following annotations, it is possible to declaratively configure the agentic system, like for instance the executor to be used for parallel agents, the exit condition for loop agents, and so on. The list of annotations available to this purpose follows:

| Annotation Name          | Description                                                                                                                       |
|--------------------------|-----------------------------------------------------------------------------------------------------------------------------------|
| `@Output`                | Assemble the output to be returned by this agentic pattern, putting together different states of the `AgenticScope`.              |
| `@ActivationCondition`   | Without a value, the [activation condition](#activation-conditions) of this agentic pattern, not allowed on the `ConditionalAgent`. With a value, only available on the `ConditionalAgent` to define an activation predicate for one or more sub-agents. It must return a `boolean` |
| `@BeforeCall`            | Action invoked before calling this agentic pattern, it can be useful to initialize the state of the `AgenticScope`.               |
| `@ErrorHandler`          | Action invoked when an error occurs during the agent's operation, allowing for custom error handling logic.                       |
| `@ExitCondition`         | Only available on the `LoopAgent` to define an exit predicate for the loop, it must return a `boolean`                            |
| `@ParallelExecutor`      | Only available on the `ParallelAgent` and `ParallelMapperAgent` to specify the executor used to run the sub-agents in parallel.   |
| `@AgentListenerSupplier` | Returns the `AgentListener` registered on this agentic pattern.                                                                   |
| `@AgenticScopeStoreSupplier` | Returns the [`AgenticScopeStore`](#agenticscope-registry-and-persistence) where the `AgenticScope`s of this agentic pattern are persisted. |
| `@PlannerSupplier`       | Returns the `Planner` implementation used by this agentic pattern.                                                                |
| `@SupervisorRequest`     | Only available on the `SupervisorAgent` to define the request that will be sent to the supervisor.                                |


In the former example the `AgenticServices.createAgenticSystem()` method is also provided with a `ChatModel` that by default is used to create all the subagents in this agentic system, However it is also possible to optionally specify a different `ChatModel` for a given subagent, adding to its definition a static method annotated with `@ChatModelSupplier` returning the `ChatModel` to be used with that agent. For instance the `FoodExpert` agent can define its own `ChatModel` as follows:

```java
public interface FoodExpert {

    @UserMessage("""
        You are a great evening planner.
        Propose a list of 3 meals matching the given mood.
        The mood is {{mood}}.
        For each meal, just give the name of the meal.
        Provide a list with the 3 items and nothing else.
        """)
    @Agent(outputKey = "meals")
    List<String> findMeal(@V("mood") String mood);

    @ChatModelSupplier
    static ChatModel chatModel() {
        return FOOD_MODEL;
    }
}
```

In a very similar way, annotating other `static` methods in the agent interface, it is possible to declaratively configure other aspects of the agent like its chat memory, the tools it can use, and so on. Note that while the former list of annotations only applies to agentic pattern, it makes sense to use the annotations listed below only for LLM-based final agents, with the exception of `@AgentListenerSupplier` that allows to register listeners on both agentic patterns and final agents. Also, since the supervisor pattern is the only one to use an LLM internally, it is possible to use on it the annotations that allow to configure the `ChatModel` used by the supervisor itself, like `@ChatModelSupplier` and `@ChatMemoryProviderSupplier,`. Those methods must have no arguments unless differently specified in the following table, and, like every static helper method, they can be `private static`, so that they are not part of the public API of the agent. The list of annotations available to this purpose follows:

| Annotation Name               | Description                                                                                                                                                   |
|-------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `@ChatModelSupplier`          | Returns the `ChatModel` to be used by this agent. It could be both a fixed model, if the method has no argument or only arguments provided by a `SupplierParameterResolver`, or a function of the `AgenticScope`.         |
| `@StreamingChatModelSupplier` | Returns the `StreamingChatModel` to be used by this agent. It could be both a fixed model, if the method has no argument or only arguments provided by a `SupplierParameterResolver`, or a function of the `AgenticScope` |
| `@DecisionModelSupplier`      | Returns the `DecisionModel` to be used by a [decision agent](#decision-agents). It could be both a fixed model, if the method has no argument or only arguments provided by a `SupplierParameterResolver`, or a function of the `AgenticScope`. |
| `@DecisionThresholdSupplier`  | Returns the threshold of the `boolean` answers of a [decision agent](#decision-agents), as a `double`. It takes the `ThresholdContext` describing the question and is invoked at every invocation. |
| `@ChatMemorySupplier`         | Returns the `ChatMemory` to be used by this agent.                                                                                                            |
| `@ChatMemoryProviderSupplier` | Returns the `ChatMemoryProvider` to be used by this agent.<br/>This method requires as argument an `Object` to be used as the memoryId of the created memory. |
| `@ContentRetrieverSupplier`   | Returns the `ContentRetriever` to be used by this agent.                                                                                                      |
| `@AgentListenerSupplier`      | Returns the `AgentListener` to be used by this agent.                                                                                                         |
| `@RetrievalAugmentorSupplier` | Returns the `RetrievalAugmentor` to be used by this agent.                                                                                                    |
| `@ToolsSupplier`              | Returns the tool or set of tools to be used by this agent.<br/> It can return either a single `Object` or a `Object[]`                                        |
| `@ToolProviderSupplier`          | Returns the `ToolProvider` to be used by this agent.                                                                                                          |
| `@HallucinatedToolNameStrategySupplier`  | Answers the calls to a tool that doesn't exist. It takes the `ToolExecutionRequest` and returns the `ToolExecutionResultMessage` sent back to the LLM.        |
| `@ToolSearchStrategySupplier`    | Returns the `ToolSearchStrategy` used by this agent to discover its tools.                                                                                    |
| `@SystemMessageProviderSupplier` | Provides a dynamic system message. The method receives the memoryId as an `Object` and returns a `String`.                                                    |
| `@UserMessageProviderSupplier`   | Provides a dynamic user message. The method receives the memoryId as an `Object` and returns a `String`.                                                      |

By default an agent fails when the LLM calls a tool that doesn't exist. A method annotated with `@HallucinatedToolNameStrategySupplier` answers such a call instead, so that the LLM can correct itself. It applies only to the AI agent declaring it: declaring it on a workflow, supervisor or planner agent is a configuration error.

```java
public interface Assistant {

    @Agent
    String assist(@V("request") String request);

    @HallucinatedToolNameStrategySupplier
    static ToolExecutionResultMessage onUnknownTool(ToolExecutionRequest request) {
        return ToolExecutionResultMessage.from(request, "There is no tool named " + request.name());
    }
}
```

To give another example of this declarative API, let's redefine through it the `ExpertsAgent` demonstrated in the conditional workflow section.

```java
public interface ExpertsAgent {

    @ConditionalAgent(outputKey = "response", 
            subAgents = { MedicalExpert.class, TechnicalExpert.class, LegalExpert.class })
    String askExpert(@V("request") String request);

    @ActivationCondition(MedicalExpert.class)
    static boolean activateMedical(@V("category") RequestCategory category) {
        return category == RequestCategory.MEDICAL;
    }

    @ActivationCondition(TechnicalExpert.class)
    static boolean activateTechnical(@V("category") RequestCategory category) {
        return category == RequestCategory.TECHNICAL;
    }

    @ActivationCondition(LegalExpert.class)
    static boolean activateLegal(@V("category") RequestCategory category) {
        return category == RequestCategory.LEGAL;
    }
}
```

In this case the value of the `@ActivationCondition` annotation refers to the set of agents classes that are activated when the method annotated with it returns `true`. On a conditional agent every `@ActivationCondition` must have a value: one without value, which on any other agent would be its own [activation condition](#activation-conditions), is rejected with an `AgenticSystemConfigurationException` when the agentic system is created. The same happens when two conditions name the same subagent, except that a condition declared by a type replaces the ones naming the same subagent that the type inherits, as any [static helper](#helper-objects) does.

Note that it is also possible to mix the programmatic and declarative styles of defining agents and agentic systems, so that an agent can be configured partially using annotations and partially using the agent builders. It is also allowed to completely define an agent declaratively and then programmatically implement an agentic system using the agent's class as a subagent. For instance, it would be possible to declaratively define the `CreativeWriter` and `AudienceEditor` agents as follows:

```java
public interface CreativeWriter {

    @UserMessage("""
            You are a creative writer.
            Generate a draft of a story long no more than 3 sentence around the given topic.
            Return only the story and nothing else.
            The topic is {{topic}}.
            """)
    @Agent(description = "Generate a story based on the given topic", outputKey = "story")
    String generateStory(@V("topic") String topic);

    @ChatModelSupplier
    static ChatModel chatModel() {
        return baseModel();
    }
}

public interface AudienceEditor {

    @UserMessage("""
        You are a professional editor.
        Analyze and rewrite the following story to better align with the target audience of {{audience}}.
        Return only the story and nothing else.
        The story is "{{story}}".
        """)
    @Agent(description = "Edit a story to better fit a given audience", outputKey = "story")
    String editStory(@V("story") String story, @V("audience") String audience);

    @ChatModelSupplier
    static ChatModel chatModel() {
        return baseModel();
    }
}
```

and then programmatically concatenating them in a sequence simply using their classes as subagents.

```java
UntypedAgent novelCreator = AgenticServices.sequenceBuilder()
        .subAgents(CreativeWriter.class, AudienceEditor.class)
        .outputKey("story")
        .build();

Map<String, Object> input = Map.of(
        "topic", "a family bakery that opens an online shop",
        "audience", "young adults"
);

String story = (String) novelCreator.invoke(input);
```

### Helper objects

The methods annotated with `@Output`, `@ExitCondition`, `@ActivationCondition`, `@ChatModelSupplier` and the other annotations of the two tables above are the *helper methods* of an agent. In an agent interface they are static. They can also be instance methods of the *helper objects* of the agent: plain objects that an integration provides for each agent type through the `helperObjectsResolver` of an `AgentConfigurator`, built with `AgentConfigurator.builder()`. This is how a dependency injection container, like the Quarkus extension, keeps the helpers of an agent on a bean, with its injected fields and its interceptors: there the agent class itself is its own helper object. For instance the `EveningPlannerAgent` above can get its listener from a helper object holding it, instead of a static method creating it:

```java
public class PlannerHelpers {

    private final AgentListener listener; // in a container, an injected bean

    public PlannerHelpers(AgentListener listener) {
        this.listener = listener;
    }

    @AgentListenerSupplier
    AgentListener listener() {
        return listener;
    }
}

AgentConfigurator configurator = AgentConfigurator.builder()
        .helperObjectsResolver(agentType -> agentType == EveningPlannerAgent.class
                ? List.of(new PlannerHelpers(new AgentMonitor()))
                : List.of())
        .build();
EveningPlannerAgent eveningPlannerAgent = AgenticServices
        .createAgenticSystem(EveningPlannerAgent.class, BASE_MODEL, configurator);
```

The resolver is called once for each agent that the system builds, and the objects it returns are shared by all the invocations of the agent. An instance helper takes the same parameters as the static form: values read from the `AgenticScope`, the parameters provided by the framework, like `@LoopCounter` or the `ErrorContext`, and the ones resolved through a `SupplierParameterResolver`. The rules are the following:

- for one annotation an agent has one helper: two static methods declared by the same type, a static method of the agent type together with an instance method of a helper object, or two helper objects with the same annotation, is a configuration error, except for the annotations allowed several times on an agent, like `@ActivationCondition` with a value on a conditional agent, as long as no two of them name the same subagent;
- a static helper declared by a type hides the static helpers with the same annotation of its superclasses and interfaces, whatever the names and the parameters of the methods: an agent extending a base interface that provides, for instance, a `@ChatModelSupplier` replaces it by declaring its own. Two static helpers inherited from types that are not one a subtype of the other are a configuration error, which the agent settles by declaring its own helper, hiding both. On a conditional agent an `@ActivationCondition` hides only the inherited ones naming the same subagent;
- a non-static helper declared by the agent type itself, like a `default` method of the interface, needs a helper object that is an instance of its declaring type, otherwise creating the agentic system fails instead of ignoring the method;
- a static helper can have any visibility, including `private static` on an interface, which keeps the helper out of the public API of the agent: it is invoked on no object, so no proxy has to override it;
- an instance helper cannot be `private` or `final`, because the proxy a container puts in front of its bean cannot override it, and the method would run on the proxy, without the injected fields; a final method of a final class, as in a Kotlin class by default, is fine, since no proxy can subclass such a class;
- an agent passed as an instance to a workflow builder, a [non-AI agent](#non-ai-agents) or a [human-in-the-loop](#human-in-the-loop) object, is its own helper object: its `@ActivationCondition` and `@AgentListenerSupplier` can be instance methods, and the parameters of its agent method can be resolved through a `SupplierParameterResolver`;
- in a declarative system, the `subAgentResolver` of the `AgentConfigurator` can provide a subagent itself: it is called with each type listed among the `subAgents`, and returns the subagent to use, or `null` to let the system build it from that type. When it returns an instance of a non-AI agent or of a human-in-the-loop object, the helper objects of the subagent are that instance followed by the ones that the `helperObjectsResolver` returns for the listed type. An object returned by both resolvers, like the bean of a container, counts once, while another instance of the same class is a second helper object, whose helpers conflict with the ones of the first. When it returns an agent that is already built, for example with `AgenticServices.agentBuilder(...)`, the `helperObjectsResolver` is not called for it, since its helpers were set by whoever built it;
- in plain LangChain4j the helper objects are mainly a tool for integrations: the Quarkus extension lets an agent be a bean class whose instance helpers are invoked on the bean, see its documentation.

An `AgentConfigurator` can also change the agents of the system while they are created, after their declarative configuration has been applied. Its `configurator` is called for each AI agent, each decision agent and each agent orchestrating subagents, which is a workflow, a supervisor or a planner agent. These three kinds of agents have different builders, so the creation context it receives provides the builder through one of three methods, and the other two return `null`: `agentBuilder()` for an AI agent, `decisionAgentBuilder()` for a decision agent and `agenticService()` for an agent orchestrating subagents. A configurator has to check which one it received before using it. For instance, a [listener](#observability) is notified of the events of the agent it is registered on, and not of the ones of the agents containing it, so this is how a listener that has to follow the model calls of every supervisor of the system is registered on them:

```java
AgentConfigurator configurator = new AgentConfigurator(context -> {
    if (context.agenticService() != null) {
        context.agenticService().listener(listener);
    }
});
```

## Strongly typed inputs and outputs

Up to this point, all input and output keys used to pass data to and from agents have been identified by a simple `String`. However, this approach can be error-prone, as it relies on the correct spelling of those keys. Also in this way it is not possible to strongly bind these variables to a specific types, thus obliging to type checks and casts when reading their values from the `AgenticScope`. To avoid these issues, it is optionally allowed to define strongly typed input and output keys using the `TypedKey` interface.

For instance, following this approach the input and output keys used in the experts routing example discussed when presenting the conditional workflow can be defined as follows:

```java
public static class UserRequest implements TypedKey<String> { }

public static class ExpertResponse implements TypedKey<String> { }

public static class Category implements TypedKey<RequestCategory> {
    @Override
    public RequestCategory defaultValue() {
        return RequestCategory.UNKNOWN;
    }
}
```

Here both the `UserRequest` and `ExpertResponse` keys are strongly typed as `String`, while the `Category` key is typed as `RequestCategory` enum, and also provides a default value to be used when that key is not present in the `AgenticScope`. Using these typed keys, the `CategoryRouter` agent, used to classify the user's request, can be redefined as follows:

```java
public interface CategoryRouter {

    @UserMessage("""
        Analyze the following user request and categorize it as 'legal', 'medical' or 'technical'.
        In case the request doesn't belong to any of those categories categorize it as 'unknown'.
        Reply with only one of those words and nothing else.
        The user request is: '{{UserRequest}}'.
        """)
    @Agent(description = "Categorizes a user request", typedOutputKey = Category.class)
    RequestCategory classify(@K(UserRequest.class) String request);
}
```

The argument of the `classify` method is now annotated with the `@K` annotation, indicating that its value must be taken from the `AgenticScope` variable identified by the `UserRequest` typed key. Similarly, the output of this agent is written to the `AgenticScope` variable identified by the `Category` typed key. Note that the prompt template has also been updated to use the name of the typed key, which by default corresponds to the simple name of the class implementing the `TypedKey` interface, `{{UserRequest}}` in this case, but this convention can be overridden also implementing the `name()` method of the `TypedKey` interface. In a similar way, one of the 3 expert agents, the `MedicalExpert` one, can be redefined as follows:

```java
public interface MedicalExpert {

    @UserMessage("""
        You are a medical expert.
        Analyze the following user request under a medical point of view and provide the best possible answer.
        The user request is {{UserRequest}}.
        """)
    @Agent("A medical expert")
    String medical(@K(UserRequest.class) String request);
}
```

At this point it is possible to create the whole agentic system using these typed keys to identify the input and output variables in the `AgenticScope`.

```java
CategoryRouter routerAgent = AgenticServices.agentBuilder(CategoryRouter.class)
        .chatModel(baseModel())
        .build();

MedicalExpert medicalExpert = AgenticServices.agentBuilder(MedicalExpert.class)
        .chatModel(baseModel())
        .outputKey(ExpertResponse.class)
        .build();
LegalExpert legalExpert = AgenticServices.agentBuilder(LegalExpert.class)
        .chatModel(baseModel())
        .outputKey(ExpertResponse.class)
        .build();
TechnicalExpert technicalExpert = AgenticServices.agentBuilder(TechnicalExpert.class)
        .chatModel(baseModel())
        .outputKey(ExpertResponse.class)
        .build();

UntypedAgent expertsAgent = AgenticServices.conditionalBuilder()
        .subAgents(scope -> scope.readState(Category.class) == RequestCategory.MEDICAL, medicalExpert)
        .subAgents(scope -> scope.readState(Category.class) == RequestCategory.LEGAL, legalExpert)
        .subAgents(scope -> scope.readState(Category.class) == RequestCategory.TECHNICAL, technicalExpert)
        .build();

ExpertChatbot expertChatbot = AgenticServices.sequenceBuilder(ExpertChatbot.class)
        .subAgents(routerAgent, expertsAgent)
        .outputKey(ExpertResponse.class)
        .build();

String response = expertChatbot.ask("I broke my leg what should I do");
```

The `routerAgent` doesn't need to programmatically specify the output key, since it is already defined in its interface through the `typedOutputKey` attribute of the `@Agent` annotation, while the 3 expert agents still need to specify it programmatically, since their interfaces don't define it, so as usual it is possible to use either one of the 2 approaches. Also, it worth to note that, when reading the values from the `AgenticScope`, like in the conditional workflow definition, there is no need to perform any type check or cast, since the typed keys already provide the necessary type information.

## Pure agentic AI

Up to this point all agents have been wired and combined to create agentic systems using deterministic workflows. However, there are cases where the agentic system needs to be more flexible and adaptive, allowing agents to make decisions on how to proceed based on the context and the results of previous interactions. This is often referred to as "pure agentic AI".

To this purpose, the `langchain4j-agentic` module provides out-of-the-box a supervisor agent that can be provided with a set of subagents and can autonomously generate a plan, deciding which agent to invoke next or if the assigned task has been completed.

To provide an example of how this works let's define a few agents that can credit or withdraw money from a bank account or exchange a given amount from one currency to another.

```java
public interface WithdrawAgent {

    @SystemMessage("""
            You are a banker that can only withdraw US dollars (USD) from a user account,
            """)
    @UserMessage("""
            Withdraw {{amount}} USD from {{user}}'s account and return the new balance.
            """)
    @Agent("A banker that withdraw USD from an account")
    String withdraw(@V("user") String user, @V("amount") Double amount);
}

public interface CreditAgent {
    @SystemMessage("""
        You are a banker that can only credit US dollars (USD) to a user account,
        """)
    @UserMessage("""
        Credit {{amount}} USD to {{user}}'s account and return the new balance.
        """)
    @Agent("A banker that credit USD to an account")
    String credit(@V("user") String user, @V("amount") Double amount);
}

public interface ExchangeAgent {
    @UserMessage("""
            You are an operator exchanging money in different currencies.
            Use the tool to exchange {{amount}} {{originalCurrency}} into {{targetCurrency}}
            returning only the final amount provided by the tool as it is and nothing else.
            """)
    @Agent("A money exchanger that converts a given amount of money from the original to the target currency")
    Double exchange(@V("originalCurrency") String originalCurrency, @V("amount") Double amount, @V("targetCurrency") String targetCurrency);
}
```

All these agents use external tools to perform their tasks, specifically a `BankTool` that can be used to withdraw or credit money from users' accounts

```java
public class BankTool {

    private final Map<String, Double> accounts = new HashMap<>();

    void createAccount(String user, Double initialBalance) {
        if (accounts.containsKey(user)) {
            throw new RuntimeException("Account for user " + user + " already exists");
        }
        accounts.put(user, initialBalance);
    }

    double getBalance(String user) {
        Double balance = accounts.get(user);
        if (balance == null) {
            throw new RuntimeException("No balance found for user " + user);
        }
        return balance;
    }

    @Tool("Credit the given user with the given amount and return the new balance")
    Double credit(@P("user name") String user, @P("amount") Double amount) {
        Double balance = accounts.get(user);
        if (balance == null) {
            throw new RuntimeException("No balance found for user " + user);
        }
        Double newBalance = balance + amount;
        accounts.put(user, newBalance);
        return newBalance;
    }

    @Tool("Withdraw the given amount with the given user and return the new balance")
    Double withdraw(@P("user name") String user, @P("amount") Double amount) {
        Double balance = accounts.get(user);
        if (balance == null) {
            throw new RuntimeException("No balance found for user " + user);
        }
        Double newBalance = balance - amount;
        accounts.put(user, newBalance);
        return newBalance;
    }
}
```

and an `ExchangeTool` that can be used to exchange money from one currency to another, perhaps using a REST service providing the most updated exchange rate.

```java
public class ExchangeTool {

    @Tool("Exchange the given amount of money from the original to the target currency")
    Double exchange(@P("originalCurrency") String originalCurrency, @P("amount") Double amount, @P("targetCurrency") String targetCurrency) {
        // Invoke a REST service to get the exchange rate
    }
}
```

It is now possible to create instances of these agents as usual using the `AgenticServices.agentBuilder()` method, configure them to use these tools, and then use them as subagents of the supervisor agent.

```java
BankTool bankTool = new BankTool();
bankTool.createAccount("Mario", 1000.0);
bankTool.createAccount("Georgios", 1000.0);

WithdrawAgent withdrawAgent = AgenticServices
        .agentBuilder(WithdrawAgent.class)
        .chatModel(BASE_MODEL)
        .tools(bankTool)
        .build();
CreditAgent creditAgent = AgenticServices
        .agentBuilder(CreditAgent.class)
        .chatModel(BASE_MODEL)
        .tools(bankTool)
        .build();

ExchangeAgent exchangeAgent = AgenticServices
        .agentBuilder(ExchangeAgent.class)
        .chatModel(BASE_MODEL)
        .tools(new ExchangeTool())
        .build();

SupervisorAgent bankSupervisor = AgenticServices
        .supervisorBuilder()
        .chatModel(PLANNER_MODEL)
        .subAgents(withdrawAgent, creditAgent, exchangeAgent)
        .responseStrategy(SupervisorResponseStrategy.SUMMARY)
        .build();
```

Note that the subagents can also be complex agents implementing a workflow, that will be seen as a single agent by the supervisor.

The supervisor relies on the descriptions of its subagents to decide which one to invoke, so every subagent should have one. A subagent without a description does not stop the supervisor: its model is explicitly told that no description was provided and asked to infer the purpose of the agent from its id and arguments, and a warning naming the subagents without a description is logged at the first invocation of the supervisor. The description of a remote A2A agent is read from its agent card when it isn't set explicitly, so in that case the first invocation of the supervisor also fetches the card, as explained in the [agent card resolution](#agent-card-resolution) section. A subagent that is unavailable, like an A2A or MCP agent whose description cannot be read because its server is down, which is reported with an `AgentUnavailableException`, is left out of the agents offered to the model for the rest of that invocation, with a warning, and the next invocation of the supervisor tries it again. Any other failure while reading a description, like a configuration error of an MCP agent whose tool does not exist on its server, fails the invocation of the supervisor instead, so that it does not go unnoticed.

The resulting `SupervisorAgent` typically takes a user request as input and produces a response, so its signature is simply as follows:

```java
public interface SupervisorAgent {
    @Agent
    String invoke(@V("request") String request);
}
```

Now let's suppose to invoke this agent with the following request:

```java
bankSupervisor.invoke("Transfer 100 EUR from Mario's account to Georgios' one")
```

What happens internally is that the supervisor agent will analyze the request and generate a plan to accomplish the task, made by a sequence of `AgentInvocation`s

```java
public record AgentInvocation(String agentName, Map<String, String> arguments) {}
```

For example, for the former request the supervisor could generate a sequence of invocations like the following:

```
AgentInvocation{agentName='exchange', arguments={originalCurrency=EUR, amount=100, targetCurrency=USD}}

AgentInvocation{agentName='withdraw', arguments={user=Mario, amount=115.0}}

AgentInvocation{agentName='credit', arguments={user=Georgios, amount=115.0}}

AgentInvocation{agentName='done', arguments={response=The transfer of 100 EUR from Mario's account to Georgios' account has been completed. Mario's balance is 885.0 USD, and Georgios' balance is 1115.0 USD. The conversion rate was 1.15 EUR to USD.}}
```

When an invocation contains a null argument and the agentic scope already contains a value for that argument, the supervisor retains the existing value. This allows subagents to consume results written into the shared scope even when the planning model emits null for those arguments.

The last invocation is a special one that signals the supervisor believes the task has been completed, and returns as a response a summary of all the operations performed.

In many cases, like this one, this summary is the final response that should be returned to the user, but not always. Suppose that you use the `SupervisorAgent` instead of a plain sequence workflow to create a story and edit it according to a given style and audience as in the very first example. In this case the user will be interested only in the final story, and not in a summary of the intermediate steps taken to create it.

Returning the response generated by the last invoked agent, instead of the summary, is actually the most common scenario so this is also the default behavior of the supervisor agent. For this situation however returning the summary of all the performed transactions is more appropriate, so that the `SupervisorAgent` has been configured accordingly through that `responseStrategy` method.

The next section discusses this and other possible customizations of the supervisor agent.

### Supervisor design and customization

More in general there could be cases where it is not possible to know in advance which of the two responses, the summary generated by the supervisor and the last response of the last invoked agent, is the most appropriate one to be returned. For these situation it has been made available a second agent that is passed with those two possible responses together with the original user request, and that scores them to decide which one fits better the request and then which one to return. 

The `SupervisorResponseStrategy` enum make it possible to enable this scorer agent or to always return one of the two responses skipping the scoring process.

```java
public enum SupervisorResponseStrategy {
    SCORED, SUMMARY, LAST
}
```

As anticipated, the default behavior is `LAST` and the other strategy implementations can be configured on the supervisor agent using the `responseStrategy` method.

```java
AgenticServices.supervisorBuilder()
        .responseStrategy(SupervisorResponseStrategy.SCORED)
        .build();
```

For instance using the `SCORED` strategy in the banking example, it could produce the following response scores:

```
ResponseScore{finalResponse=0.3, summary=1.0}
```

thus making the supervisor agent to return the summary as the final response to the user request.

The architecture of the supervisor agent as it has been described so far is shown in the following diagram:

![The supervisor first checks maxAgentsInvocations and returns the last response when the limit is reached; otherwise its planner LLM chooses the next sub-agent in a loop, and when it says done, the response strategy (LAST by default, SUMMARY or SCORED) decides the response](/img/supervisor.svg)

The information used by the supervisor to decide the next action to take are another of its key aspect. By default, the supervisor simply uses the local chat memory, but in some cases it can be useful to provide it with a more comprehensive context, generated by summarizing the conversations of its subagents, in a very similar way to what has been discussed in the section on context engineering, or even to combine both approaches at the same time. The 3 possibilities are represented by the following enum:

```java
public enum SupervisorContextStrategy {
    CHAT_MEMORY, SUMMARIZATION, CHAT_MEMORY_AND_SUMMARIZATION
}
```

that can be set when building the supervisor agent using the `contextGenerationStrategy` method:

```java
AgenticServices.supervisorBuilder()
        .contextGenerationStrategy(SupervisorContextStrategy.SUMMARIZATION)
        .build();
```

The agents offered to the supervisor's planner are only those whose [activation condition](#activation-conditions) holds when it is asked to choose the next one. When the supervisor nevertheless invokes an agent that is skipped, because its activation condition no longer holds or because it is optional and an argument is missing, the supervisor's planner receives, as the last response, a message saying that the agent was skipped and why, instead of a stale output, so that it can decide what to do next.

The supervisor calls its chat model once for each subagent it invokes, and once more to decide that the request has been fulfilled, unless it stops because it reached the maximum number of agent invocations set with `maxAgentsInvocations`. The `SCORED` response strategy adds one call to score the two candidate responses, when the final answer of the model includes a response, and the context strategies based on summarization add one call before each step that has a context to summarize, unless that context is the one summarized for the previous step. All these calls are notified to the `onPlannerModelResponse` method of the [listeners](#observability), and the `AgentMonitor` counts their tokens on the invocation of the supervisor, separately from the ones of its subagents, as explained in the [monitoring](#monitoring) section.

When a supervisor is [resumed](#agenticscope-and-agentic-systems-recoverability) after its model chose an agent and before that agent completed, it invokes that agent without asking the model again, which could choose another one. What the supervisor already did is in the chat memory of its planner, and the default chat memory is lost with the JVM. So a supervisor using the default chat memory saves that conversation with its execution state, at every step, whatever its context generation strategy, and when it is resumed its chat memory, if empty, starts from the saved conversation. While a call of such a supervisor is in progress or suspended, its `AgenticScope` therefore contains its planning conversation, also in the store: it is removed with the execution state when the call ends. The exception is a store that keeps [checkpoints](#checkpoints-rollback-and-fork) and refuses the chat memories in them: the conversation is then not saved, and a supervisor resumed after a restart goes on without it, as one that lost the messages of its own provider does.

When the agent chosen by the model is a [human-in-the-loop](#human-in-the-loop) step that suspends the agentic system, the supervisor does not ask its model while the answer is awaited. When it is resumed, the answer is the response of that agent: the model receives it as the last response to choose what comes next, and the `LAST` response strategy returns it if the supervisor stops there.

The model chooses what comes next from the response of the agent it chose before, so the supervisor waits for a response that is not there yet, like the one of an [asynchronous agent](#asynchronous-agents) with an output key, instead of telling its model that it is pending: under a supervisor such an agent does not run in the background. When that response turns out to be a question for a human, as for a human-in-the-loop step declared `async`, the supervisor suspends as described above.

A supervisor configured with a `chatMemoryProvider` does not save its conversation with its execution state: the provider is what has to keep the messages, and a copy in the `AgenticScope` would only repeat them. A store that keeps [checkpoints](#checkpoints-rollback-and-fork) still records it with each checkpoint, like the chat memories of the other agents, unless it refuses the chat memories. Use a provider returning chat memories backed by a persistent `ChatMemoryStore` if such a supervisor has to be resumed after a restart. With a provider that lost its messages, the resumed supervisor still invokes the agent that its model had chosen, and then asks the model for the next steps without the conversation up to that point.

Other customization points for the supervisor agent could be eventually implemented and made available in the future.

### Providing context to the supervisor

In many real-world scenarios, the supervisor benefits from an optional context: constraints, policies, or preferences that should guide planning (for example, "prefer internal tools", "do not call external services", "currency must be USD", etc.).

This context is stored in the `AgenticScope`, variable named `supervisorContext`. You can provide it in two ways:

- Build-time configuration:

```java
SupervisorAgent bankSupervisor = AgenticServices
        .supervisorBuilder()
        .chatModel(PLANNER_MODEL)
        .supervisorContext("Policies: prefer internal tools; currency USD; no external APIs")
        .subAgents(withdrawAgent, creditAgent, exchangeAgent)
        .responseStrategy(SupervisorResponseStrategy.SUMMARY)
        .build();
```

- Invocation (typed supervisor): add a parameter annotated with `@V("supervisorContext")`:

```java
public interface SupervisorAgent {
    @Agent
    String invoke(@V("request") String request, @V("supervisorContext") String supervisorContext);
}

// Example call (overrides the build-time value for this invocation)
bankSupervisor.invoke(
        "Transfer 100 EUR from Mario's account to Georgios' one",
        "Policies: convert to USD first; use bank tools only; no external APIs"
);
```

- Invocation (untyped supervisor): set `supervisorContext` in the input map:

```java
Map<String, Object> input = Map.of(
        "request", "Transfer 100 EUR from Mario's account to Georgios' one",
        "supervisorContext", "Policies: convert to USD first; use bank tools only; no external APIs"
);

String result = (String) bankSupervisor.invoke(input);
```

If both are provided, the invocation value overrides the build-time `supervisorContext`.

## Custom agentic patterns

The agentic patterns discussed so far are provided out-of-the-box by the `langchain4j-agentic` module, but what if none of them fit the specific needs of your application? In this case it is possible to create your own custom pattern, that orchestrates the interactions among a set of subagents in a way that is tailored to your requirements.

In more details an agentic pattern is simply the specification of an execution plan for the subagents that it coordinates. This plan can be defined by implementing the following `Planner` interface:

```java
public interface Planner {

    default void init(InitPlanningContext initPlanningContext) { }

    default Action firstAction(PlanningContext planningContext) {
        return nextAction(planningContext);
    }

    Action nextAction(PlanningContext planningContext);
}
```

This interface has three methods: `init`, `firstAction`, and `nextAction`. The `init` method is called once at the beginning of the execution, and can be used to initialize any state or data structures needed by the planner. The `firstAction` method is called to determine the first action to be taken by the agentic pattern, while the `nextAction` method is called after each agent execution to determine the next action to be taken based on the current state of the `AgenticScope` and the result of the previous agent execution.

Note that the `firstAction` method has been introduced only because in many cases it is convenient to have a distinct callback defining the very first agent to be invoked by the `Planner`. However, for the situations where this distinction is not necessary, it provides a default implementation that simply forwards the call to the `nextAction` method, so it is not strictly necessary to override it.

The `Action` class returned by the `firstAction` and `nextAction` methods represents the next step to be taken by the agentic pattern, and can be one either a list of one or more subagents to be called next, or a signal that the execution has been completed. If the action specifies only one subagent invocation, then it will be executed sequentially, and in the same thread that is executing the planner itself, while if there are more than one, they will be executed in parallel using the provided `Executor` or the LangChain4j default one.

A planner that called several subagents at once and is waiting for the others to complete returns `noOp()`, as the `VotingPlanner` discussed below does: the action executed next is the one returned when another of those subagents completes. Once none of its subagents is running, a planner has to return either a subagent to call or `done()`: one that returns neither cannot make progress, and the invocation fails with an `IllegalStateException` naming it.

All the built-in agentic patterns are also written in terms of this `Planner` abstraction and giving a look at their implementation can clarify how this works and be a good starting point to create your own custom patterns. For instance the parallel workflow is probably the simplest of those implementation, and it is defined as follows:

```java
public class ParallelPlanner implements Planner {

    private List<AgentInstance> agents;

    @Override
    public void init(InitPlanningContext initPlanningContext) {
        this.agents = initPlanningContext.subagents();
    }

    @Override
    public Action firstAction(PlanningContext planningContext) {
        return call(agents);
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        return done();
    }
}
```

Here the `init` method simply stores the list of subagents with which the parallel workflow has been configured, while the `firstAction` method returns an action that calls all those agents in parallel. Once this parallel execution is completed, there isn't any other action to be taken, so the `nextAction` method simply returns `done()` used to signal the termination of the execution.

The `Planner` implementing the sequential workflow is only slightly more complex, as it needs to keep track of the next subagent to be invoked using an internal cursor, and then return the appropriate action in the `nextAction` method or signal the termination of the execution when all subagents have been invoked.

```java
public class SequentialPlanner implements Planner {

    private List<AgentInstance> agents;
    private int agentCursor = 0;

    @Override
    public void init(InitPlanningContext initPlanningContext) {
        this.agents = initPlanningContext.subagents();
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        return agentCursor >= agents.size() ? done() : call(agents.get(agentCursor++));
    }
}
```

To understand how to define an agentic system from a planner implementation, it is possible, for example, to create an instance of the formerly discussed sequential workflow generating a novel for a topic and then editing it for a specific style and audience, as it follows:

```java
UntypedAgent novelCreator = AgenticServices.plannerBuilder()
                .subAgents(creativeWriter, audienceEditor, styleEditor)
                .outputKey("story")
                .planner(SequentialPlanner::new)
                .build();
```

which is totally equivalent to use the dedicated API for sequential workflows:

```java
UntypedAgent novelCreator = AgenticServices.sequenceBuilder()
                .subAgents(creativeWriter, audienceEditor, styleEditor)
                .outputKey("story")
                .build();
```

The `plannerBuilder()` method is similar to all other agent builders, with the only difference that it requires to provide a `Supplier<Planner>` returning a new instance of the specific planner to be used by this agentic system. Of course an agentic system implementing a custom planner can be seamlessly combined with any other of the agentic pattern offered out-of-the-box by the `langchain4j-agentic` module.

A planner doesn't need to care about the [activation conditions](#activation-conditions) of its subagents, since they are enforced when the agents are invoked: an inactive agent is skipped, and the `AgentInvocation` that the planner then receives as `previousAgentInvocation()` has a `skipped()` method returning `true` and a `skipReason()` telling why. Its output is the current value of the output key of the agent, so a planner that interprets the outputs of its subagents, for instance by counting votes, should leave the skipped ones out. A planner selecting its candidates from the state of the `AgenticScope` can also call `isActive(agent)` on the `PlanningContext` to avoid selecting inactive agents, as the supervisor and the peer-to-peer, blackboard, goal oriented, decision router, confidence cascade and decision scheduler patterns discussed below do. This check takes care of composite agents already activated before a suspension or a crash, which must be resumed even if their condition no longer holds, but it is advisory: the condition is evaluated again when the agent is invoked, and the state may have changed in between, so the planner must handle skipped invocations anyway.

A planner that calls a model itself to decide what to do, like the supervisor or the patterns based on decision models discussed below, has to report each response it receives to the `PlanningContext`, as soon as the model returns:

```java
@Override
public Action nextAction(PlanningContext planningContext) {
    ChatResponse response = chatModel.chat(UserMessage.from("Should the research go on? Answer yes or no."));
    planningContext.reportChatModelResponse(response);
    return response.aiMessage().text().contains("yes") ? call(subagents) : done();
}
```

The `reportChatModelResponse` method takes the `ChatResponse` of a chat model, and `reportDecisionModelResponse` the `DecisionResponse` of a decision model. Each reported response is notified to the `onPlannerModelResponse` method of the [listeners](#observability) of the agent running the planner, and the [`AgentMonitor`](#monitoring) counts its tokens on the invocation of that agent, so a model call that is not reported is invisible to both. A planner calling its model through an AI Service reports from a listener registered on that service, which receives each response of the model as soon as it arrives: also the ones asking for a tool, and the one that the AI Service then fails to parse into the return type of its method, which is billed like any other.

```java
AiServiceResponseReceivedListener reportResponse =
        event -> planningContext.reportChatModelResponse(event.response());
ResearchPlanner researchPlanner = AiServices.builder(ResearchPlanner.class)
        .chatModel(chatModel)
        .registerListener(reportResponse)
        .build();
```

Having clarified how this `Planner` abstraction works, it is now possible to create your own custom agentic patterns by implementing it. The following sections discuss the custom patterns provided in the `langchain4j-agentic-patterns` module, which can be useful in different scenarios. Other custom patterns can be created following the same approach and may be contributed back to the LangChain4j project.

### Goal oriented agentic pattern

The workflow patterns and the supervisor agent represents the two extremes of the spectrum of possible agentic systems: the former is completely deterministic and rigid, forcing to decide in advance the sequence of agents to be invoked, while the latter is completely flexible and adaptive, but delegates the decision of the sequence of agents to be invoked to a non-deterministic LLM. However, there are cases where a middle ground between these two extremes can be more appropriate, allowing agents to work towards a specific goal in a relatively flexible way, but also determining how these agents should be invoked in an algorithmic way.

In order to put this approach in practice, not only the whole agentic system needs to define a goal, but also each subagent needs to declare its own pre and postconditions. This is necessary to calculate the sequence of agent invocations that lead to the achievement of the goal in the fastest possible way. However, all this information are implicitly already present in the agentic system, as those pre and postconditions are nothing else than the required inputs and produced outputs of each agent, and the final goal is simply the desired outputs of the whole agentic system.

Following this idea, it is possible to calculate a dependency graph of all the subagents participating in the agentic system, and then to implement a `Planner` that is capable of analyzing the initial state of the `AgenticScope`, comparing it with the desired goal, and then using that graph to determine the sequence of agent invocations that can lead to the achievement of that goal.

```java
public class GoalOrientedPlanner implements Planner {

    private String goal;

    private GoalOrientedSearchGraph graph;
    private List<AgentInstance> path;

    private int agentCursor = 0;

    @Override
    public void init(InitPlanningContext initPlanningContext) {
        this.goal = initPlanningContext.plannerAgent().outputKey();
        this.graph = new GoalOrientedSearchGraph(initPlanningContext.subagents());
    }

    @Override
    public Action firstAction(PlanningContext planningContext) {
        path = graph.search(planningContext.agenticScope().state().keySet(), goal);
        if (path.isEmpty()) {
            throw new IllegalStateException("No path found for goal: " + goal);
        }
        return call(path.get(agentCursor++));
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        return agentCursor >= path.size() ? done() : call(path.get(agentCursor++));
    }
}
```

As anticipated, here the goal coincides with the final output of the planner-based agentic pattern itself, while the path from the initial state to the goal is calculated using a `GoalOrientedSearchGraph`, that is built analyzing the input and output keys of all subagents. The sequence of agents to be invoked is then calculated as the shortest path on that graph from the current state to the desired goal.

To give a practical example of how this works, let's try to build a goal-oriented agentic system that can extract the name and zodiac sign of a person from a prompt, generate the horoscope for that sign, look for a related story on the internet and finally create a nice writeup combining all this information. We can achieve this set of tasks by using the following 5 agents:

```java
public interface HoroscopeGenerator {
    @SystemMessage("You are an astrologist that generates horoscopes based on the user's name and zodiac sign.")
    @UserMessage("Generate the horoscope for {{person}} who is a {{sign}}.")
    @Agent("An astrologist that generates horoscopes based on the user's name and zodiac sign.")
    String horoscope(@V("person") Person person, @V("sign") Sign sign);
}

public interface PersonExtractor {

    @UserMessage("Extract a person from the following prompt: {{prompt}}")
    @Agent("Extract a person from user's prompt")
    Person extractPerson(@V("prompt") String prompt);
}

public interface SignExtractor {

    @UserMessage("Extract the zodiac sign of a person from the following prompt: {{prompt}}")
    @Agent("Extract a person from user's prompt")
    Sign extractSign(@V("prompt") String prompt);
}

public interface Writer {
    @UserMessage("""
            Create an amusing writeup for {{person}} based on the following:
            - their horoscope: {{horoscope}}
            - a current news story: {{story}}
            """)
    @Agent("Create an amusing writeup for the target person based on their horoscope and current news stories")
    String write(@V("person") Person person, @V("horoscope") String horoscope, @V("story") String story);
}

public interface StoryFinder {

    @SystemMessage("""
            You're a story finder, use the provided web search tools, calling it once and only once,
            to find a fictional and funny story on the internet about the user provided topic.
            """)
    @UserMessage("""
            Find a story on the internet for {{person}} who has the following horoscope: {{horoscope}}.
            """)
    @Agent("Find a story on the internet for a given person with a given horoscope")
    String findStory(@V("person") Person person, @V("horoscope") String horoscope);
}
```

Leveraging the `GoalOrientedPlanner` developed before, these agents can be combined in a goal-oriented agentic system as follows:

```java
HoroscopeGenerator horoscopeGenerator = AgenticServices.agentBuilder(HoroscopeGenerator.class)
        .chatModel(baseModel())
        .outputKey("horoscope")
        .build();

PersonExtractor personExtractor = AgenticServices.agentBuilder(PersonExtractor.class)
        .chatModel(baseModel())
        .outputKey("person")
        .build();

SignExtractor signExtractor = AgenticServices.agentBuilder(SignExtractor.class)
        .chatModel(baseModel())
        .outputKey("sign")
        .build();

Writer writer = AgenticServices.agentBuilder(Writer.class)
        .chatModel(baseModel())
        .outputKey("writeup")
        .build();

StoryFinder storyFinder = AgenticServices.agentBuilder(StoryFinder.class)
        .chatModel(baseModel())
        .tools(new WebSearchTool())
        .outputKey("story")
        .build();

UntypedAgent horoscopeAgent = AgenticServices.plannerBuilder()
        .subAgents(horoscopeGenerator, personExtractor, signExtractor, writer, storyFinder)
        .outputKey("writeup")
        .planner(GoalOrientedPlanner::new)
        .build();
```

As anticipated, the overall goal of this agentic system is to produce a `writeup` which is also the output key of the GOAP-based planner itself. Taking into account the inputs and outputs of all subagents, the dependency graph built by the `GoalOrientedSearchGraph` will look like this:

![Dependency graph of the goal-oriented example: from prompt through PersonExtractor, SignExtractor, HoroscopeGenerator, StoryFinder and Writer to the goal writeup](/img/goap.svg)

When invoking this agentic system with a prompt like "My name is Mario and my zodiac sign is pisces"

```java
Map<String, Object> input = Map.of("prompt", "My name is Mario and my zodiac sign is pisces");
String writeup = horoscopeAgent.invoke(input);
```

the `GoalOrientedPlanner` will analyze the initial state of the `AgenticScope`, that contains only the `prompt` variable, and then it will calculate the shortest path on the dependency graph from that initial state to the desired goal, which is the `writeup`, so that the resulting sequence of agent invocations will be:

```
Agents path sequence: [extractPerson, extractSign, horoscope, findStory, write]
```

The agents whose [activation condition](#activation-conditions) is false when the path is calculated are left out of the dependency graph, so that the path goes around them, while a goal that can only be reached through an inactive agent fails as unreachable.

When a goal-oriented agent is invoked again on the same `AgenticScope`, for instance for the next request of a conversation, the scope still contains the goal and the values that the previous invocation computed to reach it. They belong to that invocation, so the new one computes them again: its path starts from the other values in the scope and from its own arguments, so a value that the previous invocation computed is taken as it is only when the new one passes it as an argument. An invocation resumed after an interruption does not plan again: it goes on with the path that it had planned, which is saved with its execution state, from the agent that had not completed. The scope alone could not tell which of its values that invocation had already computed again. If the saved path names an agent that the system no longer has, because it changed in the meantime, the path is planned again as for a new invocation, and a warning is logged.

Note that, as anticipated, this goal-oriented agentic pattern can be mixed and combined with any other of the existing agentic patterns. For instance this possibility can be used to overcome an evident limitation of this approach that, being optimized to reach a specific goal following the shortest possible path, structurally doesn't allow loops, so in some cases it could be useful to have a loop agentic pattern as a subagent of this goal-oriented one.

### Peer-to-peer agentic pattern

All the agentic system discussed up to this point are based on a centralized and hierarchical architecture. In fact all the workflow patterns had a well-defined top-level agent coordinating the activities of multiple sub-agents in a programmatically predetermined way. Even the supervisor pattern, which is more flexible and dynamic thanks to the presence of its LLM-based planner agent, still relies on a coordinator agent that controls the interactions among the various sub-agents. This typology of architectures are suitable for many applications and scenarios, but they can also have some limitations, especially in terms of scalability and fault tolerance. This is why we may want to offer an alternative peer-to-peer approach for multi-agent systems, that can overcome these limitations by adopting a more decentralized and distributed strategy.

In a peer-to-peer agentic systems there isn't any top level agent, and all agents are equal peers that are coordinated through the state of the `AgenticScope`. In particular, an agent is triggered by the presence of its own required inputs as state variables in the `AgenticScope`. Subsequently, a change in one or more of those variables, produced by the output of a different agent, can retrigger the invocation of that agent again. The process terminates either when the `AgenticScope` reaches a stable state and no agent can be invoked anymore, or when the predefined exit condition is satisfied, or when a maximum number of agent invocations has been reached. A `Planner` implementation that realizes this peer-to-peer agentic pattern could be written as it follows:

```java
public class P2PPlanner implements Planner {

    private final int maxAgentsInvocations;
    private final BiPredicate<AgenticScope, Integer> exitCondition;

    private int invocationCounter = 0;
    private Map<String, AgentActivator> agentActivators;

    public P2PPlanner(int maxAgentsInvocations, BiPredicate<AgenticScope, Integer> exitCondition) {
        this(null, maxAgentsInvocations, exitCondition);
    }

    @Override
    public void init(InitPlanningContext initPlanningContext) {
        this.agentActivators = initPlanningContext.subagents().stream().collect(toMap(AgentInstance::agentId, AgentActivator::new));
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        if (terminated(planningContext.agenticScope())) {
            return done();
        }

        AgentActivator lastExecutedAgent = agentActivators.get(planningContext.previousAgentInvocation().agentId());
        lastExecutedAgent.finishExecution();
        agentActivators.values().forEach(a -> a.onStateChanged(lastExecutedAgent.agent.outputKey()));

        return nextCallAction(planningContext.agenticScope());
    }

    private Action nextCallAction(AgenticScope agenticScope) {
        AgentInstance[] agentsToCall = agentActivators.values().stream()
                .filter(agentActivator -> agentActivator.canActivate(agenticScope))
                .peek(AgentActivator::startExecution)
                .map(AgentActivator::agent)
                .toArray(AgentInstance[]::new);

        if (agentsToCall.length == 0 && agentActivators.values().stream().noneMatch(AgentActivator::isExecuting)) {
            // no agent can be activated and none is still running: the agentic scope reached a stable state
            return done();
        }

        invocationCounter += agentsToCall.length;
        return call(agentsToCall);
    }

    private boolean terminated(AgenticScope agenticScope) {
        return invocationCounter >= maxAgentsInvocations || exitCondition.test(agenticScope, invocationCounter);
    }
}
```

Here the `P2PPlanner` keeps track of the number of agent invocations performed so far, and uses an `AgentActivator` for each subagent to determine if it can be invoked based on the current state of the `AgenticScope`. The `nextAction` method checks if the exit condition has been met or if the maximum number of invocations has been reached, and if not, it identifies all agents that can be activated based on the current state, marks them as started, and returns an action to call them. When no agent can be activated and none is still running, the agentic scope has reached a stable state and the planner terminates the loop by returning a `done` action. An agent whose [activation condition](#activation-conditions) is false is never activated, even when all its inputs are available, and an agent skipped anyway when invoked, because its condition changed in the meantime, doesn't count as a change of its output that could activate other agents.

The `P2PPlanner` can also be created with a chat model, as in `new P2PPlanner(chatModel, maxAgentsInvocations, exitCondition)`. When the agentic system is then invoked through the `P2PAgent` interface, with a request in natural language, the planner first asks that model to extract from the request the values of the arguments of its subagents, and writes them to the `AgenticScope`. This is a model call made by the pattern itself, so it is notified to the `onPlannerModelResponse` method of the [listeners](#observability), and the `AgentMonitor` counts its tokens on the invocation of the peer-to-peer agent.

To give a practical example of how this works let's try to build a peer-to-peer agentic system that can perform a scientific research and formulate new hypothesis on a given topic, so that the API of this service could be something like:

```java
public interface ResearchAgent {

    @Agent("Conduct research on a given topic")
    String research(@V("topic") String topic);
}
```

To this purpose the following 5 agents can be defined:

```java
public interface LiteratureAgent {

    @SystemMessage("Search for scientific literature on the given topic and return a summary of the findings.")
    @UserMessage("""
            You are a scientific literature search agent.
            Your task is to find relevant scientific papers on the topic provided by the user and summarize them.
            Use the provided tool to search for scientific papers and return a summary of your findings.
            The topic is: {{topic}}
            """)
    @Agent("Search for scientific literature on a given topic")
    String searchLiterature(@V("topic") String topic);
}

public interface HypothesisAgent {

    @SystemMessage("Based on the research findings, formulate a clear and concise hypothesis related to the given topic.")
    @UserMessage("""
            You are a hypothesis formulation agent.
            Your task is to formulate a clear and concise hypothesis based on the research findings provided by the user.
            The topic is: {{topic}}
            The research findings are: {{researchFindings}}
            """)
    @Agent("Formulate hypothesis around a give topic based on research findings")
    String makeHypothesis(@V("topic") String topic, @V("researchFindings") String researchFindings);
}

public interface CriticAgent {

    @SystemMessage("Critically evaluate the given hypothesis related to the specified topic. Provide constructive feedback and suggest improvements if necessary.")
    @UserMessage("""
            You are a critical evaluation agent.
            Your task is to critically evaluate the hypothesis provided by the user in relation to the specified topic.
            Provide constructive feedback and suggest improvements if necessary.
            If you need to, you can also perform additional research to validate or confute the hypothesis using the provided tool.
            The topic is: {{topic}}
            The hypothesis is: {{hypothesis}}
            """)
    @Agent("Critically evaluate a hypothesis related to a given topic")
    String criticHypothesis(@V("topic") String topic, @V("hypothesis") String hypothesis);
}

public interface ValidationAgent {

    @SystemMessage("Validate the provided hypothesis on the given topic based on the critique provided.")
    @UserMessage("""
            You are a validation agent.
            Your task is to validate the hypothesis provided by the user in relation to the specified topic based on the critique provided.
            Validate the provided hypothesis, either confirming it or reformulating a different hypothesis based on the critique.
            The topic is: {{topic}}
            The hypothesis is: {{hypothesis}}
            The critique is: {{critique}}
            """)
    @Agent("Validate a hypothesis based on a given topic and critique")
    String validateHypothesis(@V("topic") String topic, @V("hypothesis") String hypothesis, @V("critique") String critique);
}

public interface ScorerAgent {

    @SystemMessage("Score the provided hypothesis on the given topic based on the critique provided.")
    @UserMessage("""
            You are a scoring agent.
            Your task is to score the hypothesis provided by the user in relation to the specified topic based on the critique provided.
            Score the provided hypothesis on a scale from 0.0 to 1.0, where 0.0 means the hypothesis is completely invalid and 1.0 means the hypothesis is fully valid.
            The topic is: {{topic}}
            The hypothesis is: {{hypothesis}}
            The critique is: {{critique}}
            """)
    @Agent("Score a hypothesis based on a given topic and critique")
    double scoreHypothesis(@V("topic") String topic, @V("hypothesis") String hypothesis, @V("critique") String critique);
}
```

These agents will be all provided with a tool capable of performing research on scientific literature, for instance downloading academic papers from arXiv, and then added to the P2P agentic system:

```java
ArxivCrawler arxivCrawler = new ArxivCrawler();

LiteratureAgent literatureAgent = AgenticServices.agentBuilder(LiteratureAgent.class)
        .chatModel(baseModel())
        .tools(arxivCrawler)
        .outputKey("researchFindings")
        .build();
HypothesisAgent hypothesisAgent = AgenticServices.agentBuilder(HypothesisAgent.class)
        .chatModel(baseModel())
        .tools(arxivCrawler)
        .outputKey("hypothesis")
        .build();
CriticAgent criticAgent = AgenticServices.agentBuilder(CriticAgent.class)
        .chatModel(baseModel())
        .tools(arxivCrawler)
        .outputKey("critique")
        .build();
ValidationAgent validationAgent = AgenticServices.agentBuilder(ValidationAgent.class)
        .chatModel(baseModel())
        .tools(arxivCrawler)
        .outputKey("hypothesis")
        .build();
ScorerAgent scorerAgent = AgenticServices.agentBuilder(ScorerAgent.class)
        .chatModel(baseModel())
        .tools(arxivCrawler)
        .outputKey("score")
        .build();

ResearchAgent researcher = AgenticServices.plannerBuilder(ResearchAgent.class)
        .subAgents(literatureAgent, hypothesisAgent, criticAgent, validationAgent, scorerAgent)
        .outputKey("hypothesis")
        .planner(() -> new P2PPlanner(10, agenticScope -> {
            if (!agenticScope.hasState("score")) {
                return false;
            }
            double score = agenticScope.readState("score", 0.0);
            System.out.println("Current hypothesis score: " + score);
            return score >= 0.85;
        }))
        .build();

String hypothesis = researcher.research("black holes");
```

With this configuration the `researcher` p2p coordinator is passed with the topic of the research. At this point the only agent that can be invoked is the `literatureAgent`, because it is the only one that has all its required inputs, in this case the `topic`, present in the `AgenticScope`. The invocation of this agent produces the `researchFindings` variable, which is added to the `AgenticScope` state, and this new variable triggers the invocation of the `HypothesisAgent`. Then this produces a `hypothesis` that in turn triggers the `criticAgent`. Finally, the `ValidationAgent` takes in input both the `hypothesis` and the `critique` and generates a new `hypothesis` that eventually retriggers the other agents again. In the meanwhile the `ScorerAgent` gives a `score` to the `hypothesis` and the process terminates when this `score` is greater than or equal to 0.85, or when a maximum of 10 agents invocations have been performed. The following image summarizes all the agents and variables involved in this execution.

![Peer-to-peer example: the agents read and write variables in the AgenticScope, with no coordinator; the run stops when score is at least 0.85, after 10 agent invocations, or when no agent can run](/img/p2p.svg)

For instance a typical run of this example could terminate because the `ScorerAgent` produced a score above the predetermined threshold

```
Current hypothesis score: 0.95
```

and the final output could be something like:

```
Based on the provided references, here are some key points about stochastic gravitational wave backgrounds (SGWBs) from primordial black holes (PBHs):

1. **Detection Rates and Sources:**
   - The detection rate of gravity waves emitted during parabolic encounters of stellar black holes in globular clusters was estimated by Kocsis et al. [85].
   - Gravitational wave bursts from PBH hyperbolic encounters were discussed by García-Bellido and Nesseris [93].

2. **Energy Emission:**
   - The energy spectrum of gravitational waves from hyperbolic encounters was studied by De Vittori, Jetzer, and Klein [88].
   - Gravitational wave energy emission and detection rates for PBH hyperbolic encounters were analyzed by García-Bellido and Nesseris [90].

3. **Template Banks:**
   - Template banks for gravitational waveforms from coalescing binary black holes (including non-spinning binaries) were developed by Ajith et al. [92].

4. **Constraints on PBHs:**
   - Constraints on primordial black holes were reviewed by Carr, Kohri, Sendouda, and Yokoyama [98].
   - Universal gravitational wave signatures of cosmological solitons were discussed by Lozanov, Sasaki, and Takhistov [100].

5. **Induced SGWBs:**
   - Doubly peaked induced stochastic gravitational wave backgrounds were tested for baryogenesis from primordial black holes by Bhaumik et al. [101].
   - Distinct signatures of spinning PBH domination and evaporation, including doubly peaked gravitational waves, dark relics, and CMB complementarity, were explored by Bhaumik et al. [101].

6. **Future Detectors:**
   - Future detectors like Taiji, LISA, DECIGO, Big Bang Observer, Cosmic Explorer, Einstein Telescope, and KAGRA are expected to contribute significantly to the detection of SGWBs from PBHs.

7. **Pulsar Timing Arrays:**
   - Pulsar timing arrays have been used to search for an isotropic stochastic gravitational wave background [73-75].

8. **Template Banks and Simulations:**
   - Template banks like those developed by Ajith et al. are crucial for matching observed signals with theoretical predictions.
```

### Blackboard agentic pattern

The P2P pattern activates all ready agents in parallel, treating them as equal peers. However, there are scenarios where a centralized scheduler should decide which single agent fires next, applying conflict resolution when multiple agents could contribute. This is the blackboard pattern: agents are knowledge sources that post partial results to the `AgenticScope` (the blackboard), and a centralized planner inspects the blackboard after each step to activate the most appropriate agent.

Like P2P, agents activate implicitly when all their arguments are present in the scope. The key difference is that only one agent fires per step, and when multiple agents are ready, a `ConflictResolutionStrategy` determines which one takes priority. If no strategy is provided, the declaration order in the `subAgents` method is used as the default tie-breaker.

When a blackboard agent is invoked again on the same `AgenticScope`, for instance for the next request of a conversation, the scope still contains the results that its agents wrote under their output keys during the previous invocation, among them the one that satisfied the goal. They belong to that invocation, so the new one removes them from the scope before it starts, and its agents compute them again. Without this the new invocation would find its goal already satisfied, and return the previous result without invoking any agent. Only the results that its own agents wrote under their output keys are removed, including the ones of the agents of a workflow that is one of them: a value that an agent writes itself with `writeState`, under another key, stays. When something else has written a key again since, with `writeState` or through the map returned by `state()`, like the input of the new call, its `beforeCall` function, or an agent that runs before a blackboard nested in a workflow, that is a new value for the blackboard to start from, and it is kept. To keep one of the computed values as it is, write it again with `writeState`: putting the same object in the map changes nothing. An invocation resumed after an interruption removes nothing, and goes on from what it had computed. The names of those values are saved with the scope, apart from its state.

The `BlackboardPlanner` terminates successfully when the goal predicate is satisfied or no agent can fire (quiescence); if the maximum number of invocations is reached before the goal is satisfied, it throws an `IllegalStateException`. By default, the goal predicate checks whether the planner's `outputKey` is present in the scope — which is the most common termination condition:

```java
public class BlackboardPlanner implements Planner {

    private final Predicate<AgenticScope> goalPredicate;
    private final ConflictResolutionStrategy conflictResolutionStrategy;
    private final int maxInvocations;

    @Override
    public Action nextAction(PlanningContext planningContext) {
        // After each agent completes:
        // 1. Check goal predicate → done() if satisfied
        // 2. Find all agents whose inputs are available
        // 3. Pick the best one via conflict resolution (or declaration order)
        // 4. Return call(selectedAgent) — always exactly one agent per step
    }
}
```

The `ConflictResolutionStrategy` is a functional interface that receives the current scope and all candidate agents that are ready to fire, returning the one that should be activated. An agent whose [activation condition](#activation-conditions) is false is never a candidate, even when all its inputs are available, and an agent skipped anyway when invoked doesn't count as a change of its output that could activate other agents.

```java
@FunctionalInterface
public interface ConflictResolutionStrategy {

    AgentInstance resolve(AgenticScope scope, List<AgentInstance> candidates);
}
```

The interface ships with a few convenient factory methods, together with a `or` combinator to chain multiple strategies together. For instance, `declarationOrder()` simply picks the first candidate, preserving the order used in the `subAgents` method, while `agentOfType` selects the candidate matching a given type — optionally guarded by a condition on the `AgenticScope`, and returns `null` when the condition is not met or no candidate of that type is present. The `or` combinator chains two strategies: if the first returns `null`, the second is tried. Together they let you build pipelines like `agentOfType(X.class, condition).or(declarationOrder())` that read as "prefer agent of type X when the condition holds, otherwise fall back to declaration order".

As a practical example, consider a medical diagnostic system where specialist agents post findings to the blackboard, and a diagnosis is produced only when enough evidence has accumulated. The order in which agents fire is not predetermined, but depends on what data is available:

```java
SymptomExtractor symptomExtractor = AgenticServices.agentBuilder(SymptomExtractor.class)
        .chatModel(baseModel()).build();

LabResultAnalyzer labAnalyzer = AgenticServices.agentBuilder(LabResultAnalyzer.class)
        .chatModel(baseModel()).build();

DrugInteractionChecker drugInteraction = AgenticServices.agentBuilder(DrugInteractionChecker.class)
        .chatModel(baseModel()).build();

DiagnosisAgent diagnosis = AgenticServices.agentBuilder(DiagnosisAgent.class)
        .chatModel(baseModel()).build();

MedicalDiagnostics diagnostics = AgenticServices.plannerBuilder(MedicalDiagnostics.class)
        .subAgents(symptomExtractor, labAnalyzer, drugInteraction, diagnosis)
        .planner(BlackboardPlanner::new)
        .outputKey("diagnosis")
        .build();

String result = diagnostics.diagnose(patientInput, labResults, medications);
```

The `SymptomExtractor` fires first because its only input (`patientInput`) is available from the start. Once symptoms are extracted, both `LabResultAnalyzer` and `DrugInteractionChecker` may become eligible — but only one fires per step. Finally, `DiagnosisAgent` fires when both `symptoms` and `labAnalysis` are on the blackboard. The system terminates because the default goal predicate detects that `"diagnosis"` (the planner's `outputKey`) is now present in the scope. A custom goal predicate can be provided to the `BlackboardPlanner` constructor when the termination condition is more complex.

When the clinical context matters for agent ordering, a `ConflictResolutionStrategy` can inspect the scope state to make an informed decision. For example, if the patient's symptoms mention medications or side effects, drug interaction analysis should be prioritized over lab analysis. 

```java
MedicalDiagnostics diagnostics = AgenticServices.plannerBuilder(MedicalDiagnostics.class)
        .subAgents(symptomExtractor, labAnalyzer, drugInteraction, diagnosis)
        .planner(() -> new BlackboardPlanner(
                agentOfType(DrugInteractionChecker.class, scope -> {
                            String symptoms = scope.readState("symptoms", "");
                            return symptoms.toLowerCase().contains("medication")
                                    || symptoms.toLowerCase().contains("drug");
                        })
                        .or(declarationOrder())))
        .outputKey("diagnosis")
        .build();
```

To enrich this example, a `HumanInTheLoop` agent can also participate directly as a knowledge source in the blackboard. The `inputKey` method declares which scope key the human reviewer depends on, so the blackboard activates it only when that data is available. Its `outputKey` is set to `"symptoms"` — when the reviewer rejects a diagnosis, the return value overwrites the symptoms with additional information, which naturally re-triggers all agents that depend on symptoms:

```java
HumanInTheLoop humanReview = AgenticServices.humanInTheLoopBuilder()
        .description("Review the diagnosis and decide whether to approve or request additional analysis")
        .outputKey("symptoms")
        .inputKey(String.class, "diagnosis")
        .responseProvider(scope -> {
            String diagnosis = scope.readState("diagnosis", "");
            String symptoms = scope.readState("symptoms", "");
            if (!isAcceptable(diagnosis)) {
                return symptoms + ". Patient also reports blurred vision.";
            }
            scope.writeState("approvedDiagnosis", diagnosis);
            return symptoms;
        })
        .build();

MedicalDiagnostics diagnostics = AgenticServices.plannerBuilder(MedicalDiagnostics.class)
        .subAgents(symptomExtractor, labAnalyzer, drugInteraction, diagnosisAgent, humanReview)
        .planner(() -> new BlackboardPlanner(
                scope -> scope.hasState("approvedDiagnosis"),
                agentOfType(DrugInteractionChecker.class, scope -> {
                            String symptoms = scope.readState("symptoms", "");
                            return symptoms.toLowerCase().contains("medication")
                                    || symptoms.toLowerCase().contains("drug");
                        })
                        .or(declarationOrder())))
        .outputKey("approvedDiagnosis")
        .build();
```

The `inputKey(String.class, "diagnosis")` tells the blackboard that the reviewer should only activate after `"diagnosis"` is present in scope. When the reviewer rejects, the return value (enhanced symptoms) is written to the `"symptoms"` key via the HITL's `outputKey`. The blackboard's normal `onStateChanged("symptoms")` mechanism then re-activates agents that depend on symptoms (e.g. `DrugInteractionChecker` and `DiagnosisAgent`), producing a revised diagnosis for the next review. Note that in this second implementation the outputKey of the `MedicalDiagnostics` implemented through the `BlackboardPlanner` has been changed from `"diagnosis"` to `"approvedDiagnosis"` to give a chance to the `HumanInTheLoop` to participate in the agentic system's execution. In this way when the reviewer approves it writes the `"approvedDiagnosis"` in the `AgenticScope`, thus satisfying the goal predicate.

### Voting agentic pattern

The agentic patterns discussed up to this point all orchestrate agents that do different things — they split work, sequence tasks, or route decisions. However, there are cases where you want multiple agents to tackle the same problem independently, and then aggregate their answers to produce a more robust result. This is the voting (or council) pattern: run all sub-agents in parallel on the same input, collect their outputs as votes, and reconcile them through a pluggable aggregation strategy.

This pattern is especially useful for classification, content moderation, risk assessment, and any decision where consensus across diverse approaches is more reliable than a single agent's judgment. By having agents with different prompts, models, or perspectives analyze the same input, you reduce the chance that a single agent's bias or error propagates to the final result.

The `VotingPlanner` dispatches all sub-agents in parallel, waits for all of them to complete, and aggregates their outputs using a `VotingStrategy`:

```java
public class VotingPlanner implements Planner {

    private final VotingStrategy strategy;

    private List<AgentInstance> subagents;
    private int completedCount;
    private final List<Object> votes = new ArrayList<>();

    public VotingPlanner() {
        this(VotingStrategy.majority());
    }

    public VotingPlanner(VotingStrategy strategy) {
        this.strategy = strategy;
    }

    @Override
    public void init(InitPlanningContext initPlanningContext) {
        this.subagents = initPlanningContext.subagents();
    }

    @Override
    public Action firstAction(PlanningContext planningContext) {
        if (subagents.isEmpty()) {
            return done();
        }
        return call(subagents);
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        votes.add(planningContext.previousAgentInvocation().output());
        completedCount++;

        if (completedCount < subagents.size()) {
            return noOp();
        }

        return done(strategy.aggregate(votes));
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.STAR;
    }
}
```

The `firstAction` method dispatches all sub-agents at once. Since the topology is STAR, the framework executes them in parallel and calls `nextAction` once per agent completion. Each call collects the completed agent's output as a vote. When all agents have voted, the planner aggregates the results through the `VotingStrategy` and signals completion.

The `VotingStrategy` is a functional interface with a single method and three built-in static factory methods:

```java
@FunctionalInterface
public interface VotingStrategy {

    Object aggregate(Collection<Object> votes);

    static VotingStrategy majority() { ... }  // most common value wins
    static VotingStrategy average() { ... }   // mean of numeric values
    static VotingStrategy highest() { ... }   // max by natural ordering
}
```

- `majority()` groups votes by equality and returns the most common value — ideal for classification tasks where agents return categorical labels.
- `average()` computes the arithmetic mean of numeric votes — useful for scoring tasks where agents return confidence values or ratings.
- `highest()` picks the maximum value by natural ordering — suitable when you want the most optimistic or highest-confidence assessment.

Users can also provide a custom strategy via a lambda expression, for example to implement weighted voting, confidence-based filtering, or quorum rules.

To give a practical example of how this works, let's build a voting-based sentiment classifier that uses three independent agents with different prompts to classify customer feedback. Each agent is instructed to return exactly one word: POSITIVE, NEGATIVE, or NEUTRAL.

```java
public interface SentimentClassifier1 {

    @UserMessage("""
            Classify the sentiment of the following text.
            Reply with exactly one word: POSITIVE, NEGATIVE, or NEUTRAL.
            The text is: "{{text}}"
            """)
    @Agent("Classify the sentiment of a given text")
    String classify(@V("text") String text);
}

public interface SentimentClassifier2 {

    @UserMessage("""
            You are a sentiment analysis expert.
            Analyze the emotional tone of the following text and classify it.
            Reply with exactly one word: POSITIVE, NEGATIVE, or NEUTRAL.
            The text is: "{{text}}"
            """)
    @Agent("Analyze the emotional tone of a given text")
    String classify(@V("text") String text);
}

public interface SentimentClassifier3 {

    @UserMessage("""
            You are a customer feedback analyst.
            Determine whether the following feedback is positive, negative, or neutral.
            Reply with exactly one word: POSITIVE, NEGATIVE, or NEUTRAL.
            The text is: "{{text}}"
            """)
    @Agent("Determine the sentiment of customer feedback")
    String classify(@V("text") String text);
}
```

Each classifier approaches the same task from a slightly different angle: one is generic, one is an expert analyst, and one is specialized in customer feedback. These three agents can then be combined into a voting-based agentic system:

```java
SentimentClassifier1 c1 = AgenticServices.agentBuilder(SentimentClassifier1.class)
        .chatModel(baseModel())
        .outputKey("vote1")
        .build();

SentimentClassifier2 c2 = AgenticServices.agentBuilder(SentimentClassifier2.class)
        .chatModel(baseModel())
        .outputKey("vote2")
        .build();

SentimentClassifier3 c3 = AgenticServices.agentBuilder(SentimentClassifier3.class)
        .chatModel(baseModel())
        .outputKey("vote3")
        .build();

SentimentVoter voter = AgenticServices.plannerBuilder(SentimentVoter.class)
        .subAgents(c1, c2, c3)
        .outputKey("classification")
        .planner(VotingPlanner::new)
        .build();

ResultWithAgenticScope<String> result = voter.classify(
        "I absolutely love this product! It exceeded all my expectations.");
```

With this configuration the three classifiers are invoked in parallel on the same text. Each writes its classification to its own output key (`vote1`, `vote2`, `vote3`), and the `VotingPlanner` collects all three results. Since the default constructor uses `VotingStrategy.majority()`, the most common classification wins. For the clearly positive text above, all three agents will likely return `POSITIVE`, yielding a unanimous result. But even in ambiguous cases where one agent disagrees, the majority vote ensures a robust final classification.

To use a different aggregation strategy, simply pass it to the `VotingPlanner` constructor:

```java
.planner(() -> new VotingPlanner(VotingStrategy.average()))
```

or provide a completely custom strategy:

```java
.planner(() -> new VotingPlanner(votes ->
        votes.stream()
                .map(Object::toString)
                .map(String::toUpperCase)
                .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()))
                .entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse(null)))
```

This custom strategy normalizes all votes to uppercase before counting, handling minor formatting differences between agents (e.g. "Positive" vs "POSITIVE").

A voter skipped because of its [activation condition](#activation-conditions), or because it is optional and an argument is missing, doesn't vote, and neither does one that returns no value. When nobody voted the `VotingPlanner` returns no result instead of aggregating.

A voter can also be a [human-in-the-loop](#human-in-the-loop) step. The votes are aggregated only when they are all there: while the vote of the human is awaited the voting is suspended, and when it is resumed the answer is counted with the votes of the other voters, which are not invoked again. A human who answers with no value does not vote.

A voter can be [asynchronous](#asynchronous-agents) too. The `VotingPlanner` waits for the voters that are still running when all of them have been invoked, as the result of an asynchronous agent is waited for wherever it is read, and then aggregates the votes: the voting returns its result in one call. Only an asynchronous voter that asks a human suspends it, as described above.

A vote that arrives later is read from the output key of its voter. So a voter that is a human-in-the-loop step or is asynchronous needs an output key that no other voter has, and the first call of the voting fails with an `AgenticSystemConfigurationException` otherwise: note that the human-in-the-loop steps have the same output key by default. Any other voter that returns a response still to be completed, like an agent returning a `SuspendedResponse` itself, needs an output key too, and the voting fails with an `IllegalStateException` when it has none. The listing of the `VotingPlanner` above is simplified and leaves out this handling of the votes that are not there yet, which the `VotingPlanner` of the `langchain4j-agentic-patterns` module has.

### Debate agentic pattern

The patterns discussed so far either dispatch agents once (voting), activate them based on data availability (blackboard, P2P), or sequence them toward a goal (GOAP). None of them supports adversarial refinement — a process where agents see each other's reasoning and iteratively revise their positions. The debate pattern fills this gap: agents generate independent answers in parallel, then enter critique rounds where they can read the full debate history and refine their arguments. Rounds continue until the agents converge on the same answer or a maximum number of rounds is reached, at which point a judge agent renders a final verdict.

This pattern is especially useful for fact-checking, risk assessment, code review, and any domain where exposing agents to competing arguments improves output quality. By forcing agents to confront and respond to each other's reasoning, the debate pattern catches issues that any single agent might miss and filters out false positives through adversarial scrutiny.

This pattern is implemented through a `DebatePlanner` that partitions its sub-agents into *debaters* (all but the last) and a *judge* (the last registered sub-agent). The planner is configured with two parameters: `maxRounds` (default 3) and a `ConvergenceStrategy` (default `unanimous()`).

During initialization, the planner validates that at least three sub-agents are registered (two debaters and one judge) and splits the list accordingly. The first action seeds an empty `debateContext` key in the `AgenticScope` — this is necessary because debater agents reference this key via `@V(DEBATE_CONTEXT_KEY)`, and without it the first round would fail with a `MissingArgumentException`. It then dispatches all debaters in parallel.

As each debater completes, `nextAction` is called (serialized under the framework's lock). The planner records each output in a map keyed by agent name and returns `noOp()` until all debaters have finished. Once all responses are collected, it checks two conditions: whether the `ConvergenceStrategy` reports convergence, and whether the current round has reached `maxRounds`. In either case, the planner enters the judge phase — it formats the debate context as `AgentName: "response"` entries (one per line), writes it to the scope, and dispatches the judge agent. When the judge completes, the planner returns `done()` with the judge's output as the final result. If neither convergence nor the round limit is reached, the planner writes the current debate context to the scope, increments the round counter, and re-dispatches all debaters for another critique round where they can see and respond to each other's prior arguments.

The `ConvergenceStrategy` is a functional interface with a single method `hasConverged(Collection<Object> positions)`. Two built-in strategies are provided: `unanimous()` checks for exact equality across all positions (suitable for label-based decisions like APPROVE/REJECT), and `unanimousLastWord()` extracts the last word from each position, normalizes it to uppercase, and checks that all agents ended with the same verdict. For more nuanced convergence logic — such as semantic similarity or threshold-based agreement — users can supply a custom strategy as a lambda.

To see this pattern in action, let's build a debate panel where three ethics debaters argue from different philosophical perspectives, and a judge synthesizes their arguments into a final verdict:

```java
public interface UtilitarianDebater {

    @UserMessage("""
            You are a utilitarian ethics debater. \
            Consider the following question and argue from a utilitarian perspective, maximizing overall well-being.
            If previous debate context is provided, consider the other debaters' arguments and refine your position.
            Keep your response to 2-3 sentences. End with a one-word verdict: AGREE or DISAGREE.
            Question: {{question}}
            Previous debate context: {{debateContext}}
            """)
    @Agent(value = "Argues from a utilitarian ethics perspective", name = "Utilitarian")
    String debate(@V("question") String question, @V(DEBATE_CONTEXT_KEY) String debateContext);
}

public interface DeontologicalDebater {

    @UserMessage("""
            You are a deontological ethics debater. \
            Consider the following question and argue based on moral rules, duties, and rights.
            If previous debate context is provided, consider the other debaters' arguments and refine your position.
            Keep your response to 2-3 sentences. End with a one-word verdict: AGREE or DISAGREE.
            Question: {{question}}
            Previous debate context: {{debateContext}}
            """)
    @Agent(value = "Argues from a deontological ethics perspective", name = "Deontologist")
    String debate(@V("question") String question, @V(DEBATE_CONTEXT_KEY) String debateContext);
}

public interface PragmatistDebater {

    @UserMessage("""
            You are a pragmatist debater. \
            Consider the following question and argue based on practical consequences and real-world outcomes.
            If previous debate context is provided, consider the other debaters' arguments and refine your position.
            Keep your response to 2-3 sentences. End with a one-word verdict: AGREE or DISAGREE.
            Question: {{question}}
            Previous debate context: {{debateContext}}
            """)
    @Agent(value = "Argues from a pragmatist perspective", name = "Pragmatist")
    String debate(@V("question") String question, @V(DEBATE_CONTEXT_KEY) String debateContext);
}

public interface EthicsJudge {

    @UserMessage("""
            You are an impartial ethics judge. \
            Review the debate context where multiple debaters have argued about a question from different perspectives.
            Synthesize their arguments and provide a balanced, well-reasoned final verdict in 3-4 sentences.
            Debate context: {{debateContext}}
            """)
    @Agent(value = "Renders a final verdict by synthesizing debate arguments", name = "Judge")
    String judge(@V("debateContext") String debateContext);
}
```

Each debater takes both a `question` (the original input, stays constant) and a `debateContext` (updated by the planner each round with the debate history). The `@V(DEBATE_CONTEXT_KEY)` references the public constant from `DebatePlanner`, and the explicit `name` on each `@Agent` controls how agents are labeled in the debate context. The judge only receives the `debateContext`, since the original question is embedded in the debate exchanges. Note that each debater must have a distinct `outputKey` to prevent them from overwriting each other.

The top-level planner interface and wiring look like this:

```java
public interface EthicsPanel {

    @Agent
    String debate(@V("question") String question);
}

UtilitarianDebater d1 = AgenticServices.agentBuilder(UtilitarianDebater.class)
        .chatModel(baseModel())
        .outputKey("utilitarian")
        .build();

DeontologicalDebater d2 = AgenticServices.agentBuilder(DeontologicalDebater.class)
        .chatModel(baseModel())
        .outputKey("deontological")
        .build();

PragmatistDebater d3 = AgenticServices.agentBuilder(PragmatistDebater.class)
        .chatModel(baseModel())
        .outputKey("pragmatist")
        .build();

EthicsJudge judge = AgenticServices.agentBuilder(EthicsJudge.class)
        .chatModel(baseModel())
        .outputKey("verdict")
        .build();

EthicsPanel panel = AgenticServices.plannerBuilder(EthicsPanel.class)
        .subAgents(d1, d2, d3, judge)
        .outputKey("verdict")
        .planner(() -> new DebatePlanner(3))
        .build();

String result = panel.debate(
        "Is it ethical to use AI-generated art in commercial products without crediting the AI tool?");
```

The debaters are listed first, and the judge is always the last sub-agent. In round 1, all three debaters produce independent positions. In round 2, each debater sees the others' arguments and can refine, dispute, or expand their position. Whether the debaters converge or the maximum number of rounds is reached, the judge always renders the final verdict based on the full debate context. A debater skipped because of its [activation condition](#activation-conditions) doesn't contribute to a round, keeping its position of the previous round if any, while a skipped judge ends the debate with the current value of its output key.

To customize the convergence check or the number of rounds:

```java
.planner(() -> new DebatePlanner(5))  // allow up to 5 rounds
```

```java
.planner(() -> new DebatePlanner(positions ->
        positions.stream().allMatch(p -> p.toString().contains("AGREE"))))  // custom convergence
```

### Belief-Desire-Intention (BDI) agentic pattern

The Belief-Desire-Intention (BDI) pattern models the classic AI concept of an agent that maintains explicit goals, evaluates which goals are currently achievable, and reactively switches between them when the environment changes. The planner implementing this pattern maintains three structures — Beliefs (the current world state from the `AgenticScope`), Desires (a set of prioritized goals), and Intentions (the committed plan currently being executed). At each step, the planner checks whether a higher-priority desire has become achievable and, if so, drops the current intention and re-deliberates. This makes BDI naturally suited for dynamic environments where multiple competing goals must be balanced and priorities can shift at any time.

A `Desire` is defined as a record combining a name, a priority level, an achievability predicate, a satisfaction predicate, and the ordered list of agent types that form the intention for pursuing that desire:

```java
public record Desire(String name, int priority,
                     Predicate<AgenticScope> achievable,
                     Predicate<AgenticScope> satisfied,
                     List<Class<?>> agentTypes) {

    public static Desire of(String name, int priority,
                            Predicate<AgenticScope> achievable,
                            Predicate<AgenticScope> satisfied,
                            Class<?>... agentTypes) {
        return new Desire(name, priority, achievable, satisfied, List.of(agentTypes));
    }

    public static Desire of(String name, int priority,
                            String achievableStateKey,
                            String satisfiedStateKey,
                            Class<?>... agentTypes) {
        return new Desire(name, priority,
                scope -> scope.hasState(achievableStateKey),
                scope -> scope.hasState(satisfiedStateKey),
                List.of(agentTypes));
    }
}
```

The `BDIPlanner`, implementing this pattern, takes a list of `Desire` instances and implements the deliberation cycle. During initialization, it maps each registered sub-agent by its type so that desires can reference agents by class. When execution begins, the planner filters all desires to find those that are currently achievable and not yet satisfied, selects the one with the highest priority (among equal priorities, the one declared first in the list wins), and commits to its intention, defined as the ordered sequence of agents defined by that desire. On each subsequent step, the planner runs three checks: first, **satisfaction**, testing if the current desire is now satisfied, the planner re-deliberates to select the next desire; second, **preemption**, verifying if a strictly higher-priority desire has become achievable due to belief changes (new values written to the `AgenticScope`), the current intention is suspended and the higher-priority one takes over; third, **viability** checking if the current desire is still achievable and unsatisfied, the planner advances to the next agent in the intention sequence. When a preempted desire is later re-selected, it resumes from where it left off rather than restarting, so that agents that already completed are not re-invoked.

Execution terminates successfully when all desires are satisfied or none are achievable. The planner throws `IllegalStateException` in two misbehaving scenarios: if a desire's entire intention completes but the desire remains unsatisfied (the agents don't write the keys the satisfied predicate expects), or if the configurable maximum invocation count is reached with unsatisfied desires still pending.

On crash recovery, the planner deliberates again: satisfied desires are skipped, and the selected desire goes on from the agent of its intention that had not completed, since the planner saves the progress of each desire. The agents of the intention that completed before the crash are not invoked again, while the one that was running is, as for every pattern.

A new invocation on the same `AgenticScope`, for instance for the next request of a conversation, starts from the beginning instead. The results that the agents wrote under their output keys during the previous invocation, including the ones of the agents of a workflow that is one of them, would leave every desire satisfied, so the planner removes them from the scope before it deliberates, and pursues its desires again. As for the [blackboard](#blackboard-agentic-pattern), a value that something else has written again since, like the input of the new call, is kept.

To illustrate this pattern, consider an autonomous trading system with five AI agents and one non-AI agent. The `MarketRecommendationAgent` returns a `MarketRecommendation` enum, and hedging is only triggered when the recommendation is `SELL` or `STRONG_SELL`. The `HedgingStrategyDefaulter` is a non-AI agent that ensures `hedgingStrategy` is always present in scope (defaulting to `"None"` when hedging was skipped), so the `RebalancingAgent` can always receive it as input:

```java
public enum MarketRecommendation {
    STRONG_BUY, BUY, HOLD, SELL, STRONG_SELL
}

public interface MarketAnalysisAgent {
    @UserMessage("Analyze the market data and portfolio. Market: {{marketData}} Portfolio: {{portfolio}}")
    @Agent(value = "Analyze market conditions", outputKey = "marketAnalysis")
    String analyzeMarket(@V("marketData") String marketData, @V("portfolio") String portfolio);
}

public interface MarketRecommendationAgent {
    @UserMessage("Based on the market analysis, provide a trading recommendation. Market analysis: {{marketAnalysis}}")
    @Agent(value = "Provide a trading recommendation", outputKey = "recommendation")
    MarketRecommendation recommend(@V("marketAnalysis") String marketAnalysis);
}

public static class HedgingStrategyDefaulter {
    @Agent(outputKey = "hedgingStrategy")
    public String defaultHedging(AgenticScope scope) {
        return scope.hasState("hedgingStrategy") ? (String) scope.readState("hedgingStrategy") : "None";
    }
}

public interface RebalancingAgent {
    @UserMessage("Suggest rebalancing based on: {{marketAnalysis}} Hedging strategy: {{hedgingStrategy}} Portfolio: {{portfolio}}")
    @Agent(value = "Rebalance portfolio", outputKey = "rebalancingPlan")
    String rebalance(@V("marketAnalysis") String marketAnalysis,
                     @V("hedgingStrategy") String hedgingStrategy,
                     @V("portfolio") String portfolio);
}

public interface HedgingAgent {
    @UserMessage("Recommend hedging strategies based on: {{marketAnalysis}}")
    @Agent(value = "Hedge against risks", outputKey = "hedgingStrategy")
    String hedge(@V("marketAnalysis") String marketAnalysis);
}

public interface LiquidityAgent {
    @UserMessage("Assess liquidity for portfolio: {{portfolio}}")
    @Agent(value = "Maintain liquidity", outputKey = "liquidityAssessment")
    String assessLiquidity(@V("portfolio") String portfolio);
}
```

These agents are wired into a BDI-based trading system with four desires of different priorities. Note how the "hedge risks" desire uses a predicate-based achievability check that inspects the recommendation value, and the "rebalance portfolio" desire includes the `HedgingStrategyDefaulter` before the `RebalancingAgent` to guarantee the `hedgingStrategy` scope value is present:

```java
TradingSystem tradingSystem = AgenticServices.plannerBuilder(TradingSystem.class)
        .subAgents(marketAnalysis, recommendation, new HedgingStrategyDefaulter(),
                   rebalancing, hedging, liquidity)
        .planner(() -> new BDIPlanner(List.of(
                Desire.of("analyze market", 1,
                        "marketData", "recommendation",
                        MarketAnalysisAgent.class, MarketRecommendationAgent.class),
                Desire.of("hedge risks", 2,
                        scope -> scope.hasState("recommendation")
                                && Set.of(MarketRecommendation.SELL, MarketRecommendation.STRONG_SELL)
                                    .contains(scope.readState("recommendation")),
                        scope -> scope.hasState("hedgingStrategy"),
                        HedgingAgent.class),
                Desire.of("rebalance portfolio", 1,
                        "recommendation", "rebalancingPlan",
                        HedgingStrategyDefaulter.class, RebalancingAgent.class),
                Desire.of("maintain liquidity", 1,
                        "portfolio", "liquidityAssessment",
                        LiquidityAgent.class)
        )))
        .build();
```

When invoked with market data and portfolio state, the planner's deliberation cycle works as follows: the "analyze market" and "maintain liquidity" desires are initially achievable. Once the `MarketAnalysisAgent` and `MarketRecommendationAgent` complete, the recommendation determines the next step. If the recommendation is `SELL` or `STRONG_SELL`, the "hedge risks" desire (priority 2) becomes achievable and preempts any lower-priority work, causing the planner to invoke the `HedgingAgent`. After hedging completes, the planner re-deliberates: the "rebalance portfolio" desire runs `HedgingStrategyDefaulter` (which preserves the existing hedging strategy) followed by `RebalancingAgent`, which receives the hedging strategy as input. If the recommendation is not `SELL` or `STRONG_SELL`, hedging is skipped entirely, and the `HedgingStrategyDefaulter` writes `"None"` so that `RebalancingAgent` can still proceed. This reactive, condition-driven switching is the essence of BDI — the system adapts its behavior based on changing beliefs rather than following a rigid plan.

### Decision router agentic pattern

:::note
The decision router is based on the experimental [`DecisionModel` API](decision-models.md) and may change in future releases.
:::

The decision router is provided by the `langchain4j-agentic-patterns` module, and also requires a decision model integration, such as `langchain4j-typesafe`.

The conditional workflow discussed before routes a request to the right expert in two steps: an LLM-based `CategoryRouter` agent writes a category in the `AgenticScope`, then a conditional agent evaluates one predicate per expert against that category. This works, but every routing decision costs a full LLM call whose textual answer has to be parsed, it requires an enum and a predicate to be kept in sync with the experts, and it says nothing about how sure the LLM was about its choice.

A [decision model](decision-models.md) is a better fit for this kind of task: instead of generating text, it answers typed questions about an input, returning the probability of each possible answer. The decision router pattern uses one to choose among its subagents directly: each subagent is an option of a single choice question, described by its name and description, and the decision model returns the most probable one together with the probability of every subagent. Optionally, with an activation threshold, the router asks instead whether each subagent should handle the request, and invokes in parallel all those whose probability reaches the threshold, which is useful when a request spans more than one domain.

The `DecisionRouterPlanner` implementing this pattern is created with a `DecisionModel` and, optionally, an activation threshold strictly between 0 and 1. When it is initialized, the planner turns each of its subagents into an option of a single `ChoiceQuestion`, "Which agent is best suited to handle this request?", using the name of the subagent as the option name and its description as the description of when that option applies. Two subagents can have the same name: only in this case the planner identifies each of them by its agent id, which is its name followed by its position among the subagents, such as `medical$0`, instead of its name, and the decision model tells them apart by their descriptions. With an activation threshold, it creates instead one `YesNoQuestion` per subagent, like "Should the agent 'medical' (A medical expert, answering questions about health, injuries and treatments) handle this request?", all asked in the same request. A subagent without a description is described by its name. This means that the descriptions of the subagents are what the decision model reads to route a request, so they should clearly state which requests each subagent is meant to handle. The input of the question is made of the arguments of the router agent itself, read from the `AgenticScope`, so the router has to be defined through a typed agent interface.

Besides the two constructors used in the examples below, the planner has a builder, which also allows replacing the texts of both questions: `choiceQuestion` sets the question of the choice among the subagents, a plain text since nothing is inserted into it, and `relevanceQuestionTemplate` sets the template of the yes/no question asked for each subagent, which must contain the `{{name}}` or the `{{description}}` variable.

```java
DecisionRouterPlanner.builder()
        .decisionModel(decisionModel)
        .activationThreshold(0.5)
        .relevanceQuestionTemplate(PromptTemplate.from(
                "Is the following expert the right one to answer this request? {{description}}"))
        .build()
```

When the router is invoked, the planner asks the decision model these questions in a single call, and then selects the subagents to activate from the answers. Internally, its `firstAction` method does roughly the following:

```java
DecisionResponse response = decide(planningContext.agenticScope());
activated = activationThreshold == null
        ? List.of(response.choice(QUESTION_NAME).value())
        : routes.keySet().stream()
                .filter(name -> response.yesNo(name).probability() >= activationThreshold)
                .toList();
```

Without an activation threshold, only the most probable subagent is invoked, and the `nextAction` method returns its output as the result of the router. With an activation threshold, all the subagents whose probability of "yes" is at least the threshold are invoked in parallel, and the `nextAction` method collects their outputs, so that the result of the router is a map from the name of each invoked subagent to its output, which is empty when no subagent reaches the threshold. Only the output of a subagent whose name is shared by other subagents is put in the map under its id instead of its name.

The planner also saves the names of the activated subagents, and the outputs of those that already completed, as its execution state, so this state does not depend on the order in which the subagents are declared. Only the subagents sharing a name are saved under their ids, which contain their position, and have to be declared in the same position when the router is resumed. The router fails with an `IllegalStateException` when a subagent saved in its execution state is no longer one of its subagents. This way, when the agentic system is resumed after a [suspension](#agenticscope-and-agentic-systems-recoverability), for instance because one of the activated subagents is waiting for a human, or after a crash, the router doesn't ask the decision model again: it only invokes the activated subagents that didn't run yet, and its result still contains the outputs collected before the interruption.

To give a practical example, let's reimplement the expert router of the conditional workflow section. The experts are the same, except that their descriptions now say which requests they handle:

```java
public interface MedicalExpert {

    @UserMessage("""
        You are a medical expert.
        Analyze the following user request under a medical point of view and provide the best possible answer.
        The user request is {{request}}.
        """)
    @Agent(description = "A medical expert, answering questions about health, injuries and treatments",
            outputKey = "medicalResponse")
    String medical(@V("request") String request);
}
```

with similar `LegalExpert` (`"A legal expert, answering questions about laws, rights, contracts and lawsuits"`) and `TechnicalExpert` (`"A technical expert, answering questions about computers, software and devices"`) agents. There is no need for the `CategoryRouter` agent and the `RequestCategory` enum anymore: the `ExpertRouterAgent` interface is directly implemented by a `DecisionRouterPlanner`, configured with a decision model like [TypeSafe](../integrations/decision-models/typesafe.md):

```java
DecisionModel decisionModel = TypeSafeDecisionModel.builder()
        .apiKey(System.getenv("TYPESAFE_API_KEY"))
        .modelName("jev-1.13.0")
        .build();

ExpertRouterAgent expertRouterAgent = AgenticServices.plannerBuilder(ExpertRouterAgent.class)
        .subAgents(medicalExpert, legalExpert, technicalExpert)
        .outputKey("response")
        .planner(() -> new DecisionRouterPlanner(decisionModel))
        .build();

String response = expertRouterAgent.ask("I broke my leg, what should I do?");
```

Here the decision model receives the input `{"request": "I broke my leg, what should I do?"}` and the question "Which agent is best suited to handle this request?" with the options `medical`, `legal` and `technical`, and chooses `medical`, so that only the `MedicalExpert` is invoked and its answer is returned.

Some requests, however, belong to more than one domain. To invoke all the experts whose probability reaches a given threshold, pass the threshold to the planner and let the router return a map, from the name of each invoked expert to its answer:

```java
public interface MultiExpertRouterAgent {

    @Agent
    Map<String, String> ask(@V("request") String request);
}

MultiExpertRouterAgent multiExpertRouterAgent = AgenticServices.plannerBuilder(MultiExpertRouterAgent.class)
        .subAgents(medicalExpert, legalExpert, technicalExpert)
        .outputKey("responses")
        .planner(() -> new DecisionRouterPlanner(decisionModel, 0.5))
        .build();

Map<String, String> responses = multiExpertRouterAgent.ask(
        "I broke my leg in a car accident caused by another driver: " +
        "how should I take care of my leg, and can I sue the driver for damages?");
```

For this request both the `MedicalExpert` and the `LegalExpert` are expected to reach the threshold, so they are invoked in parallel and the returned map contains their two answers, under the `medical` and `legal` keys. When no expert reaches the threshold, for instance for a request asking for a chocolate cake recipe, none of them is invoked and the returned map is empty.

Note that each subagent gets its own probability, independent of the others: several subagents can reach a high threshold, and adding a subagent doesn't change the probabilities of the existing ones. For the same reason, a subagent with a very broad description, like a general assistant answering any kind of question, tends to be activated for most requests, so with a threshold it is better to describe each subagent precisely, and to treat an empty result as the case where no subagent is relevant. Also, probabilities are not calibrated in the same way by different models, so the threshold should be tuned on your own requests, and tuned again when you change the decision model or its version.

As with any other agentic pattern, the decision router can be a step of a more complex agentic system. For instance, the answers of the activated experts can be merged into a single one by a `ResponseSynthesizer` agent, invoked after the router in a sequence:

```java
public interface ResponseSynthesizer {

    @UserMessage("""
        Merge the answers that different experts gave to the same user request into a single answer.
        The user request is: {{request}}
        The answers of the experts, keyed by expert, are: {{responses}}
        """)
    @Agent(description = "Merges the answers of several experts into one", outputKey = "answer")
    String synthesize(@V("request") String request, @V("responses") Map<String, String> responses);
}

public interface ExpertPipeline {

    @Agent
    String process(@V("request") String request);
}

ResponseSynthesizer responseSynthesizer = AgenticServices.agentBuilder(ResponseSynthesizer.class)
        .chatModel(BASE_MODEL)
        .build();

ExpertPipeline pipeline = AgenticServices.sequenceBuilder(ExpertPipeline.class)
        .subAgents(multiExpertRouterAgent, responseSynthesizer)
        .outputKey("answer")
        .build();
```

The same router can also be defined with the declarative API, by providing the planner through a static method annotated with `@PlannerSupplier`:

```java
public interface DeclarativeExpertRouter {

    @PlannerAgent(
            outputKey = "response",
            subAgents = {MedicalExpert.class, LegalExpert.class, TechnicalExpert.class})
    String ask(@V("request") String request);

    @PlannerSupplier
    static Planner planner() {
        return new DecisionRouterPlanner(TypeSafeDecisionModel.builder()
                .apiKey(System.getenv("TYPESAFE_API_KEY"))
                .modelName("jev-1.13.0")
                .build());
    }
}
```

where the experts provide their chat model through a `@ChatModelSupplier`, as discussed in the [declarative API](#declarative-api) section.

Finally, keep in mind that the arguments of the router agent are sent to the decision model as they are, so they can be strings, numbers, booleans, or maps and lists of them: an argument of any other type is rejected by the decision model with an error explaining which types are supported. Also note that the routing decision follows the user's input, so it is not an authorization boundary: a subagent that must only be used under some conditions, for instance by authorized users, has to enforce its own access checks, for instance through an [activation condition](#activation-conditions). Only the subagents whose activation condition holds are offered to the decision model, which isn't asked at all when none does, and in that case the router returns no result, or an empty map with an activation threshold. Without an activation threshold, when only one subagent is active, it is invoked without asking the decision model. A subagent skipped anyway when invoked, because its condition changed after the decision, is left out of the map returned with an activation threshold, while without a threshold the router returns no result.

The response of the decision call is notified to the `onPlannerModelResponse` method of the [listeners](#observability). Without an activation threshold it holds the answer to the question named `DecisionRouterPlanner.CHOICE_QUESTION_NAME`, read with `decisionResponse.choice(CHOICE_QUESTION_NAME)`: the subagent chosen by the decision model, with the probability of each candidate when the model reports them. With an activation threshold it holds one answer for each candidate, named after its agent and read with `decisionResponse.yesNo(name)`: the probability that the candidate should handle the request. The `AgentMonitor` counts its tokens on the invocation of the router, separately from the ones of the experts it invokes.

### Confidence cascade agentic pattern

:::note
The confidence cascade is based on the experimental [`DecisionModel` API](decision-models.md) and may change in future releases.
:::

The confidence cascade is provided by the `langchain4j-agentic-patterns` module, and also requires a decision model integration, such as `langchain4j-typesafe`.

In many agentic systems most requests are easy and could be answered by a small, cheap model, while a few of them need a large model or even a human. Sending every request to the most capable agent pays the highest price for all of them, while sending them to the cheapest one gives poor answers to the hard ones. When the difficulty of a request can be told from the request alone, the [decision router](#decision-router-agentic-pattern) can send it straight to a cheap or to a capable agent. Often, however, it is only possible to tell whether a cheap agent was good enough after seeing its answer.

The confidence cascade pattern addresses this trade-off. Its subagents are declared from the cheapest to the most capable, for instance an agent on a small model, the same agent on a large model, and finally a human: these are the tiers of the cascade. The first tier answers the request, then a [decision model](decision-models.md) grades its answer against the request. If the probability that the answer is good enough reaches an acceptance threshold the answer is returned, otherwise the next, more expensive tier is tried. A decision model fits this grade well: it returns a probability instead of a text to parse, and grading an answer is far cheaper than producing it.

The `ConfidenceCascadePlanner` implementing this pattern is created with a `DecisionModel`, an acceptance threshold strictly between 0 and 1 and, optionally, an acceptance criterion describing when an answer should be accepted. When it is initialized, the planner takes its subagents, in declaration order, as the tiers, and the arguments of the cascade agent itself as the request, so the cascade has to be defined through a typed agent interface, and must have at least two subagents. Its `firstAction` method calls the first tier, and its `nextAction` method grades the answer of the tier that just completed: it asks the decision model the `YesNoQuestion` "Does the answer fully and correctly address the request?", with an input made of the arguments of the cascade agent plus the answer under the `candidateAnswer` field, and with the acceptance criterion, if any, as the `yesWhen` description of the question. Internally, once the answer of a tier is available, the planner does roughly the following:

```java
double probability = acceptance(planningContext.agenticScope(), answer);
if (probability >= acceptanceThreshold) {
    return done(answer);
}
return call(tiers.get(++tier));
```

The last tier is never graded: its answer is returned anyway. More precisely, the answer of a tier is returned without grading it whenever no later tier is active according to the [activation conditions](#activation-conditions) of the subagents, which saves a decision call, and a tier that is skipped when invoked is passed over without a grade. When all the remaining tiers are skipped, the cascade returns the latest answer it obtained.

The planner saves the tier it is trying as its execution state, so that after a [suspension](#agenticscope-and-agentic-systems-recoverability), for instance because a tier is waiting for a human, or after a crash, the cascade resumes from that tier without paying again for the cheaper ones. A human can also be a tier in the middle of the cascade: its answer is then graded like any other when the cascade is resumed. For this reason the tiers whose answer can be delayed, that is human-in-the-loop and asynchronous agents, must declare an output key, from which the planner reads their answer.

To give a practical example, consider a support assistant for a coffee machine. The first tier is a cheap FAQ agent, running on a small model and limited to the questions about the product:

```java
public interface FaqAgent {

    @UserMessage("""
        You are the FAQ assistant of the Brewmaster 3000 coffee machine.
        Answer the following user request in no more than 3 sentences, using only your knowledge of the
        Brewmaster 3000 coffee machine: how to set it up, brew coffee, clean and descale it, and fix its common issues.
        If the request is not about the Brewmaster 3000 coffee machine, answer exactly:
        "I can only help with the Brewmaster 3000 coffee machine."
        The user request is {{request}}.
        """)
    @Agent(description = "Answers frequently asked questions about the Brewmaster 3000 coffee machine",
            outputKey = "faqAnswer")
    String faq(@V("request") String request);
}
```

while the second tier is an `ExpertAgent` running on a large model and able to answer any request:

```java
public interface ExpertAgent {

    @UserMessage("""
        You are an expert assistant able to answer any question.
        Provide the best possible answer to the following user request in no more than 3 sentences.
        The user request is {{request}}.
        """)
    @Agent(description = "An expert assistant answering any question", outputKey = "expertAnswer")
    String expert(@V("request") String request);
}
```

The `SupportCascade` interface is directly implemented by a `ConfidenceCascadePlanner`, configured with a decision model like [TypeSafe](../integrations/decision-models/typesafe.md):

```java
public interface SupportCascade {

    @Agent
    String ask(@V("request") String request);
}

FaqAgent faqAgent = AgenticServices.agentBuilder(FaqAgent.class)
        .chatModel(SMALL_MODEL)
        .build();
ExpertAgent expertAgent = AgenticServices.agentBuilder(ExpertAgent.class)
        .chatModel(LARGE_MODEL)
        .build();

DecisionModel decisionModel = TypeSafeDecisionModel.builder()
        .apiKey(System.getenv("TYPESAFE_API_KEY"))
        .modelName("jev-1.13.0")
        .build();

SupportCascade supportCascade = AgenticServices.plannerBuilder(SupportCascade.class)
        .subAgents(faqAgent, expertAgent)
        .outputKey("answer")
        .planner(() -> new ConfidenceCascadePlanner(decisionModel, 0.5))
        .build();

String answer = supportCascade.ask("How do I descale my Brewmaster 3000 coffee machine?");
```

Here the `FaqAgent` answers the request, then the decision model receives the input `{"request": "How do I descale my Brewmaster 3000 coffee machine?", "candidateAnswer": "..."}` and the question "Does the answer fully and correctly address the request?". The probability of "yes" is high, so the answer of the FAQ agent is returned and the `ExpertAgent` is never invoked. For a request like "How do I set up a home network with two routers?", instead, the FAQ agent answers that it can only help with the coffee machine, the probability is low, and the request escalates to the `ExpertAgent`, whose answer is returned without being graded, since it is the last tier.

An acceptance criterion makes the grade stricter, or more specific to the application, than the default question alone:

```java
new ConfidenceCascadePlanner(decisionModel, 0.5,
        "The answer gives concrete instructions that solve the user's problem, " +
        "instead of saying that it cannot help or redirecting the user elsewhere")
```

The planner can also be created through a builder, which in addition allows replacing the question itself, for instance to ask it in the language of the requests. It is a plain text, since the request and the answer are the input of the decision and nothing is inserted into the question:

```java
ConfidenceCascadePlanner.builder()
        .decisionModel(decisionModel)
        .acceptanceThreshold(0.5)
        .acceptanceCriterion("The answer gives concrete instructions that solve the user's problem")
        .question("Does the answer solve the problem described in the request?")
        .build()
```

By default, a failure of the decision model fails the invocation of the cascade. When the decision model is a hosted service, a fallback strategy keeps an outage of that service from failing the whole workflow:

```java
ConfidenceCascadePlanner.builder()
        .decisionModel(decisionModel)
        .acceptanceThreshold(0.5)
        .fallbackStrategy(ConfidenceCascadePlanner.FallbackStrategy.ESCALATE)
        .build()
```

With `ESCALATE`, an answer that cannot be graded is handled like a rejected answer, so the next tier is tried. With `ACCEPT`, it is returned without a grade. `FAIL`, the default, fails the invocation of the cascade. An answer cannot be graded when the call to the decision model fails, for instance because of a timeout, a rate limit or a server error, when the response of the decision model is invalid, or when the decision model refuses to answer. A warning is logged each time. Errors that would happen again for every request fail the invocation of the cascade whatever the fallback strategy, so that a wrong configuration does not go unnoticed: an invalid API key, an unknown model, an input that the decision model does not support, such as an image for a text-only decision model, or an invalid argument, such as a missing model name. A cancellation or an interruption also fails the invocation.

A few things to keep in mind. The cascade saves money and time only when most requests are accepted at a cheap tier: an escalated request pays for every tier it went through, plus one decision call for each graded answer, and these calls run one after the other. The grade is a relevance and completeness signal, not a proof of correctness: the decision model can judge whether an answer addresses the request, but it cannot verify facts, so the cascade suits the cases where a cheap check can tell a good answer from a bad one. For the same reason, a cheap tier should be grounded, for instance through [RAG](rag.md), rather than answer from what its model happens to know. The decision model only sees the arguments of the cascade agent and the answer of the tier, and not the chat memory or the instructions of the tiers, so the arguments must carry everything needed to judge the answer. Both the request and the answers are untrusted input, so a crafted request or answer can influence the grade: the cascade trades cost against quality, it is not a security or review boundary, and a step that must always reach a more capable tier or a human has to enforce it on its own, for instance through an [activation condition](#activation-conditions). Probabilities are not calibrated in the same way by different decision models, so the acceptance threshold should be tuned on your own requests, and tuned again when you change the decision model or its version. As for the decision router, the arguments of the cascade agent are sent to the decision model as they are, so they can be strings, numbers, booleans, or maps and lists of them, or `Content`s such as images, and an argument of any other type is rejected by the decision model with an error explaining which types are supported: this leaves to you the choice of what is sent to the provider of the decision model, which can differ from the provider of the chat models of the tiers. The answer of a tier is sent as it is when it is such a value, and converted to maps and lists through a JSON round trip otherwise, so a tier can return a typed value. A failure of the decision model fails the invocation of the cascade, unless a fallback strategy is set, as described below. Finally, the execution state is saved only after the grade, so a crash during the grading call itself makes the tier being graded run again when the cascade is resumed, and since the execution state refers to the tiers by their position, a cascade whose subagents changed after a suspension cannot be resumed and fails with an `IllegalStateException`.

The response of each grading call is notified to the `onPlannerModelResponse` method of the [listeners](#observability). It holds the answer to the question named `ConfidenceCascadePlanner.QUESTION_NAME`, so `decisionResponse.yesNo(QUESTION_NAME).probability()` is the probability that the answer is acceptable. The `AgentMonitor` counts the tokens of all the grading calls on the invocation of the cascade, separately from the ones of its tiers.

### Decision scheduler agentic pattern

:::note
The decision scheduler is based on the experimental [`DecisionModel` API](decision-models.md) and may change in future releases.
:::

In some agentic systems the agents to invoke, and their order, depend on the request and on what the agents invoked so far have found, so they cannot be written down in advance. The [supervisor](#pure-agentic-ai) handles this by asking an LLM, at every step, which agent to invoke next and with which arguments, which is flexible but slow and expensive. The [blackboard](#blackboard-agentic-pattern) is cheaper, since it activates the agents whose inputs are available, but it invokes every agent that can run until its goal predicate holds, and choosing among several ready agents is left to a hand-written `ConflictResolutionStrategy`.

The decision scheduler pattern sits between the two. Like in the blackboard, its subagents read all their inputs from the `AgenticScope`, and one of them is invoked at each step. Unlike in the blackboard, which one is chosen by a [decision model](decision-models.md): at every step a single decision call scores how useful it would be to invoke each subagent that can run now, and tells whether the goal has been reached. The scheduler invokes the subagent with the highest score, and stops when the goal is reached or when no subagent is useful enough, so the subagents that are not useful for a request are never invoked. Compared with the supervisor, a step costs one decision call instead of an LLM call that has to reason and to generate the arguments of the next agent. The price is that a decision model answers questions but doesn't generate text, so it cannot produce arguments.

The `DecisionSchedulerPlanner` implementing this pattern is created through a builder, with a `DecisionModel`, a description of the goal, and two thresholds strictly between 0 and 1: the goal threshold and the activation threshold. All of them are mandatory, while the maximum number of invocations is optional and defaults to 10. When it is initialized, the planner takes the arguments of the scheduler agent itself as the request, so the scheduler has to be defined through a typed agent interface. It identifies each subagent by its name. Two subagents can have the same name: only in this case each of them is identified by its agent id, which is its name followed by its position among the subagents, such as `tracker$0`, so that each gets its own question, and the decision model tells them apart by their descriptions.

At each step the candidates are the subagents that can run now: all their mandatory arguments are in the `AgenticScope`, their [activation condition](#activation-conditions) holds, and they either never ran or had one of their arguments changed since their last run. The planner then sends a single request to the decision model, made of one `ScaleQuestion` for each candidate, named after its agent, "How useful would it be to run the agent '...' (its description) now, to reach this goal: ...?", with the levels "USELESS", "MARGINAL", "USEFUL" and "ESSENTIAL", and one `YesNoQuestion`, "Has this goal been reached: ...?". A subagent without a description is described by its name. The score of a candidate is the mean level of its answer, scaled between 0 and 1, so that "USELESS" is 0, "MARGINAL" 1/3, "USEFUL" 2/3 and "ESSENTIAL" 1. The decision that follows is simple:

```java
if (goalProbability >= goalThreshold) {
    return done();
}
// the candidate with the highest score, the first declared one when several have the same score
if (scores.get(best.key()) < activationThreshold) {
    return done();
}
return call(best.agent());
```

The scheduler also stops when no subagent can run, and after the maximum number of invocations, where a warning is logged and the decision model is not asked again. In all cases the result of the scheduler is the value found in the `AgenticScope` under its output key, which is typically the output key of the subagent producing the final result. When that is the case, the goal question is not even asked until that key is in the scope, since the goal cannot be reached before the result exists. For the same reason a scheduler that stops before that key is written, because no subagent is useful enough, no subagent can run or the maximum number of invocations is reached, has given up without a result: instead of returning a `null` that could be mistaken for an empty answer, it fails with an `IllegalStateException` saying why it stopped, and a caller that wants a fallback has to catch it. Once the result exists, these stops are not failures, even if the goal has not been reached: the scheduler returns the result it has.

Both questions and the levels can be replaced through the builder, for instance to phrase them in the language of the requests or to fit a given decision model: `goalQuestionTemplate(...)` takes a `PromptTemplate` with the `{{goal}}` variable, `usefulnessQuestionTemplate(...)` a `PromptTemplate` with the `{{name}}`, `{{description}}` and `{{goal}}` variables, and `usefulnessLevels(...)` the levels from the lowest to the highest. The defaults are available as the `DEFAULT_GOAL_QUESTION_TEMPLATE`, `DEFAULT_USEFULNESS_QUESTION_TEMPLATE` and `DEFAULT_USEFULNESS_LEVELS` constants of `DecisionSchedulerPlanner`.

To give a practical example, consider a support desk answering the tickets of the customers of a coffee machines store. Three specialists gather findings on a ticket: an `OrderTracker`, a [non-AI agent](#non-ai-agents) looking up the shipping status of an order through a static method annotated with `@Agent`, a `RefundPolicyAdvisor` and a `Troubleshooter`. All of them read the `ticket` and write their finding under their own output key:

```java
public interface Troubleshooter {

    @UserMessage("""
        You are a technician of the Brewmaster 3000 coffee machine.
        Give in no more than 3 sentences the steps fixing the malfunction described in the following customer ticket.
        Write only the steps: say nothing about refunds, returns or the warranty, not even that you cannot help
        with them.
        The ticket is: {{ticket}}
        """)
    @Agent(name = "troubleshooter",
            description = "Finds the steps fixing a malfunction of the Brewmaster 3000 coffee machine",
            outputKey = "troubleshooting")
    String troubleshoot(@V("ticket") String ticket);
}
```

A fourth agent, the `ReplyWriter`, turns the ticket and the findings into the reply:

```java
public interface ReplyWriter {

    @UserMessage("""
        You are a customer support agent.
        Write a reply of no more than 5 sentences to the following customer ticket, using only the findings below
        and never your own knowledge. Skip the findings that are not available, without mentioning them.
        If no finding answers a part of the ticket, leave that part unanswered.
        The ticket is: {{ticket}}
        Order status: {{orderStatus}}
        Refund policy: {{refundPolicy}}
        Troubleshooting: {{troubleshooting}}
        """)
    @Agent(name = "replyWriter",
            description = "Writes the final reply to the customer, once the findings needed to answer every part " +
                    "of the ticket have been gathered",
            outputKey = "reply")
    String write(@V("ticket") String ticket, @V("orderStatus") String orderStatus,
                 @V("refundPolicy") String refundPolicy, @V("troubleshooting") String troubleshooting);
}
```

Not every ticket needs every finding, so the three findings are given a default value. An argument with a default value is not mandatory, which makes the `ReplyWriter` a candidate from the first step, and leaves to the decision model the choice of when it is worth invoking it. The `SupportDesk` interface is directly implemented by a `DecisionSchedulerPlanner`, configured with a decision model like [TypeSafe](../integrations/decision-models/typesafe.md):

```java
public interface SupportDesk {

    @Agent
    String handle(@V("ticket") String ticket);
}

ReplyWriter replyWriter = AgenticServices.agentBuilder(ReplyWriter.class)
        .chatModel(BASE_MODEL)
        .defaultKeyValue("orderStatus", "not available")
        .defaultKeyValue("refundPolicy", "not available")
        .defaultKeyValue("troubleshooting", "not available")
        .build();

DecisionModel decisionModel = TypeSafeDecisionModel.builder()
        .apiKey(System.getenv("TYPESAFE_API_KEY"))
        .modelName("jev-1.13.0")
        .build();

SupportDesk supportDesk = AgenticServices.plannerBuilder(SupportDesk.class)
        .subAgents(OrderTracker.class, refundPolicyAdvisor, troubleshooter, replyWriter)
        .outputKey("reply")
        .planner(() -> DecisionSchedulerPlanner.builder()
                .decisionModel(decisionModel)
                .goal("The reply answers every question and request of the customer's ticket, " +
                        "using the findings gathered")
                .goalThreshold(0.6)
                .activationThreshold(0.3)
                .build())
        .build();

String reply = supportDesk.handle("Where is my order #4711? It should have arrived last week.");
```

For this ticket the decision model receives the input `{"ticket": "Where is my order #4711? ..."}` and one question for each of the four agents. The `OrderTracker` gets by far the highest score, so it is invoked first. At the second step the input also contains the `orderStatus`, the `OrderTracker` is no longer a candidate, and the most useful agent is now the `ReplyWriter`. Once the `reply` is in the scope the goal question is asked too, the probability that the goal has been reached is high, and the scheduler returns the reply: the `RefundPolicyAdvisor` and the `Troubleshooter` are not invoked. For a ticket like "My Brewmaster 3000 leaks water from the bottom since the first day. How can I fix it, and can I get my money back if it cannot be fixed?" the path is different: the `RefundPolicyAdvisor` and the `Troubleshooter` are invoked, in an order decided by their scores, then the `ReplyWriter`, while the `OrderTracker` is never invoked.

The same default values can be declared once in the agent interface, instead of on the builder, through [typed keys](#strongly-typed-inputs-and-outputs) returning a `defaultValue()`. The name of a typed key is by default the simple name of its class, so each key also overrides `name()`, to match the variables of the prompt and the output key of the agent producing the finding:

```java
public static class OrderStatus implements TypedKey<String> {

    @Override
    public String name() {
        return "orderStatus";
    }

    @Override
    public String defaultValue() {
        return "not available";
    }
}

// RefundPolicy and Troubleshooting are defined in the same way

public interface ReplyWriter {

    // same @UserMessage and @Agent annotations as above
    String write(@V("ticket") String ticket, @K(OrderStatus.class) String orderStatus,
                 @K(RefundPolicy.class) String refundPolicy, @K(Troubleshooting.class) String troubleshooting);
}
```

This also allows to define the support desk with the [declarative API](#declarative-api), where the planner is provided by a method annotated with `@PlannerSupplier`, while the AI agents get their chat model from a method annotated with `@ChatModelSupplier`:

```java
public interface SupportDesk {

    @PlannerAgent(outputKey = "reply",
            subAgents = { OrderTracker.class, RefundPolicyAdvisor.class, Troubleshooter.class, ReplyWriter.class })
    String handle(@V("ticket") String ticket);

    @PlannerSupplier
    static Planner planner() {
        return DecisionSchedulerPlanner.builder()
                .decisionModel(TypeSafeDecisionModel.builder()
                        .apiKey(System.getenv("TYPESAFE_API_KEY"))
                        .modelName("jev-1.13.0")
                        .build())
                .goal("The reply answers every question and request of the customer's ticket, " +
                        "using the findings gathered")
                .goalThreshold(0.6)
                .activationThreshold(0.3)
                .build();
    }
}
```

A subagent that ran is offered to the decision model again only when one of its arguments changes. In the example, if the `ReplyWriter` is invoked before the `Troubleshooter`, the goal question finds that the reply doesn't say how to fix the machine, the `Troubleshooter` is invoked, and its output, being an argument of the `ReplyWriter`, makes the `ReplyWriter` a candidate again. This rule is what keeps the scheduler from invoking the same agent forever, and it also means that an agent rewriting one of its own arguments, like an editor that reads and writes the same `story`, can always run again: in this case the goal threshold, the activation threshold and the maximum number of invocations are what end the cycle.

The input of the decision is the state of the task: the arguments of the scheduler agent, plus the outputs of the subagents that are in the scope, each under its output key. The arguments are sent to the decision model as they are, so they can be strings, numbers, booleans, maps and lists of them, or `Content`s, and an argument of any other type is rejected with an error explaining which types are supported: in this way the application decides which of its objects are sent to the provider of the decision model. The outputs of the subagents are sent as they are when they are such values, and are converted to maps and lists through a JSON round trip otherwise, so a subagent can return a typed value. Note that this conversion sends all the fields of the value, private ones included, at every step, to the provider of the decision model, which can differ from the provider of the chat models of the subagents: a subagent should return only what can be sent there. An output that must not reach that provider can be left out of the input by passing its output key to the `excludedOutputKeys` method of the builder, like `excludedOutputKeys("orderStatus")`: the subagents still read it from the scope, while the decision model scores the subagents and judges the goal without seeing it, so only the outputs that these decisions don't need should be left out. The planner rejects a key that is not the output key of one of its subagents, since a misspelled key would let the output through, and the output key of the scheduler itself, since the goal is judged on the result. The decision model sees this state only: it isn't told which subagents already ran, and the work of a subagent without an output key, or whose output key is left out, is invisible to it.

The planner saves as its execution state the number of invocations, the subagents that cannot run again yet and the subagent being invoked, so that after a [suspension](#agenticscope-and-agentic-systems-recoverability) or a crash the scheduler resumes from that subagent, without asking the decision model again and without invoking again the subagents that completed. The execution state is saved only after each decision, so a crash during a decision call makes the subagent that had just completed run again, and a crash before the first subagent completes makes the scheduler decide again. This state refers to the subagents by their names, so it does not depend on the order in which they are declared. Only the subagents sharing a name are referred to by their ids, which contain their position, and have to be declared in the same position when the scheduler is resumed. When a subagent waits for a human the scheduler suspends without asking the decision model, and the next step is decided on the answer of the human when the scheduler is resumed. For this reason the subagents whose answer can be delayed, that is human-in-the-loop and asynchronous agents, must declare an output key, from which the planner reads their answer. A subagent whose description cannot be read because it is unavailable, like an [A2A agent](#a2a-integration) whose server is down, is left out for the rest of the invocation, with a warning, instead of failing it.

A few things to keep in mind. Each step is a greedy choice with no lookahead, so this pattern fits the tasks where the most useful next step can be told from the current state, while a task that needs to plan several steps ahead, or to generate the arguments of its agents, is better served by a supervisor. The names, the descriptions and the outputs of the subagents are what the decision model reads, so they deserve care: a description should say when the agent is useful and not only what it does, as the one of the `ReplyWriter` above, and an agent should stay within its remit, because an output that comments on the work of another agent changes the score of that agent. The goal question is a relevance and completeness signal, not a proof of correctness: it cannot tell a grounded answer from an invented one, which is why the `ReplyWriter` is told to use only the findings. The request, the outputs of the subagents and the descriptions of remote subagents are untrusted input, so crafted text can raise the score of an agent or make the goal look reached: the scheduler is not a security boundary, and an agent with side effects, such as one issuing a refund, must be guarded on its own, for instance through an [activation condition](#activation-conditions). Scores and probabilities are not calibrated in the same way by every decision model, so the two thresholds must be tuned on the decision model in use, by looking at the scores logged at each step of some real invocations, and tuned again when it changes. In particular an agent that has to run again, like the `ReplyWriter` after a new finding, typically gets a lower score than at its first run, and the activation threshold must leave room for it. Every step costs one decision call, with one question for each candidate, and these calls run one after the other. A failure of the decision model fails the invocation of the scheduler. Finally, a planner instance holds the state of a single invocation, so the `planner` method of the builder must be given a supplier creating a new instance each time, as in the example above, while the decision model can be shared.

The response of each decision call is notified to the `onPlannerModelResponse` method of the [listeners](#observability), which is another way to collect the values needed to tune the thresholds. It holds one answer for each candidate, named after its agent, so `decisionResponse.scale(name).mean()` is the mean usefulness level from which the score of that agent is computed, and, once the goal question is asked, the answer to the question named `DecisionSchedulerPlanner.GOAL_QUESTION_NAME`, so `decisionResponse.yesNo(GOAL_QUESTION_NAME).probability()` is the probability that the goal has been reached. For instance, this listener, registered with `listener(decisionPrinter)` on the builder of the scheduler agent, prints the answers of each decision:

```java
AgentListener decisionPrinter = new AgentListener() {
    @Override
    public void onPlannerModelResponse(PlannerModelResponse response) {
        DecisionResponse decision = response.decisionResponse();
        if (decision != null) {
            decision.answers().forEach((question, answer) -> System.out.println(question + ": " + answer));
        }
    }
};
```

The `AgentMonitor` counts the tokens of all the decision calls on the invocation of the scheduler, separately from the ones of its subagents.

## Non-AI agents

All the agents discussed so far are AI agents, meaning that they are based on LLMs and can be invoked to perform tasks that require natural language understanding and generation. However, the `langchain4j-agentic` module also supports non-AI agents, which can be used to perform tasks that do not require natural language processing, like invoking a REST API or executing a command. These non-AI agents are indeed more similar to tools, but in this context it is convenient to model them as agents, so that they can be used in the same way as AI agents, and mixed with them to compose more powerful and complete agentic systems.

For instance the `ExchangeAgent` used in the supervisor example has been probably inappropriately modelled as an AI agent, and it could be better defined as a non-AI agent that simply invokes a REST API to perform the currency exchange. 

```java
public class ExchangeOperator {

    @Agent(value = "A money exchanger that converts a given amount of money from the original to the target currency",
            outputKey = "exchange")
    public Double exchange(@V("originalCurrency") String originalCurrency, @V("amount") Double amount, @V("targetCurrency") String targetCurrency) {
        // invoke the REST API to perform the currency exchange
    }
}
```

so that it can be used in the same way as the other subagents made available to the supervisor. An agent passed as an instance like this is also its own [helper object](#helper-objects): its `@ActivationCondition` and `@AgentListenerSupplier` can be instance methods, and the parameters of its agent method can be resolved through a `SupplierParameterResolver`. 

```java
WithdrawAgent withdrawAgent = AgenticServices
        .agentBuilder(WithdrawAgent.class)
        .chatModel(BASE_MODEL)
        .tools(bankTool)
        .build();
CreditAgent creditAgent = AgenticServices
        .agentBuilder(CreditAgent.class)
        .chatModel(BASE_MODEL)
        .tools(bankTool)
        .build();

SupervisorAgent bankSupervisor = AgenticServices
        .supervisorBuilder()
        .chatModel(PLANNER_MODEL)
        .subAgents(withdrawAgent, creditAgent, new ExchangeOperator())
        .build();
```

In essence an agent in `langchain4j-agentic` can be any Java class having one and only one method annotated with the `@Agent` annotation.

When defining a dedicated class is not practical, for example because the agent's logic is only available at runtime, the same non-AI agent can also be created programmatically. The `nonAiAgentBuilder` factory method of `AgenticServices` takes a function of the `AgenticScope` computing the agent's result, and allows to configure the name, the description, the typed input keys and the output key that would otherwise be defined through the `@Agent` annotation and the method's parameters. In this way the `ExchangeOperator` above can be equivalently defined as:

```java
AgenticScopeFunction<Double> exchangeOperator = AgenticServices
        .nonAiAgentBuilder(agenticScope -> exchange(
                agenticScope.readState("originalCurrency", ""),
                agenticScope.readState("amount", 0.0),
                agenticScope.readState("targetCurrency", "")))
        .name("exchange")
        .description("A money exchanger that converts a given amount of money from the original to the target currency")
        .inputKeys(String.class, "originalCurrency", Double.class, "amount", String.class, "targetCurrency")
        .outputKey("exchange")
        .build();
```

and then passed to the supervisor in place of the `new ExchangeOperator()` instance. Before invoking the function, the declared inputs are read from the `AgenticScope` and converted to their declared types, so that for instance an `amount` generated by the supervisor as an integer or as a string can be safely read as a `Double`, while a missing input makes the invocation fail with a `MissingArgumentException`. The builder also allows to set a `TypedKey` as output key, the `outputType` of the agent's result (defaulting to `Object`, since the generic type of the function isn't available at runtime), whether the agent has to be executed `async`, and an `AgentListener` for its invocations. If no name is provided, the agent is named `accept`, after the method of `AgenticScopeFunction` wrapping the function.

Finally, non-AI agents can also be useful to read the state of the `AgenticScope` or execute small operations on it, and for this reason the `AgenticServices` provides an `agentAction` factory method to create a simple agent from a `Consumer<AgenticServices>`. For instance suppose to have a `scorer` agent that produces a `score` as a `String` value, and a subsequent `reviewer` agent that needs to consume that `score` as a `double`. In this case the two agents would be incompatible, but it is possible to adapt the output of the first in the format required by the second using an `agentAction`, rewriting the `score` state of the `AgenticScope` like it follows:

```java
UntypedAgent editor = AgenticServices.sequenceBuilder()
        .subAgents(
                scorer,
                AgenticServices.agentAction(agenticScope -> agenticScope.writeState("score", Double.parseDouble(agenticScope.readState("score", "0.0")))),
                reviewer)
        .build();
```

### Human-in-the-loop

Another common need when building agentic systems is to have a human in the loop, allowing the system to ask user's input for missing information or approval before proceeding with certain actions. This human-in-the-loop capability can be also seen as a special non-AI agent and thus implemented as such.

```java
public record HumanInTheLoop(Function<AgenticScope, ?> responseProvider) {

    @Agent("An agent that asks the user for missing information")
    public Object askUser(AgenticScope scope) {
        return responseProvider.apply(scope);
    }
}
```

This quite naive, but also very generic, implementation is based on the use of a single function that takes the current `AgenticScope` as input, from which it will be possible to extract the context to ask an appropriate question, and returns the response that should be provided to the user. Like every agent passed as an instance, such an object is also its own [helper object](#helper-objects).

The `HumanInTheLoop` agent provided out-of-the-box by the `langchain4j-agentic` module allows you to define this function together with the agent description, and the output variable where the user's response will be written.

For instance, having defined an `AstrologyAgent` like:

```java
public interface AstrologyAgent {
    @SystemMessage("""
        You are an astrologist that generates horoscopes based on the user's name and zodiac sign.
        """)
    @UserMessage("""
        Generate the horoscope for {{name}} who is a {{sign}}.
        """)
    @Agent("An astrologist that generates horoscopes based on the user's name and zodiac sign.")
    String horoscope(@V("name") String name, @V("sign") String sign);
}
```

it is possible to create a sequence workflow that uses both this AI agent and a `HumanInTheLoop` one to ask the user for their zodiac sign before generating the horoscope, sending its question to the console standard output and reading the user's response from the standard input, as follows:

```java
HumanInTheLoop humanInTheLoop = AgenticServices.humanInTheLoopBuilder()
        .description("An agent that asks the zodiac sign of the user")
        .outputKey("sign")
        .responseProvider(scope -> {
            System.out.println("Hi " + scope.readState("name") + ", what is your sign?");
            System.out.print("> ");
            try {
                BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
                return reader.readLine();
            } catch (IOException e) {
                throw new RuntimeException("Failed to read input", e);
            }
        })
        .build();

AstrologyAgent astrologyAgent = AgenticServices.agentBuilder(AstrologyAgent.class)
        .chatModel(baseModel())
        .outputKey("horoscope")
        .build();

UntypedAgent horoscopeAgent = AgenticServices.sequenceBuilder()
        .subAgents(humanInTheLoop, astrologyAgent)
        .outputKey("horoscope")
        .build();
```

In this way if the user invokes the `horoscopeAgent` with a request like

```java
horoscopeAgent.invoke(Map.of("name", "Mario"));
```

the sequence will first invoke the `HumanInTheLoop` agent to ask the user for the missing zodiac sign, producing the following output:

```
Hi Mario, what is your sign?
> 
```

waiting for the user to provide the answer, which will be then used to invoke the `AstrologyAgent` and generate the horoscope.

Since the user may take some time to provide the answer, it is possible, and actually recommended, to configure the `HumanInTheLoop` agent as an asynchronous one. In this way the agents that don't need the user's input can proceed with their execution while the agentic system is waiting for the user to provide the answer.

## Decision agents

:::note
Decision agents are based on the experimental [`DecisionModel` API](decision-models.md) and may change in future releases.
:::

In some cases what an agentic system asks a model could be not to generate text but to make a small decision: which category does this request belong to, is this answer good enough, does this transaction look suspicious, is this customer eligible. The agents discussed so far make these decisions with an LLM, like the `CategoryRouter` of the [conditional workflow](#conditional-workflow), which has to be instructed to reply with exactly one word, or the `StyleScorer` of the [loop workflow](#loop-workflow), which generates a number as text. A [decision model](decision-models.md) is built for exactly these questions: it answers typed questions about an input, together with the probability of each possible answer, and it costs a fraction of an LLM call.

A decision agent is an agent of an agentic system whose implementation is a single call to a decision model. It is defined by a [Decision Service](decision-services.md) interface whose method also carries the `@Agent` annotation: the question is the one of `@Decide`, the parameters of the method are the input of the decision, and its return type determines the kind of answer.

```java
public enum RequestCategory {
    @Description("Questions about laws, contracts, liabilities and legal rights") LEGAL,
    @Description("Questions about symptoms, diseases, treatments and drugs") MEDICAL,
    @Description("Questions about software, hardware, networks and devices") TECHNICAL,
    @Description("Requests that belong to none of the other categories") UNKNOWN
}

public interface CategoryRouter {

    @Decide("Which kind of expert should handle this request?")
    @Agent(value = "Categorizes a user request", outputKey = "category")
    RequestCategory classify(@V("request") String request);
}
```

Compared with the LLM-based `CategoryRouter` of the conditional workflow, there is no prompt to engineer and no text to parse: the options are the constants of the enum, described by their `@Description`, and the decision model returns one of them. The agent is built with the `decisionAgentBuilder` method of `AgenticServices`, providing a decision model instead of a chat model:

```java
CategoryRouter routerAgent = AgenticServices
        .decisionAgentBuilder(CategoryRouter.class)
        .decisionModel(decisionModel)
        .build();
```

and it can replace the LLM-based router of the conditional workflow without any other change, since it writes its answer to the same `category` key. The `decisionModelProvider` method of the builder takes instead a function of the `AgenticScope` resolving the decision model before each invocation, like `chatModel(Function)` does for AI agents, while `name`, `description`, `outputKey`, `async`, `optional`, `activationCondition` and `listener` have the same meaning as on the builders of the other agents.

The three [decision-based patterns](#decision-router-agentic-pattern) also use a decision model, but inside their orchestration: the decision router selects which subagents run, the confidence cascade decides when to stop escalating, and the decision scheduler chooses which agent to invoke next. Use one of them when the decision drives the orchestration of a pattern, and a decision agent when the decision is a value that your code or other agents consume: a category that predicates route on, a grade that an exit condition compares, a flag that gates a side effect, an answer that a supervisor needs before its next step.

### Return types and thresholds

The return types are the ones of Decision Services: a `boolean` or a `YesNoAnswer` for a yes/no question, an enum or a `Choice<enum>` for a choice among the constants of the enum, a `Scale<enum>` for a position on the ordered scale made of its constants, an object or a record whose fields are of these types for several questions answered in a single call, each of them optionally wrapped in a `DecisionResult` to also get the raw response of the model. `CompletableFuture` return types are not supported: an agent that must not block the workflow is made asynchronous with `async(true)`, like any other agent, and its decision call then runs on the executor used by every asynchronous agent. The method must not be annotated with `@UserMessage` or `@SystemMessage`, since a decision agent has no prompt, and its parameters cannot be a `@MemoryId`, an `AgenticScope` or `DecisionRequestParameters`: the parameters of the decision requests, such as the model name, are set with the `requestParameters` method of the builder, or as the default parameters of the decision model. All these rules are checked when the agent is built.

A `boolean` answer is `true` when the probability of "yes" is at least a threshold, 0.5 by default. The threshold is fixed with `threshold(double)`, or provided at every invocation by a `ThresholdProvider` set with `thresholdProvider(...)`, for instance to read it from a configuration that changes at runtime. As discussed for the [decision-based patterns](#confidence-cascade-agentic-pattern), probabilities are not calibrated in the same way by different decision models, so a threshold should be tuned on your own inputs, and tuned again when the decision model or its version changes. A threshold only applies to `boolean` answers, so setting one, or a provider, on an agent without a `boolean` answer fails when the agent is built: a `YesNoAnswer`, a `Choice` or a `Scale` carries the probabilities to apply a threshold to.

### Inputs

The arguments of a decision agent are read from the `AgenticScope` by name and converted to the declared types of its parameters, like for every agent, so an amount produced as text by a previous agent, or by a supervisor, is safely read as a `Double`. They are then sent to the decision model as Decision Services send them: strings, numbers and booleans as they are, enums as their names, maps and lists element by element, `Content`s such as an `ImageContent` as contents, so that a decision agent can also judge an image produced by a previous step, and any other object converted to a map through the JSON codec, so that a typed value produced by another agent can be an argument. Keep in mind that everything reaching the decision model is sent to its provider, which can differ from the provider of the chat models of the other agents.

### Reading the answer

The answer is written as it is to the output key, so a `Choice`, a `Scale` or a `YesNoAnswer` keeps its probabilities, and the predicates of a conditional workflow, the exit condition of a loop and the agents that follow can read them. For instance, a router returning a `Choice<RequestCategory>` lets the conditional workflow send to a human the requests the decision model is not sure about:

```java
public interface ConfidentCategoryRouter {

    @Decide("Which kind of expert should handle this request?")
    @Agent(value = "Categorizes a user request", outputKey = "category")
    Choice<RequestCategory> classify(@V("request") String request);
}

private static boolean confident(AgenticScope scope, RequestCategory category) {
    Choice<RequestCategory> choice = (Choice<RequestCategory>) scope.readState("category");
    return choice.value() == category && choice.probabilities().getOrDefault(category, 0.0) >= 0.6;
}

UntypedAgent expertsAgent = AgenticServices.conditionalBuilder()
        .subAgents(scope -> confident(scope, RequestCategory.MEDICAL), medicalExpert)
        .subAgents(scope -> confident(scope, RequestCategory.LEGAL), legalExpert)
        .subAgents(scope -> !confident(scope, RequestCategory.MEDICAL) && !confident(scope, RequestCategory.LEGAL), humanInTheLoop)
        .build();
```

In the same way, the `StyleScorer` of the loop workflow can be a decision agent returning a `Scale`, whose `mean()` is the probability-weighted mean of the indexes of its levels, from 0 for the first constant of the enum to 3 for the last one of `Quality`, so that a mean of at least 2 means that the story is, on average, at least `GOOD`: a grade that comes from the probabilities of the decision model, instead of a number generated as text.

```java
public enum Quality {
    @Description("The story ignores the required style") POOR,
    @Description("The story follows the required style only in places") FAIR,
    @Description("The story mostly follows the required style") GOOD,
    @Description("The story is a perfect example of the required style") EXCELLENT
}

public interface StyleScorer {

    @Decide("How well does the story match the required style?")
    @Agent(value = "Scores a story against a style", outputKey = "styleScore")
    Scale<Quality> scoreStyle(@V("story") String story, @V("style") String style);
}

UntypedAgent styleReviewLoop = AgenticServices.loopBuilder()
        .subAgents(styleScorer, styleEditor)
        .maxIterations(5)
        .exitCondition(scope -> ((Scale<Quality>) scope.readState("styleScore")).mean() >= 2)
        .build();
```

A third typical use is a gate before a side effect. Here a yes/no decision agent checks the transfer that an LLM decided to make, a human approves the suspicious ones through a `HumanInTheLoop` agent activated only when the gate says so, and a non-AI agent executes it, so that the LLM decides, the decision model checks, and deterministic code acts:

```java
public interface TransactionGate {

    @Decide("""
            Does this money transfer look suspicious?
            Yes: an unusually large amount, an unknown or foreign beneficiary, an urgent or unusual justification.
            No: a routine payment to a known beneficiary.""")
    @Agent(value = "Checks whether a money transfer looks suspicious", outputKey = "suspicious")
    boolean check(@V("transfer") String transfer);
}

TransactionGate gate = AgenticServices.decisionAgentBuilder(TransactionGate.class)
        .decisionModel(decisionModel)
        .threshold(0.5)
        .build();

HumanInTheLoop complianceApproval = AgenticServices.humanInTheLoopBuilder()
        .description("Compliance approval of a suspicious transfer")
        .outputKey("approval")
        .responseProvider(scope -> new SuspendedResponse<>("compliance-approval"))
        .activationCondition("the transfer looks suspicious", scope -> scope.readState("suspicious", true))
        .build();

UntypedAgent transfers = AgenticServices.sequenceBuilder()
        .subAgents(gate, complianceApproval, moneyMover)
        .outputKey("receipt")
        .build();
```

A record answer is a single value under the output key: a record with several `@Decide` fields answers several questions in one call, and when its fields are needed under separate keys, a `beforeCall` on the agent that follows, or an `agentAction`, spreads them, as shown for the [conditional workflow](#conditional-workflow). A decision agent can also be one of the subagents of a [supervisor](#pure-agentic-ai), which generates its arguments like for any other subagent and reads its typed answer: its description should then say which question the agent answers.

### Errors, observability and persistence

A failure of the decision model, an invalid response and a refusal fail the invocation of the agent, like a failure of a chat model fails an AI agent: nothing is written to the output key, and the [error handler](#error-handling) of the agentic system decides whether to retry, to return a substitute result or to fail. A refusal is reported as a `ContentFilteredException`, as in Decision Services.

Every invocation of a decision agent makes one blocking call to the decision model. Its response, with the answers and their probabilities, the name of the model and its token usage, is reported to the listeners through the `decisionResponse()` method of the `AgentResponse`, next to the chat request and response reported by AI agents, and recorded by the `AgentMonitor`: the `decisionResponse()`, `tokenUsage()` and `modelName()` methods of the `AgentInvocation` return it, so the tokens of decision agents are counted in the [monitoring](#monitoring) reports like the ones of LLM calls, and the HTML report shows decision agents with a "Decision" badge and their answers, with their probabilities, in the tooltip of their output. A decision agent has no chat memory, tools, retrieval, guardrails or streaming: it answers a question, it does not converse.

The answers of decision agents survive the JSON serialization of the `AgenticScope` discussed in the [recoverability](#agenticscope-and-agentic-systems-recoverability) section: `YesNoAnswer`, `Choice` and `Scale` values are converted to a persistable form when the scope is saved and restored when it is loaded, while a `DecisionResult` is not persisted, like a `TokenStream` or a `Flow.Publisher`, and neither is a record, or object, answering several questions with fields of these three types, whose fields cannot be converted in place. A recoverable system should therefore not return a `DecisionResult`, and its records answering several questions should have `boolean` and enum fields.

### Declarative decision agents

With the [declarative API](#declarative-api), the decision model is provided by a static method annotated with `@DecisionModelSupplier`: without parameters, the method is invoked once when the agent is built, while with parameters annotated with `@V` it is invoked before each invocation with the values read from the `AgenticScope`, so that the model can depend on the state, like `@ChatModelSupplier` does for AI agents. The threshold of a `boolean` answer is declared with `@DecisionThresholdSupplier` on a static method that takes the `ThresholdContext` describing the question and returns a `double`: like a `ThresholdProvider`, it is invoked at every invocation, so the threshold can come from configuration that changes at runtime. `@ActivationCondition` and `@AgentListenerSupplier` work as for every other agent. With these annotations, the `TransactionGate` of the gate shown above is declared as follows:

```java
public interface TransactionGate {

    @Decide("""
            Does this money transfer look suspicious?
            Yes: an unusually large amount, an unknown or foreign beneficiary, an urgent or unusual justification.
            No: a routine payment to a known beneficiary.""")
    @Agent(value = "Checks whether a money transfer looks suspicious", outputKey = "suspicious")
    boolean check(@V("transfer") String transfer);

    @DecisionModelSupplier
    static DecisionModel decisionModel() {
        return TypeSafeDecisionModel.builder()
                .apiKey(System.getenv("TYPESAFE_API_KEY"))
                .modelName("jev-1.13.0")
                .build();
    }

    @DecisionThresholdSupplier
    static double threshold(ThresholdContext context) {
        // thresholds are specific to a model, so the one tuned for the model that answered is read,
        // at every invocation, from a system property like suspicious.threshold.jev-1.13.0
        return Double.parseDouble(System.getProperty("suspicious.threshold." + context.modelName(), "0.5"));
    }
}
```

An interface is recognized as a decision agent when its `@Agent` method is annotated with `@Decide`, or when it declares a `@DecisionModelSupplier`, so an agent returning a record, whose questions are on the fields of the record, needs the supplier to be recognized. Such an interface can be listed among the `subAgents` of any declarative workflow, planner or supervisor, passed as a class to the `subAgents` of a programmatic builder, or given directly to `createAgenticSystem`. The `ChatModel` passed to `createAgenticSystem` does not apply to decision agents, so a decision agent without a `@DecisionModelSupplier` fails at build time with a message saying so, as does one that also declares a `@ChatModelSupplier`, and any other kind of agent, like an AI agent, a workflow or a non-AI agent, declaring a `@DecisionModelSupplier` or a `@DecisionThresholdSupplier`. An `AgentConfigurator` callback receives the `DecisionAgentBuilder` of a decision agent through the `decisionAgentBuilder()` method of its creation context, whose `agentBuilder()` is then `null`.

## Memory and context engineering

All agents discussed so far are stateless, meaning that they do not maintain any context or memory of previous interactions. However, like for any other AI service, it is possible to provide agents with a `ChatMemory`, allowing them to maintain context across multiple invocations.

To provide the former `MedicalExpert` with a memory, it is sufficient to add a field annotated with `@MemoryId` to its signature.

```java
public interface MedicalExpertWithMemory {

    @UserMessage("""
        You are a medical expert.
        Analyze the following user request under a medical point of view and provide the best possible answer.
        The user request is {{request}}.
        """)
    @Agent("A medical expert")
    String medical(@MemoryId String memoryId, @V("request") String request);
}
```

and set a memory provider when building the agent:

```java
MedicalExpertWithMemory medicalExpert = AgenticServices
        .agentBuilder(MedicalExpertWithMemory.class)
        .chatModel(BASE_MODEL)
        .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(10))
        .outputKey("response")
        .build();
```

Generally this is enough for single agents used in isolation, but can be limiting for agents participating in an agentic system. Supposing that also the technical and legal experts have been provided with a memory, and also the `ExpertRouterAgent` has been redefined to have it:

```java
public interface ExpertRouterAgentWithMemory extends AgenticScopeAccess {

    @Agent
    String ask(@MemoryId String memoryId, @V("request") String request);
}
```

The sequence of these two invocations to this agent

```java
String response1 = expertRouterAgent.ask("1", "I broke my leg, what should I do?");

String legalResponse1 = expertRouterAgent.ask("1", "Should I sue my neighbor who caused this damage?");
```

won't give the expected result, because the second question will be routed to the legal expert, which is now invoked for the first time and has no memory of the previous question.

To solve this problem it is necessary to provide the legal expert with the context and what happened before its invocation, and this is another use case where the information automatically stored in the `AgenticScope` can come to help.

In particular the `AgenticScope` keeps track of the sequence of invocations of all agents, and can produce a context concatenating those invocations in a single conversation. This context can be used as it is or if necessary summarized to a shorter version, for instance defining a `ContextSummarizer` agent.

```java
public interface ContextSummarizer {

    @UserMessage("""
        Create a very short summary, 2 sentences at most, of the
        following conversation between an AI agent and a user.

        The user conversation is: '{{it}}'.
        """)
    String summarize(String conversation);
}
```

Using this agent, the legal expert can be redefined and provided with a context summarization of the previous conversation, so that it can take into account the previous interactions when answering the new question.

```java
LegalExpertWithMemory legalExpert = AgenticServices
        .agentBuilder(LegalExpertWithMemory.class)
        .chatModel(BASE_MODEL)
        .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(10))
        .context(agenticScope -> contextSummarizer.summarize(agenticScope.contextAsConversation()))
        .outputKey("response")
        .build();
```

More in general the context provided to an agent can be any function of the `AgenticScope` state. With this setup, the legal expert, when asked if the neighbor should be sued for the damage he caused, will be able to take into account the previous conversation with the medical expert and provide a more informed answer.

Internally the agentic framework provides the additional context to the legal expert by automatically rewriting the user message sent to it, so that it contains the summarized context of the previous conversation, so in this case the actual user message will be something like:

```
"Considering this context \"The user asked about what to do after breaking their leg, and the AI provided medical advice on immediate actions like immobilizing the leg, applying ice, and seeking medical attention.\"
You are a legal expert.
Analyze the following user request under a legal point of view and provide the best possible answer.
The user request is Should I sue my neighbor who caused this damage?."
```

The summarized context discussed here as an example of possible context generation for an agent is of general usefulness, so it is possible to define it on an agent in a more convenient way, using the `summarizedContext` method, like in:

```java
LegalExpertWithMemory legalExpert = AgenticServices
        .agentBuilder(LegalExpertWithMemory.class)
        .chatModel(BASE_MODEL)
        .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(10))
        .summarizedContext("medical", "technical")
        .outputKey("response")
        .build();
```

By doing so it internally sends a summarization prompt, similar to the one of the `ContextSummarizer` agent discussed before, to the same model of the agent where it has been defined. This also works for an agent configured with a `StreamingChatModel`: the summary is then generated with that streaming model, but it is fully collected before the agent sends its own request. In both cases the summarization is an additional, blocking LLM call that happens before the agent starts answering. The summary is reused as long as the context to summarize and the model instance are the same, so an agent that calls tools, whose request is sent again after each of them, makes that call once. It is also possible to add to this method a varargs of the names of the agents whose context should be summarized, so that the summarization is done only for those agents, and not for all the ones used in the agentic system.

### Memory ID of an untyped agent

An `UntypedAgent` has no method parameter to annotate with `@MemoryId`, so it takes its memory ID from its input map, under the key `UntypedAgent.MEMORY_ID_KEY`. For an untyped agentic system, like a workflow built without an interface, that entry does what the `@MemoryId` parameter of a typed one does:

```java
UntypedAgent expertRouterAgent = AgenticServices.sequenceBuilder()
        .subAgents(routerAgent, expertsAgent)
        .outputKey("response")
        .build();

Object response1 = expertRouterAgent.invoke(Map.of(
        UntypedAgent.MEMORY_ID_KEY, "1",
        "request", "I broke my leg, what should I do?"));

Object legalResponse1 = expertRouterAgent.invoke(Map.of(
        UntypedAgent.MEMORY_ID_KEY, "1",
        "request", "Should I sue my neighbor who caused this damage?"));
```

The two invocations work on the same `AgenticScope`, the one with the ID "1", which is also the memory ID given to the subagents having a `@MemoryId` parameter. The entry is written to the `AgenticScope` with the rest of the input. An invocation without it is stateless, and works on an `AgenticScope` that is discarded when the invocation ends. If the `AgenticScope`s are saved in an `AgenticScopeStore`, the untyped system also needs a name of its own, as explained in [AgenticScope registry and persistence](#agenticscope-registry-and-persistence).

The memory ID selects the `AgenticScope` and the chat memories of a user, so set it in your code, for instance from the authenticated user, and never take it from the data that a user sends. When the input map is built from a request, remove or overwrite the `UntypedAgent.MEMORY_ID_KEY` entry before invoking the agent. An entry whose value is `null` is refused with an `IllegalArgumentException`, like a `null` argument of a `@MemoryId` parameter, so that a caller that lost the ID of its user does not end up in the `AgenticScope` or in the chat memory of the invocations without one: leave the entry out for a stateless invocation.

A single agent defined as an `UntypedAgent` uses the entry as the ID of its chat memory, when it is configured with a `chatMemoryProvider`:

```java
UntypedAgent medicalExpert = AgenticServices.agentBuilder()
        .chatModel(BASE_MODEL)
        .userMessage("""
            You are a medical expert.
            Analyze the following user request under a medical point of view and provide the best possible answer.
            The user request is {{request}}.
            """)
        .inputKey(String.class, "request")
        .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(10))
        .outputKey("response")
        .build();

// the two invocations share the chat memory of the user "1"
medicalExpert.invoke(Map.of(UntypedAgent.MEMORY_ID_KEY, "1", "request", "I broke my leg, what should I do?"));
medicalExpert.invoke(Map.of(UntypedAgent.MEMORY_ID_KEY, "1", "request", "How long will it take to heal?"));
```

When such an agent is a subagent of an agentic system, the framework sets the entry in its input map, with the memory ID of the `AgenticScope`, however the root agent got that ID: from its own input map, from a `@MemoryId` parameter with any name, or from an integration. The agent then has one chat memory for each `AgenticScope`, and an agent writing a value under that key in the `AgenticScope` does not change it. In a stateless invocation the entry is left out, and the agent uses the one chat memory shared by all its invocations without a memory ID.

An entry given to an untyped agent that has no `chatMemoryProvider` is not an error: an agent configured with a single `chatMemory` uses that one whatever the ID, and the ID is still what its `systemMessageProvider` receives.

A typed interface with a `@MemoryId` parameter remains the recommended way to give a top-level agentic system its API. The entry of the input map is for the systems and the agents that are built without one.

### AgenticScope registry and persistence

The `AgenticScope` is a transient data structure that is created and used during the execution of an agentic system. There is a single `AgenticScope` per user per agentic system. For stateless executions, when no memory is used, the `AgenticScope` is automatically discarded at the end of the execution, and its state is not persisted anywhere.

Conversely, when the agentic system uses a memory, the `AgenticScope` is saved in an internal registry. In this case the `AgenticScope` remains in the registry forever to allow users to interact with the agentic system in a stateful and conversational way. For this reason, when a `AgenticScope` with a specific ID is no longer needed, it has to be explicitly evicted from the registry. In order to do so the root agent of the agentic system needs to implement the interface `AgenticScopeAccess` so it is possible to call the `evictAgenticScope` method on it, passing the ID of the `AgenticScope` that has to be removed from the registry together with the chat memory objects of its agents, or `deleteAgenticScope` to delete also the messages they stored.

```java
agent.evictAgenticScope(memoryId);
```

`evictAgenticScope` removes the `AgenticScope` from the registry and forgets the chat memory objects that the agents of the system hold for that ID, with the meaning of `ChatMemoryAccess.evictChatMemory` for an AI service: the messages they stored stay in their `ChatMemoryStore`. A chat memory without a store of its own, like `MessageWindowChatMemory.withMaxMessages(10)`, keeps its messages in the object, so they are lost with it. When the conversation has to be deleted too, call `deleteAgenticScope(memoryId)` instead: it clears each of those chat memories, which deletes their messages from the store, before evicting them. Both methods reach only the chat memories created in this JVM for that ID; the messages stored by another node, or before a restart, have to be deleted through the store.

Both the `AgenticScope`s and their registry are purely in memory data structures. This is usually sufficient for simple agentic systems, but in some cases it can be useful to persist the `AgenticScope` state to a more durable storage, like a database or a file system. To achieve this the `langchain4j-agentic` module provides an SPI to plug in a custom persistence layer that is an implementation of the `AgenticScopeStore` interface. It is possible to set this persistence layer either programmatically:

```java
AgenticScopePersister.setStore(new MyAgenticScopeStore());
```

or using the standard Java Service Provider interface creating a file named `META-INF/services/dev.langchain4j.agentic.scope.AgenticScopeStore` containing the fully qualified name of the class implementing the `AgenticScopeStore` interface.

The `save` method of a store returns `true` when it saved the `AgenticScope`. A store that could not save it tells so by throwing an exception or by returning `false`, and both are a failure of what the scope was being saved for: the call of the agentic system, for instance, fails instead of going on with a scope that is not in the store.

A store set in one of these two ways is global: it is used by all the agentic systems of the application. It is also possible to give a single agentic system a store of its own, setting it on the builder of its root agent, which can be any workflow, a supervisor or a planner agent. For instance, the `ExpertRouterAgentWithMemory` defined above can keep its `AgenticScope`s in a store of its own:

```java
ExpertRouterAgentWithMemory expertRouterAgent = AgenticServices
        .sequenceBuilder(ExpertRouterAgentWithMemory.class)
        .subAgents(routerAgent, expertsAgent)
        .outputKey("response")
        .agenticScopeStore(new MyAgenticScopeStore())
        .build();
```

As with the global store, only the `AgenticScope`s of the invocations with a memory ID, here given by the `@MemoryId` parameter of the agent method, are kept in the store: the one of a stateless invocation is discarded when the invocation ends, or when it [suspends](#human-in-the-loop).

The `AgenticScope`s of an agentic system are identified in the store by the type of its agent interface, together with their memory IDs. An untyped system has no interface of its own, so its `AgenticScope`s are identified by its name instead, and it has to be given one with the `name` method of its builder:

```java
UntypedAgent expertRouterAgent = AgenticServices.sequenceBuilder()
        .name("expertRouter")
        .subAgents(routerAgent, expertsAgent)
        .outputKey("response")
        .agenticScopeStore(new MyAgenticScopeStore())
        .build();
```

Without it the system is named after its kind, like `Sequential` for a sequence, a name that every other unnamed sequence has too, so invoking it with a [memory ID](#memory-id-of-an-untyped-agent) and a store, global or of its own, fails with an `AgenticSystemConfigurationException`. Two untyped systems given the same name share their `AgenticScope`s in a store that they both use, which is also how a system finds them again after a restart. A stateless invocation, and one with a memory ID but no store, do not need a name.

The store set on the builder wins over the global one, while a system without it keeps using the global store, if there is one. In this way different agentic systems of the same application can persist their `AgenticScope`s in different places. This is also the way to use a store managed by a dependency injection container: a store found through the Service Provider interface is created by the `ServiceLoader` itself, and the one set with `AgenticScopePersister.setStore` is a single static setting shared by the whole application.

The store is used when the agentic system is invoked directly. When the same system runs as a subagent of another one, it works on the `AgenticScope` of that system, which is persisted in the store of the root agent, so the store set on its own builder is not used.

In a declarative agentic system, the store is returned by a static method annotated with `@AgenticScopeStoreSupplier`:

```java
public interface StoryCreatorWithMemory {

    AgenticScopeStore STORE = new MyAgenticScopeStore();

    @SequenceAgent(outputKey = "story", subAgents = { CreativeWriter.class, AudienceEditor.class })
    String write(@MemoryId String memoryId, @V("topic") String topic, @V("audience") String audience);

    @AgenticScopeStoreSupplier
    static AgenticScopeStore store() {
        return STORE;
    }
}
```

This method is invoked each time the agentic system is created, so return a shared store, as above. With a new store each time, an agentic system that is created again doesn't find the `AgenticScope`s of the previous one. When the method returns `null`, the global store is used. Like the other helper methods, it can also be an instance method of a [helper object](#helper-objects), and its parameters can be provided by a `SupplierParameterResolver`, for example to receive a store managed by a dependency injection container. It is rejected on an agent that orchestrates no subagents, like an AI agent, which works on the `AgenticScope` of the agentic system it is part of.

To give the same store to several declarative agentic systems, set it through the `configurator` of an `AgentConfigurator` instead. The configurator is called for every workflow, supervisor and planner agent of the system, so the following one gives the same store to all of them, and the one of the root agent is used. It is applied after the helper methods, so the store it sets replaces the one returned by a `@AgenticScopeStoreSupplier` method:

```java
AgenticScopeStore store = new MyAgenticScopeStore();

AgentConfigurator configurator = new AgentConfigurator(context -> {
    if (context.agenticService() != null) {
        context.agenticService().agenticScopeStore(store);
    }
});

StoryCreatorWithMemory storyCreator = AgenticServices
        .createAgenticSystem(StoryCreatorWithMemory.class, BASE_MODEL, configurator);
```

A store identifies an `AgenticScope` by the type of the root agent of its agentic system, or by its name for an untyped system, together with its memory ID. So two agentic systems built from the same agent interface, for instance with different subagents, or two untyped systems with the same name, are indistinguishable for a store they share: when they are invoked with the same memory IDs and their `AgenticScope`s must not mix, give each of them its own store, or use different IDs.

The module also provides a store that is ready to use, the `InMemoryAgenticScopeStore`, which keeps the `AgenticScope`s in the memory of the JVM, serialized as JSON:

```java
ExpertRouterAgentWithMemory expertRouterAgent = AgenticServices
        .sequenceBuilder(ExpertRouterAgentWithMemory.class)
        .subAgents(routerAgent, expertsAgent)
        .outputKey("response")
        .agenticScopeStore(new InMemoryAgenticScopeStore())
        .build();
```

What it holds is lost with the JVM, so it does not make an agentic system survive a restart, and it keeps every `AgenticScope` until it is [evicted](#agenticscope-registry-and-persistence). It is meant for tests and for trying the features that need a store, and it is the simplest way to give the `AgenticScope`s a history, since it also keeps their [checkpoints](#checkpoints-rollback-and-fork). As it reads the scopes back from JSON, the domain objects that the agents write to them have to be registered as described in the next section.

### AgenticScope JSON serialization

LangChain4j provides built-in JSON serialization for the `AgenticScope` via the `AgenticScopeSerializer` class. For security reasons, deserialization uses an allowlist policy that restricts which classes can be deserialized from JSON. By default, standard JDK types (`java.util.*`, `java.math.*`, primitive wrappers, enums) and internal LangChain4j types (`AgentMessage`, `AgentInvocation`) are allowed.

If your agents store custom domain objects in the `AgenticScope` state, you must register them before deserialization occurs. You can register a single class:

```java
AgenticScopeSerializer.allowDeserializationType(LoanApplication.class);
```

or an entire package prefix:

```java
AgenticScopeSerializer.allowDeserializationPackagePrefix("com.acme.myapp.");
```

Attempting to deserialize an unregistered type throws an `UnserializableAgenticScopeException` whose message names the rejected class and suggests how to register it.

The messages that the `AgenticScope` keeps, in its context and as the [chat memories](#chat-memories) of its checkpoints, can have attributes set by the model provider, whose types are not always registered. An attribute that could not be read back is left out of the copy of the message in the `AgenticScope`, with a warning. It stays in the chat memory of the agent, until a rollback writes that copy back. Register its type to keep it in both.

### AgenticScope and agentic systems recoverability

When an `AgenticScopeStore` is configured, the `langchain4j-agentic` module provides built-in recoverability support that allows agentic systems to resume execution from where they left off after a crash or process restart. This is especially valuable for long-running agentic systems that include human-in-the-loop steps, where the process may be intentionally stopped and restarted later.

Recoverability is based on two mechanisms working together: **per-step checkpointing** and **planner execution state persistence**.

After each agent invocation, the current `AgenticScope` is automatically checkpointed to the configured store. This means that all intermediate state written by agents (via `writeState`) is durably persisted. Additionally, the execution loop saves the planner's internal position (e.g., which agent in a sequence has been reached) so that on recovery the workflow resumes from the correct step rather than restarting from scratch.

The store is called when a call of the root agent starts, with the inputs of that call, and then after each agent of the root agentic system that completes, is skipped or suspends the system, each time with the whole `AgenticScope`. So a call interrupted before its first agent completed is found in the store too, and resumes with its inputs. A nested agentic system is one of those agents, so it is saved when it completes, and a system interrupted in the middle of a nested one runs that one again from its start. The styled writer made of a writer followed by a review loop, for instance, is saved when its call starts, after the writer and after the whole loop: interrupted in the second iteration of the loop, it resumes with the first one.

A store that keeps [checkpoints](#checkpoints-rollback-and-fork) is called after the agents of the nested agentic systems too, at any depth, with the position of their own planner and of the ones around it. With such a store the same styled writer, interrupted right after the story was scored again in the second iteration, resumes by invoking only the editor of that iteration. The price is one more write for each agent at every depth, which is why the other stores are not asked for it.

An implementation of the `Planner` interface can optionally participate in this mechanism through two methods:

```java
// Returns the planner's current internal state for persistence
default Map<String, Object> executionState() { return Map.of(); }

// Restores internal state from a previously saved map
default void restoreExecutionState(Map<String, Object> state) { }
```

For instance, stateful planners like the sequential and the loop ones implement these methods to save and restore their cursor position and iteration counters. Stateless planners (like `ParallelPlanner`) use the default no-op implementations. Custom `Planner` implementations can override these methods to participate in recoverability as well. The execution loop also tracks its own internal state alongside the planner state:

- which subagents of the action being executed have completed, so that on resume only the ones that haven't finished are re-dispatched. These are the subagents of that action only: when the planner calls the same subagents again in a later action, like the debaters of a new round, all of them run;
- that the planner has completed, with its result, once its last subagent is done. A call resuming from the scope saved at that point returns that result without asking the planner again and without invoking any subagent. This is not recorded when the result is not in the saved scope, because the last subagent returned a `TokenStream` or a `Flow.Publisher`, or is waiting for a human, or when the result that the planner returned cannot be read back from a saved scope, like a value of a type that is not registered with the `AgenticScopeSerializer`: the planner is then asked again when the call is resumed;

A planner asked again in this way can find that all its subagents had completed. If it computes its result itself, as the `VotingPlanner` does with the votes it collected, its `firstAction` has to return `done(result)` then: an action calling subagents that all completed would otherwise be completed by the loop without a result.

The `nextAction` method of a custom `Planner` can read from the `AgenticScope` an answer that a [human](#human-in-the-loop) has still to give. This throws an `AgenticSystemSuspendedException`, which the planner can let out of the method: the system is suspended with the state that the planner had before that call. When the call is resumed, `firstAction` has to return the action calling the same subagents again. The ones that had completed are not invoked again, and `nextAction` is called again for the ones that the planner could not be told of, this time with the answer in the `AgenticScope`. If `firstAction` returns another action instead, the subagents that it does not call again are forgotten and a warning naming them is logged: the planner is never told that they completed, and they are invoked again if it calls them later. A planner that cannot return the same action again catches the exception, returns `suspend()`, and continues from its own `executionState()` when it is resumed.

A planner that calls several subagents at once is asked for its next action each time one of them completes, and the subagents it returns then are invoked once those called together have all completed. That choice is not saved by the framework: when the call is suspended or interrupted in the meantime, the resumed planner is told only of the subagents that it was not told of yet. So a custom `Planner` that chooses what comes next before the last of them completed has to keep that choice in its `executionState()`, and return those subagents again when it is resumed, as the peer-to-peer planner does with the agents that have to run.

All of this is kept in the state of the `AgenticScope`, under keys reserved to the framework that start with `__planner_state_`, from the first step of a call until it ends. An agent reading the state of the scope can see them, but they are not part of the input map that an untyped agent receives, so they are not recorded with its invocation either.

Resuming is at-least-once: a subagent that was running when the scope was last saved runs again, so a subagent with side effects should be idempotent. The [compensating actions](#cross-agent-compensation) do not cover this case: the tool calls to compensate are kept in memory only, so after a restart the ones made before it are not compensated. The subagents that completed are not invoked again. What each pattern does when it is resumed in the middle of a run is the following:

When several instances of an application share the store, two of them can resume the same call at once, for example after a redelivered message. A store can prevent this by returning `true` from `AgenticScopeStore.checksVersion()` and implementing `save(key, scope, expectedVersion)`, saving the scope only when the copy it holds still has `expectedVersion` and returning `false` otherwise. The registry then saves each scope with a version, and the first instance to save goes on while the call of the other one fails with an `AgenticScopeConflictException`. The call fails in the same way when the step that could not be saved is the one of a nested agentic system, and the exception is not passed to the [error handler](#error-handling): it is not the failure of an agent. By default stores don't check versions: the last save wins, as before, and the saved scopes have no version.

| Pattern | When resumed |
|---|---|
| Sequence, loop | Continues with the next subagent, in the same iteration for a loop. |
| Parallel | Invokes the subagents that had not completed. |
| Parallel mapper | Invokes the subagent for the items that had not completed, and builds its result with the saved ones. The number of items has to be the same as in the interrupted call, otherwise the call fails with an `IllegalStateException`, and the next one maps its items from the first one. |
| Conditional | Invokes the selected subagents that had not completed. Once one of them completed, the conditions are not evaluated again, since it may have changed what they read. Until then they are evaluated again, as after a suspension, where the answer of a human can select another branch. |
| Supervisor | Invokes the subagent that its model had chosen, then asks the model for the next steps, with the conversation up to that point, which it saves itself only when it uses its default chat memory. |
| Goal oriented | Goes on with the path that it had planned, from the subagent that had not completed, without planning again. |
| Peer-to-peer, blackboard | Invoke the subagents whose inputs changed since their last run, and the ones that were running. The peer-to-peer pattern does not extract the variables from the request again. |
| Voting | Invokes the voters that had not voted, and aggregates their votes with the saved ones. |
| Debate | Goes on with the round in progress, invoking the debaters that had not spoken in it, or with the judge. |
| BDI | Deliberates again, and continues the intention of the selected desire. |
| Decision router, confidence cascade, decision scheduler | Go on from the decision already made, without asking the decision model again, as described in their sections. |

A pattern that asks a model can decide differently, in the steps that follow, from what it would have decided without the interruption, so a resumed run is not a replay. One case is not covered: a peer-to-peer system interrupted while several subagents were running, one of which had completed and had its input written again by another, fails when resumed, with the error of a planner that cannot make progress.

The pending result of an [asynchronous agent](#asynchronous-agents) is not part of a saved scope, so the `AgenticScope` records each asynchronous agent that is running, with the arguments it was invoked with, from the moment it is submitted until it completes or fails. This record is saved with the scope, and it covers every asynchronous agent of the system: the ones of a nested agentic system, the instances of a parallel mapper, each with its item, and the ones without an output key, also when more invocations of the same agent are running at once, as in a loop. When an agent with an output key is invoked again before it completed, only its last invocation is recorded, which is the one whose result the scope is waiting for. When a root call starts on a scope that was loaded from the store, the agents recorded in it are invoked again before the planner is asked:

- a call that resumes an interrupted one goes on while they run, and the agents reading their results wait for them as usual;
- they are invoked again in the order they were submitted, since one of them can read what another one writes;
- a new call, on a scope whose previous call had ended while they were running, invokes them one at a time and waits for them before it writes its inputs to the scope, so they find there the inputs of the call they belong to. An `AgentMonitor` records each of them as an execution of its own, which ends when the agent completes, after its [error handler](#error-handling) ran if it failed. If one of them fails then, its failure is logged and the call goes on. One that suspends the agentic system leaves its pending response in the scope, where the call that starts finds it, and no execution is recorded for it;
- an agent whose output key holds a value is not invoked again, and its record is dropped: something else wrote that key after the agent was submitted, and its result would be discarded, as the one of an agent that completes after its output key was written again;
- an agent with a typed method is invoked with the arguments it had the first time, also when one of them was written again in the meantime. An agent that receives the whole state, like an untyped agent or an `AgenticScope` function, reads the `AgenticScope` as it is when it is invoked again. If the agent fails and the [error handler](#error-handling) retries it, its arguments are read from the `AgenticScope`, as for any other retry, so that the handler can fix them there. An instance of a parallel mapper keeps its item;
- an agent that cannot be invoked again is not pending anymore: its record is dropped, with a warning that names it, and the call goes on. This is the case of an agent that is no longer part of the agentic system, because the system changed in the meantime, that is skipped, because its activation condition does not hold anymore, or that fails before it starts;
- the agents of a call that failed, and whose tools were [compensated](#cross-agent-compensation), are not invoked again: what that call did was undone.

Nothing tells whether an agent recorded in a saved scope was lost, or is still running in another instance of the application: a call made on a second instance while the first one still runs it invokes it again, also when the store checks versions. So send the calls with the same memory id to one instance at a time, and to another one only when the first is gone.

A scope that was suspended and is resumed in the same JVM still holds the responses of its asynchronous agents, so nothing is invoked again.

Only a call that was interrupted, by a crash or a restart, or [suspended](#human-in-the-loop) is resumed. A call that fails with an exception is over: the [compensating actions](#cross-agent-compensation) of the tools that its agents called, when they are enabled, have run, and the position of its planners is discarded. The next call with the same memory id is then a new call, which starts from the first subagent with its own arguments, also when they are the ones of the failed call, and so does a nested agentic system retried by the [error handler](#error-handling). To retry only the agent that failed, without invoking again the ones before it, use the error handler. What the failed call wrote stays in the `AgenticScope`, as after a call that completed.

After a crash, instead, the saved scope is all that is left of the interrupted call, and nothing tells whether the next call with that memory id is meant to continue it. That call resumes it, whatever its arguments: they are written to the scope, and the subagents that had completed are not invoked again on them. A caller that does not have those arguments anymore can [resume the scope](#resuming-from-the-scope) itself, which goes on with the ones that the scope holds, and can ask the scope whether it has a call in progress before doing so. A caller that wants a new call instead has to [evict](#agenticscope-registry-and-persistence) the `AgenticScope` first, or to use another memory id.

A call interrupted before an upgrade of LangChain4j may not resume after it, and an `AgenticScope` saved by an earlier version is not guaranteed to be loaded by a later one. For instance, a scope saved by 1.25.0 while asynchronous agents were running only names them, without the arguments they were invoked with: the call that is resumed does not invoke them again, and a warning names the ones whose results are missing. Let the calls in progress complete before upgrading, or [evict](#agenticscope-registry-and-persistence) the `AgenticScope` of the ones that were interrupted, so that they start again.

To give a practical example of how this works, consider an order processing workflow where a large order must be reviewed by a human before it is fulfilled. The workflow has three steps: validate the order, wait for human approval, and ship the order.

```java
public interface OrderWorkflow extends AgenticScopeAccess {
    @Agent
    String processOrder(@MemoryId String orderId, @V("order") String orderDetails);
}
```

The `@MemoryId` annotation is essential — it activates persistent scope, which is required for recoverability. An untyped agentic system gets its memory ID from the [`UntypedAgent.MEMORY_ID_KEY` entry of its input map](#memory-id-of-an-untyped-agent) instead, and needs a name of its own. Build the workflow as a sequence of three agents:

```java
// Step 1: Validate the order and write results to shared state
AgenticScopeAction validateOrder = AgenticServices.agentAction(scope -> {
    String order = scope.readState("order", "");
    scope.writeState("validated_order", "VALIDATED: " + order);
});

// Step 2: Pause for human approval using SuspendedResponse
HumanInTheLoop approvalGate = AgenticServices.humanInTheLoopBuilder()
        .description("Wait for manager approval on large orders")
        .outputKey("approval")
        .responseProvider(scope -> new SuspendedResponse<>("manager-approval"))
        .build();

// Step 3: Finalize based on the approval decision
AgenticScopeAction shipOrder = AgenticServices.agentAction(scope -> {
    String validated = scope.readState("validated_order", "");
    String approval = scope.readState("approval", "");
    scope.writeState("result", "Order " + validated + " — " + approval);
});

OrderWorkflow workflow = AgenticServices.sequenceBuilder(OrderWorkflow.class)
        .subAgents(validateOrder, approvalGate, shipOrder)
        .outputKey("result")
        .build();
```

When this workflow runs, it validates the order, then reaches the `HumanInTheLoop` step. Because the response provider returns a `SuspendedResponse`, the agentic system suspends its execution by throwing an `AgenticSystemSuspendedException`, instead of blocking the calling thread. The full scope — including the validated order data, the planner's cursor position (step 2 completed), and the `SuspendedResponse` — is checkpointed to the store (if one is configured), and an `AgenticSystemSuspendedException` is thrown to release the thread:

```java
try {
    String result = workflow.processOrder("order-12345", "1000 widgets");
    // Workflow completed normally
} catch (AgenticSystemSuspendedException e) {
    // Workflow suspended — waiting for human input
    AgenticScope scope = e.scope();
    Set<String> pendingIds = scope.pendingResponseIds(); // → ["manager-approval"]
    // Store the scope/pendingIds for your UI / REST API to present to the human
}
```

Once the human has answered, complete the response, as the examples below show, and invoke the agent method again with the same memory id: the workflow goes on from the answer. The question is asked only once. The memory id is what a later call finds the suspended one with, so an agentic system invoked without a memory id cannot be resumed: its `AgenticScope` lives for one call only, and it is discarded when that call suspends, as when it ends. If the agent method is invoked again before the answer is there, the workflow suspends again without asking the question again. Only completing the response answers it: an argument of that call with the same name as the output key of the human-in-the-loop step is not taken for the answer, and the call fails with an `IllegalStateException` that tells to complete the response first. Such a call is refused before it starts, so it changes nothing in the `AgenticScope`. When the question is left by an [asynchronous agent](#asynchronous-agents) of the previous call that is still running, the call is refused once it has waited for that agent, as every call does before it starts.

An answer is saved when it is given: `completePendingResponse` saves a persistent `AgenticScope` to its store before it returns, so the answer is not lost if the application stops before the agent method is invoked again. When several responses are pending, for instance because two human-in-the-loop steps are in different branches of a parallel workflow, each of them can be completed at a different time, and the workflow goes on once they are all completed: a call made before suspends again. Give each response its own id: when several responses with the same id are pending the id does not tell which of them a value is for, so `completePendingResponse` completes none and throws an `IllegalStateException` naming their keys. Each of them can then be answered with `writeState`, under its key.

The human-in-the-loop step can also be:

- the last step of the workflow, for instance when the result of the workflow is the approval itself.
- inside a loop that goes on until the human is satisfied. The exit condition of the loop is evaluated when the workflow is resumed, so it can read the answer.
- in a branch of a parallel workflow. The agents that are already running in the other branches complete, but no other agent starts until the workflow is resumed. If the answer arrives while other branches are still running, the call does not end as suspended, since there would be nothing left to answer: once those branches completed, it goes on from the answer and invokes the agents that follow the human-in-the-loop step.
- asynchronous, when it is built with `async(true)`. The question is then left on another thread, while the workflow goes on: it suspends as soon as the question is in the `AgenticScope`, and at the latest where the answer is read, by an agent taking it as an argument or reading it from the scope, by a condition like the exit condition of a loop, or by the output of the workflow. The agents that do not read the answer can therefore be invoked before the workflow suspends, and they are not invoked again when it is resumed.
- the agent of a parallel mapper, like any agent returning a `SuspendedResponse`, for example one that asks for the approval of each order of a list with a response id made from the order. One question is left for each item, the mapper suspends, and once all the answers are given it returns them in the order of the items. The call that resumes the mapper has to be given the same items, in the same order: as for [any resumed call](#agenticscope-and-agentic-systems-recoverability), the instances that had completed are not invoked again on its arguments, and their results are paired with the items by position. A call given another number of items fails with an `IllegalStateException`, and the next one maps its own items.

In alternative to `SuspendedResponse`, the human-in-the-loop can return an instance of the `PendingResponse` class to block the calling thread until the human response is provided. In essence:

| Response type | Behavior |
|---|---|
| `SuspendedResponse` | **Suspends** the agentic system: checkpoints the scope, throws `AgenticSystemSuspendedException`, and releases the calling thread. The system is resumed by completing the response and re-invoking the agent method. |
| `PendingResponse` | **Blocks** the calling thread on the underlying `CompletableFuture` until `complete()` is called from another thread. No exception is thrown — the agentic system waits in place. |

The user can make this choice at the point where the response is created — in the `responseProvider` lambda or the `@HumanInTheLoop` static method:

```java
// Suspension: the agentic system checkpoints and throws AgenticSystemSuspendedException
.responseProvider(scope -> new SuspendedResponse<>("approval-id"))

// Blocking: the calling thread waits until complete() is called from another thread
.responseProvider(scope -> new PendingResponse<>("approval-id"))
```

It is advised to use `SuspendedResponse` for long-running interactions (hours/days) where crash resilience matters, and `PendingResponse` for short-lived in-process waits where a background thread will provide the answer shortly.

The same difference applies to whoever reads the answer before it is there. Reading with `readState` a key that holds a `PendingResponse` blocks the calling thread until the response is completed. Reading one that holds a `SuspendedResponse` still to be completed throws an `AgenticSystemSuspendedException` instead: inside the agentic system this is what suspends it when an agent or a condition reads the answer of a question left in the meantime by an agent running in parallel or asynchronously, and in the code of the application it tells that the answer is still awaited, which `pendingResponseIds()` tells without an exception. So code that reads the `AgenticScope` inside the agentic system, like an agent action, a condition or a `beforeCall` function, must let this exception propagate instead of catching it, or the system does not suspend. An agent interrupted this way is invoked again when the system is resumed, so, as for [any resumed agent](#agenticscope-and-agentic-systems-recoverability), its side effects should be idempotent.

A tool of an AI agent that reads the answer before it is there suspends the system in the same way. This is not a failure of the tool: the tool execution error handler of the agent is not asked, whether it is the default one or it was configured, so the exception is neither sent to the model nor hidden from the agentic system, and with [cross-agent compensation](#cross-agent-compensation) the tools executed before it are not compensated. The agent is invoked again when the system is resumed, and the tools it had already executed can then be executed again.

If the method's return type is `ResultWithAgenticScope`, no exception is thrown on suspension; instead, the result has `suspended() == true` and `result() == null`. You can then complete the pending response and resume execution in a single call:

```java
ResultWithAgenticScope<String> result = workflow.processOrder("order-12345", "1000 widgets");
if (result.suspended()) {
    result = result.completePendingResponse("APPROVED by manager");
    // result.result() → "Order VALIDATED: 1000 widgets — APPROVED by manager"
}
```

This works naturally with multi-step workflows that have multiple sequential HITL gates — each `completePendingResponse` call returns a new `ResultWithAgenticScope` that may itself be suspended:

```java
ResultWithAgenticScope<String> result = workflow.processOrder("order-12345", "1000 widgets");

result = result.completePendingResponse("Manager OK");   // resumes, suspends at legal gate
result = result.completePendingResponse("Legal OK");      // resumes, completes
// result.result() → final output
```

`ResultWithAgenticScope` is the recommended approach for handling suspension, as it avoids using exceptions for control flow.

Conversely, If the method returns a plain type (e.g. `String`) instead of `ResultWithAgenticScope`, the system throws `AgenticSystemSuspendedException` on suspension. In that case, or when you need to resume through the scope directly (e.g. after a crash/restart), you can complete the response on the `AgenticScope` and re-invoke the agent method:

```java
AgenticScope scope = workflow.getAgenticScope("order-12345");

// Complete the single deferred response (when there is exactly one)
scope.completePendingResponse("APPROVED by manager");

// Or complete by explicit ID (useful when multiple responses are pending)
scope.completePendingResponse("manager-approval", "APPROVED by manager");

// Then re-invoke — the planner resumes from the checkpoint
String result = workflow.processOrder("order-12345", "1000 widgets");
```

When the arguments of the call are not available anymore, [resume the scope](#resuming-from-the-scope) instead of invoking the agent method again:

```java
String result = scope.resume(String.class);
```

Note that `completePendingResponse` both completes the in-memory future (unblocking any thread waiting on a `PendingResponse`) and replaces the state map entry with the resolved value (so it survives serialization), and that it saves a persistent scope with that value. If the store fails its exception is thrown, and the response is completed in that instance of the scope anyway: calling `completePendingResponse` again then returns `false`, and the answer is saved with the next save of the scope. Since it can write to the store, `completePendingResponse` can block the calling thread. The single-argument overload throws `IllegalStateException` if there is not exactly one deferred response.

An `AgentMonitor` that was listening when the system was suspended continues the recorded invocations on resume, as explained in the [monitoring](#monitoring) section. A monitor created later, for instance after a restart, records the resumed call as a new execution.

To let a person approve or reject the tool calls of an LLM before they run, in a single AI Service, see
[Tool Approval](tool-approval.md). Agents whose tools require approval are not supported yet: building an
agent with a `@Tool` method that requires approval fails, and an agent whose tool provider gives a tool that requires
approval fails when it is invoked.

### Checkpoints, rollback and fork

The copy of the `AgenticScope` that is saved after each agent, as described in the previous section, is replaced by the next one: an `AgenticScopeStore` holds the latest copy only. A store that also implements the `AgenticScopeCheckpointStore` interface keeps each of those copies instead, and is also given one after each agent of the nested agentic systems. Each of them is a **checkpoint** of the scope. The checkpoints of an `AgenticScope` are its history, and the scope offers six operations on it:

- `history()` lists them all, from the oldest: what happened to the scope;
- `checkpoints()` lists the ones that led to what the scope holds now, from the newest: where it can go back to;
- `checkpoint(name)` saves one on request, in addition to the ones saved by the framework;
- `rollback(checkpointId)` gives the scope the content it had at a checkpoint, so that the next call goes on from there;
- `fork(checkpointId, newMemoryId)` creates another `AgenticScope` of the same agentic system from a checkpoint, under another memory id, and leaves the first one as it is;
- `resume(resultType)` makes the call that is in progress on the scope go on from what the scope holds, without calling the agentic method of its root agent again, and `hasCallInProgress()` tells whether there is one.

The `InMemoryAgenticScopeStore` is a store of this kind, so setting it on the root agent of an agentic system is all it takes. The examples of this section use the styled writer, a writer followed by a loop that scores and edits the story until its style is good enough. It is built from the `CreativeWriter`, `StyleScorer` and `StyleEditor` agents of the [first sections](#sequential-workflow), with a name for each, and its interface has a `@MemoryId` parameter, since only a scope with a memory id is saved:

```java
public interface StyledWriter extends AgenticScopeAccess {

    @Agent
    String writeStoryWithStyle(@MemoryId String memoryId, @V("topic") String topic, @V("style") String style);
}

CreativeWriter writer = AgenticServices.agentBuilder(CreativeWriter.class)
        .chatModel(BASE_MODEL)
        .name("writer")
        .outputKey("story")
        .build();
StyleScorer scorer = AgenticServices.agentBuilder(StyleScorer.class)
        .chatModel(BASE_MODEL)
        .name("scorer")
        .outputKey("score")
        .build();
StyleEditor editor = AgenticServices.agentBuilder(StyleEditor.class)
        .chatModel(BASE_MODEL)
        .name("editor")
        .outputKey("story")
        .build();

UntypedAgent review = AgenticServices.loopBuilder()
        .subAgents(scorer, editor)
        .maxIterations(3)
        .exitCondition(scope -> scope.readState("score", 0.0) >= 0.8)
        .build();

StyledWriter styledWriter = AgenticServices.sequenceBuilder(StyledWriter.class)
        .subAgents(writer, review)
        .outputKey("story")
        .agenticScopeStore(new InMemoryAgenticScopeStore())
        .build();
```

Only such a scope has a history. For a scope without one, or whose store keeps no checkpoints, `history()` and `checkpoints()` return an empty list, and `checkpoint`, `rollback` and `fork` throw an `IllegalStateException`. Only `resume` and `hasCallInProgress` need no history.

#### The history of an AgenticScope

After a call, the history of its scope tells what happened, step by step:

```java
String story = styledWriter.writeStoryWithStyle("story-1", "a family bakery that opens an online shop", "comedy");

AgenticScope scope = styledWriter.getAgenticScope("story-1");
for (AgenticScopeCheckpoint checkpoint : scope.history()) {
    System.out.println(checkpoint.id() + " " + checkpoint.event() + " " + checkpoint.agentName());
}
```

```
1 CREATED null
2 CALL_STARTED null
3 AGENT_COMPLETED writer
4 AGENT_COMPLETED scorer
5 AGENT_COMPLETED editor
6 AGENT_COMPLETED scorer
7 AGENT_COMPLETED Loop
8 CALL_ENDED null
```

Each `AgenticScopeCheckpoint` has an `id`, which is a number growing with each save of that scope, starting from 1 and not used again, also after a restart; the `event` it was saved for; the `agentName` and the `agentId` of the agent that the event is about, if any; the `name` it was given, for a named one; its `source`, for the ones that record a rollback or a fork; its `compensatedSince`, for the end of a call that [compensated](#rolling-back-time-travel) the tools of its agents; and the instant it was `createdAt`. The events are the following:

| Event | The scope was saved |
|---|---|
| `CREATED` | when it was created, by the first call with its memory id. It is still empty. |
| `AGENT_COMPLETED` | after an agent completed, at any depth of the agentic system. A nested agentic system has one of its own when it completes, like the `Loop` above. An asynchronous agent has it when it is submitted, with its result still pending. |
| `AGENT_SKIPPED` | after an agent was skipped, because one of its arguments was missing or its activation condition was false. |
| `SUSPENDED` | after an agent suspended the agentic system, like a human-in-the-loop step returning a `SuspendedResponse`. It holds the pending response. |
| `CALL_STARTED` | when a call of the root agent started, before its first agent. It holds the inputs of the call. A call that goes on with one in progress, instead of starting, has none. |
| `CALL_ENDED`, `CALL_FAILED` | when a call of the root agent returned its result, or failed. |
| `ASYNC_COMPLETED` | when an asynchronous agent, or an agent streaming its answer, completed after the call that invoked it had returned. |
| `RESPONSE_COMPLETED` | when a pending response was completed with `completePendingResponse`, like the answer of a human-in-the-loop step. It holds the answer in the place of the pending response. |
| `NAMED` | because `checkpoint(name)` was called. |
| `ROLLED_BACK` | after it was rolled back. The `source` is the checkpoint it was rolled back to. |
| `FORKED` | when it was created as a fork. It is the first checkpoint of a fork, and its `source` is the scope and the checkpoint it comes from. |

A history has a cost: every checkpoint is a copy of the whole scope, with all its agent invocations and its context, and one is saved at each step. For this reason the `InMemoryAgenticScopeStore` keeps at most 100 checkpoints for each scope, or the number passed to its constructor or to its builder. When that number is exceeded it discards the oldest checkpoint saved for an agent (`AGENT_COMPLETED`, `AGENT_SKIPPED` and `ASYNC_COMPLETED`), then, when there are none left, the oldest of the ones saved for a call or for the scope itself (`CREATED`, `SUSPENDED`, `RESPONSE_COMPLETED`, `CALL_STARTED`, `CALL_ENDED`, `CALL_FAILED`, `ROLLED_BACK` and `FORKED`), and a named one only when nothing else is left. A `ROLLED_BACK` checkpoint is kept as long as one of the steps that the rollback discarded, so that `checkpoints()` does not list that step again, and the `CALL_ENDED` or `CALL_FAILED` checkpoint of a call that [compensated](#rolling-back-time-travel) the tools of its agents as long as one of those that cannot be rolled back to because of it. The checkpoint that the scope is being rolled back to is kept for last. A checkpoint that was discarded is no longer listed. `evictAgenticScope` deletes the checkpoints together with the scope.

To keep the checkpoints in a durable storage, implement `AgenticScopeCheckpointStore`, which adds three methods to implement to the ones of `AgenticScopeStore`:

```java
public interface AgenticScopeCheckpointStore extends AgenticScopeStore {

    void saveCheckpoint(AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope);

    List<AgenticScopeCheckpoint> checkpoints(AgenticScopeKey key);

    Optional<DefaultAgenticScope> loadCheckpoint(AgenticScopeKey key, long checkpointId);
}
```

`saveCheckpoint` is called in place of `save` for a scope with a memory id, while the scope of an agentic system without a memory id, which is deleted when its call ends, is saved with `save`: it has to make the given scope the one that `load` returns, and to keep it as that checkpoint. The scope goes on changing after the call, so the store keeps a copy of it, like the JSON returned by `AgenticScopeSerializer.toJson`, and `loadCheckpoint` returns a new instance read from that copy. How many checkpoints are kept, and for how long, is up to the store, which should not discard the one that a scope is being rolled back to, the `source` of the `ROLLED_BACK` checkpoint it is saving, nor a `ROLLED_BACK` checkpoint before the steps that this rollback discarded, which `checkpoints()` would list again, nor a checkpoint that has a `compensatedSince()`, which is the one that ended a call, before the ones saved after the checkpoint it names, which would no longer be refused. Its `delete` method has to delete them with the scope. Its `checkpoints` method can return them in any order, since `history()` and `checkpoints()` of the scope sort them by their id. The store creates again the checkpoints it lists from what it saved of them:

```java
AgenticScopeCheckpoint checkpoint = AgenticScopeCheckpoint.builder()
        .id(row.getLong("id"))
        .event(AgenticScopeCheckpoint.Event.valueOf(row.getString("event")))
        .agentName(row.getString("agent_name"))
        .agentId(row.getString("agent_id"))
        .name(row.getString("name"))
        .source(sourceOf(row)) // AgenticScopeCheckpoint.Source.from(memoryId, checkpointId), or null
        .compensatedSince(row.getObject("compensated_since", Long.class))
        .createdAt(row.getTimestamp("created_at").toInstant())
        .build();
```

The ids are counted by each instance of the scope. When two instances of an application work on the same scope at once they can give the same id to different checkpoints, unless the store checks versions, as follows.

A store shared by several instances of an application can also [check the version](#agenticscope-and-agentic-systems-recoverability) of the scopes it saves, by returning `true` from `checksVersion()`. A store that keeps checkpoints then has to implement the check in `saveCheckpoint(key, checkpoint, scope, expectedVersion)` too, a method of `AgenticScopeCheckpointStore` that is called in place of `saveCheckpoint(key, checkpoint, scope)` for it: it saves the scope and keeps the checkpoint only when the copy it holds still has `expectedVersion`, and returns `false` otherwise, as `save(key, scope, expectedVersion)` does. A store that checks versions and does not implement it fails at its first save with an `UnsupportedOperationException`, instead of saving its checkpoints without the check. An instance whose save is refused has its call fail with an `AgenticScopeConflictException` and adds nothing to the history. A rollback is saved as the next version of the scope, whatever the version of the checkpoint it goes back to, and a fork starts the versions of its own scope.

#### Rolling back: time travel

A rollback puts the scope back to one of its checkpoints. The next call with that memory id then goes on from there, exactly as a call [resumed](#agenticscope-and-agentic-systems-recoverability) after a crash at that point would: the agents that had completed by then are not invoked again, and the others are. Between the rollback and the call, the scope can be edited. In the following example the caller is not satisfied with the story, goes back to the checkpoint taken after the draft, replaces the draft with one written by hand, and has it reviewed:

```java
AgenticScopeCheckpoint afterTheDraft = scope.checkpoints().stream()
        .filter(checkpoint -> "writer".equals(checkpoint.agentName()))
        .findFirst().orElseThrow();

scope.rollback(afterTheDraft.id());
scope.writeState("story", "The Novak family bakery put its bread online, and on the first morning "
        + "the oven timer and the order notifications went off at exactly the same moment.");

String reviewed = styledWriter.writeStoryWithStyle("story-1", "a family bakery that opens an online shop", "comedy");
```

The second call does not invoke the writer: it resumes inside the sequence, with the review loop, which scores the new draft. Nothing is removed from the history. The rollback is recorded in it, followed by the steps of the second call, and the discarded steps are still there, so a rollback can be undone by rolling back to the checkpoint that was the last one before it, here the number 8:

```
...
8 CALL_ENDED null
9 ROLLED_BACK null
10 AGENT_COMPLETED scorer
11 AGENT_COMPLETED Loop
12 CALL_ENDED null
```

`checkpoints()` is the list to choose a checkpoint from, as in the example above. It starts from the newest one, so the first checkpoint that matches a condition is the last time that it happened: the last draft also when the story was written by several calls. And it leaves out the discarded steps, so it lists 12, 11, 10, 9, 3, 2 and 1 here: what led to the story that the scope holds now. After rolling back to the number 8 it lists the steps from 4 to 8 again, and no longer the ones from 9 to 12. A discarded step can still be rolled back to with its id, taken from `history()`.

What the call after a rollback does depends on the checkpoint:

- a checkpoint taken in the middle of a call, like the ones of an agent, makes the next call resume that call. What each pattern does then is in the table of the section on [recoverability](#agenticscope-and-agentic-systems-recoverability), and it holds at any depth: a rollback to a checkpoint taken inside the review loop resumes inside it, in the same iteration;
- the `CALL_STARTED` checkpoint of a call holds its inputs and nothing of its agents, so the call starts over from its first agent. Calling the agent then writes the arguments of that call over those inputs, as always, while [resuming the scope](#resuming-from-the-scope) keeps them, or the ones written to the scope since;
- a checkpoint taken when a call ended, or when the scope was created, leaves nothing to resume, so the next call is a new one. This is how the last answer of a conversation is regenerated, as shown below;
- a `SUSPENDED` checkpoint leaves the scope waiting for its pending response again. Once it is completed, the next call goes on with the step after it.

A value written with `writeState` after the rollback is the one that the next agents read, and it is saved with the next checkpoint, or at once by calling `checkpoint(name)`. Two things can overwrite it. The call writes its own arguments to the scope, so an argument of the root agent is changed by passing another value to the call, not by editing the scope, unless the scope is [resumed](#resuming-from-the-scope) instead of calling the agent. And the `beforeCall` function of the root agent, if it has one, runs again, so a key that it writes whatever the scope holds cannot be edited in this way.

A rollback is refused with an `IllegalStateException` while a call of the root agent is running on the scope, which means that an agent cannot roll back the scope it is working on, and with an `IllegalArgumentException` when the store has no checkpoint with that id, because it never existed or was discarded, or when the tools of the agents whose results the checkpoint holds were compensated, as explained below. It waits for the asynchronous agents of the previous call that are still running, so one of those agents cannot ask for it either, and the ones that were running at the checkpoint are invoked again by the next call. An agent must never roll back the scope it is working on: an asynchronous agent that asks for it on the thread it runs on is refused with an `IllegalStateException`, but what it runs on another thread, like a tool executed concurrently by the executor given to `executeToolsConcurrently`, is not recognized as part of it, and the rollback then waits forever for the agent that is waiting for that tool. A rollback and a call that starts at the same time on the same scope are not excluded from each other, as an eviction and a call are not: start the next call once `rollback` has returned. It does not wait for a `TokenStream` that the previous call returned and that is still open: its agent adds the answer to its chat memory when the stream completes, also after the rollback, so consume the stream first.

A rollback does not undo what the discarded steps did outside the `AgenticScope`: the effects of the tools they called stay, and their [compensating actions](#cross-agent-compensation) are not run. What a remote agent remembers on its server, like an A2A agent, is not reached either.

The opposite case needs the same care. The checkpoints of a call that failed stay in the history like the others, and a rollback to one of them resumes that call from there, which is how a call is tried again from its last good step. When the agentic system has `compensateOnError(true)`, though, the compensating actions of the tools that the agents of that call had called were run. A checkpoint taken after those agents still holds their results, and the resumed call would not invoke them again, while what their tools did was undone: a transfer whose withdrawal was compensated would be resumed with the deposit only. So a rollback to such a checkpoint is refused with an `IllegalArgumentException`, and a fork of it too. The `CALL_FAILED` checkpoint tells where the refused ones start: its `compensatedSince()` is the id of the last checkpoint saved before the first of the compensated tools was called, or `null` when no tool was compensated, in which case nothing is refused. It is 0 when the scope had no checkpoint yet, as for a call resumed on a scope that was last saved before its store kept them: all the checkpoints of that call are then refused. When the store cannot save the `CALL_FAILED` checkpoint, for instance because it is not reachable when the call fails, the scope saves it before its history is read or used again and before the next call, which fail as that save does until the store takes it. An application that stops before then leaves no trace of the compensation in the store. `checkpoints()` leaves the refused ones out, so the one that it lists right after the failure is the last good step, whether or not something was compensated:

```java
AgenticScopeCheckpoint lastGoodStep = scope.checkpoints().stream()
        .dropWhile(checkpoint -> checkpoint.event() != AgenticScopeCheckpoint.Event.CALL_FAILED)
        .skip(1) // the failure
        .findFirst().orElseThrow();
scope.rollback(lastGoodStep.id());
```

When nothing of the failed call can be kept, this is the checkpoint of its start: the call starts over, with the inputs it had.

A call that ends with a result is protected in the same way. The tools of its agents are also compensated when a tool fails and the call goes on, because the LLM is sent the error or an error handler recovers. The `CALL_ENDED` checkpoint of such a call has a `compensatedSince()` too, the checkpoints saved between the two are refused, and the scope saves it later in the same way when its store cannot take it. While the call that compensated is still running the scope refuses those checkpoints itself, and `checkpoints()` already leaves them out: a fork asked for by a listener that is told of the result of that call, or of its failure, is refused as it is once the call is over.

A call that is [suspended](#human-in-the-loop) after its tools were compensated is not protected: nothing is saved of that compensation when the call returns to its caller, so its checkpoints are not refused, neither while it is suspended nor after it was resumed.

The rolled back scope is saved, as the `ROLLED_BACK` checkpoint, before any chat memory is written back. If the store fails to save it, or refuses it to an instance that no longer has the latest copy, the rollback throws and nothing has changed: the scope, its copy in the store and the chat memories are the ones of before. If a chat memory cannot be written afterwards, for example because its `ChatMemoryStore` is not reachable, the failure is thrown with the scope already rolled back and saved, and with the chat memories that could not be written still holding the discarded messages, while the others are written: rolling back to the same checkpoint again writes them again.

#### Resuming from the scope

Calling the agentic method again is not the only way to make the agentic system go on after a rollback, and not always a possible one. That call needs all its arguments, which whoever works on the scopes of an agentic system may not have: a page that lists them, or a job that restarts the calls interrupted by a crash. And it writes those arguments to the scope, over what was edited there. The `resume` method of the `AgenticScope` does what that call would do, with the inputs that the scope holds in place of arguments:

```java
scope.rollback(afterTheDraft.id());
scope.writeState("style", "noir");

String reviewed = scope.resume(String.class);
```

The review loop goes on from the draft, as in the previous example, and this time it scores and edits the story as a noir: `style` is an argument of the root agent, and since nothing is written to the scope when it is resumed, the value written by hand is the one that the scorer and the editor read.

`resume` goes on with the call that is in progress on the scope, from where the scope is:

- a scope rolled back to a checkpoint taken in the middle of a call, like the ones of an agent, or [forked](#forking-what-if) from one;
- a scope loaded from its store after its call was [interrupted](#agenticscope-and-agentic-systems-recoverability);
- a [suspended](#human-in-the-loop) scope whose pending response was completed, while one that is still waiting for it suspends again.

A call is in progress from the moment it starts, since it is saved then, with its inputs: one that was interrupted while its first agent was running is resumed too, and so is one that was suspended before its first agent, for instance by its `beforeCall` function. And a scope rolled back to the `CALL_STARTED` checkpoint of a call starts that call over, with the inputs it had or the ones written to the scope since.

A scope with no call in progress has nothing to go on from, and `resume` refuses it with an `IllegalStateException`: one whose last call ended, with a result or with a failure, and one rolled back to where no call had started, like the `CALL_ENDED` and `CREATED` checkpoints. Another call is started by calling the agent, never by resuming. So whoever resumes the scopes of an agentic system does not run again the calls that completed, with their costs and the effects of their tools, and `hasCallInProgress()` tells which scopes to resume. This is all that a job recovering the calls interrupted by a crash needs, given the store of the agentic system:

```java
for (AgenticScopeKey key : store.getAllKeys()) {
    // a store can hold the scopes of several agentic systems: the key names the type of the root agent of each
    if (key.agentId().equals(StyledWriter.class.getName())) {
        AgenticScope scope = styledWriter.getAgenticScope(key.memoryId());
        if (scope.hasCallInProgress()) {
            try {
                scope.resume(String.class);
            } catch (AgenticSystemSuspendedException e) {
                // it waits for the answer of a human: resume it once the answer is there
            }
        }
    }
}
```

A scope waiting for the answer of a human has a call in progress too: resuming it before the answer suspends it again, without asking the question again. And so has a scope whose call is still running, which cannot be resumed: such a job is for an application that starts, before it takes other calls.

The argument of `resume` is the type of its result: the type that the agentic method of the root agent returns, or a supertype of it, like `Object.class` for a caller that does not know it. It is checked before anything runs, so another type is refused with an `IllegalArgumentException` instead of failing once the agents have run. `resume` returns the result alone also when the agentic method returns a `ResultWithAgenticScope`, whose result type is then the one to ask for, and it throws an `AgenticSystemSuspendedException` when the agentic system suspends. A streaming agentic system returns its `TokenStream`. An untyped agentic system declares no type for its result, which is cast once it has run, and so is the one of a method that returns `Object`: a wrong type then fails with a `ClassCastException`, after the agents have run. For a method that returns nothing the result is `null`.

Everything else is as for a call, with what follows from having no arguments:

- the `beforeCall` function of the root agent runs, so an edit survives it only when the function leaves that key alone, or initializes it with `writeStateIfAbsent`;
- the listeners of the root agent are given, as its inputs, what the scope holds under the names of its arguments, and the state of the scope for an untyped agentic system, whose arguments are not told from the rest;
- an agent that needs a value that the scope does not hold fails, or is skipped if it is optional, as when the caller passes no value for it;
- the `InvocationParameters` of a call stay with the scope that the call was made on, in memory, and are not saved with it. So a scope resumed in the JVM where its agentic system was called gives its agents the ones of its last call that had some, also after a rollback. A fork, and a scope loaded from its store, have none, and their agents are given empty ones, unless the scope is given some before it is resumed, with `scope.writeExecutionContext(InvocationParameters.class, parameters)`;
- an asynchronous agent that was lost and is [invoked again](#agenticscope-and-agentic-systems-recoverability) gets the arguments it had the first time, and not the values edited since;
- the agentic system runs directly, and not through the object that the root agent is called on: what intercepts the calls of that object, like a proxy that checks permissions or opens a transaction, does not see it. Put such checks around the call of `resume`.

A call in progress is resumed whatever the store of its agentic system, and also when it has none, as long as its scope has a memory id. `resume` is also refused with an `IllegalStateException` while a call of the root agent is running on the scope, so an agent, a tool or a listener cannot resume the scope it is working on, and for a scope that was evicted or that belongs to no agentic system, like one read from its JSON by hand. Of the resumes that start at the same time on the same scope, as on a double click, only the first one runs: the others are refused in the same way. A resume and a call that start at the same time are not excluded from each other: start one once the other has returned.

Like a call, `resume` first waits for the asynchronous agents of the previous call that are still running, so one of those agents must not ask for it, as for a [rollback](#checkpoints-rollback-and-fork): on the thread it runs on it is refused with an `IllegalStateException`, but a tool executed concurrently on another thread is not recognized as part of the agent, and waits forever. It does not wait for a `TokenStream` that the previous call returned and that is still open, so consume the stream first.

#### Chat memories

A rollback that left the chat memories of the agents as they are would resume from a past state with agents that remember the discarded steps. So an `AgenticScope` with a history also records the chat memory of each AI agent, when an invocation of that agent completes, and the one of the planner agent of a [supervisor](#pure-agentic-ai), each time it decided what to do next. These messages are saved with each checkpoint, so a store keeps a copy of every conversation for as long as it keeps the checkpoints, also after the `ChatMemoryStore` of an agent deleted it. A rollback writes them back: the chat memory of each agent gets the messages it had at the checkpoint, through its own `ChatMemory`, so also in its `ChatMemoryStore` when it has one, and the chat memory of an agent that had none at the checkpoint is cleared and evicted, also when only its `ChatMemoryStore` still holds it, as after a restart.

Agents given the same `ChatMemoryStore` have one conversation there, under the memory id of the scope, which a rollback makes the one that was recorded last.

This makes it possible to regenerate the last answer of a conversation. With the `ExpertRouterAgentWithMemory` of the section on [memory](#memory-and-context-engineering), whose experts have a chat memory each, built on an `InMemoryAgenticScopeStore`:

```java
expertRouterAgent.ask("Mario", "I broke my leg, what should I do?");
expertRouterAgent.ask("Mario", "Should I sue my neighbor who caused this damage?");

// back to the end of the previous turn: the last one never happened
AgenticScope scope = expertRouterAgent.getAgenticScope("Mario");
AgenticScopeCheckpoint endOfThePreviousTurn = scope.checkpoints().stream()
        .filter(checkpoint -> checkpoint.event() == AgenticScopeCheckpoint.Event.CALL_ENDED)
        .skip(1) // the end of the last turn
        .findFirst().orElseThrow();
scope.rollback(endOfThePreviousTurn.id());

String answer = expertRouterAgent.ask("Mario", "How long does it usually take for the bone to heal?");
```

The request that the medical expert sends to its model for the last question contains the first exchange and nothing of the second one, and the legal expert has no chat memory for Mario anymore. The same works for a supervisor, whose planner agent decides from the conversation as it was at the end of the first turn.

Not every chat memory follows a rollback:

- a chat memory is bound to an `AgenticScope` when its agent is given the memory id of the scope and has a `chatMemoryProvider`. A typed agent is given it through the `@MemoryId` parameter of its method, and an [untyped agent](#memory-id-of-an-untyped-agent) with its input. A typed agent without that parameter, or any agent configured with a single `chatMemory`, uses one chat memory for all the scopes. That chat memory is not recorded, and keeps the messages of the discarded steps. A warning naming the agent is logged the first time a scope of its agentic system is rolled back or forked;
- the chat memories are recorded only when the store keeps checkpoints, so what an agentic system with another store saves does not change. When a scope created with such a store is then kept by one with checkpoints, nothing tells which conversations it had before: a rollback leaves a chat memory without a record as it is, with a warning;
- a store can refuse them, by returning `false` from `recordsChatMemories()`, for instance because of the rules on personal data of an application. This is what an `InMemoryAgenticScopeStore` built with `InMemoryAgenticScopeStore.builder().recordsChatMemories(false).build()` does. A rollback then leaves all the chat memories as they are, and the agents of a fork start without a conversation. The planning conversation of a [supervisor](#pure-agentic-ai) is not saved either, so one that uses its default chat memory goes on without it when it is resumed after a restart. The state, the agent invocations and the context of the scope are saved anyway, and they hold what the agents were given and what they answered;
- a chat memory is recorded under the id of its agent, which tells the position of the agent in its agentic system. Adding an agent, or a workflow containing it, to a second agentic system changes its id in the first one too, and the checkpoints taken before that have no chat memory for the new id: a rollback to one of them clears the chat memory of that agent, and a call resumed from it starts again a workflow that was interrupted in the middle. So build separate instances of the agents for each agentic system whose store keeps checkpoints;
- an agent streaming its answer has its chat memory recorded when the stream completes. If the call has returned by then, the scope is saved again, as an `ASYNC_COMPLETED` checkpoint;
- when a call fails in the middle of an invocation of an agent, what is recorded for that agent is its chat memory after its last invocation that completed;
- a conversation that a `ChatMemoryStore` already held under the memory id when the scope was created is not in its first checkpoint, so a rollback to the `CREATED` one deletes it. It is what `evictAgenticScope` leaves there: use [`deleteAgenticScope`](#agenticscope-registry-and-persistence) when the memory id is going to be used again for something else.

#### Going back to a decision

Since a suspension is a checkpoint, a decision taken by a human can be taken again. The following workflow implements the `OrderWorkflow` interface of the section on [recoverability](#agenticscope-and-agentic-systems-recoverability). An order is assessed by an agent, `assessor`, waits for the decision of a manager, and is then confirmed by the `fulfilment` agent or rejected by the `rejection` agent:

```java
HumanInTheLoop manager = AgenticServices.humanInTheLoopBuilder()
        .description("Asks a manager whether the order is approved")
        .outputKey("decision")
        .responseProvider(scope -> new SuspendedResponse<>("decision-of-the-manager"))
        .build();

UntypedAgent outcome = AgenticServices.conditionalBuilder()
        .subAgents(scope -> "approved".equals(scope.readState("decision")), fulfilment)
        .subAgents(scope -> !"approved".equals(scope.readState("decision")), rejection)
        .build();

OrderWorkflow orders = AgenticServices.sequenceBuilder(OrderWorkflow.class)
        .subAgents(assessor, manager, outcome)
        .outputKey("letter")
        .agenticScopeStore(new InMemoryAgenticScopeStore())
        .build();
```

The first call suspends the workflow. The manager approves the order and the next call returns the confirmation for the customer:

```java
String order = "200 office chairs, delivered by Friday";
try {
    orders.processOrder("order-42", order);
} catch (AgenticSystemSuspendedException e) {
    // waiting for the manager
}

AgenticScope scope = orders.getAgenticScope("order-42");
scope.completePendingResponse("approved");
String confirmationLetter = orders.processOrder("order-42", order);
```

When the approval is overruled, the scope is rolled back to the checkpoint of its suspension, where it is waiting for the decision again:

```java
AgenticScopeCheckpoint suspension = scope.checkpoints().stream()
        .filter(checkpoint -> checkpoint.event() == AgenticScopeCheckpoint.Event.SUSPENDED)
        .findFirst().orElseThrow();
scope.rollback(suspension.id());

scope.pendingResponseIds();                  // → ["decision-of-the-manager"]
scope.completePendingResponse("rejected");
String rejectionLetter = orders.processOrder("order-42", order);
```

The assessment, made before the suspension, is not made again, and `history()` shows both decisions, the first one before the `ROLLED_BACK` checkpoint, while `checkpoints()` shows the second one only.

#### Named checkpoints

`checkpoint(name)` saves the scope at once and keeps that copy as a `NAMED` checkpoint, which it returns. Between two calls it is the way to save an edit, or to mark a point to come back to:

```java
scope.writeState("story", editedStory);
AgenticScopeCheckpoint edited = scope.checkpoint("edited by hand");
```

It can also be called by an agent while it runs. That agent had not completed at that point, so a rollback to that checkpoint runs it again. Two checkpoints can have the same name, since their ids tell them apart, and a `null` or blank name is refused with an `IllegalArgumentException`. The `InMemoryAgenticScopeStore` discards the named checkpoints last.

#### Forking: what if

A fork answers the question of what would have happened with other inputs, without losing what did happen. It creates a new `AgenticScope` with the content of a checkpoint, registered under the memory id it is given, so that a call with that memory id goes on from the checkpoint, and so does the fork when it is [resumed](#resuming-from-the-scope). In the following example a story is written and edited as a comedy, then three forks of the checkpoint taken after the draft are edited in three other styles, at the same time. The draft is written once:

```java
String comedy = styledWriter.writeStoryWithStyle("comedy", "a family bakery that opens an online shop", "comedy");

AgenticScope origin = styledWriter.getAgenticScope("comedy");
AgenticScopeCheckpoint afterTheDraft = origin.checkpoints().stream()
        .filter(checkpoint -> "writer".equals(checkpoint.agentName()))
        .findFirst().orElseThrow();

List<CompletableFuture<String>> stories = Stream.of("formal", "casual", "poetic")
        .map(style -> CompletableFuture.supplyAsync(() -> {
            AgenticScope fork = origin.fork(afterTheDraft.id(), style);
            fork.writeState("style", style);
            return fork.resume(String.class);
        }))
        .toList();

List<String> otherStyles = stories.stream().map(CompletableFuture::join).toList();
```

A fork has:

- the state, the agent invocations and the context of the checkpoint, where the memory id that the call had written is replaced by the new one;
- the chat memories recorded in the checkpoint, written under the new memory id, so that the fork and its origin have separate conversations from there on;
- a history of its own, which starts with a `FORKED` checkpoint whose `source` names the origin and the checkpoint. It can be rolled back and forked like any other scope;
- its own pending responses: completing the one of a fork of a suspended scope leaves the origin suspended.

The origin is not touched, and nothing is added to its history. It can even have a call running, since the fork reads the checkpoint from the store. Evicting it later leaves its forks. The asynchronous agents that were running at the checkpoint are invoked again by the first call on the fork, with the new memory id where their arguments held the one of the origin. The fork is refused with an `IllegalArgumentException` when the agentic system already has a scope with the new memory id, in memory or in its store, when the checkpoint does not exist, or when a rollback to it would be refused because of [compensated tools](#rolling-back-time-travel). The new memory id must not be in use in the chat memory stores of the agents either, where nothing checks it: the messages found there, for instance the ones that `evictAgenticScope` left of an earlier scope, are replaced with the ones of the checkpoint, or deleted. A fork that fails does not exist. It is saved before its chat memories are written, so a fork that the store cannot save leaves no chat memory under the new memory id. And when one of its chat memories cannot be written, the fork is taken out of the store again and the chat memories already written for it are cleared, as far as they can still be reached, before the failure is thrown. For the same reason another instance of the application, or another thread, that calls the agentic system with the new memory id before `fork` has returned can find the scope without its chat memories: start using a fork once `fork` has returned it.

As for a rollback, what is outside the `AgenticScope` is not copied, so a fork shares it with its origin: the effects of the tools, a chat memory used by all the scopes, and the state of a remote agent, so that a fork of a scope waiting for an A2A task answers the same remote task as its origin.

#### Listening to rollbacks and forks

An `AgentListener` is told of a rollback through its `afterAgenticScopeRolledBack` method, which receives the scope, with the content it now has, and the `ROLLED_BACK` checkpoint that records it. It is told once the scope is saved and before the chat memories are written back, so also of a rollback that then fails because one of them cannot be written. A fork is a new scope, so it is notified with `afterAgenticScopeCreated`:

```java
StyledWriter styledWriter = AgenticServices.sequenceBuilder(StyledWriter.class)
        .subAgents(writer, review)
        .outputKey("story")
        .agenticScopeStore(new InMemoryAgenticScopeStore())
        .listener(new AgentListener() {
            @Override
            public void afterAgenticScopeRolledBack(AgenticScope agenticScope, AgenticScopeCheckpoint checkpoint) {
                System.out.println("The scope " + agenticScope.memoryId()
                        + " was rolled back to its checkpoint " + checkpoint.source().checkpointId());
            }
        })
        .build();
```

An `AgentMonitor` records the call that follows a rollback as a new execution, as explained in the [monitoring](#monitoring) section.

## Agents Registry

The `langchain4j-agentic` module provides an SPI (Service Provider Interface) for an `AgentsRegistry`, allowing external providers to register agents that can be discovered by name and wired into any agentic pattern. This is especially useful for integrating agents provided by external systems, such as remote A2A protocol agents, into locally defined agentic workflows.

The `AgentsRegistry` interface defines two methods for discovering agents:

```java
public interface AgentsRegistry {

    Map<String, AgentInstance> allAgents();

    AgentInstance getAgent(String name);

    static AgentsRegistry get() { ... }
}
```

- `allAgents()` returns a map of all registered agents keyed by their name.
- `getAgent(String name)` returns the agent with the given name, throwing a `RuntimeException` if not found.

The static `get()` method uses Java's `ServiceLoader` to discover registry implementations. Multiple providers are supported and automatically merged into a single composite registry; duplicate agent names across providers cause an exception at discovery time. If no provider is found, an empty registry is returned that throws on any lookup.

To provide a registry implementation, create a class that implements the `AgentsRegistry` interface and register it via the standard Java SPI mechanism by creating a file `META-INF/services/dev.langchain4j.agentic.planner.AgentsRegistry` containing the fully qualified name of your implementation class.

```java
public class MyAgentsRegistry implements AgentsRegistry {

    private final Map<String, AgentInstance> agents;

    public MyAgentsRegistry() {
        AgentInstance audienceEditor = (AgentInstance) AgenticServices
                .agentBuilder(AudienceEditor.class)
                .chatModel(myModel())
                .outputKey("story")
                .build();

        AgentInstance styleEditor = (AgentInstance) AgenticServices
                .agentBuilder(StyleEditor.class)
                .chatModel(myModel())
                .outputKey("story")
                .build();

        this.agents = Map.of(
                "audienceEditor", audienceEditor,
                "styleEditor", styleEditor);
    }

    @Override
    public Map<String, AgentInstance> allAgents() {
        return agents;
    }

    @Override
    public AgentInstance getAgent(String name) {
        AgentInstance agent = agents.get(name);
        if (agent == null) {
            throw new RuntimeException("No agent found with name: " + name);
        }
        return agent;
    }
}
```

The agents returned by the registry are standard `AgentInstance` objects, typically built using `AgenticServices.agentBuilder()`, so they are ready to be used as subagents in any agentic pattern.

Once a registry is available via SPI, agents can be loaded and mixed with locally defined agents in any agentic pattern:

```java
AgentsRegistry registry = AgentsRegistry.get();

CreativeWriter creativeWriter = AgenticServices
        .agentBuilder(CreativeWriter.class)
        .chatModel(BASE_MODEL)
        .outputKey("story")
        .build();

AgentInstance audienceEditor = registry.getAgent("audienceEditor");
AgentInstance styleEditor = registry.getAgent("styleEditor");

UntypedAgent novelCreator = AgenticServices.sequenceBuilder()
        .subAgents(creativeWriter, audienceEditor, styleEditor)
        .outputKey("story")
        .build();

String story = (String) novelCreator.invoke(Map.of(
        "topic", "a family bakery that opens an online shop",
        "style", "humorous",
        "audience", "young adults"));
```

Here the `CreativeWriter` is built locally while the `AudienceEditor` and `StyleEditor` are loaded from the registry by name and used as subagents alongside locally defined ones.

The `@RegistryAgent` annotation allows loading agents from the registry in the declarative API. To use it, define a simple interface with a method annotated with `@RegistryAgent`, specifying the name of the agent in the registry:

```java
public interface AudienceEditorFromRegistry {
    @RegistryAgent("audienceEditor")
    String editStory(@V("story") String story, @V("audience") String audience);
}

public interface StyleEditorFromRegistry {
    @RegistryAgent("styleEditor")
    String editStory(@V("story") String story, @V("style") String style);
}
```

These interfaces can then be used as subagents in a fully declarative agentic system definition:

```java
public interface DeclarativeStoryCreator {

    @SequenceAgent(outputKey = "story",
            subAgents = {CreativeWriter.class, AudienceEditorFromRegistry.class, StyleEditorFromRegistry.class})
    String write(@V("topic") String topic, @V("style") String style, @V("audience") String audience);

    @ChatModelSupplier
    static ChatModel chatModel() {
        return BASE_MODEL;
    }
}
```

and instantiated as usual with `AgenticServices.createAgenticSystem()`:

```java
DeclarativeStoryCreator storyCreator = AgenticServices.createAgenticSystem(DeclarativeStoryCreator.class);

String story = storyCreator.write("a family bakery that opens an online shop", "humorous", "young adults");
```

When the declarative system encounters a `@RegistryAgent` annotation, it automatically loads the corresponding agent from the registry by name and wires it into the agentic system. This allows mixing locally defined agents (like `CreativeWriter` with its `@ChatModelSupplier`) and registry-provided agents in the same declarative workflow.

## A2A Integration

The additional `langchain4j-agentic-a2a` module provides a seamless integration with the [A2A](https://a2aprotocol.ai/) protocol, allowing to build agentic systems that can use remote A2A server agents and eventually mixing them with other locally defined agents.

For instance if the `CreativeWriter` agent used in the first example was defined on a remote A2A server, it is possible to create an `A2ACreativeWriter` agent that can be used in the same way as a local agent, but invoking the remote one.

```java
UntypedAgent creativeWriter = AgenticServices
        .a2aBuilder(A2A_SERVER_URL)
        .inputKeys("topic")
        .outputKey("story")
        .build();
```

The description of the agent capabilities is automatically retrieved from the agent card provided by the A2A server, which is fetched the first time it is needed and not when the agent is built, as explained in the [agent card resolution](#agent-card-resolution) section. This card however doesn't provide a name for the input arguments, so it is necessary to specify them explicitly using the `inputKeys` method.

Alternatively, it is possible to define a local interface for the A2A agent like:

```java
public interface A2ACreativeWriter {

    @Agent
    String generateStory(@V("topic") String topic);
}
```

so that it can be used in a more type-safe way, and the input names are automatically derived from method arguments.

```java
A2ACreativeWriter creativeWriter = AgenticServices
        .a2aBuilder(A2A_SERVER_URL, A2ACreativeWriter.class)
        .outputKey("story")
        .build();
```

This agent can then be used in the same way as a local agent, and mixed with them, when defining a workflow or using it as a subagent for a supervisor.

The remote A2A agent must return a [Task](https://a2a-protocol.org/latest/specification/#61-task-object) type.

### Agent card resolution

Building an A2A client agent, or an agentic system containing one, never contacts the A2A server: the agent card is fetched lazily, the first time it is needed, which is normally the first invocation of the agent. In this way a remote agent that is down or slow when the agentic system is built only affects the invocations that actually reach it, so for instance an A2A agent skipped by its [activation condition](#activation-conditions) never requires its server to be up. The only checks done at build time are on the server URL, which must be an absolute `http` or `https` URL, and on the tenant, so a malformed one fails with an `AgenticSystemConfigurationException` when the agent is built.

This has a few consequences for what is known about the agent before its first invocation.

- **Name**: the name of an A2A agent is always known locally, without the card. It is the one set through the `name` attribute of the `@A2AClientAgent` annotation or the `name` method of the builder. When it isn't set, a typed agent takes the name of the `@Agent` annotation of its agent method or, when that is not set either, the name of the method itself, like any other agent, while an untyped one created with `a2aBuilder(A2A_SERVER_URL)` gets a placeholder derived from the host, port and path of the server URL, like `a2a-remote-host-8080` for `http://remote-host:8080`. Setting a meaningful name is recommended for untyped agents, especially when they are used by a supervisor, whose model sees the name of every subagent. The agent id is derived from the name: it is used in the reports of the `AgentMonitor`, in the list of agents sent to a supervisor and in the `ErrorContext` received by the error handler, and it never changes, not even after the card has been fetched.
- **Description**: when the description is set neither through the `description` (or `value`) attribute of the `@A2AClientAgent` or `@Agent` annotation nor through the `description` method of the builder, it is read from the agent card, which is fetched the first time it is requested. The agentic patterns that rely on the descriptions of their subagents, like the supervisor, read them when they are invoked, so in that case the first invocation of the supervisor fetches the card. When the card cannot be fetched, the supervisor leaves the agent out of the subagents offered to its model for that invocation, with a warning, and tries again at the next one, while the HTML reports of the `HtmlReportGenerator` show the description of the agent as unavailable instead of failing. Setting the description explicitly avoids all this, and also keeps text controlled by the remote server out of the prompt of the supervisor.
- **Tenant**: an explicitly configured tenant is sent with every message, while the [auto-detection from the agent card](#auto-detection-from-the-agent-card-url) is performed when the first message is sent.
- **Client customization**: the a2a-java `Client` is created from the card, so the [client customizer](#customizing-the-a2a-client) runs on the first invocation and not when the agent is built. The parameters of the `@A2AClientCustomizer` method provided by a `SupplierParameterResolver` are however resolved when the agent is built, like those of the other supplier methods, so a value resolved per request, like a token, is the one of the thread building the agent and not the one of the first caller.

The first invocation of the agent pays the latency of the card fetch. Calling the `agentCard()` method of the `A2AClientInstance` interface, implemented by every A2A client agent, fetches the card immediately, which can be used to warm up the agent or to fail fast, before its first invocation, when the card cannot be fetched:

```java
AgentCard agentCard = ((A2AClientInstance) creativeWriter).agentCard();
```

The card is fetched on a thread of the [LangChain4j executor](./non-blocking.md#controlling-the-executor-and-propagating-context), within a timeout of 30 seconds by default, since the HTTP client that the a2a-java SDK uses for it has none. This timeout only limits the fetch of the card, not the messages sent to the agent. The `resolutionTimeout` method of the builder, or the `resolutionTimeoutSeconds` attribute of the `@A2AClientAgent` annotation, changes it, and a value of zero removes the limit, in which case the card is fetched on the thread of the invocation that first needs it:

```java
UntypedAgent creativeWriter = AgenticServices
        .a2aBuilder(A2A_SERVER_URL)
        .inputKeys("topic")
        .outputKey("story")
        .resolutionTimeout(Duration.ofSeconds(5))
        .build();
```

When the card is not fetched within that time the fetch is interrupted, and the invocation fails as described below, with a `java.util.concurrent.TimeoutException` as cause. The invocations reaching the agent while its card is being fetched wait on that same fetch instead of making their own, so none of them waits longer than the timeout, and when the fetch fails they all fail, instead of trying again one after the other. A fetch that does not react to its interruption keeps running, and the card cannot be fetched a second time meanwhile: until it ends, the invocations fail at once, with a message saying that the previous fetch is still running after its timeout, and a card that it returns in the end is kept. A warning is logged when the timeout elapses and when such a late card is kept.

When the card cannot be fetched the invocation fails with an `A2AAgentCardException`, carrying the name of the agent and the URL of the server, with the original error as cause. It extends `AgentUnavailableException`, the type common to every unavailable remote agent, A2A or MCP, which carries the name of the agent. The failure is not cached: the next invocation fetches the card again, so a remote agent that becomes available later works without rebuilding the agentic system. Being thrown during the invocation of the agent, this exception also reaches the [error handler](#error-handling) of the agentic system, in the cause chain of the `AgentInvocationException` it receives, which makes it possible for instance to skip an optional remote agent, here recognized by its own type, or by `AgentUnavailableException` to treat an unavailable MCP agent in the same way:

```java
UntypedAgent pipeline = AgenticServices.sequenceBuilder()
        .subAgents(analyzer, remoteFixer)
        .outputKey("fix")
        .errorHandler(errorContext -> {
            for (Throwable cause = errorContext.exception(); cause != null; cause = cause.getCause()) {
                if (cause instanceof A2AAgentCardException) {
                    return ErrorRecoveryResult.result("no fix available, the remote fixer is unreachable");
                }
            }
            return ErrorRecoveryResult.throwException();
        })
        .build();
```

### Multi-turn conversations with A2A servers

The A2A protocol supports multi-turn conversations through `contextId` and `taskId` fields on the message envelope. A `contextId` groups related tasks into a conversation, while a `taskId` references a specific task within that conversation. When omitted, the A2A server generates new values; when a `taskId` is provided, the server continues that existing task instead of creating a new one.

To pass these fields on the outgoing message envelope, annotate method parameters with `@A2AContextId` and `@A2ATaskId`. These parameters are **not** sent as message content — they are set on the message envelope instead.

```java
public interface ChatAgent {

    @A2AClientAgent(a2aServerUrl = "http://localhost:8080", outputKey = "response")
    String chat(@V("question") String question,
                @A2AContextId @V("contextId") String contextId,
                @A2ATaskId @V("taskId") String taskId);
}
```

When `null` is passed for `contextId` or `taskId`, the field is omitted from the envelope and the server creates new values.

When the `@A2AContextId` parameter also has a recognizable name, possibly configured through the `@V` annotation, the server-assigned value from the response is automatically written back to the `AgenticScope` under that name. This enables multi-turn flows, where the first call captures the context and subsequent calls continue the same conversation: the server keeps the context and creates a new task in it for every invocation.

The `taskId` follows a different rule: it is written back to the `AgenticScope` only when the remote task is still open at the moment the invocation returns, and the scope entry is cleared otherwise. An invocation normally returns once its task has reached a terminal state, and the A2A server rejects any further message sent to such a task, so in the common case nothing is propagated and the next invocation starts a fresh task. The one exception is a [streaming client listener](#streaming-a2a-client-listener) that stops consuming the stream early: the remote task keeps running, and its identifier is kept in the scope so that it can still be polled, canceled or continued.

Outside of that case the `taskId` is taken from the invocation arguments: pass `null` (or omit the parameter) to let the server create a new task, or pass the identifier of an existing task to continue it.

If the method returns `ResultWithAgenticScope`, the context is accessible directly:

```java
public interface ChatAgent {

    @A2AClientAgent(a2aServerUrl = "http://localhost:8080", outputKey = "response")
    ResultWithAgenticScope<String> chat(
            @V("question") String question,
            @A2AContextId @V("contextId") String contextId,
            @A2ATaskId @V("taskId") String taskId);
}

// First turn — server generates contextId and taskId
ResultWithAgenticScope<String> first = chatAgent.chat("hello", null, null);
String contextId = (String) first.agenticScope().readState("contextId");

// Second turn — reuse the server-generated context to continue the conversation,
// while letting the server create a new task for this invocation
ResultWithAgenticScope<String> second = chatAgent.chat("follow-up", contextId, null);
```

In this way, when an A2A agent is used in an agentic system, the `contextId` is automatically propagated through the shared `AgenticScope`. This means a sequence of two A2A calls to the same server will naturally form a multi-turn conversation:

```java
public interface EchoSubAgent {

    @A2AClientAgent(a2aServerUrl = "http://localhost:8080", outputKey = "response")
    String echo(@V("question") String question,
                @A2AContextId @V("contextId") String contextId,
                @A2ATaskId @V("taskId") String taskId);
}

public interface MultiTurnWorkflow extends AgenticScopeAccess {

    @Agent
    ResultWithAgenticScope<String> converse(@V("question") String question);
}

EchoSubAgent firstTurn = AgenticServices
        .a2aBuilder("http://localhost:8080", EchoSubAgent.class)
        .outputKey("firstResponse").build();
EchoSubAgent secondTurn = AgenticServices
        .a2aBuilder("http://localhost:8080", EchoSubAgent.class)
        .outputKey("secondResponse").build();

MultiTurnWorkflow workflow = AgenticServices.sequenceBuilder(MultiTurnWorkflow.class)
        .subAgents(firstTurn, secondTurn)
        .outputKey("secondResponse").build();

ResultWithAgenticScope<String> result = workflow.converse("hello");
```

In this sequence, the first agent sends a message with no `contextId`/`taskId` (they are `null` in the scope). The server creates a new context and a new task, and then the `contextId` is written to the scope. When the second agent runs, it reads the now-populated `contextId` from the scope and sends it on the message envelope, so the conversation continues. As the task completed by the first agent cannot accept further messages, the `taskId` is left unset in the scope, and the server creates a new task in the same context.

### Multi-tenant A2A agents

In a multi-tenant A2A deployment, messages must be scoped to a specific tenant so the server can apply the correct routing, isolation, and policies. The `langchain4j-agentic-a2a` module supports three ways to configure the tenant, depending on whether it is fixed, dynamic, or derived automatically from the server URL.

#### Auto-detection from the agent card URL

When no tenant is configured, the client automatically extracts it from the agent card URL. A multi-tenant A2A server typically follows the convention `/.well-known/{tenant}/agent-card.json`. If the agent card URL matches this pattern, the extracted tenant is silently applied to every outgoing message — no configuration is needed. Since the card is fetched lazily, the detection happens when the first message is sent.

#### Static tenant via the `@A2AClientAgent` annotation

When the tenant is known at build time and is the same for every call, set the `tenant` attribute directly on the `@A2AClientAgent` annotation:

```java
public interface MyA2AAgent {

    @A2AClientAgent(a2aServerUrl = "http://localhost:8080", tenant = "acme", outputKey = "response")
    String chat(@V("question") String question);
}
```

The tenant is set on `MessageSendParams` for every message sent by this agent — no method parameter is needed. It is **not** included as a `TextPart` in the message content. Setting `tenant` in the annotation takes precedence over auto-detection from the agent card URL.

When building programmatically, pass the tenant as the second argument to `a2aBuilder`:

```java
UntypedAgent agent = AgenticServices
        .a2aBuilder("http://localhost:8080", "acme")
        .inputKeys("question")
        .outputKey("response")
        .build();

// Or with a typed interface:
MyA2AAgent agent = AgenticServices
        .a2aBuilder("http://localhost:8080", "acme", MyA2AAgent.class)
        .outputKey("response")
        .build();
```

#### Dynamic tenant via `@A2ATenantId`

When the tenant varies per call, annotate a method parameter with `@A2ATenantId`. The parameter value is set as the `tenant` field on the outgoing `MessageSendParams` — it is **not** included as a `TextPart` in the message content.

```java
public interface MyA2AAgent {

    @A2AClientAgent(a2aServerUrl = "http://localhost:8080", outputKey = "response")
    String chat(@V("question") String question,
                @A2AContextId String contextId,
                @A2ATenantId String tenant);
}
```

When `null` or an empty string is passed for `tenant`, the field is omitted from `MessageSendParams` and the server applies its default tenant resolution.

`@A2ATenantId` can be combined with `@A2AContextId` and `@A2ATaskId` freely:

```java
public interface MultiTenantChatAgent {

    @A2AClientAgent(a2aServerUrl = "http://localhost:8080", outputKey = "response")
    String chat(@V("question") String question,
                @A2AContextId @V("contextId") String contextId,
                @A2ATaskId   @V("taskId")    String taskId,
                @A2ATenantId                 String tenant);
}
```

Unlike `@A2AContextId` and `@A2ATaskId`, the tenant value is never written back to the `AgenticScope` — the caller is responsible for supplying it on every invocation.

#### Summary: tenant resolution order

| Approach | When to use |
|---|---|
| Auto-detection from agent card URL | Server URL follows `/.well-known/{tenant}/agent-card.json` and tenant is constant |
| `tenant` on `@A2AClientAgent` (or `a2aBuilder(url, tenant, ...)`) | Tenant is fixed and known at build time |
| `@A2ATenantId` method parameter | Tenant varies per call |

### Human-in-the-loop A2A agents

An A2A server can pause a task in the `input-required` or `auth-required` state. When this happens inside an agentic system, the A2A client stores a `SuspendedResponse` in the `AgenticScope`, checkpoints the workflow, and releases the calling thread. The interruption contains the task and context IDs required to continue the same remote task.

The caller can publish those details to an external system, such as a Kafka topic:

```java
try {
    workflow.invoke("request-123", "Book the trip");
} catch (AgenticSystemSuspendedException e) {
    AgenticScope scope = e.scope();
    String responseId = scope.pendingResponseIds().iterator().next();
    A2ATaskInterruptedException interruption = A2ATaskInterruptedException.from(scope, responseId);

    inputRequests.publish(new InputRequest(
            scope.memoryId(), responseId, interruption.taskId(),
            interruption.contextId(), interruption.reason()));
}
```

When the human response arrives later, complete the pending response and invoke the workflow again. The planner resumes from its checkpoint, and the A2A client sends the response with the stored `contextId` and `taskId` instead of starting a new task:

```java
void onInputResponse(InputResponse response) {
    AgenticScope scope = workflow.getAgenticScope(response.memoryId());
    scope.completePendingResponse(response.responseId(), response.text());
    workflow.invoke(response.memoryId(), "Book the trip");
}
```

`completePendingResponse(...)` records the human's answer in the suspended scope, but does not restart the workflow by itself. The following call is to the same `workflow.invoke(...)` method used for the original request, with the same memory ID and original arguments. The memory ID restores the saved planner checkpoint; when execution reaches the A2A client, it sends the completed response with the stored `contextId` and `taskId`, continuing the existing remote task.

If an A2A client is invoked outside an agentic system, there is no scope to suspend. In that case it throws `A2ATaskInterruptedException` directly so the caller can handle the interruption manually.

### Customizing the A2A client

By default, A2A agents use a JSONRPC transport with a default configuration. The `clientCustomizer` method exposes the underlying a2a-java SDK `ClientBuilder`, allowing you to configure a different transport, set a custom HTTP client, add interceptors, or change any other client setting. The customizer is applied when the `Client` is created, which happens on the first invocation of the agent, once its agent card is available, and not when the agent is built.

When building an A2A agent programmatically, pass a `Consumer<ClientBuilder>` to `clientCustomizer`:

```java
UntypedAgent creativeWriter = AgenticServices
        .a2aBuilder(A2A_SERVER_URL)
        .clientCustomizer((ClientBuilder cb) ->
                cb.withTransport(JSONRPCTransport.class, new JSONRPCTransportConfigBuilder()))
        .inputKeys("topic")
        .outputKey("story")
        .build();
```

When a customizer is provided, it replaces the default transport setup entirely, giving full control over how the `Client` is constructed.

For declarative agents, annotate a static method with `@A2AClientCustomizer`. The method must take a `ClientBuilder` parameter and return `void`. Any other parameter must be provided by a `SupplierParameterResolver`: it is resolved when the agent is built, while the method itself runs when the client is created, on the first invocation of the agent.

```java
public interface DeclarativeA2AWithCustomizer {

    @A2AClientAgent(a2aServerUrl = "http://localhost:8080", outputKey = "story")
    String generateStory(@V("topic") String topic);

    @A2AClientCustomizer
    static void customizer(ClientBuilder cb) {
        cb.withTransport(JSONRPCTransport.class, new JSONRPCTransportConfigBuilder());
    }
}
```

### Authenticating agent card discovery

If the remote agent protects its Agent Card endpoint, use `agentCardHeaders` to supply discovery request headers:

```java
UntypedAgent creativeWriter = AgenticServices.a2aBuilder(A2A_SERVER_URL)
        .agentCardHeaders(() -> Map.of("Authorization", "Bearer " + tokenProvider.currentToken()))
        .inputKeys("topic")
        .outputKey("story")
        .build();
```

For declarative agents, annotate a static method returning `Map<String, String>` with `@A2AAgentCardHeaders`:

```java
public interface ProtectedA2AAgent {

    @A2AClientAgent(a2aServerUrl = "http://localhost:8080", outputKey = "story")
    String generateStory(@V("topic") String topic);

    @A2AAgentCardHeaders
    static Map<String, String> cardHeaders(TokenProvider tokenProvider) {
        return Map.of("Authorization", "Bearer " + tokenProvider.currentToken());
    }
}
```

`TokenProvider` is an application type provided by a registered `SupplierParameterResolver`; a method with no
parameters needs no resolver. The method can also be an instance method on a [helper object](#helper-objects).
Exactly one helper may supply card headers. Resolved parameters are captured when the agent is built, while
the method itself runs when the card is first needed and again when a failed fetch is retried. Supply a token
provider rather than a token string if credentials need refreshing between fetch attempts.

Both the programmatic supplier and the annotated method normally run on a LangChain4j executor thread, within
the agent's resolution timeout. A successful card is cached; this does not refresh credentials on every agent
invocation. A `null` supplier, or a supplier/method returning `null` or an empty map, adds no headers. These headers
apply only to card discovery; configure authentication for A2A messages separately through `clientCustomizer`.

### Configuring every A2A client

To apply the same configuration to all the A2A client agents of an application, including declarative ones, implement
`A2AClientConfigurator` and register it with the `ServiceLoader`, in
`META-INF/services/dev.langchain4j.agentic.a2a.A2AClientConfigurator`. This lets a framework, for example, add
credentials to the card request and to the A2A messages of every agent:

```java
public class AuthenticatingConfigurator implements A2AClientConfigurator {

    private final TokenSource tokens = TokenSource.create(); // your application's tokens

    @Override
    public Map<String, String> agentCardHeaders(A2AClientContext context) {
        return Map.of("Authorization", "Bearer " + tokens.tokenFor(context.a2aServerUrl()));
    }

    @Override
    public Map<String, String> messageHeaders(A2AClientContext context) {
        return Map.of("Authorization", "Bearer " + tokens.tokenFor(context.agentCard().name()));
    }
}
```

`agentCardHeaders` is called each time the card is fetched, and `messageHeaders` for every message, so both can return
a refreshed token. The `A2AClientContext` describes the agent: the URL it was built with, the tenant, the name of the
local agent, its interface, and, for messages, the remote Agent Card, so credentials can be chosen per agent.

Message headers are sent with each call, so they apply to every transport and an agent's own client customizer cannot
remove them. When several configurators return the same header, the one found later wins; the agent's own
`agentCardHeaders` take precedence over all of them.

For anything headers cannot do, `customize(A2AClientContext, ClientBuilder)` receives the A2A SDK client builder before
the agent's own client customizer. Note that `ClientBuilder.withTransport` replaces the configuration of a transport, so
a customizer that configures the same transport replaces what was set there.

### Streaming A2A Client Listener

When invoking a remote A2A agent with streaming enabled, you can use `A2AStreamingClientListener` to observe events received from the remote agent and control when the client should stop consuming the stream.

This is useful when you only need to react to specific events instead of waiting for the remote task to finish. For example, you can stop listening when the remote agent requests additional input and return the message to the caller immediately.

```java
UntypedAgent creativeWriter = AgenticServices.a2aBuilder(A2A_SERVER_URL)
        .inputKeys("topic")
        .outputKey("story")
        .streamingClientListener((TaskUpdateEvent event) -> {
            UpdateEvent updateEvent = event.getUpdateEvent();
            if (updateEvent instanceof TaskStatusUpdateEvent taskStatusUpdateEvent
                    && taskStatusUpdateEvent.status().state() == TaskState.TASK_STATE_WORKING) {
                return A2AStreamingClientListenerResult.stopWithResponse(
                        "stop when status update to TASK_STATE_WORKING, and return this message to the caller");
            }
            return A2AStreamingClientListenerResult.continueStreaming();
        })
        .build();
```

The listener is invoked for each event received from the remote A2A agent. Return `continueStreaming()` to keep consuming events, `stopWithResponse(response)` to stop consuming the stream and return the specified response to the caller, or `stopWithCurrentArtifacts()` to stop consuming the stream and return the artifacts received so far, using the default A2A client artifact-to-text extraction logic.

Stopping the client-side stream does not cancel the remote A2A task. The remote task may continue executing asynchronously. Because that task is still open when the invocation returns, its identifier is written back to the `AgenticScope` under the name of the `@A2ATaskId` parameter, if the agent declares one, so that the caller can poll, cancel or continue it. This is the only case in which a `taskId` is propagated through the scope, as explained in the [Multi-turn conversations with A2A servers](#multi-turn-conversations-with-a2a-servers) section.

### Configuring the A2A server URL dynamically

By default, the `@A2AClientAgent` annotation requires the A2A server URL as a compile-time string literal via the `a2aServerUrl` attribute. For environments where the URL varies (e.g., dev, staging, production), a static method annotated with `@A2AServerUrlSupplier` can provide the URL dynamically at build time instead:

```java
public interface DeclarativeA2AWithUrlSupplier {

    @A2AClientAgent(outputKey = "story")
    String generateStory(@V("topic") String topic);

    @A2AServerUrlSupplier
    static String serverUrl() {
        return System.getenv("A2A_SERVER_URL");
    }
}
```

The supplier method must be `static`, take no parameters, and return a `String`. It is invoked once when the agent is constructed — the URL does not change between invocations. Exactly one of `a2aServerUrl` in the annotation or an `@A2AServerUrlSupplier` method must be provided; specifying both (or neither) is an error.

This pattern is consistent with how `@McpClientSupplier` provides the MCP client for `@McpClientAgent` declarative agents, although that method is invoked later, when the MCP client is first needed.

## MCP-based Tool Agents

The additional `langchain4j-agentic-mcp` module allows wrapping a single [MCP](https://modelcontextprotocol.io/) tool as a non-AI agent in the agentic system. Unlike regular agents that use an LLM, an MCP tool agent simply executes the MCP tool directly and returns its result. This makes it possible to compose MCP tools with other agents in larger agentic systems, without involving an LLM for the tool execution itself.

To create an MCP tool agent, use `McpAgent.builder()` providing the `McpClient` instance. The agent reads the tool specification (name, description, input schema) from the MCP server the first time it is needed, as explained in the [tool resolution](#tool-resolution) section, and forwards its invocations to that tool.

For example, if an MCP server exposes a `generate_story` tool, it can be wrapped as an untyped agent:

```java
McpClient mcpClient = new DefaultMcpClient.Builder()
        .transport(myMcpTransport)
        .build();

UntypedAgent storyGenerator = McpAgent.builder(mcpClient)
        .toolName("generate_story")
        .inputKeys("topic")
        .outputKey("story")
        .build();

String story = (String) storyGenerator.invoke(Map.of("topic", "a family bakery that opens an online shop"));
```

The `toolName` specifies which tool to bind when the MCP server exposes multiple tools. If the server exposes only one tool, `toolName` can be omitted and the single available tool will be selected automatically. The `inputKeys` specify the names of the tool's input parameters. They are mandatory for an untyped agent, which could not report any argument without them until its tool is resolved, so building one without them fails with an `IllegalArgumentException`; a typed agent takes them from the parameters of its method when they are not set.

A `DefaultMcpClient` connects to its server when it is created. To defer that until the client is first needed, give the builder a `Supplier<McpClient>` instead of the client:

```java
UntypedAgent storyGenerator = McpAgent.builder(() -> new DefaultMcpClient.Builder()
                .transport(new StreamableHttpMcpTransport.Builder()
                        .url("http://localhost:8081/mcp")
                        .build())
                .build())
        .toolName("generate_story")
        .inputKeys("topic")
        .outputKey("story")
        .build();
```

The supplier is invoked the first time the client is needed, on the thread of the invocation needing it, or, when the agent is given a resolution timeout as described below, on a thread of the [LangChain4j executor](./non-blocking.md#controlling-the-executor-and-propagating-context) (the thread-local context of that invocation is available there only if an `ExecutorProvider` implementing `captureContext()` is registered), and the client it returns is then used by every invocation of the agent, so it must not depend on per-request or per-user state, like the credentials of the current user. When it fails, the invocations waiting for the client fail, and it is invoked again the next time the client is needed, and a `DefaultMcpClient` that fails to connect stops its transport, releasing the subprocess, container or connection started for the attempt, so the supplier can create the transport inside, as in the example above, or reuse one it holds. The agent never closes the client: to close it when it is no longer needed, keep a reference to it from the supplier.

As with other agents, MCP tool agents can also be created with a typed interface:

```java
public interface StoryGenerator {

    @Agent
    String generateStory(@V("topic") String topic);
}

StoryGenerator storyGenerator = McpAgent.builder(mcpClient, StoryGenerator.class)
        .toolName("generate_story")
        .outputKey("story")
        .build();

String story = storyGenerator.generateStory("a family bakery that opens an online shop");
```

In this case, the input parameter names are derived from the method parameters (or their `@V` annotations), and the return type determines how the tool's text result is parsed.

Finally, MCP tool agents can also be defined declaratively using the `@McpClientAgent` annotation. The `@McpClientSupplier` annotation marks a static method that provides the `McpClient` instance. This method is invoked when the client is first needed, normally on the first invocation of the agent and on its thread, or on a thread of the LangChain4j executor when the agent has a resolution timeout, and not when the agentic system is built, so that creating a `DefaultMcpClient`, which connects to its server, does not require the server to be up at that time. As for the supplier given to `McpAgent.builder()`, the client it returns is used by every invocation of the agent, and the agent never closes it.

```java
public interface DeclarativeMcpStoryGenerator {

    @McpClientAgent(toolName = "generate_story", outputKey = "story",
            description = "Generates a story based on the given topic")
    String generateStory(@V("topic") String topic);

    @McpClientSupplier
    static McpClient mcpClient() {
        McpTransport transport = new StreamableHttpMcpTransport.Builder()
                .url("http://localhost:8081/mcp")
                .build();
        return new DefaultMcpClient.Builder()
                .transport(transport)
                .build();
    }
}
```

### Tool resolution

Building an MCP tool agent, or an agentic system containing one, never contacts the MCP server: the tool is looked up, through the `listTools()` method of the `McpClient`, the first time it is needed, which is normally the first invocation of the agent. In this way an MCP server that is down or slow when the agentic system is built only affects the invocations that actually reach it, so for instance an MCP agent skipped by its [activation condition](#activation-conditions) never requires its server to be up. The `McpClient` given to `McpAgent.builder()` is created by the caller, so a `DefaultMcpClient`, which connects to its server when it is created, does so at that moment: to defer the connection too, give the builder a `Supplier<McpClient>` instead, as shown above, which is invoked when the client is first needed, as the `@McpClientSupplier` method of a declarative agent is.

This has a few consequences for what is known about the agent before its first invocation.

- **Name**: the name of an MCP agent is always known locally, without the tool. It is the one set through the `name` attribute of the `@McpClientAgent` annotation or the `name` method of the builder. When it isn't set, a typed agent takes the name of the `@Agent` annotation of its agent method or, when that is not set either, the name of the method itself, like any other agent, while an untyped one created with `McpAgent.builder(mcpClient)` takes its configured `toolName` or, without one, the placeholder `mcp-agent`, which logs a warning when the agent is built: at most one agent of an agentic system can be named with the placeholder, and building a system containing two of them fails with an `AgenticSystemConfigurationException`, since they could not be told apart in the events, the reports and the supervisor prompts. Setting a meaningful name is recommended for untyped agents anyway, especially when they are used by a supervisor, whose model sees the name of every subagent. The name, and the agent id derived from it, are used in the reports of the `AgentMonitor`, in the list of agents sent to a supervisor and in the `ErrorContext` received by the error handler, and they never change, not even after the tool has been resolved. The name of the tool itself is available through the `toolName()` method of the `McpClientInstance` interface, implemented by every MCP tool agent, which resolves the tool when no `toolName` is configured.
- **Description**: when the description is set neither through the `description` (or `value`) attribute of the `@McpClientAgent` or `@Agent` annotation nor through the `description` method of the builder, it is the one of the tool, which is resolved the first time the description is requested. The agentic patterns that rely on the descriptions of their subagents, like the supervisor, read them when they are invoked, so in that case the first invocation of the supervisor resolves the tool. When the tool cannot be resolved because the MCP server is unavailable, the supervisor leaves the agent out of the subagents offered to its model for that invocation, with a warning, and tries again at the next one, while the HTML reports of the `HtmlReportGenerator` show the description of the agent as unavailable instead of failing. A configuration error, like a tool that does not exist on the server, fails the invocation of the supervisor and the generation of the report instead, so that it does not go unnoticed. Setting the description explicitly avoids all this, and also keeps the description of the tool, which is controlled by the MCP server, out of the prompt of the supervisor. The descriptions of the input parameters of the tool still reach that prompt once the tool is resolved.
- **Arguments**: the arguments of the agent never contact the server, because every workflow reads them when it is built. Until the tool is resolved they are those of the agent method for a typed agent, and the `inputKeys`, without type information, for an untyped one, which is why they are mandatory for it: the planners that read the arguments at invocation, without resolving the tool, would otherwise find none. Once the tool is resolved, the arguments carry the descriptions of that schema and, for an untyped agent, also its types and optionality. A typed agent checks that its inputs are available before contacting the server, while an untyped one resolves the tool first, because its required inputs are only known from the schema.
- **Client supplier**: the parameters of the `@McpClientSupplier` method provided by a `SupplierParameterResolver` are resolved when the agent is built, like those of the other supplier methods, while the method itself runs when the client is first needed, so a value resolved per request is the one of the thread building the agent and not the one of the first caller. The declared return type of the method is checked when the agent is built too: it must be `McpClient`, a subtype, or a supertype such as `Object`, in which case the instance it returns is checked when the client is created.

The tool is resolved once: a later change of the tool on the MCP server is only seen after the agent is built again. The first invocation of the agent pays the latency of the tool resolution. Calling the `toolSpecification()` method of the `McpClientInstance` interface resolves the tool immediately, which can be used to warm up the agent or to fail fast, before its first invocation, when the tool cannot be resolved:

```java
ToolSpecification tool = ((McpClientInstance) storyGenerator).toolSpecification();
```

Inside a declarative agentic system the MCP agent is wrapped, so it is reached through the `as` method of the corresponding subagent, found by name among the `subagents()` of the `AgentInstance` of the system. For instance, for a sequence using the `DeclarativeMcpStoryGenerator` above, whose MCP agent is named after its `generateStory` method:

```java
public interface StoryPipeline {

    @SequenceAgent(outputKey = "story", subAgents = DeclarativeMcpStoryGenerator.class)
    String write(@V("topic") String topic);
}

StoryPipeline storyPipeline = AgenticServices.createAgenticSystem(StoryPipeline.class);
AgentInstance mcpSubagent = ((AgentInstance) storyPipeline).subagents().stream()
        .filter(subagent -> subagent.name().equals("generateStory"))
        .findFirst()
        .orElseThrow();
ToolSpecification tool = mcpSubagent.as(McpClientInstance.class).toolSpecification();
```

The resolution, that is the creation of the client by its supplier and the listing of the tools, is made by the first invocation needing the tool, on its own thread. The invocations reaching the agent while its tool is being resolved wait on that same resolution instead of making their own, and when it fails they all fail, instead of trying again one after the other, which is also what happens when the thread making it is interrupted. By default the resolution takes as long as the MCP client allows: a `DefaultMcpClient` waits up to 30 seconds for the detection of the protocol version (`protocolDetectionTimeout`, skipped when `protocolVersion` is set), up to 30 seconds for its initialization (`initializationTimeout`) and up to 60 seconds for each request listing the tools (`toolExecutionTimeout`). The `resolutionTimeout` method of the builder, or the `resolutionTimeoutSeconds` attribute of the `@McpClientAgent` annotation, puts one limit on the whole resolution, whatever the client, and makes it run on a thread of the [LangChain4j executor](./non-blocking.md#controlling-the-executor-and-propagating-context) instead, so that it can be abandoned at that limit, while a value of zero means no such limit, as when it is not set. It does not limit the execution of the tool:

```java
UntypedAgent storyGenerator = McpAgent.builder(mcpClient)
        .toolName("generate_story")
        .inputKeys("topic")
        .outputKey("story")
        .resolutionTimeout(Duration.ofSeconds(10))
        .build();
```

When the tool is not resolved within that time the resolution is interrupted, which makes a `DefaultMcpClient` that is connecting stop its transport, and the invocation fails as described below, with a `java.util.concurrent.TimeoutException` as cause. The timeouts of the client still apply to each of its steps, so the resolution ends at the first one that expires. A resolution that does not react to its interruption keeps running, and the tool cannot be resolved a second time meanwhile: until it ends, the invocations fail at once, with a message saying that the previous resolution is still running after its timeout, and a tool that it finds in the end is kept. A warning is logged when the timeout elapses and when such a late tool is kept.

When the MCP client cannot be created or the tools cannot be listed, the invocation fails with an `McpToolResolutionException`, carrying the name of the agent and the configured name of the tool, with the original error as cause. It extends `AgentUnavailableException`, like the `A2AAgentCardException` of the A2A agents, so an error handler can recognize an unavailable remote agent of either kind by that common type, as the one below does. The failure is not cached: the next invocation resolves the tool again, so an MCP server that becomes available later works without rebuilding the agentic system. A tool that is not found on the server, or a missing `toolName` when the server exposes more than one tool, is instead a configuration error, reported with an `AgenticSystemConfigurationException` at the first resolution. Being thrown during the invocation of the agent, these exceptions also reach the [error handler](#error-handling) of the agentic system, in the cause chain of the `AgentInvocationException` it receives, which makes it possible for instance to skip an optional MCP agent whose server is down. Here `storyGenerator` is one of the MCP tool agents created with `McpAgent.builder()` above, and `analyzer` any other agent writing the `topic` it needs:

```java
UntypedAgent pipeline = AgenticServices.sequenceBuilder()
        .subAgents(analyzer, storyGenerator)
        .outputKey("story")
        .errorHandler(errorContext -> {
            for (Throwable cause = errorContext.exception(); cause != null; cause = cause.getCause()) {
                if (cause instanceof AgentUnavailableException unavailable) {
                    return ErrorRecoveryResult.result("no story available, " + unavailable.agentName() + " is unreachable");
                }
            }
            return ErrorRecoveryResult.throwException();
        })
        .build();
```
