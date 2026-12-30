package dev.langchain4j.mcp.client.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClient.StreamExchange;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import dev.langchain4j.mcp.protocol.McpInitializeRequest;
import dev.langchain4j.mcp.protocol.McpListToolsRequest;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Covers transparent reinitialization of an expired legacy-protocol session on 404: the retry is
 * sent with the new session id, concurrent 404s coalesce into a single reinitialization ordered
 * before retries, late 404s for a replaced session retry directly, failures unblock all waiters,
 * and a second 404 fails fast instead of hanging.
 */
class StreamableHttpMcpTransportSessionExpiryTest {

    private static final String INITIALIZE_RESULT =
            "{\"jsonrpc\":\"2.0\",\"id\":0,\"result\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"serverInfo\":{\"name\":\"test-server\",\"version\":\"1.0\"}}}";

    private HttpServer server;
    private ExecutorService serverExecutor;
    private StreamableHttpMcpTransport transport;
    private final AtomicInteger sessionCounter = new AtomicInteger();
    private final AtomicInteger initializeCount = new AtomicInteger();
    private final AtomicInteger notificationCount = new AtomicInteger();
    private final List<String> toolsListSessionIds = Collections.synchronizedList(new ArrayList<>());

    @FunctionalInterface
    private interface McpHandler {
        void handle(HttpExchange exchange, String method, Long id, String sessionId) throws IOException;
    }

    private void startServer(McpHandler handler) throws IOException {
        sessionCounter.set(0);
        initializeCount.set(0);
        notificationCount.set(0);
        toolsListSessionIds.clear();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        serverExecutor = Executors.newCachedThreadPool();
        server.setExecutor(serverExecutor);
        server.createContext("/mcp", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, Object> message = McpJson.toMap(body);
            String method = (String) message.get("method");
            Object rawId = message.get("id");
            Long id = rawId instanceof Number number ? number.longValue() : null;
            String sessionId = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
            handler.handle(exchange, method, id, sessionId);
        });
        server.start();
        transport = StreamableHttpMcpTransport.builder()
                .url("http://localhost:" + server.getAddress().getPort() + "/mcp")
                .setHttpVersion1_1()
                .build();
        transport.start(McpOperationHandler.builder().transport(transport).build());
    }

    private void startServer(boolean retrySucceeds) throws IOException {
        startServer((exchange, method, id, sessionId) -> {
            if ("initialize".equals(method)) {
                initializeCount.incrementAndGet();
                exchange.getResponseHeaders().set("Mcp-Session-Id", "session-" + sessionCounter.incrementAndGet());
                respond(exchange, 200, INITIALIZE_RESULT);
            } else if ("notifications/initialized".equals(method)) {
                notificationCount.incrementAndGet();
                respond(exchange, 200, "{}");
            } else if ("tools/list".equals(method)) {
                toolsListSessionIds.add(sessionId);
                if (retrySucceeds && "session-2".equals(sessionId)) {
                    respond(exchange, 200, toolsListResult(id));
                } else {
                    // simulate an expired session
                    respond(exchange, 404, sessionNotFound(id));
                }
            } else {
                respond(exchange, 500, "{}");
            }
        });
    }

    private static String toolsListResult(Long id) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"tools\":[]}}";
    }

    private static String sessionNotFound(Long id) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":-32000,\"message\":\"Session not found\"}}";
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting on latch");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting on latch", e);
        }
    }

    private static void respond(HttpExchange exchange, int statusCode, String body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @AfterEach
    void tearDown() throws IOException {
        if (transport != null) {
            transport.close();
        }
        if (server != null) {
            server.stop(0);
        }
        if (serverExecutor != null) {
            serverExecutor.shutdownNow();
        }
    }

    @Test
    void shouldRetryWithTheNewSessionAfterReinitialization() throws Exception {
        startServer(true);

        transport.sendInitializeRequest(new McpInitializeRequest(0L)).get(5, TimeUnit.SECONDS);

        CompletableFuture<String> response = transport.sendRequest(new McpListToolsRequest(1L, null));

        assertThat(response.get(5, TimeUnit.SECONDS)).contains("\"tools\":[]");
        // the first attempt used the original session, the retry used the reinitialized one
        assertThat(toolsListSessionIds).containsExactly("session-1", "session-2");
    }

    @Test
    void shouldFailFastWhenTheRetriedRequestIsRejectedWith404Again() throws Exception {
        startServer(false);

        transport.sendInitializeRequest(new McpInitializeRequest(0L)).get(5, TimeUnit.SECONDS);

        CompletableFuture<String> response = transport.sendRequest(new McpListToolsRequest(1L, null));

        // before the fix this future stayed pending forever; now it must fail fast
        assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("after reinitialization");
        assertThat(toolsListSessionIds).containsExactly("session-1", "session-2");
    }

    @Test
    void shouldCoalesceConcurrent404ReinitializationsAndWaitForInitializedNotification() throws Exception {
        CountDownLatch bothExpiredArrived = new CountDownLatch(2);
        CountDownLatch reinitNotificationEntered = new CountDownLatch(1);
        CountDownLatch releaseReinitNotification = new CountDownLatch(1);
        AtomicBoolean reinitNotificationCompleted = new AtomicBoolean();
        List<Boolean> session2ArrivedAfterNotification = Collections.synchronizedList(new ArrayList<>());

        startServer((exchange, method, id, sessionId) -> {
            if ("initialize".equals(method)) {
                initializeCount.incrementAndGet();
                exchange.getResponseHeaders().set("Mcp-Session-Id", "session-" + sessionCounter.incrementAndGet());
                respond(exchange, 200, INITIALIZE_RESULT);
            } else if ("notifications/initialized".equals(method)) {
                int count = notificationCount.incrementAndGet();
                if (count == 2) {
                    reinitNotificationEntered.countDown();
                    await(releaseReinitNotification);
                    reinitNotificationCompleted.set(true);
                }
                respond(exchange, 200, "{}");
            } else if ("tools/list".equals(method)) {
                toolsListSessionIds.add(sessionId);
                if ("session-1".equals(sessionId)) {
                    bothExpiredArrived.countDown();
                    await(bothExpiredArrived);
                    respond(exchange, 404, sessionNotFound(id));
                } else if ("session-2".equals(sessionId)) {
                    session2ArrivedAfterNotification.add(reinitNotificationCompleted.get());
                    respond(exchange, 200, toolsListResult(id));
                } else {
                    respond(exchange, 500, "{}");
                }
            } else {
                respond(exchange, 500, "{}");
            }
        });

        transport.sendInitializeRequest(new McpInitializeRequest(0L)).get(5, TimeUnit.SECONDS);

        CompletableFuture<String> first = transport.sendRequest(new McpListToolsRequest(1L, null));
        CompletableFuture<String> second = transport.sendRequest(new McpListToolsRequest(2L, null));

        assertThat(reinitNotificationEntered.await(5, TimeUnit.SECONDS)).isTrue();
        // A third request arriving while notifications/initialized is still in flight must defer until it finishes.
        CompletableFuture<String> third = transport.sendRequest(new McpListToolsRequest(3L, null));
        releaseReinitNotification.countDown();

        assertThat(first.get(5, TimeUnit.SECONDS)).contains("\"tools\":[]");
        assertThat(second.get(5, TimeUnit.SECONDS)).contains("\"tools\":[]");
        assertThat(third.get(5, TimeUnit.SECONDS)).contains("\"tools\":[]");

        assertThat(initializeCount).hasValue(2);
        assertThat(notificationCount).hasValue(2);
        assertThat(toolsListSessionIds.stream().filter("session-2"::equals)).hasSize(3);
        assertThat(session2ArrivedAfterNotification).containsExactly(true, true, true);
    }

    @Test
    void shouldRetryDirectlyWhenLate404ArrivesForAlreadyReplacedSession() throws Exception {
        CountDownLatch bothSession1Arrived = new CountDownLatch(2);
        CountDownLatch releaseDelayed404 = new CountDownLatch(1);

        startServer((exchange, method, id, sessionId) -> {
            if ("initialize".equals(method)) {
                initializeCount.incrementAndGet();
                exchange.getResponseHeaders().set("Mcp-Session-Id", "session-" + sessionCounter.incrementAndGet());
                respond(exchange, 200, INITIALIZE_RESULT);
            } else if ("notifications/initialized".equals(method)) {
                notificationCount.incrementAndGet();
                respond(exchange, 200, "{}");
            } else if ("tools/list".equals(method)) {
                toolsListSessionIds.add(sessionId);
                if ("session-1".equals(sessionId)) {
                    bothSession1Arrived.countDown();
                    await(bothSession1Arrived);
                    if (Long.valueOf(2L).equals(id)) {
                        await(releaseDelayed404);
                    }
                    respond(exchange, 404, sessionNotFound(id));
                } else if ("session-2".equals(sessionId)) {
                    respond(exchange, 200, toolsListResult(id));
                } else {
                    respond(exchange, 500, "{}");
                }
            } else {
                respond(exchange, 500, "{}");
            }
        });

        transport.sendInitializeRequest(new McpInitializeRequest(0L)).get(5, TimeUnit.SECONDS);

        CompletableFuture<String> first = transport.sendRequest(new McpListToolsRequest(1L, null));
        CompletableFuture<String> second = transport.sendRequest(new McpListToolsRequest(2L, null));

        // Request 1 completes reinitialization to session-2 and succeeds before request 2's 404 is delivered.
        assertThat(first.get(5, TimeUnit.SECONDS)).contains("\"tools\":[]");
        assertThat(transport.getMcpSessionId()).isEqualTo("session-2");

        releaseDelayed404.countDown();
        assertThat(second.get(5, TimeUnit.SECONDS)).contains("\"tools\":[]");

        assertThat(initializeCount).hasValue(2);
        assertThat(notificationCount).hasValue(2);
        assertThat(toolsListSessionIds).containsExactlyInAnyOrder("session-1", "session-1", "session-2", "session-2");
    }

    private void startMockTransport(MockHttpClient httpClient) {
        transport = StreamableHttpMcpTransport.builder()
                .url("https://mcp.example.test/mcp")
                .httpClient(httpClient)
                .build();
        transport.start(McpOperationHandler.builder().transport(transport).build());
    }

    private static void respondWithSession(StreamExchange exchange, String sessionId, String body) {
        exchange.open(200, Map.of("Content-Type", List.of("application/json"), "Mcp-Session-Id", List.of(sessionId)));
        exchange.body(body);
        exchange.complete();
    }

    private static void initializeMockSession(MockHttpClient httpClient, StreamableHttpMcpTransport transport)
            throws Exception {
        CompletableFuture<String> init = transport.sendInitializeRequest(new McpInitializeRequest(0L));
        StreamExchange initExchange = httpClient.nextExchange();
        respondWithSession(initExchange, "session-1", INITIALIZE_RESULT);
        StreamExchange notificationExchange = httpClient.nextExchange();
        assertThat(notificationExchange.request().body()).contains("notifications/initialized");
        assertThat(notificationExchange.request().headers()).containsEntry("Mcp-Session-Id", List.of("session-1"));
        notificationExchange.respond(202, null);
        assertThat(init.get(5, TimeUnit.SECONDS)).isEqualTo(INITIALIZE_RESULT);
        assertThat(transport.getMcpSessionId()).isEqualTo("session-1");
    }

    @Test
    void shouldFailConcurrentWaitersAndRecoverWhenReinitializeFails() throws Exception {
        MockHttpClient httpClient = MockHttpClient.withScriptedStreaming();
        startMockTransport(httpClient);
        initializeMockSession(httpClient, transport);

        CompletableFuture<String> first = transport.sendRequest(new McpListToolsRequest(1L, null));
        StreamExchange firstExchange = httpClient.nextExchange();
        CompletableFuture<String> second = transport.sendRequest(new McpListToolsRequest(2L, null));
        StreamExchange secondExchange = httpClient.nextExchange();

        // Request 1 fails with 404 and opens the single in-flight reinitialization attempt.
        firstExchange.errorHead(404);
        StreamExchange reinitExchange = httpClient.nextExchange();
        assertThat(reinitExchange.request().body()).contains("\"method\":\"initialize\"");

        // Request 2's 404 and request 3 deterministically join the same in-flight attempt before it fails.
        secondExchange.errorHead(404);
        CompletableFuture<String> third = transport.sendRequest(new McpListToolsRequest(3L, null));
        assertThat(httpClient.hasNoPendingExchanges()).isTrue();

        reinitExchange.errorHead(500);

        assertThatThrownBy(() -> first.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOf(HttpException.class)
                .hasMessageContaining("500");
        assertThatThrownBy(() -> second.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOf(HttpException.class)
                .hasMessageContaining("500");
        assertThatThrownBy(() -> third.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOf(HttpException.class)
                .hasMessageContaining("500");
        assertThat(transport.getMcpSessionId()).isEqualTo("session-1");
        assertThat(httpClient.hasNoPendingExchanges()).isTrue();

        // Recovery must succeed once the server accepts reinitialization again.
        CompletableFuture<String> recovered = transport.sendRequest(new McpListToolsRequest(4L, null));
        StreamExchange recoveredExchange = httpClient.nextExchange();
        assertThat(recoveredExchange.request().headers()).containsEntry("Mcp-Session-Id", List.of("session-1"));
        recoveredExchange.errorHead(404);

        StreamExchange recoveryInit = httpClient.nextExchange();
        respondWithSession(recoveryInit, "session-2", INITIALIZE_RESULT);
        StreamExchange recoveryNotification = httpClient.nextExchange();
        assertThat(recoveryNotification.request().headers()).containsEntry("Mcp-Session-Id", List.of("session-2"));
        recoveryNotification.respond(202, null);

        StreamExchange recoveryRetry = httpClient.nextExchange();
        assertThat(recoveryRetry.request().headers()).containsEntry("Mcp-Session-Id", List.of("session-2"));
        recoveryRetry.respond(200, toolsListResult(4L));

        assertThat(recovered.get(5, TimeUnit.SECONDS)).contains("\"tools\":[]");
        assertThat(transport.getMcpSessionId()).isEqualTo("session-2");
    }

    @Test
    void shouldFailWithoutDeadlockAndNotPublishProvisionalSessionWhenInitializedNotificationReturns404()
            throws Exception {
        MockHttpClient httpClient = MockHttpClient.withScriptedStreaming();
        startMockTransport(httpClient);
        initializeMockSession(httpClient, transport);

        CompletableFuture<String> first = transport.sendRequest(new McpListToolsRequest(1L, null));
        StreamExchange firstExchange = httpClient.nextExchange();
        CompletableFuture<String> second = transport.sendRequest(new McpListToolsRequest(2L, null));
        StreamExchange secondExchange = httpClient.nextExchange();

        // Request 1 triggers reinitialization; request 2's 404 and request 3 deterministically join it.
        firstExchange.errorHead(404);
        StreamExchange reinitExchange = httpClient.nextExchange();
        assertThat(reinitExchange.request().body()).contains("\"method\":\"initialize\"");

        secondExchange.errorHead(404);
        CompletableFuture<String> third = transport.sendRequest(new McpListToolsRequest(3L, null));
        assertThat(httpClient.hasNoPendingExchanges()).isTrue();

        // Server returns provisional session-2 for initialize, while the session is not yet committed.
        respondWithSession(reinitExchange, "session-2", INITIALIZE_RESULT);
        assertThat(transport.getMcpSessionId()).isEqualTo("session-1");

        StreamExchange reinitNotification = httpClient.nextExchange();
        assertThat(reinitNotification.request().body()).contains("notifications/initialized");
        assertThat(reinitNotification.request().headers()).containsEntry("Mcp-Session-Id", List.of("session-2"));
        reinitNotification.errorHead(404);

        assertThatThrownBy(() -> first.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOf(HttpException.class)
                .hasMessageContaining("404");
        assertThatThrownBy(() -> second.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOf(HttpException.class)
                .hasMessageContaining("404");
        assertThatThrownBy(() -> third.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOf(HttpException.class)
                .hasMessageContaining("404");

        // The half-initialized session-2 must NEVER be published into mcpSessionId.
        assertThat(transport.getMcpSessionId()).isEqualTo("session-1");
        assertThat(httpClient.hasNoPendingExchanges()).isTrue();

        CompletableFuture<String> recovered = transport.sendRequest(new McpListToolsRequest(4L, null));
        StreamExchange recoveredExchange = httpClient.nextExchange();
        assertThat(recoveredExchange.request().headers()).containsEntry("Mcp-Session-Id", List.of("session-1"));
        recoveredExchange.errorHead(404);

        StreamExchange recoveryInit = httpClient.nextExchange();
        respondWithSession(recoveryInit, "session-3", INITIALIZE_RESULT);
        StreamExchange recoveryNotification = httpClient.nextExchange();
        assertThat(recoveryNotification.request().headers()).containsEntry("Mcp-Session-Id", List.of("session-3"));
        recoveryNotification.respond(202, null);

        StreamExchange recoveryRetry = httpClient.nextExchange();
        assertThat(recoveryRetry.request().headers()).containsEntry("Mcp-Session-Id", List.of("session-3"));
        recoveryRetry.respond(200, toolsListResult(4L));

        assertThat(recovered.get(5, TimeUnit.SECONDS)).contains("\"tools\":[]");
        assertThat(transport.getMcpSessionId()).isEqualTo("session-3");
    }

    @Test
    void cancellingCallerFutureFromSendInitializeRequestShouldNotCancelSharedWaiters() throws Exception {
        MockHttpClient httpClient = MockHttpClient.withScriptedStreaming();
        startMockTransport(httpClient);

        CompletableFuture<String> firstCaller = transport.sendInitializeRequest(new McpInitializeRequest(0L));
        StreamExchange initExchange = httpClient.nextExchange();
        CompletableFuture<String> secondCaller = transport.sendInitializeRequest(new McpInitializeRequest(99L));
        CompletableFuture<String> deferred = transport.sendRequest(new McpListToolsRequest(1L, null));
        assertThat(httpClient.hasNoPendingExchanges()).isTrue();

        assertThat(firstCaller.cancel(true)).isTrue();
        assertThat(secondCaller).isNotDone();
        assertThat(deferred).isNotDone();

        respondWithSession(initExchange, "session-1", INITIALIZE_RESULT);
        StreamExchange notificationExchange = httpClient.nextExchange();
        assertThat(notificationExchange.request().headers()).containsEntry("Mcp-Session-Id", List.of("session-1"));
        notificationExchange.respond(202, null);

        StreamExchange toolsExchange = httpClient.nextExchange();
        assertThat(toolsExchange.request().headers()).containsEntry("Mcp-Session-Id", List.of("session-1"));
        toolsExchange.respond(200, toolsListResult(1L));

        assertThat(secondCaller.get(5, TimeUnit.SECONDS)).isEqualTo(INITIALIZE_RESULT);
        assertThat(deferred.get(5, TimeUnit.SECONDS)).contains("\"tools\":[]");
        assertThat(transport.getMcpSessionId()).isEqualTo("session-1");
    }
}
