---
sidebar_position: 6
---

# Elasticsearch

- [Elasticsearch inference API: decision task](https://www.elastic.co/docs/api/doc/elasticsearch/operation/operation-inference-decision)
- [Elasticsearch Java client](https://www.elastic.co/docs/reference/elasticsearch/clients/java)

From version 9.6, the [Elasticsearch](https://www.elastic.co/) inference API has a `decision` task: it answers
yes/no, choice and scale questions about one input in a single call, with a probability for each answer. On the
Elastic Inference Service, the task is available with the `jina-decision-v1` model.
`ElasticsearchDecisionModel` implements the [`DecisionModel`](/tutorials/decision-models) API on top of it.

Your cluster must run Elasticsearch 9.6 or later. On the client side, any 9.x version of the Elasticsearch Java client
works: `ElasticsearchDecisionModel` sends the request as JSON through the client's transport.

:::note
This integration is experimental and may change in future releases. The decision task of Elasticsearch is in
technical preview.
:::

## Maven Dependency

The decision model is available since version `1.26.0-beta36`.

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-elasticsearch</artifactId>
    <version>1.26.0-beta36</version>
</dependency>
```

## Inference endpoint

Elasticsearch runs a model through an inference endpoint. The endpoint has an id and defines which model answers
the questions. Create it once, for example in the Kibana Dev Tools console:

```
PUT _inference/decision/my-decision-endpoint
{
  "service": "elastic",
  "service_settings": {
    "model_id": "jina-decision-v1"
  }
}
```

`ElasticsearchDecisionModel` takes the id of this endpoint (`inferenceId`), not a model name. To use another
model, create another endpoint.

On Elastic Cloud, the Elastic Inference Service is available by default. A self-managed cluster must first be
connected to it (Cloud Connected Mode, `PUT _inference/_ccm`); otherwise the creation of the endpoint fails.

## Usage

```java
ElasticsearchClient client = ElasticsearchClient.of(config -> config
        .host(System.getenv("ELASTICSEARCH_URL"))
        .apiKey(System.getenv("ELASTICSEARCH_API_KEY")));

DecisionModel decisionModel = ElasticsearchDecisionModel.builder()
        .client(client)
        .inferenceId("my-decision-endpoint")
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
See the [Elasticsearch documentation](https://www.elastic.co/docs/reference/elasticsearch/clients/java/setup/connecting)
on how to create an `ElasticsearchClient`.

## Configuration

```java
ElasticsearchDecisionModel decisionModel = ElasticsearchDecisionModel.builder()
        .client(...)                   // required: the ElasticsearchClient that sends the requests
        .inferenceId(...)              // required: the id of an inference endpoint with the task type "decision"
        .timeout(...)                  // how long Elasticsearch waits for the answer; defaults to 30s (set by Elasticsearch)
        .customHeaders(...)            // additional HTTP headers, as a Map or a Supplier<Map>
        .customParameters(...)         // additional fields of the JSON body, see "Custom parameters" below
        .yesNoInstructions(...)        // how yes/no questions are written, see "Yes/no questions" below
        .defaultRequestParameters(...) // the default parameters of each request
        .listeners(...)                // DecisionModelListeners, see Observability in the Decision Models tutorial
        .build();
```

The address of the cluster, the credentials, retries and logging are settings of the `ElasticsearchClient`.
`ElasticsearchDecisionModel` does not retry failed requests itself.

The model name is set by the inference endpoint, so `ElasticsearchDecisionModel` does not take one:
`modelName()` returns `null`, and a request with a model name (in its parameters or in the default request
parameters) fails with an `IllegalArgumentException` before anything is sent.

Both `decide()` and `decideAsync()` are supported. `decideAsync()` is non-blocking: it uses the asynchronous transport
of the `ElasticsearchClient`.

The model supports the `YesNoQuestion`, `ChoiceQuestion` and `ScaleQuestion` question types. In the Elasticsearch
documentation, yes/no questions are called "predicate" questions and scale questions are called "score" questions.
A scale level with a description (`level(label, description)`) is sent as an object with a `label` and a
`description`. [Instructions for all questions](/tutorials/decision-models#instructions-for-all-questions)
(`instructions(...)`) are added in front of the text of each question, because the decision task has no separate
place for them.

### Input

Elasticsearch takes a single input per call. The input can be:

- text (`input(...)`),
- named fields (`inputFields(...)`), sent as text, one line per field: the name of the field and its value as JSON,
- exactly one text, image, audio, video or PDF content (`inputContents(...)`). Media can be given as base64 data or
  as a URL. Base64 data is sent as a `data:` URL, so its MIME type must be set,
- a conversation (`inputMessages(...)`) with text only, sent as a
  [transcript](/tutorials/decision-models#conversations).

Several contents, and contents other than text in named fields or in a conversation, throw an
`UnsupportedFeatureException` before anything is sent. Which media types work depends on the model of the endpoint.

### Yes/no questions

The decision task has no separate fields for the criteria of a yes/no question (`yesWhen` and `noWhen`). By default,
they are added to the text of the question as `Answer yes when: ...` and `Answer no when: ...` lines. To write them
in another way, set `yesNoInstructions(...)`. To send the text of the question only, use:

```java
DecisionModel decisionModel = ElasticsearchDecisionModel.builder()
        .client(client)
        .inferenceId("my-decision-endpoint")
        .yesNoInstructions(YesNoQuestion::text)
        .build();
```

### Custom parameters

To send a field of the decision task that `ElasticsearchDecisionModel` does not support yet, add it with
`customParameters(...)`. The custom parameters are added at the top level of the JSON body of the request.
A custom parameter with the same name as a field that the model sends (`input` or `task_settings`) replaces that
field. A custom `task_settings` cannot be combined with the instructions of the request (`instructions(...)`): this
fails with an `IllegalArgumentException` before anything is sent.

```java
DecisionModel decisionModel = ElasticsearchDecisionModel.builder()
        .client(client)
        .inferenceId("my-decision-endpoint")
        .customParameters(Map.of("parameter_name", "value"))
        .build();
```

To use other custom parameters for one request, set them in the parameters of the request. If not empty, they
replace (they are not merged with) the custom parameters of the builder:

```java
DecisionRequest request = DecisionRequest.builder()
        .input("You won a free cruise, click here!")
        .question("spam", YesNoQuestion.from("Is this message spam?"))
        .parameters(ElasticsearchDecisionRequestParameters.builder()
                .customParameters(Map.of("parameter_name", "other value"))
                .build())
        .build();
```

### Answers

Answers are validated against the request: a missing answer, an answer of the wrong type, an option that was not
offered, a probability outside of 0 to 1, or a score outside of the levels throws
`InvalidDecisionResponseException`. The confidence of choice and scale answers is computed by Elasticsearch.
Levels of a scale answer without a reported probability get a probability of 0.

Errors of Elasticsearch are mapped by their HTTP status code, for example `AuthenticationException` for 401 and
`RateLimitException` for 429.

The decision task does not report token usage: `tokenUsage()` returns `null`.

The input and the questions are sent to your Elasticsearch cluster, and from there to the service of the inference
endpoint (for example the Elastic Inference Service). Check its data processing terms, and see
[Data protection](/tutorials/decision-models#data-protection).

## Response metadata

The metadata of a response is an `ElasticsearchDecisionResponseMetadata`. It contains the raw JSON body of the
response, for example to read a field that the model does not map:

```java
DecisionResponse response = decisionModel.decide(request);
ElasticsearchDecisionResponseMetadata metadata = (ElasticsearchDecisionResponseMetadata) response.metadata();
String rawResponseBody = metadata.rawResponseBody();
```

Whatever the inference endpoint, the model reports `ModelProvider.ELASTIC` as its provider, for example in listeners
and metrics.
