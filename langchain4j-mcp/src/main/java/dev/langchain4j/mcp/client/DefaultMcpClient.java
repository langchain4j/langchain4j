package dev.langchain4j.mcp.client;

import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.exception.ToolExecutionException;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.mcp.client.logging.DefaultMcpLogMessageHandler;
import dev.langchain4j.mcp.client.logging.McpLogMessageHandler;
import dev.langchain4j.mcp.client.progress.McpProgressHandler;
import dev.langchain4j.mcp.client.transport.McpOperationHandler;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.protocol.McpCallToolRequest;
import dev.langchain4j.mcp.protocol.McpCancellationNotification;
import dev.langchain4j.mcp.protocol.McpClientMessage;
import dev.langchain4j.mcp.protocol.McpClientNotification;
import dev.langchain4j.mcp.protocol.McpClientParams;
import dev.langchain4j.mcp.protocol.McpClientRequest;
import dev.langchain4j.mcp.protocol.McpGetPromptRequest;
import dev.langchain4j.mcp.protocol.McpImplementation;
import dev.langchain4j.mcp.protocol.McpInitializeParams;
import dev.langchain4j.mcp.protocol.McpInitializeRequest;
import dev.langchain4j.mcp.protocol.McpListPromptsRequest;
import dev.langchain4j.mcp.protocol.McpListResourceTemplatesRequest;
import dev.langchain4j.mcp.protocol.McpListResourcesRequest;
import dev.langchain4j.mcp.protocol.McpListToolsRequest;
import dev.langchain4j.mcp.protocol.McpPingRequest;
import dev.langchain4j.mcp.protocol.McpReadResourceRequest;
import dev.langchain4j.mcp.protocol.McpRootsListChangedNotification;
import dev.langchain4j.service.tool.ToolExecutionResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DefaultMcpClient implements McpClient {

    private static final Logger log = LoggerFactory.getLogger(DefaultMcpClient.class);
    private static final int DEFAULT_MAX_LIST_PAGES = 1_000;
    private static final int DEFAULT_MAX_LIST_SIZE = 50_000_000;

    static final ObjectMapper OBJECT_MAPPER =
            new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private final AtomicLong idGenerator = new AtomicLong(0);
    private final McpTransport transport;
    private final String key;
    private final String clientName;
    private final String clientVersion;
    private final String protocolVersion;
    private final Duration initializationTimeout;
    private final Duration toolExecutionTimeout;
    private final Duration resourcesTimeout;
    private final Duration promptsTimeout;
    private final Duration pingTimeout;
    private final JsonNode RESULT_TIMEOUT;
    private final String toolExecutionTimeoutErrorMessage;
    private final Map<Long, CompletableFuture<JsonNode>> pendingOperations = new ConcurrentHashMap<>();
    private final McpOperationHandler messageHandler;
    private final McpLogMessageHandler logHandler;
    private final AtomicReference<List<McpResource>> resourceRefs = new AtomicReference<>();
    private final AtomicReference<List<McpResourceTemplate>> resourceTemplateRefs = new AtomicReference<>();
    private final AtomicReference<List<McpPrompt>> promptRefs = new AtomicReference<>();
    private final AtomicReference<List<ToolSpecification>> toolListRefs = new AtomicReference<>();
    private final AtomicBoolean toolListOutOfDate = new AtomicBoolean(true);
    private final AtomicReference<CompletableFuture<Void>> toolListUpdateInProgress = new AtomicReference<>(null);
    private final Duration reconnectInterval;
    private volatile boolean closed = false;
    private final Boolean autoHealthCheck;
    private final Duration autoHealthCheckInterval;
    private final ScheduledExecutorService healthCheckScheduler;
    private final ReentrantLock initializationLock = new ReentrantLock();
    private final AtomicReference<List<McpRoot>> mcpRoots;
    private final Boolean cacheToolList;
    private final McpClientListener listener;
    private final McpMetaSupplier metaSupplier;
    private final int maxListPages;
    private final int maxListSize;

    public DefaultMcpClient(Builder builder) {
        maxListPages = ensureGreaterThanZero(getOrDefault(builder.maxListPages, DEFAULT_MAX_LIST_PAGES), "maxListPages");
        maxListSize = ensureGreaterThanZero(getOrDefault(builder.maxListSize, DEFAULT_MAX_LIST_SIZE), "maxListSize");
        try {
            transport = ensureNotNull(builder.transport, "transport");
            key = getOrDefault(builder.key, () -> UUID.randomUUID().toString());
            clientName = getOrDefault(builder.clientName, "langchain4j");
            clientVersion = getOrDefault(builder.clientVersion, "1.0");
            protocolVersion = getOrDefault(builder.protocolVersion, "2025-11-25");
            initializationTimeout = getOrDefault(builder.initializationTimeout, Duration.ofSeconds(30));
            toolExecutionTimeout = getOrDefault(builder.toolExecutionTimeout, Duration.ofSeconds(60));
            resourcesTimeout = getOrDefault(builder.resourcesTimeout, Duration.ofSeconds(60));
            promptsTimeout = getOrDefault(builder.promptsTimeout, Duration.ofSeconds(60));
            logHandler = getOrDefault(builder.logHandler, new DefaultMcpLogMessageHandler());
            pingTimeout = getOrDefault(builder.pingTimeout, Duration.ofSeconds(10));
            reconnectInterval = getOrDefault(builder.reconnectInterval, Duration.ofSeconds(5));
            autoHealthCheck = getOrDefault(builder.autoHealthCheck, Boolean.TRUE);
            autoHealthCheckInterval = getOrDefault(builder.autoHealthCheckInterval, Duration.ofSeconds(30));
            listener = builder.listener;
            metaSupplier = builder.metaSupplier;
            healthCheckScheduler = autoHealthCheck
                    ? Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "mcp-server-health-checker");
                        t.setDaemon(true);
                        return t;
                    })
                    : null;
            toolExecutionTimeoutErrorMessage =
                    getOrDefault(builder.toolExecutionTimeoutErrorMessage, "There was a timeout executing the tool");
            mcpRoots = new AtomicReference<>(getOrDefault(builder.roots, new ArrayList<>()));
            cacheToolList = getOrDefault(builder.cacheToolList, Boolean.TRUE);
            RESULT_TIMEOUT = JsonNodeFactory.instance.objectNode();
            messageHandler = new McpOperationHandler(
                    pendingOperations,
                    mcpRoots::get,
                    transport,
                    logHandler::handleLogMessage,
                    () -> toolListOutOfDate.set(true));
            ((ObjectNode) RESULT_TIMEOUT)
                    .putObject("result")
                    .putArray("content")
                    .addObject()
                    .put("type", "text")
                    .put("text", toolExecutionTimeoutErrorMessage);
            transport.onFailure(() -> {
                if (!closed) {
                    try {
                        TimeUnit.MILLISECONDS.sleep(reconnectInterval.toMillis());
                    } catch (InterruptedException e) {
                        throw new RuntimeException(e);
                    }
                    log.info("Trying to reconnect...");
                    triggerReconnection();
                }
            });
            initialize();
            startAutoHealthCheck();
        } catch (RuntimeException e) {
            // Mark the client as closed if initialization fails,
            // so that the transport callback won't try to
            // reinitialize it (indefinitely).
            closed = true;
            throw e;
        }
    }

    private void initialize() {
        transport.start(messageHandler);
        long operationId = idGenerator.getAndIncrement();
        McpInitializeRequest request = new McpInitializeRequest(operationId);
        McpInitializeParams params = createInitializeParams();
        request.setParams(params);
        applyMeta(request, null);
        try {
            JsonNode capabilities =
                    transport.initialize(request).get(initializationTimeout.toMillis(), TimeUnit.MILLISECONDS);
            log.debug("MCP server capabilities: {}", capabilities.get("result"));
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            pendingOperations.remove(operationId);
        }
    }

    private McpInitializeParams createInitializeParams() {
        McpInitializeParams params = new McpInitializeParams();
        params.setProtocolVersion(protocolVersion);

        McpImplementation clientInfo = new McpImplementation();
        clientInfo.setName(clientName);
        clientInfo.setVersion(clientVersion);
        params.setClientInfo(clientInfo);

        McpInitializeParams.Capabilities capabilities = new McpInitializeParams.Capabilities();
        McpInitializeParams.Capabilities.Roots roots = new McpInitializeParams.Capabilities.Roots();
        roots.setListChanged(true);
        capabilities.setRoots(roots);
        params.setCapabilities(capabilities);

        return params;
    }

    @Override
    public String key() {
        return key;
    }

    @Override
    public List<ToolSpecification> listTools() {
        return listTools(null);
    }

    @Override
    public List<ToolSpecification> listTools(InvocationContext invocationContext) {
        assertNotClosed();
        if (isToolListRefreshNeeded()) {
            CompletableFuture<Void> updateInProgress = this.toolListUpdateInProgress.get();
            if (updateInProgress != null) {
                // if an update is already in progress, wait for it to finish
                updateInProgress.join();
                return toolListRefs.get();
            } else {
                // if no update is in progress, start one
                CompletableFuture<Void> update = new CompletableFuture<>();
                this.toolListUpdateInProgress.set(update);
                try {
                    obtainToolList(invocationContext);
                    toolListOutOfDate.set(false);
                } finally {
                    update.complete(null);
                    toolListUpdateInProgress.set(null);
                }
                return toolListRefs.get();
            }
        } else {
            return toolListRefs.get();
        }
    }

    private boolean isToolListRefreshNeeded() {
        return Boolean.FALSE.equals(cacheToolList) || toolListOutOfDate.get();
    }

    /**
     * Evicts the tool list cache, forcing the next call to
     * {@link #listTools()} to retrieve a fresh list of tools
     * from the MCP server.
     */
    public void evictToolListCache() {
        toolListOutOfDate.set(true);
    }

    @Override
    public ToolExecutionResult executeTool(ToolExecutionRequest executionRequest) {
        return executeTool(executionRequest, null);
    }

    @Override
    public ToolExecutionResult executeTool(ToolExecutionRequest executionRequest, InvocationContext invocationContext) {
        assertNotClosed();
        ObjectNode arguments = null;
        try {
            String args = executionRequest.arguments();
            if (isNullOrBlank(args)) {
                args = "{}";
            }
            arguments = OBJECT_MAPPER.readValue(args, ObjectNode.class);
        } catch (JsonProcessingException e) {
            throw new ToolArgumentsException(e);
        }
        long operationId = idGenerator.getAndIncrement();
        McpCallToolRequest operation = new McpCallToolRequest(operationId, executionRequest.name(), arguments);
        long timeoutMillis = toolExecutionTimeout.toMillis() == 0 ? Integer.MAX_VALUE : toolExecutionTimeout.toMillis();
        CompletableFuture<JsonNode> resultFuture = null;
        JsonNode result = null;
        McpCallContext context = new McpCallContext(invocationContext, operation);
        try {
            if (listener != null) {
                listener.beforeExecuteTool(context);
            }
            applyMeta(operation, context);
            resultFuture = transport.executeOperationWithResponse(context);
            result = resultFuture.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            if (listener != null) {
                listener.onExecuteToolError(context, timeout);
            }
            McpCancellationNotification cancellation = new McpCancellationNotification(operationId, "Timeout");
            applyMeta(cancellation, null);
            transport.executeOperationWithoutResponse(cancellation);
            return ToolExecutionHelper.extractResult(RESULT_TIMEOUT, false);
        } catch (ExecutionException e) {
            if (listener != null) {
                listener.onExecuteToolError(context, e);
            }
            throw new ToolExecutionException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } finally {
            pendingOperations.remove(operationId);
        }
        try {
            ToolExecutionResult toolResult = ToolExecutionHelper.extractResult(result, false);
            if (listener != null) {
                listener.afterExecuteTool(
                        context, toolResult, (Map<String, Object>) ToolExecutionHelper.toObject(result));
            }
            return toolResult;
        } catch (ToolExecutionException e) {
            if (e.errorCode() != null) {
                // protocol error
                if (listener != null) {
                    listener.onExecuteToolError(context, e);
                }
            } else {
                // application-level error (called "Tool Execution Error" in MCP spec)
                // -> we notify the listener with afterExecuteTool
                if (listener != null) {
                    listener.afterExecuteTool(
                            context, ToolExecutionHelper.extractResult(result, true), (Map<String, Object>)
                                    ToolExecutionHelper.toObject(result));
                }
            }
            throw e;
        }
    }

    @Override
    public List<McpResource> listResources() {
        return listResources(null);
    }

    @Override
    public List<McpResource> listResources(InvocationContext invocationContext) {
        assertNotClosed();
        if (resourceRefs.get() == null) {
            obtainResourceList(invocationContext);
        }
        return resourceRefs.get();
    }

    @Override
    public McpReadResourceResult readResource(String uri) {
        return readResource(uri, null);
    }

    @Override
    public McpReadResourceResult readResource(String uri, InvocationContext invocationContext) {
        assertNotClosed();
        final long operationId = idGenerator.getAndIncrement();
        McpReadResourceRequest operation = new McpReadResourceRequest(operationId, uri);
        McpCallContext context = new McpCallContext(invocationContext, operation);
        long timeoutMillis = resourcesTimeout.toMillis() == 0 ? Integer.MAX_VALUE : resourcesTimeout.toMillis();
        JsonNode result = null;
        CompletableFuture<JsonNode> resultFuture = null;
        if (listener != null) {
            listener.beforeResourceGet(context);
        }
        applyMeta(operation, context);
        try {
            resultFuture = transport.executeOperationWithResponse(context);
            result = resultFuture.get(timeoutMillis, TimeUnit.MILLISECONDS);
            McpReadResourceResult resourceResult = ResourcesHelper.parseResourceContents(result);
            if (listener != null) {
                listener.afterResourceGet(
                        context, resourceResult, (Map<String, Object>) ToolExecutionHelper.toObject(result));
            }
            return resourceResult;
        } catch (ExecutionException | TimeoutException e) {
            if (listener != null) {
                listener.onResourceGetError(context, e);
            }
            throw new RuntimeException(e);
        } catch (InterruptedException e) {
            Thread.interrupted();
            throw new RuntimeException(e);
        } catch (McpException e) {
            if (listener != null) {
                listener.onResourceGetError(context, e);
            }
            throw e;
        } finally {
            pendingOperations.remove(operationId);
        }
    }

    @Override
    public List<McpPrompt> listPrompts() {
        assertNotClosed();
        if (promptRefs.get() == null) {
            obtainPromptList();
        }
        return promptRefs.get();
    }

    @Override
    public McpGetPromptResult getPrompt(String name, Map<String, Object> arguments) {
        assertNotClosed();
        long operationId = idGenerator.getAndIncrement();
        McpGetPromptRequest operation =
                new McpGetPromptRequest(operationId, name, arguments == null ? Map.of() : arguments);
        McpCallContext context = new McpCallContext(null, operation);
        long timeoutMillis = promptsTimeout.toMillis() == 0 ? Integer.MAX_VALUE : promptsTimeout.toMillis();
        JsonNode result = null;
        CompletableFuture<JsonNode> resultFuture = null;
        if (listener != null) {
            listener.beforePromptGet(context);
        }
        applyMeta(operation, context);
        try {
            resultFuture = transport.executeOperationWithResponse(context);
            result = resultFuture.get(timeoutMillis, TimeUnit.MILLISECONDS);
            McpGetPromptResult promptResult = PromptsHelper.parsePromptContents(result);
            if (listener != null) {
                listener.afterPromptGet(
                        context, promptResult, (Map<String, Object>) ToolExecutionHelper.toObject(result));
            }
            return promptResult;
        } catch (ExecutionException | TimeoutException e) {
            if (listener != null) {
                listener.onPromptGetError(context, e);
            }
            throw new RuntimeException(e);
        } catch (InterruptedException e) {
            Thread.interrupted();
            throw new RuntimeException(e);
        } catch (McpException e) {
            if (listener != null) {
                listener.onPromptGetError(context, e);
            }
            throw e;
        } finally {
            pendingOperations.remove(operationId);
        }
    }

    @Override
    public void checkHealth() {
        assertNotClosed();
        transport.checkHealth();
        long operationId = idGenerator.getAndIncrement();
        McpPingRequest ping = new McpPingRequest(operationId);
        applyMeta(ping, null);
        try {
            CompletableFuture<JsonNode> resultFuture = transport.executeOperationWithResponse(ping);
            resultFuture.get(pingTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            throw new RuntimeException(e);
        } finally {
            pendingOperations.remove(operationId);
        }
    }

    @Override
    public void setRoots(final List<McpRoot> roots) {
        this.mcpRoots.set(roots);
        McpRootsListChangedNotification notification = new McpRootsListChangedNotification();
        applyMeta(notification, null);
        transport.executeOperationWithoutResponse(notification);
    }

    @Override
    public List<McpResourceTemplate> listResourceTemplates() {
        return listResourceTemplates(null);
    }

    @Override
    public List<McpResourceTemplate> listResourceTemplates(InvocationContext invocationContext) {
        assertNotClosed();
        if (resourceTemplateRefs.get() == null) {
            obtainResourceTemplateList(invocationContext);
        }
        return resourceTemplateRefs.get();
    }

    private synchronized void obtainToolList(InvocationContext invocationContext) {
        toolListRefs.set(fetchPaginatedList(
                "tools/list",
                (id, cursor) -> new McpListToolsRequest(id, cursor),
                toolExecutionTimeout,
                invocationContext,
                result -> ToolSpecificationHelper.toolSpecificationListFromMcpResponse(
                        (ArrayNode) result.get("result").get("tools"))));
    }

    private synchronized void obtainResourceList(InvocationContext invocationContext) {
        if (resourceRefs.get() != null) {
            return;
        }
        resourceRefs.set(fetchPaginatedList(
                "resources/list",
                (id, cursor) -> new McpListResourcesRequest(id, cursor),
                resourcesTimeout,
                invocationContext,
                ResourcesHelper::parseResourceRefs));
    }

    private synchronized void obtainResourceTemplateList(InvocationContext invocationContext) {
        if (resourceTemplateRefs.get() != null) {
            return;
        }
        resourceTemplateRefs.set(fetchPaginatedList(
                "resources/templates/list",
                (id, cursor) -> new McpListResourceTemplatesRequest(id, cursor),
                resourcesTimeout,
                invocationContext,
                ResourcesHelper::parseResourceTemplateRefs));
    }

    private void startAutoHealthCheck() {
        if (Boolean.FALSE.equals(autoHealthCheck)) {
            return;
        }
        Runnable healthCheckTask = () -> {
            try {
                checkHealth();
            } catch (Exception e) {
                log.warn("mcp server health check failed. Attempting to reconnect...", e);
                triggerReconnection();
            }
        };
        healthCheckScheduler.scheduleAtFixedRate(
                healthCheckTask,
                autoHealthCheckInterval.toMillis(),
                autoHealthCheckInterval.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    private void triggerReconnection() {
        if (initializationLock.tryLock()) {
            try {
                initialize();
            } catch (Exception e) {
                log.warn("mcp server reconnection failed", e);
            } finally {
                initializationLock.unlock();
            }
        }
    }

    private synchronized void obtainPromptList() {
        if (promptRefs.get() != null) {
            return;
        }
        promptRefs.set(fetchPaginatedList(
                "prompts/list",
                (id, cursor) -> new McpListPromptsRequest(id, cursor),
                promptsTimeout,
                null,
                PromptsHelper::parsePromptRefs));
    }

    private <T> List<T> fetchPaginatedList(
            String listMethod,
            BiFunction<Long, String, McpClientRequest> requestFactory,
            Duration timeout,
            InvocationContext invocationContext,
            Function<JsonNode, List<T>> resultParser) {
        long timeoutMillis = timeout.toMillis() == 0 ? Integer.MAX_VALUE : timeout.toMillis();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        List<T> allItems = new ArrayList<>();
        Set<String> seenCursors = new HashSet<>();
        int pages = 0;
        long totalSize = 0;
        String cursor = null;
        do {
            if (pages == maxListPages) {
                throw new IllegalResponseException("The MCP server returned more than " + maxListPages
                        + " pages for " + listMethod + ". If the server really has that many entries, raise the limit"
                        + " with DefaultMcpClient.Builder.maxListPages(...)");
            }
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) {
                throw new RuntimeException(new TimeoutException(
                        "The MCP server did not return all pages for " + listMethod + " within " + timeout));
            }
            pages++;
            McpClientRequest operation = requestFactory.apply(idGenerator.getAndIncrement(), cursor);
            McpCallContext context = new McpCallContext(invocationContext, operation);
            applyMeta(operation, context);
            JsonNode result;
            try {
                CompletableFuture<JsonNode> resultFuture = transport.executeOperationWithResponse(context);
                result = resultFuture.get(remainingNanos, TimeUnit.NANOSECONDS);
            } catch (ExecutionException | InterruptedException | TimeoutException e) {
                throw new RuntimeException(e);
            } finally {
                pendingOperations.remove(operation.getId());
            }
            totalSize += result.toString().length();
            if (totalSize > maxListSize) {
                throw new IllegalResponseException("The responses of the MCP server for " + listMethod
                        + " are larger than " + maxListSize + " characters in total. If the server really has that"
                        + " many entries, raise the limit with DefaultMcpClient.Builder.maxListSize(...)");
            }
            allItems.addAll(resultParser.apply(result));
            cursor = getNextCursor(result);
            if (cursor != null && !seenCursors.add(cursor)) {
                throw new IllegalResponseException("The MCP server returned the same cursor twice for " + listMethod
                        + ", so the list would never end");
            }
        } while (cursor != null);
        return allItems;
    }

    private static String getNextCursor(JsonNode response) {
        JsonNode resultNode = response.get("result");
        if (resultNode != null && resultNode.has("nextCursor")) {
            String nextCursor = resultNode.get("nextCursor").asText();
            if (!nextCursor.isEmpty()) {
                return nextCursor;
            }
        }
        return null;
    }

    @Override
    public void close() {
        closed = true;
        if (healthCheckScheduler != null) {
            healthCheckScheduler.shutdownNow();
        }
        try {
            transport.close();
        } catch (Exception e) {
            log.warn("Cannot close MCP transport", e);
        }
    }

    private void applyMeta(McpClientMessage message, McpCallContext context) {
        if (metaSupplier == null) {
            return;
        }
        Map<String, Object> meta = metaSupplier.apply(context);
        if (meta == null || meta.isEmpty()) {
            return;
        }
        if (message instanceof McpClientRequest request) {
            if (request.getParams() == null) {
                request.setParams(new McpClientParams());
            }
            request.getParams().setMeta(meta);
        } else if (message instanceof McpClientNotification notification) {
            if (notification.getParams() == null) {
                notification.setParams(new McpClientParams());
            }
            notification.getParams().setMeta(meta);
        }
    }

    private void assertNotClosed() {
        if (closed) {
            throw new IllegalStateException("The client is closed");
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private String toolExecutionTimeoutErrorMessage;
        private McpTransport transport;
        private String key;
        private String clientName;
        private String clientVersion;
        private String protocolVersion;
        private Duration initializationTimeout;
        private Duration toolExecutionTimeout;
        private Duration resourcesTimeout;
        private Duration pingTimeout;
        private Duration promptsTimeout;
        private McpLogMessageHandler logHandler;
        private Duration reconnectInterval;
        private Boolean autoHealthCheck;
        private Duration autoHealthCheckInterval;
        private List<McpRoot> roots;
        private Boolean cacheToolList;
        private McpClientListener listener;
        private McpProgressHandler progressHandler;
        private McpMetaSupplier metaSupplier;
        private Integer maxListPages;
        private Integer maxListSize;

        /**
         * Sets the transport protocol to use for communicating with the
         * MCP server. This is a mandatory parameter. A successfully
         * constructed DefaultMcpClient takes over the resource ownership
         * of this transport and will close it when it itself is closed.
         */
        public Builder transport(McpTransport transport) {
            this.transport = transport;
            return this;
        }

        /**
         * Sets a unique identifier for the client. If none is provided, a
         * UUID will be automatically generated.
         */
        public Builder key(String key) {
            this.key = key;
            return this;
        }

        /**
         * Sets the name that the client will use to identify itself to the
         * MCP server in the initialization message. The default value is
         * "langchain4j".
         */
        public Builder clientName(String clientName) {
            this.clientName = clientName;
            return this;
        }

        /**
         * Sets the version string that the client will use to identify
         * itself to the MCP server in the initialization message. The
         * default value is "1.0".
         */
        public Builder clientVersion(String clientVersion) {
            this.clientVersion = clientVersion;
            return this;
        }

        /**
         * Sets the protocol version that the client will advertise in the
         * initialization message. The default value right now is
         * "2024-11-05", but will change over time in later langchain4j
         * versions.
         */
        public Builder protocolVersion(String protocolVersion) {
            this.protocolVersion = protocolVersion;
            return this;
        }

        /**
         * Sets the timeout for initializing the client.
         * The default value is 30 seconds.
         */
        public Builder initializationTimeout(Duration initializationTimeout) {
            this.initializationTimeout = initializationTimeout;
            return this;
        }

        /**
         * Sets the timeout for tool execution.
         * This value applies to each tool execution individually.
         * It also applies to listing the tools: there, it covers all pages of the list together.
         * The default value is 60 seconds.
         * A value of zero means no timeout.
         */
        public Builder toolExecutionTimeout(Duration toolExecutionTimeout) {
            this.toolExecutionTimeout = toolExecutionTimeout;
            return this;
        }

        /**
         * Sets the timeout for resource-related operations (listing resources as well as reading the contents of a resource).
         * When listing resources or resource templates, it covers all pages of the list together.
         * The default value is 60 seconds.
         * A value of zero means no timeout.
         */
        public Builder resourcesTimeout(Duration resourcesTimeout) {
            this.resourcesTimeout = resourcesTimeout;
            return this;
        }

        /**
         * Sets the timeout for prompt-related operations (listing prompts as well as rendering the contents of a prompt).
         * When listing prompts, it covers all pages of the list together.
         * The default value is 60 seconds.
         * A value of zero means no timeout.
         */
        public Builder promptsTimeout(Duration promptsTimeout) {
            this.promptsTimeout = promptsTimeout;
            return this;
        }

        /**
         * Sets the error message to return when a tool execution times out.
         * The default value is "There was a timeout executing the tool".
         */
        public Builder toolExecutionTimeoutErrorMessage(String toolExecutionTimeoutErrorMessage) {
            this.toolExecutionTimeoutErrorMessage = toolExecutionTimeoutErrorMessage;
            return this;
        }

        /**
         * Sets the log message handler for the client.
         */
        public Builder logHandler(McpLogMessageHandler logHandler) {
            this.logHandler = logHandler;
            return this;
        }

        /**
         * The timeout to apply when waiting for a ping response.
         * Currently, this is only used in the health check - if the
         * server does not send a pong within this timeframe, the health
         * check will fail. The timeout is 10 seconds.
         */
        public Builder pingTimeout(Duration pingTimeout) {
            this.pingTimeout = pingTimeout;
            return this;
        }

        /**
         * The delay before attempting to reconnect after a failed connection.
         * The default is 5 seconds.
         */
        public Builder reconnectInterval(Duration reconnectInterval) {
            this.reconnectInterval = reconnectInterval;
            return this;
        }

        /**
         * Enables or disables the automatic health check feature.
         * When enabled, the client will periodically send ping messages to the server
         * to ensure the connection is alive, and will attempt to reconnect if it's not.
         * The default is enabled
         */
        public Builder autoHealthCheck(boolean autoHealthCheck) {
            this.autoHealthCheck = autoHealthCheck;
            return this;
        }

        /**
         * Sets the interval for the automatic health checks.
         * This is only used when the auto health check feature is enabled.
         * The default is 30 seconds
         */
        public Builder autoHealthCheckInterval(Duration interval) {
            this.autoHealthCheckInterval = interval;
            return this;
        }

        /**
         * Specify the initial set of roots that are available to the server upon its request.
         */
        public Builder roots(List<McpRoot> roots) {
            this.roots = new ArrayList<>(roots);
            return this;
        }

        /**
         * If set to true, the client will cache the tool list obtained
         * from the server until it's notified by the server that the tools
         * have changed or until the cache is evicted. If set to false,
         * there is no tool caching and the client will always fetch the
         * tool list from the server.
         * The default is true.
         */
        public Builder cacheToolList(boolean cacheToolList) {
            this.cacheToolList = cacheToolList;
            return this;
        }

        /**
         * Sets a listener to receive MCP client events.
         * A listener is notified before and after each call to the MCP server.
         * Currently, this applies to tool calls, resource retrievals, and prompt retrievals.
         */
        public Builder listener(McpClientListener listener) {
            this.listener = listener;
            return this;
        }

        /**
         * Sets the progress handler for the client. When set, the client will include
         * a progress token in tool execution requests, and progress notifications
         * received from the server will be forwarded to this handler.
         */
        public Builder progressHandler(McpProgressHandler progressHandler) {
            this.progressHandler = progressHandler;
            return this;
        }

        /**
         * Sets a supplier of {@code _meta} fields for MCP client requests and notifications.
         * The supplier is called before every request or notification sent to the server.
         * Unlike HTTP headers, this applies to all transports.
         */
        public Builder metaSupplier(McpMetaSupplier metaSupplier) {
            this.metaSupplier = metaSupplier;
            return this;
        }

        /**
         * The maximum number of pages that the client requests for one list operation: listing the tools,
         * resources, resource templates or prompts of the server.
         * A server returns a long list in pages, and the client requests the next page as long as the server
         * returns a cursor for it. This limit protects your application from a server that never stops
         * returning cursors.
         * When the server returns more pages, the list operation fails with an {@link IllegalResponseException}.
         * The list operation also fails when the server returns the same cursor twice, independently of this limit.
         * Defaults to 1,000.
         *
         * @param maxListPages the maximum number of pages, must be greater than zero;
         *                     {@code null} means the default. {@link #build()} throws an
         *                     {@link IllegalArgumentException} for zero or a negative value.
         * @return this builder
         * @see #maxListSize(Integer)
         * @since 1.11.16
         */
        public Builder maxListPages(Integer maxListPages) {
            this.maxListPages = maxListPages;
            return this;
        }

        /**
         * The maximum total size, in characters, of the server responses for one list operation: listing the tools,
         * resources, resource templates or prompts of the server.
         * The size of all pages of the list operation is added up.
         * This limit protects your application from a server that keeps returning pages until it runs out of memory.
         * Each response counts once the client has received all of it, so this limit does not limit the size of
         * one response.
         * When the responses are larger, the list operation fails with an {@link IllegalResponseException}.
         * Defaults to 50,000,000.
         *
         * @param maxListSize the maximum total size in characters, must be greater than zero;
         *                    {@code null} means the default. {@link #build()} throws an
         *                    {@link IllegalArgumentException} for zero or a negative value.
         * @return this builder
         * @see #maxListPages(Integer)
         * @since 1.11.16
         */
        public Builder maxListSize(Integer maxListSize) {
            this.maxListSize = maxListSize;
            return this;
        }

        public DefaultMcpClient build() {
            return new DefaultMcpClient(this);
        }
    }
}
