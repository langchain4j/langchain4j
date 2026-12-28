package dev.langchain4j.mcp.client.transport.websocket;

import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.spi.ServiceHelper.loadFactories;

import dev.langchain4j.Internal;
import dev.langchain4j.mcp.client.McpCallContext;
import dev.langchain4j.mcp.client.McpHeadersSupplier;
import dev.langchain4j.mcp.client.logging.McpLoggers;
import dev.langchain4j.mcp.client.transport.McpJson;
import dev.langchain4j.mcp.client.transport.McpOperationHandler;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.McpTransportCustomizer;
import dev.langchain4j.mcp.protocol.McpInitializationNotification;
import dev.langchain4j.mcp.protocol.McpInitializeRequest;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.net.ssl.SSLContext;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class WebSocketMcpTransport implements McpTransport {
    private static final Logger LOG = LoggerFactory.getLogger(WebSocketMcpTransport.class);
    static final int DEFAULT_MAX_MESSAGE_SIZE = 20 * 1024 * 1024;
    private final String url;
    private final McpHeadersSupplier headersSupplier;
    private final boolean logResponses;
    private final boolean logRequests;
    private final Logger trafficLog;
    private volatile McpOperationHandler operationHandler;
    private volatile McpInitializeRequest initializeRequest;
    private final Duration connectTimeout;
    private final int maxMessageSize;
    private volatile SSLContext sslContext;
    private volatile HttpClient httpClient;
    private final Executor executor;
    private final AtomicReference<CompletableFuture<WebSocket>> webSocketRef = new AtomicReference<>();
    private final Object sendLock = new Object();
    private final Map<WebSocket, SendQueue> sendQueues = new IdentityHashMap<>();
    private volatile boolean closed = false;
    private volatile Runnable actionOnFailure;

    /**
     * Creates the transport, after every {@link McpTransportCustomizer} had the chance to adjust a copy of the
     * builder. {@link Builder#build()} calls this constructor.
     */
    public WebSocketMcpTransport(Builder configured) {
        Builder builder = customized(configured);
        this.url = ensureNotNull(builder.url, "Missing server endpoint URL");
        this.logResponses = builder.logResponses;
        this.logRequests = builder.logRequests;
        this.trafficLog = getOrDefault(builder.logger, McpLoggers.traffic());
        this.connectTimeout = getOrDefault(builder.timeout, Duration.ofSeconds(60));
        this.maxMessageSize =
                ensureGreaterThanZero(getOrDefault(builder.maxMessageSize, DEFAULT_MAX_MESSAGE_SIZE), "maxMessageSize");
        this.headersSupplier = getOrDefault(builder.headersSupplier, (i) -> Map.of());
        this.executor = builder.executor;
        this.sslContext = builder.sslContext;
        this.httpClient = createHttpClient();
    }

    private static Builder customized(Builder configured) {
        Collection<McpTransportCustomizer> customizers = loadFactories(McpTransportCustomizer.class);
        if (customizers.isEmpty()) {
            return configured;
        }
        Builder builder = configured.copy();
        for (McpTransportCustomizer customizer : customizers) {
            LOG.debug(
                    "Calling {} for a new WebSocket MCP transport",
                    customizer.getClass().getName());
            customizer.customize(builder);
        }
        return builder;
    }

    private HttpClient createHttpClient() {
        HttpClient.Builder clientBuilder = HttpClient.newBuilder().connectTimeout(connectTimeout);
        if (sslContext != null) {
            clientBuilder.sslContext(sslContext);
        }
        if (executor != null) {
            clientBuilder.executor(executor);
        }
        return clientBuilder.build();
    }

    private synchronized WebSocket getWebSocket() {
        try {
            CompletableFuture<WebSocket> future = this.webSocketRef.get();
            if (future == null) {
                return startWebSocket().get();
            }
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } catch (ExecutionException e) {
            // if websocket initialization failed, try again once
            try {
                return startWebSocket().get();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(ex);
            } catch (ExecutionException ex) {
                // if it failed again, bail out
                throw new RuntimeException(ex);
            }
        }
    }

    @Override
    public void start(McpOperationHandler operationHandler) {
        this.operationHandler = operationHandler;
        startWebSocket();
    }

    private synchronized CompletableFuture<WebSocket> startWebSocket() {
        // if one is already initializing, just return its future
        CompletableFuture<WebSocket> current = this.webSocketRef.get();
        if (current != null && !current.isDone()) {
            return current;
        }

        // if there is no initialization in progress (this means either the current one is broken
        // or we are initializing for the first time) -> start a new one
        WebSocket.Builder builder = this.httpClient.newWebSocketBuilder();
        headersSupplier.apply(null).forEach((key, value) -> builder.header(key, value));
        builder.connectTimeout(connectTimeout);
        AtomicReference<CompletableFuture<WebSocket>> thisConnection = new AtomicReference<>();
        AtomicBoolean terminated = new AtomicBoolean(false);
        CompletableFuture<WebSocket> newWebSocketFuture = builder.buildAsync(
                URI.create(url),
                WebSocketMcpListener.withTerminationGate(
                        operationHandler,
                        trafficLog,
                        logResponses,
                        () -> {
                            // Clear webSocketRef only if it still refers to this connection,
                            // so a late callback from an older connection cannot drop a newer one.
                            terminated.set(true);
                            CompletableFuture<WebSocket> ref = thisConnection.get();
                            return ref == null || webSocketRef.compareAndSet(ref, null);
                        },
                        () -> {
                            Runnable callback = this.actionOnFailure;
                            if (!closed && callback != null) {
                                callback.run();
                            }
                        },
                        maxMessageSize));
        // if the initialize method was already called and we know the necessary data for initialization, schedule
        // a new initialization right away
        if (this.initializeRequest != null) {
            newWebSocketFuture = newWebSocketFuture.thenCompose(webSocket -> execute(
                            new McpCallContext(null, this.initializeRequest),
                            Optional.of(webSocket),
                            this.initializeRequest.getId())
                    .thenCompose(originalResponse -> execute(
                                    new McpCallContext(null, new McpInitializationNotification()),
                                    Optional.of(webSocket),
                                    null)
                            .thenCompose(nullNode -> CompletableFuture.completedFuture(webSocket))));
        }
        this.webSocketRef.set(newWebSocketFuture);
        thisConnection.set(newWebSocketFuture);
        if (terminated.get()) {
            webSocketRef.compareAndSet(newWebSocketFuture, null);
        }
        return newWebSocketFuture;
    }

    @Override
    public CompletableFuture<String> sendInitializeRequest(McpInitializeRequest operation) {
        this.initializeRequest = operation;
        CompletableFuture<String> completableFuture =
                execute(new McpCallContext(null, operation), Optional.empty(), operation.getId());
        return completableFuture
                .thenCompose(originalResponse -> {
                    return CompletableFuture.completedFuture(originalResponse);
                })
                .thenCompose(originalResponse -> execute(
                                new McpCallContext(null, new McpInitializationNotification()), Optional.empty(), null)
                        .thenCompose(nullNode -> CompletableFuture.completedFuture(originalResponse)));
    }

    @Override
    public CompletableFuture<String> sendRequest(McpCallContext context) {
        return execute(context, Optional.empty(), context.message().getId());
    }

    @Override
    public void sendMessage(McpCallContext context) {
        execute(context, Optional.empty(), null);
    }

    @Override
    public void checkHealth() {
        // no transport-specific checks right now
    }

    @Override
    public boolean requiresCancellationNotification() {
        return true;
    }

    @Override
    public void onFailure(Runnable actionOnFailure) {
        this.actionOnFailure = actionOnFailure;
    }

    /**
     * Aborts the connection, if any, and forgets the initialize request a reconnection would replay, without closing
     * the HTTP client: the next {@link #start} opens a new connection.
     */
    @Override
    public void stop() {
        initializeRequest = null;
        CompletableFuture<WebSocket> current = webSocketRef.getAndSet(null);
        if (current != null) {
            // Not sendClose(): a server that does not answer would keep the connection open, and a late answer
            // would reach the close callback, which would then forget the connection of the next start().
            current.thenAccept(ws -> {
                failQueuedSends(ws, new IllegalStateException("Transport stopped"));
                ws.abort();
            });
        }
    }

    @Override
    public void close() throws IOException {
        this.closed = true;
        failAllQueuedSends(new IllegalStateException("Transport is closed"));
        closeWebSocket(webSocketRef.get());
        // The httpClient.close() method only exists on JDK 21+, so invoke it only if we can.
        // Replace this with a normal method call when switching the base to JDK 21+.
        try {
            httpClient.getClass().getMethod("close").invoke(httpClient);
        } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException ignored) {
        }
    }

    private void closeWebSocket(CompletableFuture<WebSocket> future) {
        if (future == null) {
            return;
        }
        if (!future.isDone()) {
            // still connecting: close the connection once it is open, instead of leaving it behind
            future.thenAccept(webSocket -> webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "Client closing"));
            return;
        }
        try {
            WebSocket webSocket = future.get();
            webSocket
                    .sendClose(WebSocket.NORMAL_CLOSURE, "Client closing")
                    .thenRun(() -> LOG.info("WebSocket connection closed"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } catch (ExecutionException e) {
            if (e.getCause() != null && e.getCause() instanceof ConnectException) {
                // this means the connection was previously attempted but failed, so nothing to close
            } else {
                LOG.warn("Failed to close WebSocket connection", e);
            }
        }
    }

    private CompletableFuture<String> execute(McpCallContext context, Optional<WebSocket> webSocket, Long id) {
        CompletableFuture<String> future = new CompletableFuture<>();
        if (closed) {
            future.completeExceptionally(new IllegalStateException("Transport is closed"));
            return future;
        }
        if (id != null) {
            operationHandler.expectResponse(id, future);
        }
        try {
            String messageJson = McpJson.serialize(context.message());
            WebSocket wsToUse = webSocket.orElseGet(() -> getWebSocket());
            enqueueSend(wsToUse, messageJson, id, future);
        } catch (Exception e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    private void enqueueSend(WebSocket wsToUse, String messageJson, Long id, CompletableFuture<String> future) {
        SendQueue sendQueue;
        synchronized (sendLock) {
            if (closed) {
                sendQueue = null;
            } else {
                sendQueue = sendQueues.computeIfAbsent(wsToUse, ignored -> new SendQueue());
                if (sendQueue.terminated) {
                    sendQueue = null;
                } else {
                    sendQueue.queue.addLast(new PendingSend(messageJson, id, future));
                    if (sendQueue.sending) {
                        return;
                    }
                    sendQueue.sending = true;
                }
            }
        }
        if (sendQueue == null) {
            future.completeExceptionally(
                    new IllegalStateException(closed ? "Transport is closed" : "Transport stopped"));
            return;
        }
        drainSendQueue(wsToUse, sendQueue);
    }

    private void drainSendQueue(WebSocket wsToUse, SendQueue sendQueue) {
        List<Runnable> deferredCompletions = null;
        while (true) {
            PendingSend next;
            boolean terminated;
            synchronized (sendLock) {
                terminated = closed || sendQueue.terminated;
                next = sendQueue.queue.pollFirst();
                if (next == null) {
                    sendQueue.sending = false;
                    sendQueues.remove(wsToUse, sendQueue);
                    break;
                }
            }

            if (next.future.isDone()) {
                continue;
            }

            if (terminated) {
                IllegalStateException failure =
                        new IllegalStateException(closed ? "Transport is closed" : "Transport stopped");
                deferredCompletions = defer(deferredCompletions, () -> next.future.completeExceptionally(failure));
                continue;
            }

            AtomicBoolean inLoop = new AtomicBoolean(true);
            CompletableFuture<WebSocket> sendFuture;
            try {
                if (logRequests) {
                    trafficLog.info("> " + next.messageJson);
                }
                sendFuture = wsToUse.sendText(next.messageJson, true);
                if (sendFuture == null) {
                    NullPointerException failure = new NullPointerException("WebSocket.sendText returned null");
                    deferredCompletions = defer(deferredCompletions, () -> next.future.completeExceptionally(failure));
                    continue;
                }
            } catch (Throwable t) {
                deferredCompletions = defer(deferredCompletions, () -> next.future.completeExceptionally(t));
                continue;
            }

            AtomicReference<Throwable> syncError = new AtomicReference<>();
            sendFuture.whenComplete((ws, error) -> {
                if (inLoop.compareAndSet(true, false)) {
                    syncError.set(error);
                    return;
                }
                // Advance the queue before running caller callbacks so a reentrant send inside a callback
                // never deadlocks waiting for this callback to return.
                try {
                    drainSendQueue(wsToUse, sendQueue);
                } finally {
                    completeSendFuture(next, error);
                }
            });

            if (inLoop.compareAndSet(true, false)) {
                // sendText is still in flight; its whenComplete callback will resume draining
                break;
            }
            // sendText completed synchronously; defer caller callback until the queue advances
            Throwable error = syncError.get();
            if (error != null || next.id == null) {
                deferredCompletions = defer(deferredCompletions, () -> completeSendFuture(next, error));
            }
        }

        if (deferredCompletions != null) {
            for (Runnable completion : deferredCompletions) {
                completion.run();
            }
        }
    }

    private void failQueuedSends(WebSocket ws, Throwable reason) {
        List<PendingSend> drained;
        synchronized (sendLock) {
            SendQueue sendQueue = sendQueues.remove(ws);
            if (sendQueue == null) {
                return;
            }
            sendQueue.terminated = true;
            drained = new ArrayList<>(sendQueue.queue);
            sendQueue.queue.clear();
        }
        for (PendingSend pending : drained) {
            pending.future.completeExceptionally(reason);
        }
    }

    private void failAllQueuedSends(Throwable reason) {
        List<PendingSend> drained = new ArrayList<>();
        synchronized (sendLock) {
            for (SendQueue sendQueue : sendQueues.values()) {
                sendQueue.terminated = true;
                drained.addAll(sendQueue.queue);
                sendQueue.queue.clear();
            }
            sendQueues.clear();
        }
        for (PendingSend pending : drained) {
            pending.future.completeExceptionally(reason);
        }
    }

    private static List<Runnable> defer(List<Runnable> list, Runnable action) {
        List<Runnable> target = list != null ? list : new ArrayList<>(2);
        target.add(action);
        return target;
    }

    private static void completeSendFuture(PendingSend pending, Throwable error) {
        if (error != null) {
            pending.future.completeExceptionally(error);
        } else if (pending.id == null) {
            // for operations without an ID, consider them done immediately after the message was sent
            pending.future.complete(null);
        }
    }

    private static final class PendingSend {
        final String messageJson;
        final Long id;
        final CompletableFuture<String> future;

        PendingSend(String messageJson, Long id, CompletableFuture<String> future) {
            this.messageJson = messageJson;
            this.id = id;
            this.future = future;
        }
    }

    private static final class SendQueue {
        final ArrayDeque<PendingSend> queue = new ArrayDeque<>();
        boolean sending = false;
        boolean terminated = false;
    }

    /**
     * Reloads the SSL context used by the transport.
     * From this point on, new websocket connections will use the updated SSL context.
     * This does NOT cancel or restart the existing connection, so this takes effect only
     * after the existing connection stops working.
     */
    public void reloadSslContext(SSLContext sslContext) {
        ensureNotNull(sslContext, "sslContext");

        this.sslContext = sslContext;
        this.httpClient = createHttpClient();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private boolean logResponses;
        private boolean logRequests;
        private String url;
        private @Nullable String name;
        private Logger logger;
        private Executor executor;
        private Duration timeout;
        private SSLContext sslContext;
        private McpHeadersSupplier headersSupplier;
        private Integer maxMessageSize;

        public Builder logResponses(boolean logResponses) {
            this.logResponses = logResponses;
            return this;
        }

        public Builder logRequests(boolean logRequests) {
            this.logRequests = logRequests;
            return this;
        }

        public Builder url(String url) {
            this.url = url;
            return this;
        }

        /**
         * The URL of the MCP server that was set with {@link #url(String)}, or {@code null} if none was set yet.
         * A {@link McpTransportCustomizer} uses this to find out where the transport is going to connect.
         *
         * @since 1.25.0
         */
        @Internal
        public @Nullable String getUrl() {
            return url;
        }

        /**
         * An optional name that tells this transport apart from the others of the application, for example
         * the {@code key} of the MCP client that uses it. The transport itself does not use the name and never
         * sends it to the server: it is there for a {@link McpTransportCustomizer}, which reads it
         * with {@link #getName()} to know which transport is being built.
         *
         * @param name the name of the transport, may be {@code null}
         * @return this builder
         * @since 1.25.0
         */
        public Builder name(@Nullable String name) {
            this.name = name;
            return this;
        }

        /**
         * The name that was set with {@link #name(String)}, or {@code null} if none was set.
         *
         * @since 1.25.0
         */
        @Internal
        public @Nullable String getName() {
            return name;
        }

        /**
         * Sets a custom {@link Logger} to be used for websocket traffic logging.
         * If not specified, a default logger will be used.
         *
         * @param logger an alternate {@link Logger} to be used instead of the default one provided by Langchain4J for traffic logging.
         * @return {@code this}.
         */
        public Builder logger(Logger logger) {
            this.logger = logger;
            return this;
        }

        /**
         * An optional {@link Executor} that will be used for executing requests and handling responses.
         */
        public Builder executor(Executor executor) {
            this.executor = executor;
            return this;
        }

        /**
         * The connection timeout (applied on the websocket client level). Application-level
         * timeouts are handled by the MCP client itself.
         */
        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public Builder sslContext(SSLContext sslContext) {
            this.sslContext = sslContext;
            return this;
        }

        public Builder headersSupplier(Supplier<Map<String, String>> headersSupplier) {
            this.headersSupplier = (i) -> headersSupplier.get();
            return this;
        }

        public Builder headersSupplier(McpHeadersSupplier headersSupplier) {
            this.headersSupplier = headersSupplier;
            return this;
        }

        /**
         * The maximum size, in bytes, of a single message received from the server.
         * When a server sends a larger message, the transport closes the connection with status 1009
         * (message too big) and all pending requests fail. This protects the client against servers that send
         * an endless or huge message, which would otherwise be buffered in memory until it runs out.
         * The size is that of the JSON text, so binary content such as images, which is base64-encoded,
         * takes about a third more than its raw size.
         * Defaults to 20 MiB.
         *
         * @param maxMessageSize the maximum message size in bytes, must be greater than zero;
         *                       {@code null} means the default
         * @return this builder
         * @since 1.24.0
         */
        public Builder maxMessageSize(Integer maxMessageSize) {
            this.maxMessageSize = maxMessageSize;
            return this;
        }

        /**
         * Creates the transport, after every {@link McpTransportCustomizer} had the chance to adjust a copy
         * of this builder. This builder itself is never changed by a customizer.
         */
        public WebSocketMcpTransport build() {
            return new WebSocketMcpTransport(this);
        }

        private Builder copy() {
            Builder copy = new Builder();
            copy.logResponses = logResponses;
            copy.logRequests = logRequests;
            copy.url = url;
            copy.name = name;
            copy.logger = logger;
            copy.executor = executor;
            copy.timeout = timeout;
            copy.sslContext = sslContext;
            copy.headersSupplier = headersSupplier;
            copy.maxMessageSize = maxMessageSize;
            return copy;
        }
    }
}
