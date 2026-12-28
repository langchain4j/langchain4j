---
sidebar_position: 7
---

# Jina

- [Jina Decision Documentation](https://jina.ai/decision/)
- [jina-decision-v1 model](https://jina.ai/models/jina-decision-v1)

[Jina](https://jina.ai/) provides decision models, such as `jina-decision-v1`, through its Decisions API
(`POST https://api.jina.ai/v1/decisions`): it answers yes/no, choice and scale questions about one input in a single
call, with a probability for each answer. `JinaDecisionModel` implements the [`DecisionModel`](../../tutorials/decision-models.md)
API on top of it.

:::note
This integration is experimental and may change in future releases. Jina says that `jina-decision-v1` is
experimental. Its weights are published under a non-commercial license (CC BY-NC 4.0): check the
[Jina terms](https://jina.ai/models/jina-decision-v1) before you use it in a product.
:::

## Maven Dependency

The decision model is available since version `1.26.0-beta36`.

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-jina</artifactId>
    <version>1.26.0-beta36</version>
</dependency>
```

## Usage

Create an API key in the [Jina dashboard](https://jina.ai/api-dashboard/), then:

```java
DecisionModel decisionModel = JinaDecisionModel.builder()
        .apiKey(System.getenv("JINA_API_KEY"))
        .modelName("jina-decision-v1")
        .build();

DecisionRequest request = DecisionRequest.builder()
        .input("Help! My payouts have been failing for 3 days.")
        .question("team", ChoiceQuestion.builder()
                .text("Which team should handle this ticket?")
                .option("billing", "Payments, payouts, invoices, refunds")
                .option("support", "Problems using the product")
                .build())
        .question("urgent", YesNoQuestion.from("Does this need attention today?"))
        .build();

DecisionResponse response = decisionModel.decide(request);

ChoiceAnswer team = response.choice("team");
YesNoAnswer urgent = response.yesNo("urgent");
```

See the [Decision Models](../../tutorials/decision-models.md) tutorial for all question types and how to use the answers.

## Configuration

```java
JinaDecisionModel decisionModel = JinaDecisionModel.builder()
        // required: the Jina API key
        .apiKey(System.getenv("JINA_API_KEY"))
        // required: the model, here or in the default request parameters
        .modelName("jina-decision-v1")
        // the base URL; requests are sent to the base URL followed by "decisions"
        .baseUrl("https://api.jina.ai/v1/")
        // the connect and read timeout of each HTTP call; if not set, 60 seconds
        .timeout(Duration.ofSeconds(60))
        // the number of retries for timeouts, rate limits and server errors; if not set, 2
        .maxRetries(2)
        .logRequests(true)
        .logResponses(true)
        // additional HTTP headers, as a Map, or as a Supplier<Map> that is called for each request
        .customHeaders(Map.of("X-Team", "support"))
        // additional fields of the JSON body, see "Custom parameters" below
        .customParameters(Map.of("parameter_name", "value"))
        // the default parameters of each request
        .defaultRequestParameters(JinaDecisionRequestParameters.builder().build())
        // DecisionModelListeners, see Observability in the Decision Models tutorial
        .listeners(listener)
        .build();
```

There is no default model name: if it is not set with `modelName(...)` or in the default request parameters, the
builder fails with an `IllegalArgumentException`. A request can use another model with
`DecisionRequestParameters.builder().modelName(...)`. A blank model name in a request fails with an
`IllegalArgumentException` before anything is sent.

`logRequests(true)` and `logResponses(true)` write the input, the questions and the answers to the log, and these can
contain personal data. The API key is masked in the log.

To use another HTTP client, or to configure one (for example a proxy), set `httpClientBuilder(...)`; see
[Customizable HTTP Client](../../tutorials/customizable-http-client.md).

Both `decide()` and `decideAsync()` are supported. `decideAsync()` is non-blocking: it uses the asynchronous call of
the HTTP client.

The model supports the `YesNoQuestion`, `ChoiceQuestion` and `ScaleQuestion` question types. In the Jina
documentation, yes/no questions are called "noul" questions and scale questions are called "score" questions.
The criteria of a yes/no question (`yesWhen` and `noWhen`) are sent as the criteria of the "noul" question: a side
that is not set keeps its plain yes or no meaning. A scale level with a description (`level(label, description)`) is
sent as an object with a `label` and a `description`.
[Instructions for all questions](../../tutorials/decision-models.md#instructions-for-all-questions) (`instructions(...)`) are
added in front of the text of each question, because the Decisions API has no separate place for them.

Jina limits the number of questions, options and levels per request (for example, 2 to 10 levels on a scale).
Check the [Jina documentation](https://jina.ai/decision/) for the current limits. LangChain4j checks some of them when
a question is built (a choice question needs at least 2 options and a scale question at least 2 levels). A request
that breaks the other limits fails with an error of the API.

### Input

The Decisions API reads text only. The input can be:

- text (`input(...)`),
- named fields (`inputFields(...)`), sent as a JSON object,
- text contents (`inputContents(...)`), joined with blank lines,
- a conversation (`inputMessages(...)`) with text only, sent as a
  [transcript](../../tutorials/decision-models.md#conversations).

An image, or any other content that is not text, throws an `UnsupportedFeatureException` before anything is sent.

### Custom parameters

To send a field of the Decisions API that `JinaDecisionModel` does not support yet, add it with
`customParameters(...)`. The custom parameters are added at the top level of the JSON body of the request.
Values are written to JSON as they are, so a `Map` value becomes a JSON object and a `String` stays a string.
A custom parameter with the same name as a field that the model sends (`model`, `state` or `questions`) replaces that
field. To choose the model, use `modelName(...)`: a `model` custom parameter is not reflected in `modelName()` or in
what listeners receive. Answers are always read against the questions of the `DecisionRequest`, so do not replace
`questions` or `state`. A custom `questions` cannot be combined with the instructions of the request
(`instructions(...)`): this fails with an `IllegalArgumentException` before anything is sent.

```java
DecisionModel decisionModel = JinaDecisionModel.builder()
        .apiKey(System.getenv("JINA_API_KEY"))
        .modelName("jina-decision-v1")
        .customParameters(Map.of("parameter_name", "value"))
        .build();
```

To use other custom parameters for one request, set them in the parameters of the request. If not empty, they
replace (they are not merged with) the custom parameters of the builder. If not set or empty, the custom parameters of
the builder are used:

```java
DecisionRequest request = DecisionRequest.builder()
        .input("You won a free cruise, click here!")
        .question("spam", YesNoQuestion.from("Is this message spam?"))
        .parameters(JinaDecisionRequestParameters.builder()
                .customParameters(Map.of("parameter_name", "other value"))
                .build())
        .build();
```

The `toString()` of `JinaDecisionRequestParameters` prints the names of the custom parameters, but not their values,
because they can contain personal data.

Passing the parameters class of another decision model to `JinaDecisionModel` fails with an
`IllegalArgumentException`. `DecisionRequestParameters.builder()`, which has only the parameters common to all
decision models, works with every model.

### Answers

Answers are validated against the request: a response that cannot be read, a missing answer, an answer of the wrong
type, a probability outside of 0 to 1, or a score outside of the levels throws `InvalidDecisionResponseException`.
Such a response is not retried. The confidence of choice and scale
answers is computed by Jina. If Jina reports probabilities for some levels of a scale answer only, the other levels
get a probability of 0. If it reports no probabilities, `probabilities()` is empty.

Errors of the API are mapped by their HTTP status code, for example `AuthenticationException` for 401 and
`RateLimitException` for 429.

The token usage reports the input tokens, the output tokens and their total. Jina bills the input tokens only.

The input and the questions are sent to Jina. Check its data processing terms, and see
[Data protection](../../tutorials/decision-models.md#data-protection).

## Response metadata

The metadata of a response is a `JinaDecisionResponseMetadata`. In addition to the model name and the token usage, it
contains the raw HTTP response, for example to read a header or a field that the model does not map:

```java
DecisionResponse response = decisionModel.decide(request);
JinaDecisionResponseMetadata metadata = (JinaDecisionResponseMetadata) response.metadata();
SuccessfulHttpResponse rawHttpResponse = metadata.rawHttpResponse(); // the status code, headers and body
```

The model reports `ModelProvider.JINA` as its provider, for example in listeners and metrics.

## Examples

- [JinaDecisionModelIT](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-jina/src/test/java/dev/langchain4j/model/jina/JinaDecisionModelIT.java)
