---
sidebar_position: 1
---

# TypeSafe

- [TypeSafe Documentation](https://docs.typesafe.ai)
- [System One API Reference](https://docs.typesafe.ai/api)

[TypeSafe](https://typesafe.ai) provides decision models, such as Jev, through its System One API.
`TypeSafeDecisionModel` implements the [`DecisionModel`](/tutorials/decision-models) API on top of it.

The same API is also implemented by other servers, for example
[OpenRouter](https://openrouter.ai/docs/guides/community/jev) and inference servers such as
[SGLang](https://docs.sglang.io/docs/supported-models/decision_models) running open models.
`TypeSafeDecisionModel` can be used with any of them by setting the base URL (see [below](#other-servers)).

:::note
This integration is experimental and may change in future releases.
:::

## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-typesafe</artifactId>
    <version>1.25.1-beta35</version>
</dependency>
```

## Usage

```java
DecisionModel decisionModel = TypeSafeDecisionModel.builder()
        .apiKey(System.getenv("TYPESAFE_API_KEY"))
        .modelName("jev-1.13.0")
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

See the [Decision Models](/tutorials/decision-models) tutorial for all question types and how to use the answers.

## Configuration

```java
TypeSafeDecisionModel decisionModel = TypeSafeDecisionModel.builder()
        .apiKey(...)              // required for api.typesafe.ai, optional for other servers
        .modelName(...)           // required here or on each request (otherwise decide() fails), e.g. "jev-1.13.0"
        .baseUrl(...)             // defaults to "https://api.typesafe.ai"
        .apiPath(...)             // path of the System One endpoint, relative to baseUrl; defaults to "v1/systemone"
        .timeout(...)             // defaults to the HTTP client builder's timeouts, otherwise 15s connect / 60s read
        .maxRetries(...)          // retries after the first attempt; defaults to 2
        .customHeaders(...)       // additional HTTP headers, as a Map or a Supplier<Map>
        .customParameters(...)    // additional parameters in the JSON body, see "Custom parameters" below
        .listeners(...)           // DecisionModelListeners, see Observability in the Decision Models tutorial
        .logRequests(...)         // defaults to false
        .logResponses(...)        // defaults to false
        .logger(...)              // an alternate SLF4J logger for requests and responses
        .httpClientBuilder(...)   // see below
        .build();
```

The available models are listed in the [TypeSafe documentation](https://docs.typesafe.ai/models).
Aliases such as `jev-latest` can move to a new version at any time; in production, use a fixed version.

The HTTP client can be customized with `httpClientBuilder(...)`, see [Customizable HTTP Client](/tutorials/customizable-http-client).

Both `decide()` and `decideAsync()` are supported.

The model supports the `YesNoQuestion`, `ChoiceQuestion` and `ScaleQuestion` question types.
In the TypeSafe documentation, yes/no questions are called "noul" questions, scale questions are called "score"
questions, and the input is called the "state". A scale level with a description (`level(label, description)`) is
sent as an object with a `label` and a `description`.
Text contents are sent as their text, and images as described in [Images](#images). A conversation
(`inputMessages(...)`) is sent as a [transcript](/tutorials/decision-models#conversations), as `{"messages": [...]}`;
images in it throw an `UnsupportedFeatureException`.
The confidence of choice and scale answers is computed by the server.

### Images

Jev 1.13 and later can judge images. This is an [experimental feature](https://docs.typesafe.ai/go/images) of the
API: TypeSafe says it is not ready for production yet, and its format and limits can change between releases.
Images can be part of a list of contents (`inputContents(...)`), or values of named fields (`inputFields(...)`), so
that a question can refer to them by name:

```java
DecisionRequest request = DecisionRequest.builder()
        .inputFields(Map.of(
                "comment", "Arrived like this",
                "photo", ImageContent.from(base64Image, "image/jpeg")))
        .question("damaged", YesNoQuestion.from("Is the item in `photo` damaged?"))
        .build();
```

Each image is sent as an asset, and replaced in the input by a random reference that the server replaces with the
image. When the request contains images, the `TypeSafe-Danger-Zone-Images: true` header is sent to enable the feature.
Only PNG and JPEG images given as base64 data are supported: other formats and images given by URL throw an
`UnsupportedFeatureException` without calling the API. Other limits are checked by the server, see the
[TypeSafe documentation](https://docs.typesafe.ai/go/images): for example, each side must be 280 to 1568 pixels, an
image can be at most 16 MiB and the request body at most 32 MiB.
Like all models, decision models answer less reliably about images than about text, so keep the questions simple.

Answers are validated against the request: a missing answer, an answer of the wrong type, an option that was not
offered, a probability outside of 0 to 1, or a scale mean outside of the levels throws
`InvalidDecisionResponseException`. Levels of a scale answer without a reported probability get a probability of 0.

The input and the questions are sent to the server you configure. When using a hosted service, check its data
processing and retention terms, and see [Data protection](/tutorials/decision-models#data-protection).

## Response metadata

The metadata of a response is a `TypeSafeDecisionResponseMetadata`. In addition to the model name and the token usage,
it contains the ID that the server assigned to the request (the `x-typesafe-request-id` response header), which
identifies the request when contacting TypeSafe support, and the raw HTTP response:

```java
DecisionResponse response = decisionModel.decide(request);

TypeSafeDecisionResponseMetadata metadata = (TypeSafeDecisionResponseMetadata) response.metadata();
metadata.requestId();       // "req_01a15becf30a7f96b09e3a688369632e"
metadata.rawHttpResponse(); // the status code, headers and body
```

`requestId()` is `null` if the server does not send the header, for example another server that implements the
System One API. The request ID is available only for successful requests: when a request fails,
`TypeSafeDecisionModel` throws an exception that does not contain the ID.

## Custom parameters

To send a parameter that `TypeSafeDecisionModel` does not support yet, set it with `customParameters(...)`. It is
added to the JSON body of every request:

```java
DecisionModel decisionModel = TypeSafeDecisionModel.builder()
        .apiKey(System.getenv("TYPESAFE_API_KEY"))
        .modelName("jev-latest")
        .customParameters(Map.of("parameter_name", "value"))
        .build();
```

To set custom parameters for a single request, use `TypeSafeDecisionRequestParameters`. If not empty, they
replace (are not merged with) the custom parameters set on the builder:

```java
DecisionRequest request = DecisionRequest.builder()
        .input(...)
        .question(...)
        .parameters(TypeSafeDecisionRequestParameters.builder()
                .customParameters(Map.of("parameter_name", "another value"))
                .build())
        .build();
```

Values are written to JSON as they are, so a `Map` value becomes a JSON object and a `String` stays a string.
A custom parameter with the same name as a parameter that LangChain4j sends, such as `model`, replaces it. To choose
the model, use `modelName(...)`: a `model` custom parameter is not reflected in `modelName()` or in what listeners
receive. Answers are always read against the questions of the `DecisionRequest`, so do not replace `questions` or
`state`. Images in the input are sent as `assets` that the `state` refers to, so a request with images and a custom
`state` or `assets` fails with an `IllegalArgumentException`. If the request has no images but a custom `assets`, the
`TypeSafe-Danger-Zone-Images: true` header is sent.

Passing the parameters class of another decision model to `TypeSafeDecisionModel` fails with an
`IllegalArgumentException`. `DecisionRequestParameters.builder()`, which has only the parameters common to all
decision models, works with every model.

## Other servers

Any server that implements the System One API can be used by setting the base URL. Requests are sent to the base URL
followed by the API path, which defaults to `v1/systemone`; if the server exposes the API at another path, set it with
`apiPath(...)`. For example, with OpenRouter:

```java
DecisionModel decisionModel = TypeSafeDecisionModel.builder()
        .baseUrl("https://openrouter.ai/api")
        .apiKey(System.getenv("OPENROUTER_API_KEY"))
        .modelName("typesafe/jev-1.13")
        .build();
```

For [Ollama](https://docs.ollama.com/capabilities/decision), which also implements this API, use
[`OllamaDecisionModel`](/integrations/decision-models/ollama) instead: it supports images, and reports Ollama as the
provider.

Local and self-hosted servers usually need no API key. Without a GPU, a request can take several seconds, so consider
a longer `timeout(...)`.

`TypeSafeDecisionModel` is tested with the TypeSafe API, OpenRouter and the Jina API.

Servers can differ in the limits they apply (for example, the maximum number of options),
in how they compute confidence and in the quality of their answers: small models and general-purpose language models
served as decision models are usually less accurate and less decisive than dedicated decision models.
Check the documentation of the server you use, and evaluate the answers on your own data.

Whatever the base URL, the model reports `ModelProvider.TYPESAFE` as its provider, for example in listeners and metrics.

### Jina

[Jina](https://jina.ai/models/jina-decision-v1) serves its `jina-decision-v1` decision model through the same API, at
the path `v1/decisions`. Create an API key in the [Jina dashboard](https://jina.ai/api-dashboard/), then set the base
URL, the API path and the model name:

```java
DecisionModel decisionModel = TypeSafeDecisionModel.builder()
        .baseUrl("https://api.jina.ai")
        .apiPath("v1/decisions")
        .apiKey(System.getenv("JINA_API_KEY"))
        .modelName("jina-decision-v1")
        .build();
```

Jina says that this model is experimental. Its weights are published under a non-commercial license
(CC BY-NC 4.0): check the [Jina terms](https://jina.ai/models/jina-decision-v1) before you use it in a product.

## Spring Boot

Add the starter:

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-typesafe-spring-boot4-starter</artifactId>
    <version>1.26.0-beta36</version>
</dependency>
```

On Spring Boot 3, use `langchain4j-typesafe-spring-boot-starter` instead
(see [Spring Boot Integration](/tutorials/spring-boot-integration#supported-versions)).
The starters are available since version `1.26.0-beta36`.

A `TypeSafeDecisionModel` bean is created when its API key, base URL or model name is set in
`application.properties`:

```properties
# Mandatory properties:
langchain4j.typesafe.decision-model.api-key=${TYPESAFE_API_KEY}
langchain4j.typesafe.decision-model.model-name=jev-1.13.0

# Optional properties:
langchain4j.typesafe.decision-model.base-url=...
langchain4j.typesafe.decision-model.api-path=...
langchain4j.typesafe.decision-model.timeout=...
langchain4j.typesafe.decision-model.max-retries=...
langchain4j.typesafe.decision-model.log-requests=...
langchain4j.typesafe.decision-model.log-responses=...
langchain4j.typesafe.decision-model.custom-headers...=...
langchain4j.typesafe.decision-model.custom-parameters...=...
```

The API key is required only for `https://api.typesafe.ai`. To use another server, set its base URL and, if needed,
its API path (see [Other servers](#other-servers)).

Custom parameters set in properties (see [Custom parameters](#custom-parameters)) are always sent as JSON strings.
A dot in the key creates a nested JSON object: `custom-parameters.parameter_name.key=value` is sent as
`"parameter_name": {"key": "value"}`. To send a number or a boolean, do not set the `decision-model` properties:
create the decision model bean yourself and set `customParameters(...)` on its builder.

`DecisionModelListener` beans are registered on the decision model automatically.

The starter sends blocking calls with Spring's `RestClient` and non-blocking calls, such as `decideAsync(...)`, with
Spring's `WebClient`, which needs `spring-webflux` on the classpath: see
[Spring Boot Integration](/tutorials/spring-boot-integration#http-client). Without it, `decideAsync(...)` fails with
an `AsyncNotSupportedException`.
