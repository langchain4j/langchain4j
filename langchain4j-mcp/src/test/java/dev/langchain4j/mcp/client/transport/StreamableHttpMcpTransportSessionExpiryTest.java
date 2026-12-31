package dev.langchain4j.mcp.client.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClient.StreamExchange;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import dev.langchain4j.mcp.protocol.McpInitializeRequest;
import dev.langchain4j.mcp.protocol.McpListToolsRequest;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Covers transparent reinitialization of an expired legacy-protocol session on 404: the retry is
 * sent with the new session id, and a second 404 fails fast instead of hanging.
 */
class StreamableHttpMcpTransportSessionExpiryTest {

    private static final String INITIALIZE_RESULT =
            "{\"jsonrpc\":\"2.0\",\"id\":0,\"result\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"serverInfo\":{\"name\":\"test-server\",\"version\":\"1.0\"}}}";
    private static final String TOOLS_LIST_RESULT = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"tools\":[]}}";

    private HttpServer server;
    private ExecutorService serverExecutor;
    private StreamableHttpMcpTransport transport;
    private final AtomicInteger sessionCounter = new AtomicInteger();
    private final List<String> toolsListSessionIds = Collections.synchronizedList(new ArrayList<>());
    private volatile boolean retrySucceeds;
    private final MockHttpClient httpClient = MockHttpClient.withScriptedStreaming();
    private volatile Runnable onHeadersSupplied = () -> {};

    private void startServer(boolean retrySucceeds) throws IOException {
        this.retrySucceeds = retrySucceeds;
        sessionCounter.set(0);
        toolsListSessionIds.clear();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/mcp", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String method = (String) McpJson.toMap(body).get("method");
            String sessionId = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
            if ("initialize".equals(method)) {
                exchange.getResponseHeaders().set("Mcp-Session-Id", "session-" + sessionCounter.incrementAndGet());
                respond(exchange, 200, INITIALIZE_RESULT);
            } else if ("notifications/initialized".equals(method)) {
                respond(exchange, 200, "{}");
            } else if ("tools/list".equals(method)) {
                toolsListSessionIds.add(sessionId);
                if (retrySucceeds && "session-2".equals(sessionId)) {
                    respond(exchange, 200, TOOLS_LIST_RESULT);
                } else {
                    // simulate an expired session
                    respond(
                            exchange,
                            404,
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32000,\"message\":\"Session not found\"}}");
                }
            } else {
                respond(exchange, 500, "{}");
            }
        });
        server.start();
        transport = StreamableHttpMcpTransport.builder()
                .url("http://localhost:" + server.getAddress().getPort() + "/mcp")
                .setHttpVersion1_1()
                .build();
        transport.start(McpOperationHandler.builder().transport(transport).build());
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
    void shouldReinitializeOnceWhenConcurrentRequestsFindTheSessionExpired() throws Exception {
        int requests = 10;
        startServerThatExpiresTheFirstSession(requests);
        transport.sendInitializeRequest(new McpInitializeRequest(0L)).get(5, TimeUnit.SECONDS);

        List<CompletableFuture<String>> responses = new ArrayList<>();
        for (long id = 1; id <= requests; id++) {
            responses.add(transport.sendRequest(new McpListToolsRequest(id, null)));
        }

        // before the fix only one of these futures was completed, the others stayed pending until the caller's timeout
        assertThat(CompletableFuture.allOf(responses.toArray(CompletableFuture[]::new)))
                .succeedsWithin(5, TimeUnit.SECONDS);
        for (int i = 0; i < requests; i++) {
            assertThat(responses.get(i).get()).isEqualTo(toolsListResult(i + 1));
        }
        // one initialization by the client and one shared by all the rejected requests
        assertThat(sessionCounter).hasValue(2);
    }

    @Test
    void shouldRetryWithoutReinitializingWhenTheSessionWasAlreadyReplaced() throws Exception {
        startScriptedSession();
        CompletableFuture<String> first = transport.sendRequest(new McpListToolsRequest(1L, null));
        CompletableFuture<String> second = transport.sendRequest(new McpListToolsRequest(2L, null));
        StreamExchange firstExchange = httpClient.nextExchange();
        StreamExchange secondExchange = httpClient.nextExchange();

        firstExchange.errorHead(404);
        completeInitialization("session-2");
        respondToToolsList(httpClient.nextExchange(), 1, "session-2");
        assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(toolsListResult(1));

        // the rejection of the old session arrives only now
        secondExchange.errorHead(404);
        respondToToolsList(httpClient.nextExchange(), 2, "session-2");
        assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(toolsListResult(2));
        assertThat(httpClient.hasNoPendingExchanges()).isTrue();
    }

    @Test
    void shouldFailAllWaitingRequestsWhenReinitializationFailsAndRecoverLater() throws Exception {
        startScriptedSession();
        List<CompletableFuture<String>> responses = sendRequestsAndExpireSession(3);

        httpClient.nextExchange().errorHead(500);

        for (CompletableFuture<String> response : responses) {
            assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasMessageContaining("500");
        }
        assertThat(httpClient.hasNoPendingExchanges()).isTrue();

        // the failure is not remembered: the next request starts another reinitialization
        CompletableFuture<String> next = transport.sendRequest(new McpListToolsRequest(4L, null));
        httpClient.nextExchange().errorHead(404);
        completeInitialization("session-2");
        respondToToolsList(httpClient.nextExchange(), 4, "session-2");
        assertThat(next.get(5, TimeUnit.SECONDS)).isEqualTo(toolsListResult(4));
    }

    @Test
    void shouldFailAllWaitingRequestsWhenTheNewSessionIsRejectedDuringReinitialization() throws Exception {
        startScriptedSession();
        List<CompletableFuture<String>> responses = sendRequestsAndExpireSession(3);

        respondToInitialize(httpClient.nextExchange(), "session-2");
        StreamExchange notification = httpClient.nextExchange();
        assertThat(notification.request().body()).contains("notifications/initialized");
        notification.errorHead(404);

        for (CompletableFuture<String> response : responses) {
            assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasMessageContaining("after reinitialization");
        }
        assertThat(httpClient.hasNoPendingExchanges()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldFailAllWaitingRequestsWhenTheTransportEndsDuringReinitialization(boolean close) throws Exception {
        startScriptedSession();
        List<CompletableFuture<String>> responses = sendRequestsAndExpireSession(3);
        StreamExchange initialize = httpClient.nextExchange();

        end(close);

        assertThat(responses).allSatisfy(response -> assertThat(response).isCompletedExceptionally());
        assertThat(initialize.isCancelled()).isTrue();
        assertThat(httpClient.hasNoPendingExchanges()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldFailAllWaitingRequestsWhenTheTransportEndsBetweenTheStepsOfReinitialization(boolean close)
            throws Exception {
        startScriptedSession();
        List<CompletableFuture<String>> responses = sendRequestsAndExpireSession(3);
        StreamExchange initialize = httpClient.nextExchange();

        // the headers of the notification are requested after the initialize exchange has ended, so at this moment
        // there is no exchange that stop() or close() could cancel
        AtomicBoolean ended = new AtomicBoolean();
        onHeadersSupplied = () -> {
            if (ended.compareAndSet(false, true)) {
                end(close);
            }
        };
        respondToInitialize(initialize, "session-2");

        assertThat(ended).isTrue();
        assertThat(responses).allSatisfy(response -> assertThat(response).isCompletedExceptionally());
    }

    @Test
    void shouldReinitializeAgainWhenTheNewSessionExpiresBeforeTheReinitializationIsFinished() throws Exception {
        startScriptedSession();
        CompletableFuture<String> first = sendRequestsAndExpireSession(1).get(0);
        respondToInitialize(httpClient.nextExchange(), "session-2");
        StreamExchange unansweredNotification = httpClient.nextExchange();

        // the new session is already used by other requests, and expires as well
        CompletableFuture<String> second = transport.sendRequest(new McpListToolsRequest(2L, null));
        httpClient.nextExchange().errorHead(404);
        completeInitialization("session-3");
        respondToToolsList(httpClient.nextExchange(), 2, "session-3");
        assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(toolsListResult(2));

        unansweredNotification.respond(202, null);
        respondToToolsList(httpClient.nextExchange(), 1, "session-3");
        assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(toolsListResult(1));
    }

    @Test
    void shouldShareAnInitializationStartedByTheClient() throws Exception {
        startScriptedSession();
        CompletableFuture<String> response = transport.sendRequest(new McpListToolsRequest(1L, null));
        StreamExchange rejected = httpClient.nextExchange();
        CompletableFuture<String> reconnected = transport.sendInitializeRequest(new McpInitializeRequest(0L));

        rejected.errorHead(404);
        completeInitialization("session-2");

        assertThat(reconnected.get(5, TimeUnit.SECONDS)).isEqualTo(INITIALIZE_RESULT);
        respondToToolsList(httpClient.nextExchange(), 1, "session-2");
        assertThat(response.get(5, TimeUnit.SECONDS)).isEqualTo(toolsListResult(1));
        assertThat(httpClient.hasNoPendingExchanges()).isTrue();
    }

    private void startScriptedSession() throws Exception {
        transport = StreamableHttpMcpTransport.builder()
                .url("http://localhost/mcp")
                .httpClient(httpClient)
                .customHeaders(() -> {
                    onHeadersSupplied.run();
                    return Map.of();
                })
                .build();
        transport.start(McpOperationHandler.builder().transport(transport).build());
        CompletableFuture<String> initialized = transport.sendInitializeRequest(new McpInitializeRequest(0L));
        completeInitialization("session-1");
        initialized.get(5, TimeUnit.SECONDS);
    }

    private List<CompletableFuture<String>> sendRequestsAndExpireSession(int count) throws Exception {
        List<CompletableFuture<String>> responses = new ArrayList<>();
        List<StreamExchange> exchanges = new ArrayList<>();
        for (long id = 1; id <= count; id++) {
            responses.add(transport.sendRequest(new McpListToolsRequest(id, null)));
            exchanges.add(httpClient.nextExchange());
        }
        exchanges.forEach(exchange -> exchange.errorHead(404));
        return responses;
    }

    private void completeInitialization(String sessionId) throws Exception {
        respondToInitialize(httpClient.nextExchange(), sessionId);
        StreamExchange notification = httpClient.nextExchange();
        assertThat(notification.request().body()).contains("notifications/initialized");
        notification.respond(202, null);
    }

    private static void respondToInitialize(StreamExchange exchange, String sessionId) {
        assertThat(exchange.request().body()).contains("\"method\":\"initialize\"");
        exchange.open(200, Map.of("Content-Type", List.of("application/json"), "Mcp-Session-Id", List.of(sessionId)));
        exchange.body(INITIALIZE_RESULT);
        exchange.complete();
    }

    private static void respondToToolsList(StreamExchange exchange, long id, String expectedSessionId) {
        assertThat(exchange.request().body()).contains("tools/list").contains("\"id\":" + id);
        assertThat(exchange.request().headers()).containsEntry("Mcp-Session-Id", List.of(expectedSessionId));
        exchange.respond(200, toolsListResult(id));
    }

    private void end(boolean close) {
        if (close) {
            try {
                transport.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        } else {
            transport.stop();
        }
    }

    /**
     * Rejects the requests of the first session only when all of them have arrived, and answers the
     * reinitialization slowly, so that every rejection is handled while the reinitialization is in progress.
     */
    private void startServerThatExpiresTheFirstSession(int expectedRequests) throws IOException {
        CountDownLatch arrived = new CountDownLatch(expectedRequests);
        serverExecutor = Executors.newCachedThreadPool();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(serverExecutor);
        server.createContext("/mcp", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String method = (String) McpJson.toMap(body).get("method");
            try {
                if ("initialize".equals(method)) {
                    int session = sessionCounter.incrementAndGet();
                    if (session > 1) {
                        Thread.sleep(200);
                    }
                    exchange.getResponseHeaders().set("Mcp-Session-Id", "session-" + session);
                    respond(exchange, 200, INITIALIZE_RESULT);
                } else if (!"tools/list".equals(method)) {
                    respond(exchange, 200, "{}");
                } else if ("session-1".equals(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"))) {
                    arrived.countDown();
                    arrived.await(5, TimeUnit.SECONDS);
                    respond(exchange, 404, "{}");
                } else {
                    long id = ((Number) McpJson.toMap(body).get("id")).longValue();
                    respond(exchange, 200, toolsListResult(id));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        transport = StreamableHttpMcpTransport.builder()
                .url("http://localhost:" + server.getAddress().getPort() + "/mcp")
                .setHttpVersion1_1()
                .build();
        transport.start(McpOperationHandler.builder().transport(transport).build());
    }

    private static String toolsListResult(long id) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"tools\":[]}}";
    }
}
