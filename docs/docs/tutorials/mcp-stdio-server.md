---
sidebar_position: 17
---

# Building a Java MCP server

LangChain4j provides an MCP **client** (`langchain4j-mcp`) for connecting to MCP servers.
If you want to build a Java-based MCP **server**, use the community module: `langchain4j-community-mcp-server`.
It can run as a **stdio server** (a local subprocess launched by an MCP client)
or as a **Streamable HTTP server** (a standalone service reachable over the network).

This guide shows the minimal setup for exposing existing `@Tool`-annotated methods over MCP (JSON-RPC) via stdio.
If your server should run as a standalone service reachable over the network, see [Streamable HTTP servers](#streamable-http-servers).

## Add dependency

Add BOMs (recommended):

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-bom</artifactId>
            <version>1.25.0</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-community-bom</artifactId>
            <version>1.25.0-beta35</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

Then add the community MCP server dependency:

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-community-mcp-server</artifactId>
</dependency>
```

## Implement tools

Expose your functionality using `@Tool`:

```java
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

class Calculator {

    @Tool
    long add(@P("a") long a, @P("b") long b) {
        return a + b;
    }
}
```

MCP tool parameter names are taken from the Java method parameter names.
Compile your project with the [`-parameters`](https://docs.oracle.com/en/java/javase/17/docs/specs/man/javac.html#option-parameters)
javac option, otherwise MCP clients will see generic names such as `arg0` and `arg1`:

```xml
<build>
    <plugins>
        <plugin>
            <groupId>org.apache.maven.plugins</groupId>
            <artifactId>maven-compiler-plugin</artifactId>
            <configuration>
                <parameters>true</parameters>
            </configuration>
        </plugin>
    </plugins>
</build>
```

## Start the stdio server

```java
import dev.langchain4j.community.mcp.server.McpServer;
import dev.langchain4j.community.mcp.server.transport.StdioMcpServerTransport;
import dev.langchain4j.mcp.protocol.McpImplementation;
import java.util.List;

public class McpServerMain {

    public static void main(String[] args) throws Exception {
        McpImplementation serverInfo = new McpImplementation();
        serverInfo.setName("my-java-mcp-server");
        serverInfo.setVersion("1.0.0");

        McpServer server = new McpServer(List.of(new Calculator()), serverInfo);
        new StdioMcpServerTransport(System.in, System.out, server);

        // Keep the process alive while stdio is open
        Thread.currentThread().join();
    }
}
```

:::caution
`StdioMcpServerTransport` writes the JSON-RPC protocol to `System.out`.
Make sure your logging is configured to write to `System.err` (otherwise you will corrupt the protocol stream and the client will disconnect).
:::

## Package as a runnable JAR

MCP clients (like Claude Desktop) typically expect to start a local server process.
Packaging your server as a runnable (fat) JAR is a common approach, but any runnable process works.

## Configure an MCP client

### .mcp.json

Many MCP clients read server definitions from a `.mcp.json` file:

```json
{
  "mcpServers": {
    "my-java-tool": {
      "type": "stdio",
      "command": "java",
      "args": ["-jar", "/absolute/path/to/my-java-mcp-server.jar"]
    }
  }
}
```

### Claude Desktop

Add a server entry in `claude_desktop_config.json`:

```json
{
  "mcpServers": {
    "my-java-tool": {
      "command": "java",
      "args": ["-jar", "/absolute/path/to/my-java-mcp-server.jar"]
    }
  }
}
```

Use absolute paths; on Windows, escape backslashes.

## Streamable HTTP servers

The stdio transport serves a single local client per process.
If your MCP server should run as a standalone service that can be shared by several (local or remote) clients,
use the [Streamable HTTP](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports#streamable-http) transport.
Since version `1.24.0-beta34`, `langchain4j-community-mcp-server` provides it in its **stateless** form:
every `POST` request carries one JSON-RPC message and receives a single `application/json` response.

### Start an HTTP server

`JdkHttpMcpServerTransport` serves an `McpServer` using the HTTP server built into the JDK (`com.sun.net.httpserver`),
so no additional dependency is needed:

```java
import dev.langchain4j.community.mcp.server.McpServer;
import dev.langchain4j.community.mcp.server.transport.JdkHttpMcpServerTransport;
import java.util.List;

public class McpHttpServerMain {

    public static void main(String[] args) throws Exception {
        McpServer server = new McpServer(List.of(new Calculator()));

        try (JdkHttpMcpServerTransport transport = JdkHttpMcpServerTransport.builder()
                .server(server)
                .port(8080)
                .build()) {
            System.out.println("MCP server listening on " + transport.endpoint()); // http://127.0.0.1:8080/mcp
            transport.awaitClose();
        }
    }
}
```

Unlike the stdio transport, `System.out` is free to use, so no special logging configuration is required.

The builder accepts the following options:

| Option               | Default     | Description                                                                         |
|----------------------|-------------|-------------------------------------------------------------------------------------|
| `server`             | (required)  | The `McpServer` to expose                                                           |
| `host`               | `127.0.0.1` | The address to bind to; use `0.0.0.0` to accept remote connections                  |
| `port`               | `8080`      | The port to listen on; `0` picks a free port (read it back with `transport.port()`) |
| `path`               | `/mcp`      | The path of the MCP endpoint                                                        |
| `allowedOrigins`     | none        | Origins whose browser requests are accepted (see below)                             |
| `authenticator`      | none        | Rejects unauthenticated requests with `401 Unauthorized` (see below)                |
| `maxThreads`         | `64`        | The maximum number of requests handled concurrently                                 |
| `virtualThreads`     | `false`     | Handle each request on its own virtual thread (Java 21+); `maxThreads` is ignored   |
| `maxRequestBodySize` | 4 MiB       | Larger requests are rejected with `413 Content Too Large`                           |

:::caution
The server binds to `127.0.0.1` by default, as the MCP specification recommends for local servers.
Requests carrying an `Origin` header (i.e. sent by a browser) are rejected with `403 Forbidden`
unless the origin is listed in `allowedOrigins`, to prevent DNS rebinding attacks.
Every client that can reach the server can list and call its tools unless an `authenticator` is set.
The transport provides no TLS: before exposing it to a network,
put it behind a reverse proxy or an API gateway that terminates TLS, so that credentials are never sent in clear text.
:::

### Authentication

Since version `1.25.0-beta35`, the transport can authenticate requests.
`McpHttpAuthenticator.bearerToken(...)` accepts requests that carry `Authorization: Bearer <token>`
and answers the others with `401 Unauthorized` and a `WWW-Authenticate: Bearer` challenge,
before they reach the `McpServer`:

```java
import dev.langchain4j.community.mcp.server.transport.McpHttpAuthenticator;

JdkHttpMcpServerTransport transport = JdkHttpMcpServerTransport.builder()
        .server(server)
        .authenticator(McpHttpAuthenticator.bearerToken(System.getenv("MCP_TOKEN")))
        .build();
```

Load the token from the environment or a secret manager rather than hardcoding it; tokens are compared in constant time.
To validate tokens yourself, for example to look them up in a store or to verify a JWT, pass a predicate instead:
`McpHttpAuthenticator.bearerToken(token -> jwtVerifier.isValid(token))`.
For other credentials, implement `McpHttpAuthenticator`, which receives a case-insensitive header lookup:
`headers -> apiKeyStore.isValid(headers.apply("X-API-Key"))`.
Authenticators may be called by several threads at the same time, so they must be thread-safe;
return `false` to reject a request, as `JdkHttpMcpServerTransport` answers an exception with `500 Internal Server Error`.

Clients must be configured with the token (see [Connect MCP clients](#connect-mcp-clients)).
This is not the OAuth flow of the MCP authorization specification: there is no discovery of an authorization server.

### Mount on an existing HTTP server

If your application already runs an HTTP server (e.g. a servlet container or Spring Boot),
mount `McpHttpHandler` on it instead of starting a second server.
It does not depend on any HTTP server, for example in a Spring MVC controller:

```java
import dev.langchain4j.community.mcp.server.McpServer;
import dev.langchain4j.community.mcp.server.transport.McpHttpHandler;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class McpController {

    private final McpHttpHandler handler = new McpHttpHandler(new McpServer(List.of(new Calculator())));

    @RequestMapping("/mcp")
    ResponseEntity<String> mcp(HttpServletRequest request, @RequestBody(required = false) String body) {
        McpHttpHandler.Response response = handler.handle(request.getMethod(), request::getHeader, body);
        return ResponseEntity.status(response.statusCode())
                .headers(headers -> response.headers().forEach(headers::set))
                .body(response.body());
    }
}
```

Use `new McpHttpHandler(server, allowedOrigins)` to accept browser requests from specific origins,
and `new McpHttpHandler(server, allowedOrigins, authenticator)` to [authenticate](#authentication) requests.

### Limitations

The stateless transport creates no session and opens no SSE stream:
`GET` and `DELETE` requests are answered with `405 Method Not Allowed`, as the specification allows,
and the server cannot send messages to the client on its own (notifications, sampling, elicitation).
This is enough for tools, which covers most use cases.

If you need a stateful implementation, the following Java libraries also provide the Streamable HTTP transport
(listed alphabetically):

| Library                                                                 | Description                                                                       |
|-------------------------------------------------------------------------|-----------------------------------------------------------------------------------|
| [Helidon MCP](https://github.com/helidon-io/helidon-mcp)                | MCP server support for Helidon applications                                       |
| [MCP Java SDK](https://github.com/modelcontextprotocol/java-sdk)        | The official Java SDK of the Model Context Protocol, independent of any framework |
| [Micronaut MCP](https://github.com/micronaut-projects/micronaut-mcp)    | MCP server support for Micronaut applications                                     |
| [Quarkus MCP Server](https://github.com/quarkiverse/quarkus-mcp-server) | MCP server support for Quarkus applications                                       |
| [Tachyon](https://github.com/tachyonmcp/tachyon)                        | MCP server library for Java and Kotlin                                            |

These are independent projects, not maintained by the LangChain4j team.
Please refer to their documentation for setup, security (authentication, TLS) and deployment.

### Connect MCP clients

Once your server is running, point MCP clients to its endpoint URL, for example in `.mcp.json`:

```json
{
  "mcpServers": {
    "my-java-tool": {
      "type": "http",
      "url": "http://localhost:8080/mcp"
    }
  }
}
```

If the server has an [authenticator](#authentication), configure the client to send the token,
for example in `.mcp.json` (the token is read from the `MCP_TOKEN` environment variable):

```json
{
  "mcpServers": {
    "my-java-tool": {
      "type": "http",
      "url": "https://mcp.example.com/mcp",
      "headers": {
        "Authorization": "Bearer ${MCP_TOKEN}"
      }
    }
  }
}
```

or with the LangChain4j [MCP client](./mcp.md):

```java
McpTransport transport = StreamableHttpMcpTransport.builder()
        .url("https://mcp.example.com/mcp")
        .customHeaders(Map.of("Authorization", "Bearer " + System.getenv("MCP_TOKEN")))
        .build();
```

Claude Desktop launches only local processes,
so use [`mcp-remote`](https://www.npmjs.com/package/mcp-remote) to connect it to a Streamable HTTP server:

```json
{
  "mcpServers": {
    "my-java-tool": {
      "command": "npx",
      "args": ["-y", "mcp-remote", "http://localhost:8080/mcp"]
    }
  }
}
```

With an [authenticator](#authentication), pass the header with `--header`
(the value comes from `env`, as `mcp-remote` recommends, to avoid spaces in arguments):

```json
{
  "mcpServers": {
    "my-java-tool": {
      "command": "npx",
      "args": ["-y", "mcp-remote", "https://mcp.example.com/mcp", "--header", "Authorization:${AUTH_HEADER}"],
      "env": {
        "AUTH_HEADER": "Bearer <token>"
      }
    }
  }
}
```
