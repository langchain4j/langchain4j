---
sidebar_position: 3
---

# Judge0

https://github.com/judge0/judge0

## Maven Dependency

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-code-execution-engine-judge0</artifactId>
    <version>1.24.1-beta34</version>
</dependency>
```

## APIs

- `Judge0JavaScriptEngine`
- `Judge0JavaScriptExecutionTool`

## Self-hosted Judge0

By default, `Judge0JavaScriptExecutionTool` calls Judge0 CE on RapidAPI. To use your own Judge0 server, or another
Judge0-compatible API, set its base URL. The API key is then optional and is sent in the `X-Auth-Token` header:

```java
Judge0JavaScriptExecutionTool tool = Judge0JavaScriptExecutionTool.builder()
        .baseUrl("http://localhost:2358")
        .apiKey(System.getenv("JUDGE0_AUTH_TOKEN")) // optional
        .languageId(63) // JavaScript's ID on this server
        .build();
```

The tool sends JavaScript as language ID 102, its ID on Judge0 CE on RapidAPI. A server running the open-source Judge0 release may
number it differently (63 in Judge0 1.13.1), so set `languageId` to the ID its `/languages` endpoint lists for JavaScript.


## Examples

- [ServiceWithDynamicToolsExample](https://github.com/langchain4j/langchain4j-examples/blob/main/other-examples/src/main/java/ServiceWithDynamicToolsExample.java)
