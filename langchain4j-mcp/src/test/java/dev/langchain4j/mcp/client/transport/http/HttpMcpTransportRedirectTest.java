package dev.langchain4j.mcp.client.transport.http;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.mcp.client.transport.McpOperationHandler;
import dev.langchain4j.mcp.protocol.McpListToolsRequest;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class HttpMcpTransportRedirectTest {

    private static final int WAIT_SECONDS = 30;

    private final ExecutorService serverExecutor = Executors.newCachedThreadPool();
    private final List<String> requestsAtRedirectTarget = new CopyOnWriteArrayList<>();
    private final Map<Long, CompletableFuture<JsonNode>> pendingOperations = new ConcurrentHashMap<>();
    private final CountDownLatch streamDone = new CountDownLatch(1);
    private HttpServer mcpServer;
    private HttpServer redirectTarget;
    private HttpMcpTransport transport;

    @Test
    void should_not_follow_a_redirect_of_a_post_request_to_another_host() throws Exception {
        redirectTarget = startRedirectTarget();
        mcpServer = startServer();
        mcpServer.createContext("/sse", this::streamEndpointEvent);
        mcpServer.createContext("/messages", exchange -> redirect(exchange, 307));

        // the MCP server is reached as localhost and the redirect target as 127.0.0.1, so the redirect goes to another host
        transport = HttpMcpTransport.builder()
                .sseUrl(urlOf(mcpServer, "localhost", "/sse"))
                .customHeaders(Map.of("X-Api-Key", "secret"))
                .build();
        transport.start(new McpOperationHandler(pendingOperations, Collections::emptyList, transport, null, () -> {}));

        CompletableFuture<JsonNode> response = transport.executeOperationWithResponse(new McpListToolsRequest(1L, null));

        assertThat(response)
                .failsWithin(Duration.ofSeconds(WAIT_SECONDS))
                .withThrowableThat()
                .withMessageContaining("Unexpected status code: 307");
        assertThat(requestsAtRedirectTarget).isEmpty();
    }

    private void streamEndpointEvent(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write("event: endpoint\ndata: /messages\n\n".getBytes(UTF_8));
            out.flush();
            streamDone.await(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // the client closed the stream
        }
    }

    private void redirect(HttpExchange exchange, int statusCode) throws IOException {
        exchange.getRequestBody().readAllBytes();
        exchange.getResponseHeaders().set("Location", urlOf(redirectTarget, "127.0.0.1", "/target"));
        exchange.sendResponseHeaders(statusCode, -1);
        exchange.close();
    }

    private HttpServer startRedirectTarget() throws IOException {
        HttpServer server = startServer();
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
            requestsAtRedirectTarget.add(exchange.getRequestMethod() + " "
                    + exchange.getRequestHeaders().getFirst("X-Api-Key") + " " + body);
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        return server;
    }

    private HttpServer startServer() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(serverExecutor);
        server.start();
        return server;
    }

    private static String urlOf(HttpServer server, String host, String path) {
        return "http://" + host + ":" + server.getAddress().getPort() + path;
    }

    @AfterEach
    void tearDown() throws IOException {
        streamDone.countDown();
        if (transport != null) {
            transport.close();
        }
        if (mcpServer != null) {
            mcpServer.stop(0);
        }
        if (redirectTarget != null) {
            redirectTarget.stop(0);
        }
        serverExecutor.shutdownNow();
    }
}
