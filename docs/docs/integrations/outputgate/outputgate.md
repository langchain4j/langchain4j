---
sidebar_position: 1
---

# Outputgate

`langchain4j-community-outputgate` is a community module with an output guardrail, `OutputgateOutputGuardrail`, that checks structured (JSON) model output against an [Outputgate](https://github.com/ravismash/outputgate) contract. When the output fails, the guardrail reprompts the model with the exact violations.

JSON mode and structured outputs make the model return JSON of the right shape. They do not check what is in it: whether parts add up to their total, whether an ID matches its format, whether a quoted value really occurs in the source text. A contract checks those things with deterministic gates, so the same output always gets the same verdict and no second model call is needed to judge it.

## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-community-outputgate</artifactId>
    <version>${langchain4j-community.version}</version>
</dependency>
```

## Gates

| Gate | Checks |
|---|---|
| `SchemaGate` | JSON Schema (types, required fields, enums, ranges) |
| `MathGate` | arithmetic between fields: sums, products, ranges, custom rules |
| `RegexGate` | field formats |
| `ProvenanceGate` | each value carries a quote, and the quote occurs in the source document |
| `BudgetGate` | output tokens (taken from the response's `TokenUsage`) |

## Usage

```java
Contract contract = Contract.builder()
        .gate(SchemaGate.fromClasspath("survey.schema.json"))
        .gate(MathGate.builder()
                .sumEquals("options[*].count", "total_responses")
                .build())
        .build();

SurveyExtractor extractor = AiServices.builder(SurveyExtractor.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
        .outputGuardrails(new OutputgateOutputGuardrail(contract))
        .build();
```

When the output fails, the AI service sends the violations back to the model and calls it again, up to `OutputGuardrailsConfig.maxRetries()` times. Configure chat memory as above, so the model still sees the original request.

For a contract with a `ProvenanceGate`, set the source document with `OutputgateOutputGuardrail.builder().source(...)`: `retrievedContentAsSource()` for RAG contents, or `userMessageAsSource()` for the user message.

## Learn more

- [Module README](https://github.com/langchain4j/langchain4j-community/tree/main/langchain4j-community-outputgate)
- [Outputgate](https://github.com/ravismash/outputgate)
