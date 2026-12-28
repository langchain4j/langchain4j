# ATIF export for LangChain4j

Capture one [ATIF v1.8](https://github.com/harbor-framework/harbor/blob/main/rfcs/0001-trajectory-format.md) document from each completed AI Service invocation. Register the exporter on the service whose calls you want to observe.

```java
var exporter = new AtifExporter("inventory-assistant", "1.0", trace -> {
    try {
        trace.writeTo(directory.resolve(trace.invocationId() + ".json"));
    } catch (IOException e) {
        throw new UncheckedIOException(e);
    }
});
var assistant = AiServices.builder(Assistant.class)
        .chatModel(model)
        .registerListener(exporter)
        .build();
```

Create the output directory first. The sink runs on the notifying thread. In a busy service, hand off to a bounded queue with an explicit overflow policy. Use a unique path per invocation. For a summary you already have, call `exporter.export(summary)` directly. That method returns an immutable snapshot without firing the sink.

## What gets exported

By default, the document contains agent, tool and model names, IDs, status, and reported token counts. Messages are empty and tool arguments are empty objects. Names and IDs can still contain sensitive information. Use `new AtifExporter(name, version, AtifExporter.Capture.TEXT, sink)` only when you intend to store prompts, responses, arguments and tool results. Model thinking and exception messages are excluded. Non-text content is represented by a placeholder.

Each response creates a step, even during streaming. Results reference the call in the same step. Missing provider IDs use deterministic local IDs and same-name results follow declaration order. Unmatched observations are skipped. Malformed argument objects are flagged without copying the raw payload. Missing token counts suppress the corresponding total. The exporter never estimates cost.

This is an invocation trace. It does not reconstruct previous chat history, execute tools during export, or embed nested invocations. Register on child services separately to capture their traces. Check the capture policy before sharing exported files.

## Test from the repository root

```sh
mvn -pl langchain4j-atif -am -DembeddingsSkipDownload=true -Dtest=AtifExporterTest -Dsurefire.failIfNoSpecifiedTests=false test
```

The tests use deterministic chat models and local Java tools. No provider credentials are needed.
