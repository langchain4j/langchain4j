package dev.langchain4j.mcp.client.transport;

import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Internal;
import dev.langchain4j.mcp.client.McpRoot;
import dev.langchain4j.mcp.client.McpServerMessageContext;
import dev.langchain4j.mcp.client.logging.McpLogMessage;
import dev.langchain4j.mcp.client.progress.McpProgressHandler;
import dev.langchain4j.mcp.client.progress.McpProgressNotification;
import dev.langchain4j.mcp.protocol.McpPingResponse;
import dev.langchain4j.mcp.protocol.McpRootsListResponse;
import dev.langchain4j.mcp.protocol.McpServerMethod;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Handles incoming messages from the MCP server.
 *
 * <p>A transport receives its handler in {@link McpTransport#start(McpOperationHandler)} and uses
 * that instance; it never creates one. It calls {@link #onMessage(String)} for every message it
 * receives, {@link #expectResponse(Long, java.util.concurrent.CompletableFuture)} before sending a
 * request, to register the id whose response it is waiting for, and
 * {@link #cancelAllPendingOperations(String)} when its connection fails.
 *
 * <p>The MCP client creates the handler with {@link #builder()}. Only the transport is required;
 * every callback that is not set does nothing.
 */
@Internal
public class McpOperationHandler {

    private final Map<Long, CompletableFuture<String>> pendingOperations;
    private static final Logger log = LoggerFactory.getLogger(McpOperationHandler.class);
    private final McpTransport transport;
    private final Consumer<McpLogMessage> logMessageConsumer;
    private final Runnable onToolListUpdate;
    private final Runnable onResourceListUpdate;
    private final Runnable onPromptListUpdate;
    private final Consumer<String> onResourceUpdate;
    private final Supplier<List<McpRoot>> roots;
    private final McpProgressHandler progressHandler;
    private final Runnable onServerPing;
    private final Runnable onServerRootsList;
    private final BiConsumer<Long, @Nullable String> onServerCancelled;
    private final BiConsumer<Long, Map<String, Object>> onSubscriptionAcknowledged;
    private final Consumer<McpServerMessageContext> onServerMessage;

    McpOperationHandler(Builder builder) {
        this.pendingOperations = getOrDefault(builder.pendingOperations, ConcurrentHashMap::new);
        this.transport = ensureNotNull(builder.transport, "transport");
        this.roots = builder.roots != null ? builder.roots : List::of;
        this.logMessageConsumer = getOrDefault(builder.onLogMessage, message -> {});
        this.onToolListUpdate = getOrDefault(builder.onToolListUpdate, () -> {});
        this.onResourceListUpdate = getOrDefault(builder.onResourceListUpdate, () -> {});
        this.onPromptListUpdate = getOrDefault(builder.onPromptListUpdate, () -> {});
        this.onResourceUpdate = getOrDefault(builder.onResourceUpdate, uri -> {});
        this.progressHandler = getOrDefault(builder.progressHandler, notification -> {});
        this.onServerPing = getOrDefault(builder.onServerPing, () -> {});
        this.onServerRootsList = getOrDefault(builder.onServerRootsList, () -> {});
        this.onServerCancelled = getOrDefault(builder.onServerCancelled, (requestId, reason) -> {});
        this.onSubscriptionAcknowledged =
                getOrDefault(builder.onSubscriptionAcknowledged, (subscriptionId, message) -> {});
        this.onServerMessage = getOrDefault(builder.onServerMessage, context -> {});
    }

    /**
     * Creates a builder. Only {@link Builder#transport(McpTransport)} is required.
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Handles an inbound message from the server, taken exactly as it arrived on the wire, so that
     * a transport does not have to parse it first.
     *
     * <p>Valid JSON that is not a JSON-RPC object - a batch array, a scalar, a bare null - is
     * ignored. Text that is not valid JSON at all throws, so that the transport can decide: fail
     * the pending operation, or log and keep reading.
     *
     * @throws IllegalArgumentException if the message is not valid JSON, or
     * {@link dev.langchain4j.exception.JsonException} from a codec that reports the typed exceptions.
     */
    @SuppressWarnings("unchecked")
    public void onMessage(String json) {
        // Malformed input is the caller's decision, not this method's: a transport whose response
        // body is unreadable has to fail the pending operation, while a stream reader only logs it
        // and carries on. Both behaved that way before the parse moved in here.
        Object parsed = McpJson.toValue(json);
        if (!(parsed instanceof Map)) {
            // valid JSON, but not a JSON-RPC object - a batch array, a bare null or a scalar.
            // The tree model ignored these rather than failing, so they stay ignored.
            log.warn("Received a message that is not a JSON-RPC object: {}", json);
            return;
        }
        Map<String, Object> message = (Map<String, Object>) parsed;
        notifyServerMessage(message);
        if (message.containsKey("id")) {
            handleMessageWithId(message, json);
        } else if (message.containsKey("method")) {
            handleNotification(message);
        }
    }

    /**
     * Reports a request or notification from the server (not a response to a request of the client).
     */
    @SuppressWarnings("unchecked")
    private void notifyServerMessage(Map<String, Object> message) {
        if (!(message.get("method") instanceof String method)
                || message.containsKey("result")
                || message.containsKey("error")) {
            return;
        }
        Map<String, Object> params = message.get("params") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();
        try {
            onServerMessage.accept(new McpServerMessageContext(method, message.get("id"), params));
        } catch (RuntimeException e) {
            log.warn("Failed to report a message from the server", e);
        }
    }

    private void handleMessageWithId(Map<String, Object> message, String json) {
        if (message.containsKey("result") || message.containsKey("error")) {
            // response to a client-initiated operation
            Long messageId = toLong(message.get("id"));
            if (messageId == null) {
                log.warn("Received message with an unusable id: {}", message);
                return;
            }
            CompletableFuture<String> op = pendingOperations.remove(messageId);
            if (op != null) {
                op.complete(json);
            } else {
                log.warn("Received response for unknown message id: {}", messageId);
            }
        } else if (message.containsKey("method")) {
            // server-initiated request requiring a response, which has to carry the request's ID as it was sent
            Object messageId = message.get("id");
            if (!(messageId instanceof String) && !(messageId instanceof Number)) {
                log.warn("Received message with an unusable id: {}", message);
                return;
            }
            McpServerMethod method = McpServerMethod.from(String.valueOf(message.get("method")));
            if (method == null) {
                log.warn("Received response for unknown message id: {}", messageId);
                return;
            }
            switch (method) {
                case PING:
                    transport.sendMessage(new McpPingResponse(messageId));
                    onServerPing.run();
                    break;
                case ROOTS_LIST:
                    transport.sendMessage(new McpRootsListResponse(messageId, roots.get()));
                    onServerRootsList.run();
                    break;
                default:
                    log.warn("Received response for unknown message id: {}", messageId);
            }
        } else {
            log.warn("Received response for unknown message id: {}", message.get("id"));
        }
    }

    private void handleNotification(Map<String, Object> message) {
        McpServerMethod method = McpServerMethod.from(String.valueOf(message.get("method")));
        if (method == null) {
            log.warn("Received unknown message: {}", message);
            return;
        }
        switch (method) {
            case NOTIFICATION_MESSAGE:
                handleLogMessage(message);
                break;
            case NOTIFICATION_TOOLS_LIST_CHANGED:
                onToolListUpdate.run();
                break;
            case NOTIFICATION_RESOURCES_LIST_CHANGED:
                onResourceListUpdate.run();
                break;
            case NOTIFICATION_PROMPTS_LIST_CHANGED:
                onPromptListUpdate.run();
                break;
            case NOTIFICATION_RESOURCES_UPDATED:
                handleResourceUpdatedNotification(message);
                break;
            case NOTIFICATION_PROGRESS:
                handleProgressNotification(message);
                break;
            case NOTIFICATION_CANCELLED:
                handleCancelledNotification(message);
                break;
            case NOTIFICATION_SUBSCRIPTIONS_ACKNOWLEDGED:
                handleSubscriptionAcknowledgedNotification(message);
                break;
            default:
                log.warn("Received unknown message: {}", message);
        }
    }

    private void handleCancelledNotification(Map<String, Object> message) {
        Map<String, Object> params = params(message);
        Long requestId = params == null ? null : toLong(params.get("requestId"));
        if (requestId == null) {
            log.warn("Received cancelled notification without requestId: {}", message);
            return;
        }
        Object reasonValue = params.get("reason");
        String reason = reasonValue == null ? null : String.valueOf(reasonValue);
        CompletableFuture<String> pending = pendingOperations.remove(requestId);
        if (pending != null) {
            String message1 = reason != null
                    ? "Request " + requestId + " was cancelled by the server: " + reason
                    : "Request " + requestId + " was cancelled by the server";
            pending.completeExceptionally(new CancellationException(message1));
        } else {
            log.debug(
                    "Received cancelled notification for unknown or already completed request id: {} (reason: {})",
                    requestId,
                    reason);
        }
        onServerCancelled.accept(requestId, reason);
    }

    private void handleLogMessage(Map<String, Object> message) {
        Map<String, Object> params = params(message);
        if (params != null) {
            logMessageConsumer.accept(McpLogMessage.fromMap(params));
        } else {
            log.warn("Received log message without params: {}", message);
        }
    }

    private void handleResourceUpdatedNotification(Map<String, Object> message) {
        Map<String, Object> params = params(message);
        if (params == null) {
            return;
        }
        Object uri = params.get("uri");
        if (uri == null) {
            log.warn("Received resource updated notification without uri: {}", message);
        } else {
            onResourceUpdate.accept(String.valueOf(uri));
        }
    }

    private void handleSubscriptionAcknowledgedNotification(Map<String, Object> message) {
        Map<String, Object> params = params(message);
        Object meta = params == null ? null : params.get("_meta");
        Long subscriptionId =
                meta instanceof Map ? toLong(((Map<?, ?>) meta).get("io.modelcontextprotocol/subscriptionId")) : null;
        if (subscriptionId == null) {
            log.warn("Received subscriptions acknowledged notification without a subscription ID: {}", message);
            return;
        }
        onSubscriptionAcknowledged.accept(subscriptionId, message);
    }

    private void handleProgressNotification(Map<String, Object> message) {
        Map<String, Object> params = params(message);
        if (params != null) {
            progressHandler.onProgress(McpProgressNotification.fromMap(params));
        }
    }

    /**
     * JSON-RPC ids can be numbers or strings. A lossy conversion could match a different request.
     */
    private static Long toLong(Object value) {
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return ((Number) value).longValue();
        }
        try {
            if (value instanceof BigInteger integer) {
                return integer.longValueExact();
            }
            if (value instanceof BigDecimal decimal) {
                return decimal.longValueExact();
            }
            if (value instanceof Float || value instanceof Double) {
                // Preserve the exact binary value because BigDecimal.valueOf can round large integers.
                return new BigDecimal(((Number) value).doubleValue()).longValueExact();
            }
            if (value instanceof String id) {
                return Long.parseLong(id.trim());
            }
        } catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> params(Map<String, Object> message) {
        Object params = message.get("params");
        return params instanceof Map ? (Map<String, Object>) params : null;
    }

    /**
     * Registers a client-initiated request whose response is awaited; the future is completed with
     * the response as unparsed JSON text. Cancelling the future removes its registration.
     */
    public void expectResponse(Long id, CompletableFuture<String> future) {
        pendingOperations.put(id, future);
        future.whenComplete((response, error) -> {
            if (future.isCancelled()) {
                // A retry may already have registered another future with the same id.
                pendingOperations.remove(id, future);
            }
        });
    }

    public synchronized void cancelAllPendingOperations(String reason) {
        for (CompletableFuture<String> future : pendingOperations.values()) {
            future.completeExceptionally(
                    new IllegalStateException("Operation cancelled due to transport failure: " + reason));
        }
        pendingOperations.clear();
    }

    /**
     * Builds a {@link McpOperationHandler}. A setting that is not set, or set to {@code null}, keeps
     * its default: a new map for the pending operations, no roots, and a callback that does nothing.
     */
    public static class Builder {

        private Map<Long, CompletableFuture<String>> pendingOperations;
        private McpTransport transport;
        private Supplier<List<McpRoot>> roots;
        private Consumer<McpLogMessage> onLogMessage;
        private Runnable onToolListUpdate;
        private Runnable onResourceListUpdate;
        private Runnable onPromptListUpdate;
        private Consumer<String> onResourceUpdate;
        private McpProgressHandler progressHandler;
        private Runnable onServerPing;
        private Runnable onServerRootsList;
        private BiConsumer<Long, @Nullable String> onServerCancelled;
        private BiConsumer<Long, Map<String, Object>> onSubscriptionAcknowledged;
        private Consumer<McpServerMessageContext> onServerMessage;

        /**
         * The map of client-initiated requests awaiting a response, keyed by request id. Pass one
         * when something else also needs to see the pending requests. The handler keeps this map,
         * not a copy, and adds and removes entries from the threads of the transport, so it must be
         * mutable and safe for concurrent use. Defaults to a new {@link ConcurrentHashMap}.
         */
        public Builder pendingOperations(@Nullable Map<Long, CompletableFuture<String>> pendingOperations) {
            this.pendingOperations = pendingOperations;
            return this;
        }

        /**
         * The transport used to answer requests from the server. Required.
         */
        public Builder transport(McpTransport transport) {
            this.transport = transport;
            return this;
        }

        /**
         * The roots returned to a {@code roots/list} request. Defaults to no roots.
         */
        public Builder roots(@Nullable Supplier<List<McpRoot>> roots) {
            this.roots = roots;
            return this;
        }

        /**
         * Called with every log message from the server.
         */
        public Builder onLogMessage(@Nullable Consumer<McpLogMessage> onLogMessage) {
            this.onLogMessage = onLogMessage;
            return this;
        }

        /**
         * Called when the server reports that its list of tools changed.
         */
        public Builder onToolListUpdate(@Nullable Runnable onToolListUpdate) {
            this.onToolListUpdate = onToolListUpdate;
            return this;
        }

        /**
         * Called when the server reports that its list of resources changed.
         */
        public Builder onResourceListUpdate(@Nullable Runnable onResourceListUpdate) {
            this.onResourceListUpdate = onResourceListUpdate;
            return this;
        }

        /**
         * Called when the server reports that its list of prompts changed.
         */
        public Builder onPromptListUpdate(@Nullable Runnable onPromptListUpdate) {
            this.onPromptListUpdate = onPromptListUpdate;
            return this;
        }

        /**
         * Called with the URI of a resource the server reports as updated.
         */
        public Builder onResourceUpdate(@Nullable Consumer<String> onResourceUpdate) {
            this.onResourceUpdate = onResourceUpdate;
            return this;
        }

        /**
         * Called with every progress notification from the server.
         */
        public Builder progressHandler(@Nullable McpProgressHandler progressHandler) {
            this.progressHandler = progressHandler;
            return this;
        }

        /**
         * Called after the handler answered a ping from the server.
         */
        public Builder onServerPing(@Nullable Runnable onServerPing) {
            this.onServerPing = onServerPing;
            return this;
        }

        /**
         * Called after the handler answered a {@code roots/list} request from the server.
         */
        public Builder onServerRootsList(@Nullable Runnable onServerRootsList) {
            this.onServerRootsList = onServerRootsList;
            return this;
        }

        /**
         * Called with the request id and the reason, which may be null, when the server cancels a
         * request.
         */
        public Builder onServerCancelled(@Nullable BiConsumer<Long, @Nullable String> onServerCancelled) {
            this.onServerCancelled = onServerCancelled;
            return this;
        }

        /**
         * Called with the subscription id and the whole notification when the server acknowledges
         * a subscription.
         */
        public Builder onSubscriptionAcknowledged(
                @Nullable BiConsumer<Long, Map<String, Object>> onSubscriptionAcknowledged) {
            this.onSubscriptionAcknowledged = onSubscriptionAcknowledged;
            return this;
        }

        /**
         * Called with every request and notification from the server, before it is handled.
         */
        public Builder onServerMessage(@Nullable Consumer<McpServerMessageContext> onServerMessage) {
            this.onServerMessage = onServerMessage;
            return this;
        }

        /**
         * @throws IllegalArgumentException if no transport is set
         */
        public McpOperationHandler build() {
            return new McpOperationHandler(this);
        }
    }
}
