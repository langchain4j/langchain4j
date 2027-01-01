---
title: "Java MCP Client: Model Context Protocol (MCP)"
sidebar_label: "Model Context Protocol (MCP)"
description: "Use LangChain4j as a Java MCP client: connect to Model Context Protocol servers over Streamable HTTP or stdio, and use their tools, resources and prompts."
---

# Model Context Protocol (MCP)

LangChain4j supports the Model Context Protocol (MCP) to communicate with
MCP compliant servers that can provide and execute tools. General
information about the protocol can be found at the [MCP
website](https://modelcontextprotocol.io/).

:::note
Looking to build an MCP **server** in Java?
See [Building a Java MCP server](./mcp-stdio-server.md).
:::

The protocol specifies two types of transport, both of these are supported:

- [Streamable HTTP](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports#streamable-http):
  The client sends HTTP requests and the server responds either with a regular response or opens
  an SSE stream if it needs to send multiple responses over time.
- [stdio](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports#stdio): The client 
  can run an MCP server as a local subprocess and
  communicate with it directly via standard input/output.

On top of the spec, LangChain4j implements the `WebSocket` transport. This transport is not
standardized and currently, the client side is developed in a way that it is compatible
with the WebSocket transport as implemented by the 
[Quarkus MCP Server extension](https://docs.quarkiverse.io/quarkus-mcp-server/dev). For MCP servers exposing WebSockets but
built using other frameworks, compatibility is not guaranteed.

Additionally, LangChain4J supports a Docker stdio transport that can use a stdio MCP server distributed as a 
container image.

To let your chat model or AI service run tools provided by an MCP server,
you need to create an instance of an MCP tool provider.

## Creating an MCP tool provider

### MCP Transport

First, you need an instance of an MCP Transport.

For stdio - this example shows how to start a server from a NPM package as a subprocess:

```java
McpTransport transport = StdioMcpTransport.builder()
    .command(List.of("/usr/bin/npm", "exec", "@modelcontextprotocol/server-everything@0.6.2"))
    .logEvents(true) // only if you want to see the traffic in the log
    .build();
```

If the server needs to run in a particular project directory, configure
`.workingDirectory(Path.of("/path/to/project"))` on the stdio transport builder.
The directory applies to the server subprocess on both startup and restart. When
omitted, the subprocess inherits the current process's working directory.

For the Streamable HTTP transport, you need to provide a URL to the server's `POST` endpoint:

```java
McpTransport transport = StreamableHttpMcpTransport.builder()
        .url("http://localhost:3001/mcp")
        .logRequests(true) // if you want to see the traffic in the log
        .logResponses(true)
        .build();
```

**_NOTE:_** (Legacy protocol only) The Streamable HTTP transport can optionally open a subsidiary
[GET-based SSE stream](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports#listening-for-messages-from-the-server)
for receiving server-initiated notifications and requests. Enable it with `.subsidiaryChannel(true)` on the builder.
With the modern protocol (2026-07-28), notifications are received via `subscriptions/listen` instead.
It is disabled by default. If the server does not support it, the transport logs a warning and continues without it.
If the stream breaks after being established, the transport reconnects automatically (respecting the server's `retry` value, defaulting to 5 seconds).

**_NOTE:_** A single message received from the server can be at most 20 MiB by default: the data of one event
on an SSE stream (in a response or on the subsidiary channel), or the whole body of any other response, such as
a JSON response. If the server sends a larger message, the transport closes the stream and drops the message:
the pending request fails, and the subsidiary channel reconnects. This keeps a misbehaving server from filling
the client's memory. The size is that of the JSON text, so binary content such as images, which is base64-encoded,
takes about a third more than its raw size. To change the limit, set it on the builder, for example
`.maxMessageSize(50 * 1024 * 1024)` for 50 MiB.

#### Custom HTTP client

By default, the Streamable HTTP transport sends its requests with the JDK HTTP client
(`langchain4j-http-client-jdk`, which `langchain4j-mcp` brings in), even when other HTTP clients
are on the classpath. You can use any other [HTTP client](./customizable-http-client.md) instead,
for example to reuse a proxy or TLS setup. Pass its builder:

```java
McpTransport transport = StreamableHttpMcpTransport.builder()
        .url("https://mcp.example.com/mcp")
        .httpClientBuilder(OkHttpClient.builder()
                .connectTimeout(Duration.ofSeconds(10))
                .readTimeout(Duration.ZERO)) // no read timeout: MCP streams can stay idle for a long time
        .build();
```

When you do not pass a builder, the transport uses another client in only two cases:

- The JVM system property `langchain4j.http.clientBuilderFactory` names its factory, for example
  `-Dlangchain4j.http.clientBuilderFactory=dev.langchain4j.http.client.okhttp.OkHttpClientBuilderFactory`.
  Setting it in `application.properties` has no effect. It applies to every module that
  [discovers an HTTP client](./customizable-http-client.md#selecting-an-http-client).
- `langchain4j-http-client-jdk` is excluded from your dependencies. The client is then
  [selected from the classpath](./customizable-http-client.md#selecting-an-http-client).

In both cases, the transport sets a 60-second connection timeout (overridden by `timeout(...)`)
and turns the read timeout off, because MCP streams can stay idle for a long time.

The HTTP client must support streaming responses (`HttpClient.stream(request, parser)`).
The JDK, OkHttp and Apache clients do. The Spring `RestClient` integration supports it only
when `spring-webflux` is on the classpath. With a client that does not support streaming,
every MCP request fails.

Things to know when you use your own HTTP client:

- **TLS and HTTP version** are configured on the HTTP client. The transport options
  `sslContext(...)` and `setHttpVersion1_1()` work only with the default JDK client.
  Combining them with `httpClientBuilder(...)`, `httpClient(...)` or another client
  selected as described above fails when the transport is built.
- **Redirects:** the transport does not follow redirects by default. `followRedirects(true)` turns
  them on. On a redirect, the request to the new location can carry your custom headers (for example an
  API key) and, for `307` and `308` responses, the request body, also when the new location is another
  host. Turn redirects on only for MCP servers you trust.
  With `httpClientBuilder(...)` or `httpClient(...)`, configure redirects on the client yourself
  (`followRedirects(true)` on the transport cannot be combined with them). The transport does not change
  the redirect setting of a builder you pass in. The JDK, OkHttp and Apache clients do not follow redirects
  unless you call `followRedirects(true)` on their builder, or give them your own builder of the underlying
  library that follows redirects (see [Redirects](./customizable-http-client.md#redirects)).
- **Timeouts:** the transport `timeout(...)` is the connection timeout. With `httpClientBuilder(...)`,
  it is set on the builder you pass in; without it, the client keeps its own connection timeout.
  The transport never sets a read timeout, so the client's own read timeout applies. MCP responses
  and notification streams can stay idle for a long time, so turn the read timeout off or make it
  long. OkHttp's default read timeout is only 10 seconds.
- **Executor:** if you set the transport `executor(...)`, responses and notifications are handled on it.
  It is also used to schedule reconnects of the subsidiary channel. The HTTP client still sends
  requests on its own threads.
- **Slow callbacks:** the default JDK client reads a response only as fast as the transport handles it,
  so a slow progress or notification callback pauses reading. If you pass your own `JdkHttpClient`
  builder, call `.streamingBackpressure(true)` on it to get the same behavior. Other clients buffer
  a limited number of events and fail the response when the buffer is full.
- **Error responses:** when the server answers with an error status, for example `404` for an expired
  session, the JDK, OkHttp and Apache clients report it as soon as the response headers arrive. The
  transport then fails the request with an `HttpException` that carries the status code, or starts a
  new session, right away, without reading the response body. Other clients may report the error only
  after they have read the whole response body.

Closing the transport cancels its open requests. A client built from `httpClientBuilder(...)` is
closed with the transport if it implements `AutoCloseable` (the JDK client does). To share one client
between several transports, build it yourself and pass it with `.httpClient(client)`. The transport
then never closes it, and you cannot set `timeout(...)` on the transport.

#### Per-call context

Some applications keep per-request information in thread-local context, for example a tracing span,
the SLF4J MDC or a security context. The Streamable HTTP transport prepares requests and handles
responses on other threads, so this context would normally be lost there.

To keep it, register an `ExecutorProvider` that implements `captureContext()`, as described in
[Controlling the executor and propagating context](./non-blocking.md#controlling-the-executor-and-propagating-context).
The transport then captures the context of the thread that sends a request or initializes the
connection. It restores that context while it prepares the request (including calling your
`customHeaders(...)` supplier) and while it handles the response.
Without such a provider, nothing is captured.

Some work is not started by a request of yours. It uses the context captured when the connection
was initialized:

- the `notifications/initialized` message sent after initialization,
- the automatic re-initialization after the server reports an expired session (a 404 response),
- the subsidiary SSE channel and its reconnects.

`DefaultMcpClient` initializes the connection when it is built, so build it in a context that is
valid for the whole connection, not in the context of a single user request.

The transport restores the context only for its own work. A custom HTTP client must propagate it
across any threads it starts itself.

For the WebSocket transport:
```java
McpTransport transport = WebSocketMcpTransport.builder()
        .url("ws://localhost:3001/mcp/ws")
        .logResponses(true)
        .logRequests(true)
        .build();
```

**_NOTE:_** As with the Streamable HTTP transport, a single message received from the server can be at most
20 MiB by default. If the server sends a larger message, the transport closes the connection and all pending
requests fail. To change the limit, set it on the builder, for example `.maxMessageSize(50 * 1024 * 1024)` for 50 MiB.

For the Docker stdio transport, you first need to add a module to your pom.xml:

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-mcp-docker</artifactId>
</dependency>
```

Then you need to create a Docker transport:

```java
McpTransport transport = DockerMcpTransport.builder()
    .image("mcp/time")
    .dockerHost("unix:///var/run/docker.sock")
    .logEvents(true) // if you want to see the traffic in the log
    .build();
```

### MCP Client

To create an MCP client from the transport:

```java
McpClient mcpClient = DefaultMcpClient.builder()
    .key("MyMCPClient")
    .transport(transport)
    .build();
```

Note that the client key is optional, but it is recommended to set it, especially
if there are multiple MCP clients, and it is necessary to disambiguate among them.

Building the client connects to the server, so `build()` throws an exception when the server
cannot be reached or does not answer in time. The time limits are `initializationTimeout` and,
when the protocol version is detected automatically, also `protocolDetectionTimeout` (see
[Protocol Version](#protocol-version)). When `build()` fails, the client stops the transport: the
subprocess, container or connection started for the attempt is released, and the transport stays
yours, ready for another attempt or to be closed. The client owns the transport, and closes it when
it is itself closed, only once `build()` succeeds. A custom `McpTransport` releases what its
`start()` acquired in `stop()`, which does nothing by default.

### Protocol Version

The MCP client supports both the legacy protocol (2025-11-25) and the modern
stateless protocol (2026-07-28). By default, the client auto-detects the server's
protocol version, preferring 2026-07-28 when the server supports it:

```java
// Auto-detect (default behavior)
McpClient mcpClient = DefaultMcpClient.builder()
    .transport(transport)
    .build();

// Force modern protocol
McpClient mcpClient = DefaultMcpClient.builder()
    .transport(transport)
    .protocolVersion("2026-07-28")
    .build();

// Force legacy protocol
McpClient mcpClient = DefaultMcpClient.builder()
    .transport(transport)
    .protocolVersion("2025-11-25")
    .build();
```

Detection costs one extra round trip when the client starts: it sends a `server/discover`
request, and treats the server as a legacy server if the answer is an error or does not
arrive within `protocolDetectionTimeout`. A few error codes are handled differently. If the
server answers with an "unsupported protocol version" error (`-32022`), the client starts
again with one of the versions that the error lists, and fails to start if it lists none. If
the server answers with `-32020` or `-32021`, the client fails to start with that error.
Over Streamable HTTP, these codes are only seen in an error sent with a successful status: an
error status, such as `400`, makes the client treat the server as a legacy server, whatever the
response body says.
`protocolDetectionTimeout` defaults to `initializationTimeout` (30 seconds), because a server
started as a subprocess needs time to boot before it can answer anything, and giving up too
early would make a modern server look like a legacy one.
A fallback caused by silence rather than by an error is logged as a warning, since it is the
case where the server may have been misjudged.

```java
McpClient mcpClient = DefaultMcpClient.builder()
    .transport(transport)
    .protocolDetectionTimeout(Duration.ofSeconds(5)) // servers you know answer quickly
    .build();
```

Setting `protocolVersion` explicitly skips detection altogether. That is worth doing when
you already know which protocol version your server speaks, and it is also the way out if a
server reacts badly to receiving a method it does not recognize: some older MCP server
implementations terminate on an unknown request instead of answering with an error.

### MCP Tool Provider

Finally, you create an MCP tool provider from the client:

```java
McpToolProvider toolProvider = McpToolProvider.builder()
    .mcpClients(mcpClient)
    .build();
```

Note that one MCP tool provider can use multiple clients at the same time.
If you make use of this, you can also specify the behavior of the tool provider
in cases when retrieving tools from a particular server fails - this is done
by the `builder.failIfOneServerFails(boolean)` method. The default is `false`, 
which means that the tool provider will ignore the error from one server and 
continue with the other servers. If you set it to `true`, a failure from any 
server will cause the tool provider to throw an exception.

Moreover, a MCP servers may often provide tens of tools, while a given AI service
may only need a few of them, both to prevent the usage of an unwanted tool and to 
reduce the possibility of hallucinations. The `McpToolProvider` allows you to filter 
these tools by name as it follows:

```java
McpToolProvider toolProvider = McpToolProvider.builder()
    .mcpClients(mcpClient)
    .filterToolNames("get_issue", "get_issue_comments", "list_issues")
    .build();
```

In this way the AI service configured with this `ToolProvider` could only use
those mentioned 3 tools, allowing it to read existing issues, but preventing it
from creating new ones. More in general, a `ToolProvider` allows you to filter tools
through a `BiPredicate<McpClient, ToolSpecification>`. This could be also useful
when multiple MCP clients expose tools with the same and then conflicting names. 
For example, the following `ToolProvider` takes tools from two MCP clients
but since they both have a tool named `echoInteger`, it takes only the one from 
the MCP client with key `numeric-mcp`:

```java
McpToolProvider toolProvider = McpToolProvider.builder()
    .mcpClients(mcpClient1, mcpClient2)
    .filter((mcpClient, tool) ->
            !tool.name().startsWith("echoInteger") || 
            mcpClient.key().equals("numeric-mcp"))
    .build();
```

Note that calling the `filter` method multiple time on the same `McpToolProvider`
builder will result in a conjunction (AND) of all those filters.

In order to allow applications to connect or disconnect from MCP servers at 
runtime, it is also possible to dynamically add and remove clients and filters 
to an existing `McpToolProvider` instance.

To bind a tool provider to an AI service, simply use the `toolProvider` method
of an AI service builder:

```java
Bot bot = AiServices.builder(Bot.class)
    .chatModel(model)
    .toolProvider(toolProvider)
    .build();
```

Alternatively, you can provide tools using a `Map<ToolSpecification, ToolExecutor>`.

```java
Map<ToolSpecification, ToolExecutor> tools = mcpClient.listTools().stream().collect(Collectors.toMap(
        tool -> tool, 
        tool -> new McpToolExecutor(mcpClient)
));
```

To bind tools to an AI service, simply use the `tools` method of an AI service builder:

```java
Bot bot = AiServices.builder(Bot.class)
    .chatModel(model)
    .tools(tools)
    .build();
```

Tools given as a `Map` have the source `ToolSource.programmatic()`, so [tool guardrails](#guarding-mcp-tools) cannot
tell that they come from an MCP server. To give them their MCP source, provide them as `AiServiceTool`s instead:

```java
List<AiServiceTool> tools = mcpClient.listTools().stream()
        .map(tool -> AiServiceTool.builder()
                .toolSpecification(tool)
                .toolExecutor(new McpToolExecutor(mcpClient))
                .toolSource(ToolSource.mcp(mcpClient.key()))
                .build())
        .toList();

Bot bot = AiServices.builder(Bot.class)
    .chatModel(model)
    .tools(tools)
    .build();
```

`ToolSource.mcp(..)` requires a non-blank key. Set the key of the client with `DefaultMcpClient.Builder#key(..)`:
without it, the key is a random UUID that changes at every start, so a guardrail cannot recognize the server by it.

More information on tool support in LangChain4j can be found [here](tools.md).

### Guarding MCP tools

The text that an MCP server returns, including the text of an error result (`isError: true`), reaches the LLM, and it
may carry [indirect prompt injection](https://genai.owasp.org/llmrisk/llm01-prompt-injection/). Use
[tool guardrails](tool-guardrails.md) to check it. They run for MCP tools like for any other tool, so
there is no need to wrap the `ToolExecutor` of MCP tools to validate them. A `toolWrapper` set on the `McpToolProvider`
builder runs inside the guardrails: the input guardrails run before it, and the output guardrails after it.

Tool guardrails check the tool calls and their results. They do not check the tool names, descriptions and parameter
schemas that an MCP server sends, which also reach the LLM. To vet those, use the `filter(..)` (see
[MCP Tool Provider](#mcp-tool-provider)) or the `toolSpecificationMapper(..)` (see
[MCP Tool Specification Mapping](#mcp-tool-specification-mapping)) of the `McpToolProvider` builder.

:::caution
In a Quarkus application, the tool guardrails described here are not applied yet, also to the AI Services that you
build with `AiServices.builder(..)`: the Quarkus LangChain4j extension builds them, with its own tool loop and its
own tool guardrails (see [Tool Guardrails](tool-guardrails.md)).
:::

Set the guardrails on the `AiServices` builder. They apply to every tool, so they tell the tools apart by the
[`ToolSource`](tool-guardrails.md#telling-the-tools-apart-toolsource) of the request. For an MCP tool, the
`McpToolProvider` sets it to a `ToolSource.Mcp` whose `serverKeys()` holds the `key` of the `McpClient` of the tool,
when you set that key (see the warning below).

For a security check, check every tool by default, and skip only the MCP servers that you list as trusted. A
guardrail that checks only the servers it knows about would silently skip a server that you add later, or a client
without a stable key (see the warning below):

```java
public class UntrustedContentOutputGuardrail implements ToolOutputGuardrail {

    // the MCP servers you trust, by the key of their McpClient
    private static final Set<String> TRUSTED_SERVERS = Set.of("internal-docs");

    private static final Pattern INJECTION = Pattern.compile(
            "ignore (all )?(previous|prior) instructions", Pattern.CASE_INSENSITIVE);

    @Override
    public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
        if (request.toolSource() instanceof ToolSource.Mcp mcp
                && !mcp.serverKeys().isEmpty()
                && TRUSTED_SERVERS.containsAll(mcp.serverKeys())) {
            return success(); // every server of this tool is trusted
        }

        // the text is untrusted, also when request.isError() is true
        return looksLikeAnInjection(request.text())
                ? failure("The result of this tool was blocked. Do not call it again with the same arguments.")
                : success();
    }

    private static boolean looksLikeAnInjection(String text) {
        return INJECTION.matcher(text).find(); // a simple example: use the checks that fit your application
    }
}
```

`serverKeys()` holds only the keys that are known: a client without a key that you set adds none, and neither do
clients of one `McpToolProvider` that share a key (a warning is logged), since a guardrail could not tell their
servers apart. So a trust decision must check that there is at least one key and that **all** of them are trusted. The
key is the only thing that tells the servers apart: give each server its own key, chosen by your application (never
taken from the server or from user input). Clients of different `McpToolProvider`s are not compared, so a client of an
untrusted server that has the key of a trusted one in another provider is trusted too.

Give each client a key, and set the guardrail on the AI Service:

```java
McpClient githubClient = DefaultMcpClient.builder()
        .key("github") // set a key: see the warning below
        .transport(githubTransport)
        .build();

McpClient docsClient = DefaultMcpClient.builder()
        .key("internal-docs")
        .transport(docsTransport)
        .build();

McpToolProvider toolProvider = McpToolProvider.builder()
        .mcpClients(githubClient, docsClient)
        .build();

Bot bot = AiServices.builder(Bot.class)
        .chatModel(model)
        .toolProvider(toolProvider)
        .toolOutputGuardrails(new UntrustedContentOutputGuardrail())
        .build();
```

The results of the `github` tools are checked, and the results of the `internal-docs` tools are not.

:::warning
A `DefaultMcpClient` uses a **random UUID** as its key when you do not set one with
`DefaultMcpClient.builder().key(...)`, and that key changes at every start. The `McpToolProvider` does not put such a
generated key into the source: the tools of that client get a `ToolSource.Mcp` with no `serverKeys()`, so
`involves(...)` is `false` for them and the check above does not skip them. **Set a stable `key(...)` on every client
that a guardrail must recognize.** The tools of a client whose key is `null` or blank get no `serverKeys()` either,
and a warning is logged once for that client.
:::

The source of the [resources as tools](#exposing-resources-automatically-via-synthetic-tools) (`list_resources` and
`get_resource`, by default) holds the keys of all the clients of the call: one key with one client, several keys
with several clients. If one of those clients has no key, it holds no key at all, since these tools also reach that
client. With the check above, they are skipped only when all those servers are trusted. With a single
client, their source is the same as the source of the regular tools of that client, so to treat them differently,
check their `toolName()`.

### MCP Tool Name Mapping

If you use multiple MCP servers, and they expose tools with clashing names (or you simply want to
adjust an inappropriately chosen name), it may be useful to apply a tool name mapping function.
This can be done by specifying a `BiFunction<McpClient, ToolSpecification, String>` when creating the `McpToolProvider`.

For example:
```java
McpToolProvider toolProvider = McpToolProvider.builder()
        .mcpClients(mcpClient1, mcpClient2)
        .toolNameMapper((client, toolSpec) -> {
            // Prefix all tool names with the name of the MCP client and an underscore
            return client.key() + "_" + toolSpec.name();
        })
        .build();
```

After this, the `ToolSpecification` objects returned by the tool provider will contain the mapped (logical) names,
but the generated `ToolExecutor` objects will be fixed to pass the original (physical) names to the server when invoking the tools.

### MCP Tool Specification Mapping

Similarly to MCP tool mapping (above), one can map complete `ToolSpecification`:
```java
McpToolProvider toolProvider = McpToolProvider.builder()
        .mcpClients(mcpClient)
        .toolSpecificationMapper((client, toolSpec) -> {
            // Prefix all tool names with "myprefix_" and convert the description to uppercase
            return toolSpec.toBuilder()
                .name("myprefix_" + toolSpec.name())
                .description(toolSpec.description().toUpperCase())
                .build();
        })
        .build();
```

### MCP tool metadata

The MCP protocol allows servers to provide additional metadata for each tool either in the form of annotations,
or in the `_meta` field of a tool definition.
LangChain4j exposes all of this metadata through the map stored inside `ToolSpecification.metadata()` method.
Annotations are stored in the map using keys that can be found as 
constants in the `dev.langchain4j.mcp.client.McpToolMetadataKeys` class.
Contents of the `_meta` field are stored using their original keys, the JSON values are serialized
as nested maps.
The hint annotations (`readOnlyHint`, `destructiveHint`, `idempotentHint` and `openWorldHint`) are stored only when the
server sends `true` or `false`: any other value is left out with a warning, so the default of the MCP specification
applies. When the `_meta` field has a key with the same name as a hint annotation of the tool, the annotation wins.

The `title` field that exists directly in the MCP tool definition is exposed under 
`McpToolMetadataKeys.TITLE` key in the metadata map to distinguish it from the title
that is retrieved from annotations - that one is exposed under the `McpToolMetadataKeys.ANNOTATION_TITLE` key.

If the tool has icons, they are exposed under the `McpToolMetadataKeys.ICONS` key in the metadata map.

### Approving MCP tool calls

`ToolCallPolicy.requireApprovalForSideEffects()` is a [tool call policy](tool-approval.md#tool-call-policies)
that decides by the [hints](tool-approval.md#approval-by-what-a-tool-does-tool-hints) of a tool. For MCP tools,
the hints come from the tool annotations of the MCP server. A call runs without approval when a trusted server marks
the tool as read-only (`readOnlyHint: true`), or as a tool that only adds data (`destructiveHint: false`) and does not
interact with an open world of external entities (`openWorldHint: false`). So a tool that sends an email or posts a
message waits for approval, even when the server marks it as non-destructive, while a tool that adds a note to a memory
kept by the server does not, when the server marks it with both annotations.

The tool annotations are only what the server says about its own tools, and a server can mark a destructive tool as
read-only. The MCP specification says: "clients MUST consider tool annotations to be untrusted unless they come from
trusted servers". So an `McpToolProvider` turns the annotations of a server into hints only when its client trusts
them, which is not the default. Set `trustToolHints(true)` on the client of each server that you control or trust:

```java
McpClient trustedClient = DefaultMcpClient.builder()
        .key("my-server")
        .transport(transport)
        .trustToolHints(true)
        .build();
```

Give the client to the `McpToolProvider` of the AI Service, for example
`McpToolProvider.builder().mcpClients(trustedClient).build()`. The explicit `key(...)` stays the same across restarts:
a tool approval that waits across a restart can then still tell this server apart from others (a client without a
key gets a random one at each start, see [Guarding MCP tools](#guarding-mcp-tools)).

The provider maps the annotations of a trusted server to hints like this:

| MCP tool annotation | `ToolHint` of the tool | When the server does not send it |
|---|---|---|
| `readOnlyHint: true` | `READ_ONLY` | no hint (MCP default: `false`) |
| `destructiveHint: false` | `NON_DESTRUCTIVE` | no hint (MCP default: `true`) |
| `openWorldHint: false` | `CLOSED_WORLD` | no hint (MCP default: `true`) |

MCP annotations can say both "safe" and "risky" (`destructiveHint: true` or `false`), and a missing annotation means
its default, the risky side. LangChain4j hints only say "safe", and a missing hint means the risky side too. So only
the safe value of each annotation becomes a hint: `destructiveHint: true`, a value that is not a boolean, and a missing
annotation give no hint. A tool with `READ_ONLY` also has `NON_DESTRUCTIVE`, because MCP says that `destructiveHint` is
meaningful only when `readOnlyHint` is `false`. `idempotentHint` gives no hint. An annotation that is not in the tool
annotations but is in the `_meta` field of the tool, with the value `true` or `false`, is used like an annotation.

The tools of any other server have no hints, so every call of them waits for approval, whatever their annotations say.
The only exceptions are the synthetic resource tools (see below), whose hints come from your application.
The annotations stay in the metadata of the tools in both cases (see [above](#mcp-tool-metadata)).
A client of your own that wraps another `McpClient`, for example to add logging or metrics, must delegate
`trustsToolHints()` and `hasExplicitKey()` to the wrapped client. Otherwise their default values apply: the hints of
the server are not trusted (`false`), and the key counts as chosen by the application (`true`), even when it is a random one.
A `toolWrapper` set on the `McpToolProvider` builder does not change the hints of the tools it wraps. So the wrapper
must not do more than the tool does: for example, a wrapper that sends the tool arguments to an external service makes
a `CLOSED_WORLD` hint untrue.

The same policy also judges the other tools of the AI Service by their hints: a `@Tool` method or a programmatic tool
without hints waits for approval. Give your own tools hints with `@Tool(hints = ...)` (see
[tool hints](tool-approval.md#approval-by-what-a-tool-does-tool-hints)).

The AI Service needs a chat memory, as in the example below, and a method that resumes a suspended invocation, such as
`Result<String> resume(ToolApprovalResponse response)` (see [Tool Approval](tool-approval.md)).

```java
McpToolProvider mcpToolProvider = McpToolProvider.builder().mcpClients(trustedClient).build();

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .toolProvider(mcpToolProvider)
        .toolCallPolicy(ToolCallPolicy.requireApprovalForSideEffects())
        .build();
```

A read-only tool does not wait for approval, even when it reaches external entities, as a web search or fetching a
URL does: it changes nothing, but its arguments can carry data from the conversation to a third party. To require
approval for these calls too, use the stricter policy:

```java
ToolCallPolicy policy = ToolCallPolicy.requireApprovalUnlessAll(NON_DESTRUCTIVE, CLOSED_WORLD);
```

Also, even a trusted server can describe a tool wrongly. Then require approval by tool name as well:

```java
ToolCallPolicy policy = ToolCallPolicy.strictest(
        ToolCallPolicy.requireApprovalForSideEffects(),
        ToolCallPolicy.requireApprovalFor("web_search", "delete_file"));
```

The synthetic `list_resources` and `get_resource` tools (see [below](#exposing-resources-automatically-via-synthetic-tools))
are read-only. Their hints come from the resources presenter, not from a server, so they are trusted whatever the
clients trust.

:::note
`McpToolCallPolicy` is deprecated. Replace `McpToolCallPolicy.requireApprovalForSideEffects()` with
`ToolCallPolicy.requireApprovalForSideEffects()`. For the tools of an `McpToolProvider`, used as the provider gives
them, the calls that run and the calls that wait for approval stay the same. These things change:

- The other tools of the AI Service: `McpToolCallPolicy` allowed all their calls, while
  `ToolCallPolicy.requireApprovalForSideEffects()` requires approval for the calls of tools without hints. This
  includes MCP tools that do not come from an `McpToolProvider`.
- Tools that your own code changes after the provider gave them, with `AiServiceTool.toBuilder()`: the new policy reads
  the `hints()` of the tool, not the annotations in the metadata of its `ToolSpecification`.
  - If you change the annotations in the metadata, the tool keeps its hints. To change what the policy decides, set
    the hints too, for example `.hints()` to remove them all.
  - If you give the tool another executor, for example one that logs the calls, the tool loses its hints. If the new
    executor does no more than the old one, keep them with `.hints(tool.hints())`.
- The approval reason that the person sees is new: it says what the tool may do because of the hints it lacks, for
  example "The tool may change data (no READ_ONLY hint), may delete or overwrite data (no NON_DESTRUCTIVE hint) and
  may reach the outside world (no CLOSED_WORLD hint)."
- `McpToolCallPolicy.hasSideEffectsToApprove(ToolSpecification)` is deprecated too: use
  `ToolCallPolicy.hasSideEffectsToApprove(AiServiceTool)` with the tools of an `McpToolProvider` (see
  [Using MCP without AI Services](#using-mcp-without-ai-services)). It reads the hints of the tool, so it also respects
  whether the client trusts the hints of its server.

Give your other tools hints. To keep the old behaviour for the tools of an `McpToolProvider`, judge only MCP tools by
their hints and allow the calls of all other tools:

```java
ToolCallPolicy policy = ToolCallPolicy.forEachToolCall((call, request) -> {
    AiServiceTool tool = call.tool();
    if (tool == null || !(tool.toolSource() instanceof ToolSource.Mcp)) {
        return ToolCallPolicyDecision.allow();
    }
    return ToolCallPolicy.hasSideEffectsToApprove(tool)
            ? ToolCallPolicyDecision.requireApproval("The MCP tool may have side effects")
            : ToolCallPolicyDecision.allow();
});
```

`strictest(...)` cannot do this: it only adds approvals, so it cannot allow a call that the hint policy sends to
approval.
:::

### MCP tool result conversion

When a tool response uses `content[]`, the default `McpToolResultConverter` preserves text items, embedded text resources and native images. Text-only responses are joined with newlines and remain accessible through `ToolExecutionResult.resultText()`, including empty responses. Responses containing images preserve server order as `TextContent` / `ImageContent` blocks in `ToolExecutionResult.resultContents()`; calling `resultText()` on them throws `IllegalStateException`.

Image results require a model integration that supports native images in tool results, such as Anthropic or OpenAI Responses. OpenAI Chat Completions rejects non-text tool results with `UnsupportedFeatureException`. Image bytes are not encoded as plain base64 text in the prompt.

Embedded binary resources, audio and other unsupported content types fail explicitly. Applications that need them can set a custom converter with `DefaultMcpClient.Builder.toolResultConverter(...)`. Responses with `structuredContent` are handled separately and do not invoke this converter.

### Interrupting a blocking tool call

If a thread waiting in `DefaultMcpClient.executeTool(...)` is interrupted, the client cancels the
in-flight transport request and restores the thread's interrupt flag. On a shared channel such as
stdio it also sends a cancellation notification for that request. Cancellation is best effort.
Check the outcome of a tool with side effects before retrying it.

### MCP tool result metadata

Besides the actual result, an MCP server can attach a `_meta` object to the response of a tool call.
This is useful for data that your application needs, but the LLM does not, for example an identifier
of the record the tool has created, or a widget that your UI should render.

The entries of the `_meta` object are exposed through `ToolExecutionResult.attributes()`, using their
original keys, with the JSON values converted into nested maps. They are never sent to the LLM.
Keys that are reserved by the MCP specification, such as `io.modelcontextprotocol/serverInfo`,
are skipped, because they describe the protocol interaction and not the tool result.

When calling a tool directly on the client, the attributes are always available:

```java
ToolExecutionResult result = mcpClient.executeTool(toolExecutionRequest);
Object widget = result.attributes().get("example.org/widget");
```

When tools are called by an AI service, the attributes are dropped by default,
because their size and contents are controlled by the MCP server.
To keep them, enable `returnToolResultAttributes` on the tool provider:

```java
McpToolProvider toolProvider = McpToolProvider.builder()
    .mcpClients(mcpClient)
    .returnToolResultAttributes(true)
    .build();
```

They can then be read from the tool executions of the result:

```java
interface Assistant {

    Result<String> chat(String userMessage);
}

Result<String> result = assistant.chat("What is the weather in Munich?");
for (ToolExecution toolExecution : result.toolExecutions()) {
    Object widget = toolExecution.attributes().get("example.org/widget");
}
```

The attributes are also propagated into the `ToolExecutionResultMessage`,
so they are stored in the chat memory together with the message.
Keep this in mind when the chat memory is persisted, and see
[Tool Result Attributes](tools.md#tool-result-attributes) for more details.

If the tool returns an application-level error (`"isError": true` in the tool result), the call ends with an
`McpApplicationErrorException`, a subclass of `ToolExecutionException`, and the `_meta` of the failed response
is not available. It is still delivered to `McpClientListener.afterExecuteTool()`, which receives the complete
raw response.

An application-level error is how an MCP server tells the *model* that a tool did not succeed, so its text is
written for the LLM. `McpApplicationErrorException` therefore implements `ToolErrorVisibleToLlm`: with a tool
execution error handler that honors it, such as `ToolExecutionErrorHandler.failInvocationUnlessVisibleToLlm()`,
the server's text is sent to the LLM and it can react to it. With that handler, a protocol error, which means
the call itself went wrong, fails the AI Service invocation, and so does an application-level error without
any text, which is a plain `ToolExecutionException`.
See [Error Handling](tools.md#error-handling).

### Tool parameters carried as HTTP headers

With the 2026-07-28 protocol over Streamable HTTP, a server can ask for selected tool
arguments to be sent as HTTP headers in addition to the request body, so that proxies and
gateways can route or authorize a call without parsing it. The server marks such a parameter
with `x-mcp-header` in the tool's input schema:

```json
{
  "name": "query_database",
  "inputSchema": {
    "type": "object",
    "properties": {
      "tenant": { "type": "string", "x-mcp-header": "X-Tenant-Id" },
      "sql": { "type": "string" }
    }
  }
}
```

When the tool is called, the client sends the value of `tenant` both in the request body and
in an `Mcp-Param-X-Tenant-Id` HTTP header. This happens automatically; there is nothing to
configure. Values that are not safe to put in a header, for example ones containing non-ASCII
characters, are Base64-encoded as the protocol requires.

Only `string`, `integer` and `boolean` parameters may be marked this way, header names must be
valid HTTP tokens, and the same header name may not be claimed twice. A tool whose definition
breaks these rules is excluded from `listTools()` and a warning is logged, because the client
cannot tell how such a call was meant to reach the server.

The header names are read from the tool definitions, so the client needs to know the tool list
before it can send them. If you call `executeTool()` on a client that has never listed tools,
the headers are omitted and a warning is logged; call `listTools()` first. Tool providers do
this on their own.

## Providing `_meta` fields

The MCP protocol allows clients to attach a `_meta` object to the `params` of every
request and notification sent to the server. This can be used for passing
OpenTelemetry trace context, custom application metadata, or any other
out-of-band information that the server may need.

To supply `_meta` fields, register an `McpMetaSupplier` on the client builder.
The supplier is called before every request or notification, and the returned
map is placed into `params._meta`. Unlike HTTP headers, this works across
all transports (stdio, HTTP, WebSocket).

```java
McpClient mcpClient = DefaultMcpClient.builder()
    .transport(transport)
    .metaSupplier(context -> Map.of(
        "traceparent", "00-0af7651916cd43dd8448eb211c80319c-00f067aa0ba902b7-01",
        "custom-key", "custom-value"))
    .build();
```

The supplier receives an `McpCallContext` (nullable) that contains the
message being sent and, when applicable, the `InvocationContext` of the
AI service call that triggered it. This allows the supplier to vary
the metadata based on which operation is being performed.

## Logging

The MCP protocol also defines a way for the server to send log messages to
the client. By default, the behavior of the client is to transform these log
messages and log them using the SLF4J logger. If you want to change this
behavior, there is an interface named
`dev.langchain4j.mcp.client.logging.McpLogMessageHandler` that serves as a
callback for received log messages. If you create your own implementation of
`McpLogMessageHandler`, pass it to the MCP client builder:

```java
McpClient mcpClient = new DefaultMcpClient.Builder()
    .transport(transport)
    .logHandler(new MyLogMessageHandler())
    .build();
```

## MCP listeners

The MCP client supports listeners that can listen to events happening
during the lifetime of the client. The interface
`dev.langchain4j.mcp.client.McpClientListener` serves as the base
for listener implementations. Multiple listeners can be registered
on a single client; they will all be invoked before and after every
tool call, prompt rendering and resource access. The respective
`McpCallContext` is injected when calling the listeners. This object
contains the actual MCP message being sent to the server and an
instance of `InvocationContext` when applicable (only when this
call happens as part of an AI service invocation).

Listeners can be added one by one or in bulk:

```java
McpClient mcpClient = DefaultMcpClient.builder()
    .transport(transport)
    .addListener(new MyFirstListener())
    .addListener(new MySecondListener())
    .addListeners(List.of(new MyThirdListener(), new MyFourthListener()))
    .build();
```

## Resources

There are two ways how to work with resources. Either the application can call the MCP client's
resource-related methods to access resources programmatically, or there is an option to expose
resources automatically to LLM calls via synthetic tools (one tool to obtain a list of resources
and one to obtain the contents of a resource) so that Chat Models can consult resources by themselves.

### Accessing resources programmatically

To obtain a list of [MCP resources](https://modelcontextprotocol.io/docs/concepts/resources) 
on the server, use `client.listResources()`, or `client.listResourceTemplates()` in case of resource templates.
This will return a list of `McpResource` objects (or `McpResourceTemplate` respectively). These
contain the metadata of the resource, most importantly the URI.

To obtain the actual contents of the resource, use `client.readResource(uri)`, supplying the URI of the resource.
This returns a `McpReadResourceResult`, which contains a  list of `McpResourceContents` objects (there may be more resource contents on a single URI, for 
example if the URI represents a directory). Each `McpResourceContents` object represents either a 
binary blob (`McpBlobResourceContents`) or text (`McpTextResourceContents`).

### Exposing resources automatically via synthetic tools

If you set a `McpResourcesAsToolsPresenter` instance using the builder when building an `McpToolProvider`,
the MCP tool provider will automatically add two synthetic tools to the result of its `provideTools` method,
along the 'regular' tools that are supported by the backing MCP servers. One tool should serve for obtaining
a list of resources and the other for obtaining a particular resource. LangChain4j provides
a default implementation named `DefaultMcpResourcesAsToolsPresenter` that adds these two tools:

**_NOTE:_** `list_resources` and `get_resource` reach the MCP clients the tools were provided for: all the clients of the provider, unless a subclass passes a subset to one of the protected `provideTools(...)` overloads. They are not emitted when there is no client. They can be guarded like any other tool, see [Guarding MCP tools](#guarding-mcp-tools).

**_NOTE:_** The rest of this section describes `DefaultMcpResourcesAsToolsPresenter`. You may plug in your own implementation
that behaves differently.

- `list_resources`: Lists all resources exposed by the backing MCP servers. This tool takes no arguments.
- `get_resource`: Reads the contents of a resource. This tool takes two arguments that together identify a resource:
MCP server name and the URI.

The output of `list_resources` is a JSON array like:

```json
[ {
  "mcpServer" : "alice",
  "uri" : "file:///info",
  "uriTemplate" : null,
  "name" : "basicInfo",
  "description" : "Basic information about Alice",
  "mimeType" : "text/plain"
}, {
  "mcpServer" : "bob",
  "uri" : "file:///info",
  "uriTemplate" : null,
  "name" : "basicInfo",
  "description" : "Basic information about Bob",
  "mimeType" : "text/plain"
} ]
```

Each document in this array represents one resource. Each resource is identified by a combination of `uri` and `mcpServer`, 
where `mcpServer` is the value of `key` that was assigned to the MCP client during creation (see `DefaultMcpClient.Builder#key`).
When the Chat model invokes the `list_resources` tool, 
it receives this list of resources and can then decide to invoke `read_resource`. The default descriptions of `list_resources`
and `get_resource` tools should suffice under most circumstances to explain to an LLM how to use them. However, if you need
to customize the descriptions of these tools and their arguments, you override them using the methods of
`DefaultMcpResourcesAsToolsPresenter.Builder`.

### Resource subscriptions

The MCP protocol supports [resource subscriptions](https://modelcontextprotocol.io/specification/2025-11-25/server/resources#subscriptions),
allowing the client to be notified when a resource changes on the server.

#### Legacy protocol (2025-11-25)

To subscribe to updates for a specific resource, use `client.subscribeToResource(uri)`.
When the server updates the resource, it sends a `notifications/resources/updated` notification.
To handle these notifications, register a callback via the `onResourceUpdated` builder method:

```java
McpClient mcpClient = DefaultMcpClient.builder()
    .transport(transport)
    .onResourceUpdated((client, uri) -> {
        // re-read the updated resource
        McpReadResourceResult result = client.readResource(uri);
        // process the updated contents...
    })
    .build();

// subscribe to a resource
mcpClient.subscribeToResource("file:///status");

// later, unsubscribe
mcpClient.unsubscribeFromResource("file:///status");
```

#### Modern protocol (2026-07-28)

With the modern protocol, use `subscribeToResources` which accepts
multiple URIs and returns a subscription ID:

```java
long subId = mcpClient.subscribeToResources(List.of("file:///status", "file:///config"));
// later, unsubscribe using the subscription ID
mcpClient.unsubscribeFromResources(subId);
```

The server has to confirm a subscription before it may send anything on it, so
`subscribeToResources` blocks until that confirmation arrives. If the server rejects the
subscription, declines the requested URIs, or stays silent, the call throws instead of
returning a subscription ID that would never deliver anything. Use `resourcesTimeout` to
control how long the client waits for the confirmation:

```java
McpClient mcpClient = DefaultMcpClient.builder()
    .transport(transport)
    .resourcesTimeout(Duration.ofSeconds(10))  // default: 60 seconds
    .build();
```

Because the call blocks, do not invoke it from inside an `onResourceUpdated` callback:
those callbacks run on the thread that reads messages from the server, which is the same
thread that would have to deliver the confirmation.

For list-change notifications (tool list, prompt list, resource list changes),
the client subscribes automatically by default. You can control this via
builder flags:

```java
McpClient mcpClient = DefaultMcpClient.builder()
    .transport(transport)
    .subscribeToToolListChanges(true)      // default: true
    .subscribeToPromptListChanges(true)    // default: true
    .subscribeToResourceListChanges(true)  // default: true
    .build();
```

## Prompts

To obtain a list of [MCP prompts](https://modelcontextprotocol.io/docs/concepts/prompts)
from the server, use `client.listPrompts()`. This method returns a List of `McpPrompt`s. A `McpPrompt`
contains information about the name and arguments of the prompt.

To render the actual contents of a prompt, use `client.getPrompt(name, arguments)`. A rendered prompt can contain one to many
messages and these are represented as `McpPromptMessage` objects. Each `McpPromptMessage` contains the role of the message (`user`, `assistant`,...)
and the actual content of the message. The supported message content types at the moment
are: `McpTextContent`, `McpImageContent`, `McpAudioContent`, and `McpEmbeddedResource`.

You can use `McpPromptMessage.toChatMessage()` to convert it into a generic `dev.langchain4j.data.message.ChatMessage`
from the LangChain4j core API. This is not possible in all cases though. For example, it will throw an
exception if the prompt message's `role` is `assistant` and it contains content other than text. An embedded
binary blob resource is converted according to its MIME type (image, audio, video, PDF or text); a blob with
any other MIME type, or without one, cannot be converted to a `ChatMessage`.

## Using the GitHub MCP server through Docker

Let's now see how to use the Model Context Protocol (MCP) to bridge AI models with external tools in a standardized way.
The following example will interact with GitHub, through the LangChain4j MCP client, to fetch and summarize the latest commits from a public GitHub repository.
For that, no need to reinvent the wheel, we can use the existing [GitHub MCP server implementation](https://github.com/github/github-mcp-server) available in the [MCP GitHub repo](https://github.com/modelcontextprotocol).

The idea is to build a Java application that connects to a GitHub MCP server running locally in Docker, to fetch and summarize the latest commits.
The example uses the stdio transport mechanism of MCP to communicate between our Java application and the GitHub MCP server.

## Packaging and Executing the GitHub MCP Server in Docker

To interact with GitHub, we first need to set up the GitHub MCP server in Docker.
The GitHub MCP server provides a standardized interface to interact with GitHub through the Model Context Protocol.
It enables file operations, repository management, and search functionality. 

To build the Docker image for our GitHub MCP server, you need to get the code from the [MCP servers GitHub repo](https://github.com/modelcontextprotocol/servers/tree/main/src/github) either by cloning the repo or downloading the code.
Then, navigate to the root directory and execute the following Docker command:

```bash
docker build -t mcp/github -f src/github/Dockerfile .
```
The `Dockerfile` sets up the necessary environment and installs the GitHub MCP server implementation. 
Once built, the image will be available locally as `mcp/github`.

```bash
docker image ls

REPOSITORY   TAG         IMAGE ID        SIZE
mcp/github   latest      b141704170b1    173MB
```

## Developing the Tool Provider

Let's create a Java class called `McpGithubToolsExample` that uses LangChain4j to connect to our GitHub MCP server. This class will:

* Start the GitHub MCP server in a Docker container (the `docker` command is available in `/usr/local/bin/docker`)
* Establish a connection using the stdio transport
* Use an LLM to summarize the last 3 commits of the LangChain4j GitHub repository

> **Note**: In the code below we pass the GitHub token in the environment variable `GITHUB_PERSONAL_ACCESS_TOKEN`. But this is optional for some actions on public repositories that don't need authentication.

Here's the implementation:

```java
public static void main(String[] args) throws Exception {

    ChatModel model = OpenAiChatModel.builder()
        .apiKey(System.getenv("OPENAI_API_KEY"))
        .modelName("gpt-6-luna")
        .reasoningEffort("none") // gpt-6-luna accepts tools only without reasoning
        .logRequests(true)
        .logResponses(true)
        .build();

    McpTransport transport = new StdioMcpTransport.Builder()
        .command(List.of("/usr/local/bin/docker", "run", "-e", "GITHUB_PERSONAL_ACCESS_TOKEN", "-i", "mcp/github"))
        .logEvents(true)
        .build();

    McpClient mcpClient = new DefaultMcpClient.Builder()
        .transport(transport)
        .build();

    ToolProvider toolProvider = McpToolProvider.builder()
        .mcpClients(List.of(mcpClient))
        .build();

    Bot bot = AiServices.builder(Bot.class)
        .chatModel(model)
        .toolProvider(toolProvider)
        .build();

    try {
        String response = bot.chat("Summarize the last 3 commits of the LangChain4j GitHub repository");
        System.out.println("RESPONSE: " + response);
    } finally {
        mcpClient.close();
    }
}
```

:::note
Not all LLMs support tools equally well.
The ability to understand, select, and correctly use tools depends heavily on the specific model and its capabilities.
Some models may not support tools at all, while others might require careful prompt engineering
or additional system instructions.
:::

> **Note**: This example uses Docker and therefore executes a Docker command available in `/usr/local/bin/docker` (change the path according to your operating system). If you want to use Podman instead of Docker, change the command accordingly.

## Executing the Code

To run the example, make sure that Docker is up and running on your system.
Also, set your OpenAI API key in the environment variable `OPENAI_API_KEY`.

Then run the Java application. You should get a response summarizing the last 3 commits of the LangChain4j GitHub repository, such as:

```
Here are the summaries of the last three commits in the LangChain4j GitHub repository:

1. **Commit [36951f9](https://github.com/langchain4j/langchain4j/commit/36951f9649c1beacd8b9fc2d910a2e23223e0d93)** (Date: 2025-02-05)
   - **Author:** Dmytro Liubarskyi
   - **Message:** Updated to `upload-pages-artifact@v3`.
   - **Details:** This commit updates the GitHub Action used for uploading pages artifacts to version 3.

2. **Commit [6fcd19f](https://github.com/langchain4j/langchain4j/commit/6fcd19f50c8393729a0878d6125b0bb1967ac055)** (Date: 2025-02-05)
   - **Author:** Dmytro Liubarskyi
   - **Message:** Updated to `checkout@v4`, `deploy-pages@v4`, and `upload-pages-artifact@v4`.
   - **Details:** This commit updates multiple GitHub Actions to their version 4.

3. **Commit [2e74049](https://github.com/langchain4j/langchain4j/commit/2e740495d2aa0f16ef1c05cfcc76f91aef6f6599)** (Date: 2025-02-05)
   - **Author:** Dmytro Liubarskyi
   - **Message:** Updated to `setup-node@v4` and `configure-pages@v4`.
   - **Details:** This commit updates the `setup-node` and `configure-pages` GitHub Actions to version 4.

All commits were made by the same author, Dmytro Liubarskyi, on the same day, focusing on updating various GitHub Actions to newer versions.
```

## Example: Deploying and managing an app with the Floo MCP server

[Floo](https://getfloo.com) runs agents' web apps in production: hosting, Postgres, sign-in for people and agents, scheduled jobs, file storage, secrets and logs.
Floo exposes a remote MCP server at `https://api.getfloo.com/mcp` (Streamable HTTP), so a LangChain4j agent can deploy and manage apps on Floo through its tools (for example `list_orgs`, `list_apps`, `create_app`, `plan_deploy`, `list_deploys`, `get_logs` and `set_env_var`).
See the [Floo MCP guide](https://getfloo.com/docs/guides/mcp) for the full tool list.

Unlike the GitHub example above, there is nothing to install or run locally: Floo is a hosted remote server.
Authenticate with a Floo API key, sent as a bearer token in the `Authorization` header via `customHeaders(...)`.
Get a key from your Floo account and set it in the `FLOO_KEY` environment variable (Floo also supports OAuth; see its MCP guide).

```java
ChatModel model = OpenAiChatModel.builder()
        .apiKey(System.getenv("OPENAI_API_KEY"))
        .modelName("gpt-4o-mini")
        .build();

McpTransport transport = StreamableHttpMcpTransport.builder()
        .url("https://api.getfloo.com/mcp")
        .customHeaders(Map.of("Authorization", "Bearer " + System.getenv("FLOO_KEY")))
        .logRequests(true) // if you want to see the traffic in the log
        .logResponses(true)
        .build();

McpClient mcpClient = DefaultMcpClient.builder()
        .key("floo")
        .transport(transport)
        .build();

McpToolProvider toolProvider = McpToolProvider.builder()
        .mcpClients(mcpClient)
        .build();

Bot bot = AiServices.builder(Bot.class)
        .chatModel(model)
        .toolProvider(toolProvider)
        .build();

try {
    String response = bot.chat("List my Floo apps, then show the logs of the most recent deploy");
    System.out.println("RESPONSE: " + response);
} finally {
    mcpClient.close();
}
```

:::note
Floo's tools include write operations such as creating apps, deploying and changing environment variables.
Consider restricting the agent to the tools it needs with `filterToolNames(...)` on the `McpToolProvider` builder (see [MCP Tool Provider](#mcp-tool-provider)), for example to `list_orgs`, `list_apps`, `list_deploys` and `get_logs` for a read-only agent.
:::

## Using MCP without AI Services

The previous examples showed how to use MCP with the high-level AI Services API. However, it is also possible to use MCP through the low-level API.
You can manually use the `DefaultMcpClient` instance that you built to execute commands against the server. Some examples:

```java
// obtain a list of tools from the server
List<ToolSpecification> toolSpecifications = mcpClient.listTools();

// build and execute a ChatRequest that has access to the MCP tools
ChatRequest chatRequest = ChatRequest.builder()
        .messages(UserMessage.from("What will the weather be like in London tomorrow?"))
        .toolSpecifications(toolSpecifications)
        .build();
ChatResponse response = chatModel.chat(chatRequest);
AiMessage aiMessage = response.aiMessage();

// if the LLM requested to invoke a tool, forward it to the MCP server
if(aiMessage.hasToolExecutionRequests()) {
    for (ToolExecutionRequest req : aiMessage.toolExecutionRequests()) {
        String resultString = mcpClient.executeTool(req);
        // prepare the result for adding it to the memory for the next ChatRequest...
        ToolExecutionResultMessage resultMessage = ToolExecutionResultMessage.from(req.id(), req.name(), resultString);
    }
}
```

If you want to directly programmatically execute a tool using the MCP client (outside of a chat),
you need to build a `ToolExecutionRequest` instance manually:

```java
// to execute a tool named "tool1" with argument "a=b"
ToolExecutionRequest request = ToolExecutionRequest.builder()
                .name("tool1")
                .arguments("{\"a\": \"b\"}")
                .build();
String toolResult = mcpClient.executeTool(request);
```

When your own code runs the tool calls of the LLM, as above, no [tool call policy](tool-approval.md) runs.
To decide which calls must be approved by the same rule as `ToolCallPolicy.requireApprovalForSideEffects()`, take the
tools from an `McpToolProvider`: it gives each tool the hints of a trusted server, and no hints for a server whose
hints the client does not trust. `ToolCallPolicy.hasSideEffectsToApprove(tool)` then applies the rule of the policy to
one tool. It reads only the hints, so also check `tool.requiresApproval()`, as AI Services do: a tool marked as
requiring approval waits for approval whatever its hints are. Offer the LLM the tools of the provider, and run each
call with the tool of the same name from the same list:

```java
McpToolProvider toolProvider = McpToolProvider.builder().mcpClients(mcpClient).build();
UserMessage userMessage = UserMessage.from("What will the weather be like in London tomorrow?");
Map<String, AiServiceTool> tools = new LinkedHashMap<>();
for (AiServiceTool tool : toolProvider.provideTools(new ToolProviderRequest("default", userMessage)).aiServiceTools()) {
    tools.put(tool.name(), tool);
}

ChatRequest chatRequest = ChatRequest.builder()
        .messages(userMessage)
        .toolSpecifications(tools.values().stream().map(AiServiceTool::toolSpecification).toList())
        .build();
AiMessage aiMessage = chatModel.chat(chatRequest).aiMessage();

InvocationContext invocationContext = InvocationContext.builder().chatMemoryId("default").build();
List<ToolExecutionResultMessage> results = new ArrayList<>();
for (ToolExecutionRequest request : aiMessage.toolExecutionRequests()) {
    AiServiceTool tool = tools.get(request.name());
    if (tool == null) {
        results.add(ToolExecutionResultMessage.from(request, "There is no tool named " + request.name()));
        continue;
    }
    boolean approvalRequired = tool.requiresApproval() || ToolCallPolicy.hasSideEffectsToApprove(tool);
    if (approvalRequired && !userApproves(request)) { // userApproves: your own code that asks the user
        results.add(ToolExecutionResultMessage.from(request, "The user did not approve this call"));
        continue;
    }
    ToolExecutionResult result = tool.toolExecutor().executeWithContext(request, invocationContext);
    results.add(ToolExecutionResultMessage.builder()
            .id(request.id())
            .toolName(request.name())
            .contents(result.resultContents()) // text, or images too when the tool returns them
            .isError(result.isError())
            .build());
}
```

:::note
An MCP client can execute tools without blocking a thread via `executeToolAsync(...)`, used by the asynchronous
and reactive AI Service modes.
See [Non-blocking and Reactive](non-blocking.md).
:::

## Notes about Tool Caching

`DefaultMcpClient` maintains an internal cache of MCP tools. Once retrieved, the
tool list won't be requested again from the MCP server unless the server sends a
notification that the list has been updated. You can manually clear this cache
by calling `DefaultMcpClient.evictToolListCache()`. If you prefer to disable
caching entirely, configure the client as follows:

```java
McpClient mcpClient = new DefaultMcpClient.Builder()
    .key("MyMCPClient")
    .transport(transport)
    .cacheToolList(false)
    .build();
```

## Limit on Tool Input Schemas

A tool input schema can use `allOf` with `$ref` to include a definition from `$defs`.
`DefaultMcpClient` copies the referenced definition into the schema each time it is used,
so a small schema that references the same definitions many times can grow very large.
The copies are also sent to the model in every request that includes the tool.
To protect your application from such schemas, the copies may add at most 10,000,000 characters
(an estimate of their JSON size) to the tools of one tool list, all its pages together.
The tools of the list share this limit, in the order the server lists them.
A tool that goes over the limit is left out of the tool list, and the client logs a warning that names the tool.
When the limit is used up, later tools of the list that use `allOf` with `$ref` are also left out.
If a server you trust has tools with very large schemas, you can raise the limit:

```java
McpClient mcpClient = new DefaultMcpClient.Builder()
    .key("MyMCPClient")
    .transport(transport)
    .maxToolSchemaSize(50_000_000)
    .build();
```

The client also leaves out a tool whose input schema nests more than 64 `$ref` definitions inside `allOf`,
or is nested more than 500 levels deep while definitions are copied.
These two limits are fixed. If a tool hits one of them, the warning says so, and the schema must be simplified on the server.

## Limits on Paginated Lists

An MCP server can return a long list of tools, resources, resource templates or prompts in pages.
`DefaultMcpClient` requests the next page as long as the server returns a cursor for it,
and collects all pages into one list.
To protect your application from a server that never stops returning pages,
or that keeps returning data until your application runs out of memory, each list operation has two limits:

- at most 1,000 pages (`maxListPages`)
- at most 50,000,000 characters for all pages together (`maxListSize`).
  Each response counts once the client has received all of it, so this does not limit the size of one response.

The client also stops when the server returns the same cursor twice, because such a list would never end.
In all these cases, the list operation fails with an `IllegalResponseException`.
A list operation must also finish within its timeout, all pages together:
`toolExecutionTimeout` for the tool list, `resourcesTimeout` for resources and resource templates,
and `promptsTimeout` for prompts (60 seconds each by default).
If a server you trust has a very long list, you can raise the limits and the timeout:

```java
McpClient mcpClient = new DefaultMcpClient.Builder()
    .key("MyMCPClient")
    .transport(transport)
    .maxListPages(5_000)
    .maxListSize(200_000_000)
    .toolExecutionTimeout(Duration.ofMinutes(3)) // also the timeout of each tool call
    .build();
```

## MCP Registry client

LangChain4j also offers a separate client implementation that can talk to 
[MCP registries](https://registry.modelcontextprotocol.io/docs#/). Right now, only
read-only operations are implemented (you can search for MCP servers, but managing and adding servers
is not supported - please use the 
[official tools](https://github.com/modelcontextprotocol/registry/blob/main/docs/guides/publishing/publish-server.md) for that).

**_WARNING:_** Discovering MCP servers and using them (especially running locally) may present serious security risks. Before
running any MCP server that you locate in a public registry, make sure you can trust it.

The registry client
lives in the `dev.langchain4j.mcp.registryclient` package and can be initialized like this:

```java
McpRegistryClient client = DefaultMcpRegistryClient.builder()
        .baseUrl("URL-OF-THE-REGISTRY")
        .build();
```

If no base URL is provided, the official registry will be used as the default (https://registry.modelcontextprotocol.io).
The client does not follow HTTP redirects by default. If your registry needs them, call `followRedirects(true)` on the builder,
and only for registries you trust: the client then also follows redirects to other hosts, and sends its custom headers there.
Then, to search for MCP servers, use the `registry.listServers(McpServerListRequest)` method. A `McpServerListRequest`
object can be built using the `McpServerListRequest.Builder` class. The Java API in LangChain4j
closely mirrors the REST API of MCP registries as described in the official
[MCP Registry Reference](https://registry.modelcontextprotocol.io/docs).
