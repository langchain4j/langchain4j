---
name: langchain4j-mcp
description: Connect LangChain4j apps to MCP servers as a client (stdio, Streamable HTTP, WebSocket) via DefaultMcpClient and McpToolProvider. Use when calling MCP tools from AiServices — not for hosting an MCP server in this repo.
---

# LangChain4j MCP client

Docs: https://docs.langchain4j.dev/tutorials/mcp.md

**This repository ships an MCP client library (`langchain4j-mcp`), not a coding-agent MCP server.** To *build* a Java MCP stdio server, use the community module documented in https://docs.langchain4j.dev/tutorials/mcp-stdio-server.md (`langchain4j-community-mcp-server`). Do not add a root `.mcp.json` for LangChain4j itself.

Artifact: `dev.langchain4j:langchain4j-mcp` (beta line in the BOM, e.g. `1.24.1-beta34`).

## Transports

```java
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;

// stdio — local subprocess
McpTransport stdio = StdioMcpTransport.builder()
        .command(List.of("/usr/bin/npm", "exec", "@modelcontextprotocol/server-everything@0.6.2"))
        .logEvents(true)
        .build();
// Optional: .workingDirectory(Path.of("/path/to/project"))

// Streamable HTTP — server POST endpoint
McpTransport http = StreamableHttpMcpTransport.builder()
        .url("http://localhost:3001/mcp")
        .logRequests(true)
        .logResponses(true)
        .build();
```

Also available: `WebSocketMcpTransport` (Quarkus MCP Server–oriented), and Docker stdio via `langchain4j-mcp-docker` (`DockerMcpTransport`).

## Client + tool provider + AI Service

```java
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.service.AiServices;

McpClient mcpClient = DefaultMcpClient.builder()
        .key("everything") // set a stable key when filtering or using tool sources
        .transport(stdio)
        .build();

McpToolProvider toolProvider = McpToolProvider.builder()
        .mcpClients(mcpClient)
        .build();

interface Bot {
    String chat(String message);
}

Bot bot = AiServices.builder(Bot.class)
        .chatModel(model)
        .toolProvider(toolProvider)
        .build();
```

`DefaultMcpClient` connects during `build()`. Close clients when finished. Without `.key(...)`, the client uses a random UUID that changes every start — set a key for trusted-server / filter scenarios.

Filtering: `.filter(...)`, `.filterToolNames(...)`, `.failIfOneServerFails(...)` on `McpToolProvider`.

## Pitfalls

- Do not invent MCP server URLs for LangChain4j docs; point coding agents at `https://docs.langchain4j.dev/llms.txt`.
- Tool parameter names still need `-parameters` or explicit `@P` / MCP schema names.
- Custom HTTP clients: pass `.httpClientBuilder(...)` on `StreamableHttpMcpTransport`; see the MCP tutorial for streaming requirements.
