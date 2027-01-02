package dev.langchain4j.mcp.client;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.JsonException;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.exception.ToolExecutionException;
import dev.langchain4j.internal.DefaultExecutorProvider;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.logging.DefaultMcpLogMessageHandler;
import dev.langchain4j.mcp.client.logging.McpLogMessageHandler;
import dev.langchain4j.mcp.client.progress.McpProgressHandler;
import dev.langchain4j.mcp.client.transport.McpHeaderEncoding;
import dev.langchain4j.mcp.client.transport.McpJson;
import dev.langchain4j.mcp.client.transport.McpOperationHandler;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.protocol.McpCallToolParams;
import dev.langchain4j.mcp.protocol.McpCallToolRequest;
import dev.langchain4j.mcp.protocol.McpCancelTaskRequest;
import dev.langchain4j.mcp.protocol.McpCancellationNotification;
import dev.langchain4j.mcp.protocol.McpClientMessage;
import dev.langchain4j.mcp.protocol.McpClientNotification;
import dev.langchain4j.mcp.protocol.McpClientParams;
import dev.langchain4j.mcp.protocol.McpClientRequest;
import dev.langchain4j.mcp.protocol.McpErrorResponse;
import dev.langchain4j.mcp.protocol.McpGetPromptParams;
import dev.langchain4j.mcp.protocol.McpGetPromptRequest;
import dev.langchain4j.mcp.protocol.McpGetTaskRequest;
import dev.langchain4j.mcp.protocol.McpImplementation;
import dev.langchain4j.mcp.protocol.McpInitializeParams;
import dev.langchain4j.mcp.protocol.McpInitializeRequest;
import dev.langchain4j.mcp.protocol.McpInitializeResult;
import dev.langchain4j.mcp.protocol.McpListPromptsRequest;
import dev.langchain4j.mcp.protocol.McpListResourceTemplatesRequest;
import dev.langchain4j.mcp.protocol.McpListResourcesRequest;
import dev.langchain4j.mcp.protocol.McpListToolsRequest;
import dev.langchain4j.mcp.protocol.McpListToolsResult;
import dev.langchain4j.mcp.protocol.McpPingRequest;
import dev.langchain4j.mcp.protocol.McpReadResourceParams;
import dev.langchain4j.mcp.protocol.McpReadResourceRequest;
import dev.langchain4j.mcp.protocol.McpRootsListChangedNotification;
import dev.langchain4j.mcp.protocol.McpServerDiscoverParams;
import dev.langchain4j.mcp.protocol.McpServerDiscoverRequest;
import dev.langchain4j.mcp.protocol.McpServerDiscoverResponse;
import dev.langchain4j.mcp.protocol.McpSubscribeResourceRequest;
import dev.langchain4j.mcp.protocol.McpSubscriptionsListenParams;
import dev.langchain4j.mcp.protocol.McpSubscriptionsListenRequest;
import dev.langchain4j.mcp.protocol.McpUnsubscribeResourceRequest;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.spi.CapturedContext;
import dev.langchain4j.spi.ExecutorProvider;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DefaultMcpClient implements McpClient {

    private static final Logger log = LoggerFactory.getLogger(DefaultMcpClient.class);
    private static final int DEFAULT_MULTI_ROUND_TRIP_MAX_RETRIES = 3;
    private static final int DEFAULT_MAX_LIST_PAGES = 1_000;
    private static final int DEFAULT_MAX_LIST_SIZE = 50_000_000;
    private static final String TASKS_EXTENSION = "io.modelcontextprotocol/tasks";
    private static final long DEFAULT_TASK_POLL_INTERVAL_MILLIS = 1000;
    private static final int JSON_RPC_METHOD_NOT_FOUND = -32601;

    /**
     * The first MCP protocol version that conveys version, identity and capabilities as
     * per-request metadata instead of an {@code initialize} handshake.
     */
    static final String PROTOCOL_VERSION_MODERN = "2026-07-28";

    static final String PROTOCOL_VERSION_LEGACY = "2025-11-25";
    static final String PROTOCOL_VERSION_LEGACY_OLD = "2024-11-05";

    private final AtomicLong idGenerator = new AtomicLong(0);
    private final McpTransport transport;
    private final String key;
    private final boolean hasExplicitKey;
    private final boolean trustToolHints;
    private final String clientName;
    private final String clientVersion;
    private final String protocolVersion;
    private volatile boolean modernProtocol;
    private volatile String modernProtocolVersion;
    private final Duration initializationTimeout;
    private final Duration protocolDetectionTimeout;
    private final Duration toolExecutionTimeout;
    private final Duration resourcesTimeout;
    private final Duration promptsTimeout;
    private final Duration pingTimeout;
    private static final String MCP_SERVER_INFO_META_KEY = "io.modelcontextprotocol/serverInfo";

    private final String toolExecutionTimeoutErrorMessage;
    private final Map<Long, CompletableFuture<String>> pendingOperations = new ConcurrentHashMap<>();
    private final McpOperationHandler messageHandler;
    private final McpLogMessageHandler logHandler;
    private final McpProgressHandler progressHandler;
    private final ListCache<McpResource> resourceCache = new ListCache<>();
    private final ListCache<McpResourceTemplate> resourceTemplateCache = new ListCache<>();
    private final ListCache<McpPrompt> promptCache = new ListCache<>();
    private final ListCache<ToolSpecification> toolListCache = new ListCache<>();
    // The tool list of the last successful fetch, kept even when it was not cached (caching is off, or the
    // cache was invalidated while the fetch was in flight). Only used to build Mcp-Param headers.
    private volatile List<ToolSpecification> lastFetchedToolList;
    private final BiConsumer<McpClient, String> onResourceUpdated;
    private final Duration reconnectInterval;
    private volatile boolean closed = false;
    private final Boolean autoHealthCheck;
    private final Duration autoHealthCheckInterval;
    private final ScheduledExecutorService healthCheckScheduler;
    private final ReentrantLock initializationLock = new ReentrantLock();
    private final AtomicReference<List<McpRoot>> mcpRoots;
    private final Boolean cacheToolList;
    private final Boolean cacheResourceList;
    private final Boolean cachePromptList;
    private final List<McpClientListener> listeners;
    private final McpMetaSupplier metaSupplier;
    private final McpToolResultConverter toolResultConverter;

    private volatile @Nullable McpInitializeResult initializeResult;
    private final int multiRoundTripMaxRetries;
    private final int maxToolSchemaSize;
    private final int maxListPages;
    private final int maxListSize;
    private final boolean tasksExtensionEnabled;
    private final boolean subscribeToToolListChanges;
    private final boolean subscribeToPromptListChanges;
    private final boolean subscribeToResourceListChanges;
    private final Map<Long, CompletableFuture<String>> activeSubscriptions = new ConcurrentHashMap<>();
    private final Map<Long, CompletableFuture<Map<String, Object>>> pendingSubscriptionAcks = new ConcurrentHashMap<>();
    private volatile CompletableFuture<String> listChangeSubscriptionFuture;
    private final AtomicLong listChangeSubscribeGeneration = new AtomicLong();
    private final AtomicInteger listChangeRetryAttempt = new AtomicInteger();
    private final Executor listChangeResubscribeExecutor;
    private volatile CapturedContext listChangeSubscribeContext = CapturedContext.NONE;

    public DefaultMcpClient(Builder builder) {
        transport = ensureNotNull(builder.transport, "transport");
        maxToolSchemaSize = ensureGreaterThanZero(
                getOrDefault(builder.maxToolSchemaSize, ToolSpecificationHelper.DEFAULT_MAX_TOOL_SCHEMA_SIZE),
                "maxToolSchemaSize");
        maxListPages =
                ensureGreaterThanZero(getOrDefault(builder.maxListPages, DEFAULT_MAX_LIST_PAGES), "maxListPages");
        maxListSize = ensureGreaterThanZero(getOrDefault(builder.maxListSize, DEFAULT_MAX_LIST_SIZE), "maxListSize");
        try {
            key = getOrDefault(builder.key, () -> UUID.randomUUID().toString());
            hasExplicitKey = builder.key != null;
            trustToolHints = getOrDefault(builder.trustToolHints, false);
            clientName = getOrDefault(builder.clientName, "langchain4j");
            clientVersion = getOrDefault(builder.clientVersion, "1.0");
            protocolVersion = builder.protocolVersion;
            initializationTimeout = getOrDefault(builder.initializationTimeout, Duration.ofSeconds(30));
            // Defaults to the initialization timeout: a stdio server is usually a subprocess that
            // has to boot before it can answer anything, and cutting the detection request short
            // would misdetect it as a legacy server.
            protocolDetectionTimeout = getOrDefault(builder.protocolDetectionTimeout, initializationTimeout);
            toolExecutionTimeout = getOrDefault(builder.toolExecutionTimeout, Duration.ofSeconds(60));
            resourcesTimeout = getOrDefault(builder.resourcesTimeout, Duration.ofSeconds(60));
            promptsTimeout = getOrDefault(builder.promptsTimeout, Duration.ofSeconds(60));
            logHandler = getOrDefault(builder.logHandler, new DefaultMcpLogMessageHandler());
            progressHandler = builder.progressHandler;
            pingTimeout = getOrDefault(builder.pingTimeout, Duration.ofSeconds(10));
            reconnectInterval = getOrDefault(builder.reconnectInterval, Duration.ofSeconds(5));
            listChangeResubscribeExecutor =
                    getOrDefault(builder.listChangeResubscribeExecutor, DefaultExecutorProvider::getDefaultExecutor);
            autoHealthCheck = getOrDefault(builder.autoHealthCheck, Boolean.TRUE);
            autoHealthCheckInterval = getOrDefault(builder.autoHealthCheckInterval, Duration.ofSeconds(30));
            listeners = List.copyOf(builder.listeners);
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
            cacheResourceList = getOrDefault(builder.cacheResourceList, Boolean.TRUE);
            cachePromptList = getOrDefault(builder.cachePromptList, Boolean.TRUE);
            onResourceUpdated = builder.onResourceUpdated;
            toolResultConverter = getOrDefault(builder.toolResultConverter, DefaultMcpToolResultConverter::new);
            multiRoundTripMaxRetries =
                    getOrDefault(builder.multiRoundTripMaxRetries, DEFAULT_MULTI_ROUND_TRIP_MAX_RETRIES);
            tasksExtensionEnabled = getOrDefault(builder.tasksExtensionEnabled, Boolean.FALSE);
            subscribeToToolListChanges = getOrDefault(builder.subscribeToToolListChanges, Boolean.TRUE);
            subscribeToPromptListChanges = getOrDefault(builder.subscribeToPromptListChanges, Boolean.TRUE);
            subscribeToResourceListChanges = getOrDefault(builder.subscribeToResourceListChanges, Boolean.TRUE);
            messageHandler = McpOperationHandler.builder()
                    .pendingOperations(pendingOperations)
                    .roots(mcpRoots::get)
                    .transport(transport)
                    .onLogMessage(message -> {
                        logHandler.handleLogMessage(message);
                        notifyListeners(l -> l.onNotificationMessage(message));
                    })
                    .onToolListUpdate(() -> {
                        toolListCache.invalidate();
                        onListChangeSubscriptionLive();
                        notifyListeners(l -> l.onNotificationToolsListChanged());
                    })
                    .onResourceListUpdate(() -> {
                        resourceCache.invalidate();
                        resourceTemplateCache.invalidate();
                        onListChangeSubscriptionLive();
                        notifyListeners(l -> l.onNotificationResourcesListChanged());
                    })
                    .onPromptListUpdate(() -> {
                        promptCache.invalidate();
                        onListChangeSubscriptionLive();
                        notifyListeners(l -> l.onNotificationPromptsListChanged());
                    })
                    .onResourceUpdate(uri -> {
                        if (onResourceUpdated != null) {
                            onResourceUpdated.accept(this, uri);
                        }
                        notifyListeners(l -> l.onNotificationResourceUpdated(uri));
                    })
                    .progressHandler(notification -> {
                        if (progressHandler != null) {
                            progressHandler.onProgress(notification);
                        }
                        notifyListeners(l -> l.onNotificationProgress(notification));
                    })
                    .onServerPing(() -> notifyListeners(l -> l.onServerPing()))
                    .onServerRootsList(() -> notifyListeners(l -> l.onServerRootsList()))
                    .onServerCancelled(
                            (requestId, reason) -> notifyListeners(l -> l.onNotificationCancelled(requestId, reason)))
                    .onSubscriptionAcknowledged((subscriptionId, message) -> {
                        CompletableFuture<Map<String, Object>> ackFuture =
                                pendingSubscriptionAcks.remove(subscriptionId);
                        if (ackFuture != null) {
                            ackFuture.complete(message);
                        }
                    })
                    .onServerMessage(serverMessage -> notifyListeners(l -> l.onServerMessage(serverMessage)))
                    .build();
            transport.onFailure(() -> {
                if (!closed) {
                    try {
                        TimeUnit.MILLISECONDS.sleep(reconnectInterval.toMillis());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    log.info("Trying to reconnect...");
                    triggerReconnection();
                }
            });
            initialize();
            startAutoHealthCheck();
        } catch (RuntimeException e) {
            // The caller gets no client, but keeps owning the transport: it is stopped, not closed, so that what
            // start() acquired, like a subprocess or a connection, is released while the transport can be started
            // again by another attempt. Marking the client closed stops the transport callback from reconnecting.
            releaseResources();
            try {
                transport.stop();
            } catch (Exception ex) {
                log.warn("Cannot stop MCP transport", ex);
            }
            if (e.getCause() instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw e;
        }
    }

    private void initialize() {
        transport.start(messageHandler);
        String resolvedVersion = protocolVersion;

        try {
            if (resolvedVersion == null || resolvedVersion.isEmpty()) {
                autoDetect(PROTOCOL_VERSION_MODERN, PROTOCOL_VERSION_LEGACY);
            } else if (isModernVersion(resolvedVersion)) {
                initializeModern(resolvedVersion, false);
            } else if (PROTOCOL_VERSION_LEGACY.equals(resolvedVersion)
                    || PROTOCOL_VERSION_LEGACY_OLD.equals(resolvedVersion)) {
                initializeLegacy(resolvedVersion);
            } else {
                autoDetect(resolvedVersion, resolvedVersion);
            }
        } catch (RuntimeException e) {
            // protocol detection switches the transport mode and version before it knows the outcome, so a
            // failed reconnection must not leave the transport in a mode or version the client does not use
            try {
                transport.setModernProtocol(modernProtocol);
                if (modernProtocol) {
                    transport.setProtocolVersion(modernProtocolVersion);
                }
            } catch (RuntimeException restoreFailure) {
                e.addSuppressed(restoreFailure);
            }
            throw e;
        }
    }

    private void autoDetect(String modernVersion, String legacyFallbackVersion) {
        try {
            initializeModern(modernVersion, true);
        } catch (McpException e) {
            if (isModernErrorCode(e.errorCode())) {
                if (e.errorCode() == -32022) {
                    retryWithSupportedVersion(e);
                    return;
                }
                throw e;
            }
            log.debug("Server does not support modern protocol, falling back to legacy initialize");
            initializeLegacy(legacyFallbackVersion);
        } catch (Exception e) {
            if (e.getCause() instanceof InterruptedException) {
                throw e;
            }
            if (e.getCause() instanceof TimeoutException) {
                // Unlike an error answer, silence does not prove the server is a legacy one, so say
                // so: a server that was merely slow is about to be used with the wrong protocol.
                log.warn(
                        "The server did not answer the {} protocol detection request within {}, so it is treated as a {} server. If it does support {}, raise protocolDetectionTimeout or set protocolVersion explicitly.",
                        modernVersion,
                        protocolDetectionTimeout,
                        legacyFallbackVersion,
                        modernVersion);
            } else {
                log.debug("Modern initialization (server/discover) failed, falling back to legacy initialize");
            }
            try {
                initializeLegacy(legacyFallbackVersion);
            } catch (RuntimeException legacyFailure) {
                throw new RuntimeException(
                        ("%s. The server answered neither the %s protocol detection request nor the %s initialization"
                                        + " that followed it. If the server does not tolerate being sent a method it"
                                        + " does not know, skip detection by setting the protocol version explicitly,"
                                        + " for example .protocolVersion(\"%s\").")
                                .formatted(
                                        legacyFailure.getMessage(),
                                        modernVersion,
                                        legacyFallbackVersion,
                                        legacyFallbackVersion),
                        legacyFailure);
            }
        }
    }

    private static boolean isModernErrorCode(int code) {
        return code == -32022 || code == -32021 || code == -32020;
    }

    private boolean shouldSendCancellationNotification() {
        return transport.requiresCancellationNotification() || !modernProtocol;
    }

    private void retryWithSupportedVersion(McpException e) {
        Map<String, Object> data = e.errorDataAsMap();
        if (data != null && data.get("supported") instanceof List) {
            List<?> supported = (List<?>) data.get("supported");
            // Prefer modern versions, fall back to legacy
            String bestModern = null;
            String bestLegacy = null;
            for (Object v : supported) {
                String version = String.valueOf(v);
                if (isModernVersion(version)) {
                    if (bestModern == null || version.compareTo(bestModern) > 0) {
                        bestModern = version;
                    }
                } else {
                    if (bestLegacy == null || version.compareTo(bestLegacy) > 0) {
                        bestLegacy = version;
                    }
                }
            }
            if (bestModern != null) {
                initializeModern(bestModern, false);
                return;
            }
            if (bestLegacy != null) {
                initializeLegacy(bestLegacy);
                return;
            }
        }
        throw new RuntimeException("Server does not support any compatible protocol version", e);
    }

    private void initializeLegacy(String version) {
        transport.setModernProtocol(false);
        long operationId = idGenerator.getAndIncrement();
        McpInitializeRequest request = new McpInitializeRequest(operationId);
        McpInitializeParams params = createInitializeParams(version);
        request.setParams(params);
        McpCallContext context = new McpCallContext(null, request);
        notifyListeners(l -> l.beforeInitialize(context));
        applyMeta(request, context);
        try {
            String capabilities =
                    initializeViaTransport(request).get(initializationTimeout.toMillis(), TimeUnit.MILLISECONDS);
            log.debug("MCP server capabilities: {}", capabilities);
            initializeResult = toInitializeResult(capabilities);
            modernProtocol = false;
            notifyListeners(l -> l.afterInitialize(context));
        } catch (Exception e) {
            notifyListeners(l -> l.onInitializeError(context, e));
            throw new RuntimeException(e);
        } finally {
            pendingOperations.remove(operationId);
        }
    }

    private McpInitializeParams createInitializeParams(String version) {
        McpInitializeParams params = new McpInitializeParams();
        params.setProtocolVersion(version);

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

    private static McpInitializeResult toInitializeResult(String response) {
        return McpJson.deserialize(response, McpInitializeResult.class);
    }

    /**
     * The discover result carries the same shape as an initialize result, except that the server
     * info sits under a reserved '_meta' key and no protocol version is reported.
     */
    private static McpInitializeResult toInitializeResultFromDiscover(
            String response, McpServerDiscoverResponse.Result discoveredResult) {
        McpInitializeResult discovered = McpJson.deserialize(response, McpInitializeResult.class);
        McpInitializeResult.Result result = discovered.getResult();
        if (result == null) {
            return discovered;
        }

        Map<String, Object> meta = discoveredResult == null ? null : discoveredResult.getMeta();
        Object serverInfoValue = meta == null ? null : meta.get(MCP_SERVER_INFO_META_KEY);
        McpImplementation serverInfo =
                serverInfoValue == null ? null : McpJson.convert(serverInfoValue, McpImplementation.class);

        return new McpInitializeResult(
                discovered.getId(),
                new McpInitializeResult.Result(null, result.getCapabilities(), serverInfo, result.getInstructions()));
    }

    private void initializeModern(String versionToAdvertise, boolean isProbe) {
        // Set modern mode on HTTP transport BEFORE sending server/discover,
        // so the required HTTP headers (MCP-Protocol-Version, Mcp-Method) are included
        transport.setModernProtocol(true);
        transport.setProtocolVersion(versionToAdvertise);
        long operationId = idGenerator.getAndIncrement();
        McpServerDiscoverRequest request = new McpServerDiscoverRequest(operationId);
        McpServerDiscoverParams params = new McpServerDiscoverParams();
        applyModernMeta(params, versionToAdvertise);
        request.setParams(params);
        McpCallContext context = new McpCallContext(null, request);
        if (!isProbe) {
            notifyListeners(l -> l.beforeServerDiscover(context));
        }
        applyMeta(request, context);
        CompletableFuture<String> resultFuture = null;
        try {
            resultFuture = executeViaTransport(context);
            Duration timeout = isProbe ? protocolDetectionTimeout : initializationTimeout;
            String response = resultFuture.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            McpErrorResponse.Error error =
                    McpJson.deserialize(response, McpErrorResponse.class).getError();
            if (error != null) {
                throw McpException.withErrorData(
                        error.getCode(),
                        error.getMessage(),
                        error.getData() == null ? null : McpJson.serialize(error.getData()));
            }
            log.debug("MCP server discover result: {}", response);
            McpServerDiscoverResponse.Result discovered = McpJson.deserialize(response, McpServerDiscoverResponse.class)
                    .getResult();
            initializeResult = toInitializeResultFromDiscover(response, discovered);
            modernProtocolVersion = versionToAdvertise;
            modernProtocol = true;
            McpDiscoverResult discoverResult = toDiscoverResult(discovered);
            notifyListeners(l -> l.afterServerDiscover(context, discoverResult));
            // Auto-start list-change subscriptions if enabled
            if (subscribeToToolListChanges || subscribeToPromptListChanges || subscribeToResourceListChanges) {
                startListChangeSubscriptions();
            }
        } catch (McpException e) {
            if (!isProbe) {
                notifyListeners(l -> l.onServerDiscoverError(context, e));
            }
            throw e;
        } catch (Exception e) {
            if (!isProbe) {
                notifyListeners(l -> l.onServerDiscoverError(context, e));
            }
            if (resultFuture != null) {
                resultFuture.cancel(true);
            }
            throw new RuntimeException(e);
        } finally {
            pendingOperations.remove(operationId);
        }
    }

    private static McpDiscoverResult toDiscoverResult(McpServerDiscoverResponse.Result result) {
        if (result == null) {
            return new McpDiscoverResult(List.of(), Map.of(), null, null, null);
        }

        McpServerInfo serverInfo = null;
        Object serverInfoValue =
                result.getMeta() == null ? null : result.getMeta().get(MCP_SERVER_INFO_META_KEY);
        if (serverInfoValue != null) {
            McpImplementation implementation = McpJson.convert(serverInfoValue, McpImplementation.class);
            serverInfo =
                    new McpServerInfo(implementation.getName(), implementation.getVersion(), implementation.getTitle());
        }

        return new McpDiscoverResult(
                result.getSupportedVersions() == null ? List.of() : result.getSupportedVersions(),
                result.getCapabilities() == null ? Map.of() : result.getCapabilities(),
                serverInfo,
                result.getInstructions(),
                result.getResultType());
    }

    private void applyModernMeta(McpClientParams params, String versionToAdvertise) {
        Map<String, Object> meta = params.getMeta();
        if (meta == null) {
            meta = new LinkedHashMap<>();
        } else {
            meta = new LinkedHashMap<>(meta);
        }
        meta.put("io.modelcontextprotocol/protocolVersion", versionToAdvertise);
        Map<String, Object> clientInfoMap = new LinkedHashMap<>();
        clientInfoMap.put("name", clientName);
        clientInfoMap.put("version", clientVersion);
        meta.put("io.modelcontextprotocol/clientInfo", clientInfoMap);
        meta.put(
                "io.modelcontextprotocol/clientCapabilities",
                tasksExtensionEnabled ? Map.of("extensions", Map.of(TASKS_EXTENSION, Map.of())) : Map.of());
        params.setMeta(meta);
    }

    private static boolean isModernVersion(String version) {
        return version != null && version.compareTo(PROTOCOL_VERSION_MODERN) >= 0;
    }

    public boolean isModernProtocol() {
        return modernProtocol;
    }

    /**
     * Starts {@code subscriptions/listen} for tool, prompt and resource list changes.
     *
     * <p>Called from {@link #initialize()} with {@code retry == false}, including after a
     * transport failure or session restart: any previous listen is cancelled with
     * {@code cancel(true)} and a new one is started. A retry ({@code retry == true}) of an
     * already-open listen on this same transport and notification set is dropped as a
     * duplicate. That early return is not a general-purpose guard: it must not swallow
     * {@code initialize()} or a later transport restart.
     *
     * <p>A failed listen is retried with backoff, except for non-retryable errors such
     * as HTTP 401/403 or JSON-RPC {@code Method not found} ({@code -32601}). Delayed
     * retries run on the executor configured with
     * {@link Builder#listChangeResubscribeExecutor(Executor)} with the
     * {@link CapturedContext} taken when {@code initialize()} started the listen, so a
     * host {@link ExecutorProvider} and a headers or meta supplier that read the
     * caller's identity or tracing span see that context again. Request-scoped tokens
     * may still have expired by then; a client-level token or a supplier that refreshes
     * credentials does not have that problem.
     */
    private void startListChangeSubscriptions() {
        startListChangeSubscriptions(false);
    }

    private void startListChangeSubscriptions(boolean retry) {
        if (closed) {
            return;
        }
        if (!retry) {
            rememberListChangeSubscribeContext();
        }
        CompletableFuture<String> existing = listChangeSubscriptionFuture;
        // Same transport, same notification set, listen still open: drop a duplicate retry.
        // initialize() passes retry == false and supersedes with cancel(true) instead.
        if (retry && existing != null && !existing.isDone()) {
            return;
        }
        listChangeSubscribeGeneration.incrementAndGet();
        if (existing != null) {
            existing.cancel(true);
        }
        McpSubscriptionsListenParams.Notifications notifications = new McpSubscriptionsListenParams.Notifications();
        if (subscribeToToolListChanges) {
            notifications.setToolsListChanged(true);
        }
        if (subscribeToPromptListChanges) {
            notifications.setPromptsListChanged(true);
        }
        if (subscribeToResourceListChanges) {
            notifications.setResourcesListChanged(true);
        }
        long operationId = idGenerator.getAndIncrement();
        McpSubscriptionsListenRequest request = new McpSubscriptionsListenRequest(operationId);
        McpSubscriptionsListenParams params = new McpSubscriptionsListenParams();
        params.setNotifications(notifications);
        request.setParams(params);
        McpCallContext context = new McpCallContext(null, request);
        applyMeta(request, context);
        CompletableFuture<String> future = executeViaTransport(context);
        listChangeSubscriptionFuture = future;
        long generation = listChangeSubscribeGeneration.get();
        future.whenComplete((result, error) -> {
            pendingOperations.remove(operationId);
            if (closed || generation != listChangeSubscribeGeneration.get()) {
                return;
            }
            Throwable unwrapped = error == null ? null : unwrapCompletionException(error);
            if (unwrapped instanceof CancellationException) {
                return;
            }
            boolean rejected = result != null && result.contains("\"error\"");
            boolean streamEnded = error == null && (result == null || result.isBlank());
            if (error == null && !rejected && !streamEnded) {
                return;
            }
            if (isNonRetryableListChangeFailure(unwrapped, rejected ? result : null)) {
                logNonRetryableListChangeFailure(unwrapped, rejected ? errorMessageOf(result) : null);
                return;
            }
            logListChangeSubscriptionFailure(error, rejected ? errorMessageOf(result) : null, streamEnded);
            scheduleListChangeResubscribe(generation);
        });
    }

    /**
     * Keeps the context of the thread that starts a listen, typically
     * {@link #initialize()}. A later {@code initialize()} after a transport
     * restart often runs on a transport thread with no request context, so a
     * missing capture must not wipe a previously stored one.
     */
    private void rememberListChangeSubscribeContext() {
        CapturedContext captured = DefaultExecutorProvider.captureContext();
        if (captured != null) {
            listChangeSubscribeContext = captured;
        }
    }

    /**
     * A live list-change notification is the success signal for {@code subscriptions/listen}:
     * the listen future stays pending for the life of the stream, so a pending future after
     * {@code sendRequest} is not a successful handshake. Reset backoff only here.
     */
    private void onListChangeSubscriptionLive() {
        if (listChangeRetryAttempt.getAndSet(0) > 0) {
            log.info("Re-subscribed to list-change notifications");
        }
    }

    private void logListChangeSubscriptionFailure(Throwable error, String rejectedMessage, boolean streamEnded) {
        boolean firstFailure = listChangeRetryAttempt.get() == 0;
        if (error != null) {
            if (firstFailure) {
                log.warn("List-change subscription failed", error);
            } else {
                log.debug("List-change subscription failed; will retry", error);
            }
        } else if (rejectedMessage != null) {
            if (firstFailure) {
                log.warn("List-change subscription rejected by server: {}", rejectedMessage);
            } else {
                log.debug("List-change subscription rejected by server: {}; will retry", rejectedMessage);
            }
        } else if (streamEnded) {
            if (firstFailure) {
                log.warn("List-change subscription ended; will re-subscribe");
            } else {
                log.debug("List-change subscription ended; will retry");
            }
        }
    }

    private void scheduleListChangeResubscribe(long generation) {
        if (closed || generation != listChangeSubscribeGeneration.get()) {
            return;
        }
        int attempt = listChangeRetryAttempt.incrementAndGet();
        long baseMs = Math.max(reconnectInterval.toMillis(), 1L);
        long capped = Math.min(
                baseMs * (1L << Math.min(attempt - 1, 6)),
                Duration.ofSeconds(30).toMillis());
        long jitter = ThreadLocalRandom.current().nextLong(capped + 1);
        long delay = capped / 2 + jitter / 2;
        log.debug("Re-subscribing to list-change notifications in {} ms (attempt {})", delay, attempt);
        CapturedContext context = getOrDefault(listChangeSubscribeContext, CapturedContext.NONE);
        Executor delayedExecutor =
                CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS, listChangeResubscribeExecutor);
        delayedExecutor.execute(context.wrap(() -> {
            if (closed || generation != listChangeSubscribeGeneration.get()) {
                return;
            }
            try {
                startListChangeSubscriptions(true);
            } catch (RuntimeException e) {
                if (isNonRetryableListChangeFailure(e, null)) {
                    log.warn(
                            "Failed to re-subscribe to list-change notifications with a non-retryable error; will not retry",
                            e);
                    return;
                }
                log.warn("Failed to re-subscribe to list-change notifications", e);
                scheduleListChangeResubscribe(generation);
            }
        }));
    }

    private static boolean isNonRetryableListChangeFailure(Throwable error, String rejectedResponse) {
        int httpStatus = httpStatusOf(error);
        if (httpStatus == 401 || httpStatus == 403) {
            return true;
        }
        Integer jsonRpcCode = jsonRpcErrorCodeOf(error, rejectedResponse);
        return jsonRpcCode != null && jsonRpcCode == JSON_RPC_METHOD_NOT_FOUND;
    }

    private static int httpStatusOf(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof HttpException http) {
                return http.statusCode();
            }
        }
        return -1;
    }

    private static Integer jsonRpcErrorCodeOf(Throwable error, String rejectedResponse) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof McpException mcp) {
                return mcp.errorCode();
            }
        }
        return errorCodeOf(rejectedResponse);
    }

    private static void logNonRetryableListChangeFailure(Throwable error, String rejectedMessage) {
        if (error != null) {
            log.warn("List-change subscription failed with a non-retryable error; will not re-subscribe", error);
        } else {
            log.warn(
                    "List-change subscription rejected with a non-retryable error; will not re-subscribe: {}",
                    rejectedMessage);
        }
    }

    private static McpServerDiscoverResponse.Result multiRoundTripResult(String response) {
        return McpJson.deserialize(response, McpServerDiscoverResponse.class).getResult();
    }

    private static String resultTypeOf(McpServerDiscoverResponse.Result result) {
        if (result == null || result.getResultType() == null) {
            return "complete";
        }
        return result.getResultType();
    }

    private static String getResultType(String response) {
        return resultTypeOf(multiRoundTripResult(response));
    }

    /**
     * Mirrors JsonNode.isEmpty(), for which only a non-empty array or object is non-empty: an
     * absent value, an empty array, an empty object and any scalar all count as empty.
     */
    private static boolean isNotEmpty(Object value) {
        if (value instanceof List) {
            return !((List<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        return false;
    }

    private String handleMultiRoundTrip(
            String initialResult,
            long timeoutMillis,
            McpCallContext originalContext,
            BiFunction<Long, Object, McpClientRequest> retryRequestFactory,
            String operationName)
            throws ExecutionException, InterruptedException, TimeoutException {
        if (!modernProtocol) {
            return initialResult;
        }
        String result = initialResult;
        int retryCount = 0;
        McpServerDiscoverResponse.Result parsed = multiRoundTripResult(result);
        while ("input_required".equals(resultTypeOf(parsed))) {
            if (retryCount >= multiRoundTripMaxRetries) {
                throw new RuntimeException("Multi round-trip retry limit exceeded for " + operationName);
            }
            if (isNotEmpty(parsed.getInputRequests())) {
                throw new RuntimeException("Server sent inputRequests that the client cannot handle");
            }
            Object requestState = parsed.getRequestState();
            if (requestState == null) {
                throw new RuntimeException("Server sent input_required without requestState or inputRequests");
            }
            long retryOperationId = idGenerator.getAndIncrement();
            McpClientRequest retryOperation = retryRequestFactory.apply(retryOperationId, requestState);
            McpCallContext retryContext = new McpCallContext(
                    originalContext.invocationContext(), retryOperation, originalContext.mcpParamHeaders());
            applyMeta(retryOperation, retryContext);
            CompletableFuture<String> resultFuture = executeViaTransport(retryContext);
            try {
                result = awaitResponse(retryContext, resultFuture, timeoutMillis);
            } catch (TimeoutException timeout) {
                throw new McpOperationTimeoutException(retryOperationId, resultFuture, timeout);
            }
            pendingOperations.remove(retryOperationId);
            parsed = multiRoundTripResult(result);
            retryCount++;
        }
        String resultType = resultTypeOf(parsed);
        boolean taskHandle = "task".equals(resultType) && tasksExtensionEnabled && "tools/call".equals(operationName);
        if (!"complete".equals(resultType) && !taskHandle) {
            throw new RuntimeException("Unexpected resultType for " + operationName + ": " + resultType);
        }
        return result;
    }

    private String awaitResponse(McpCallContext context, CompletableFuture<String> future, long timeoutMillis)
            throws InterruptedException, ExecutionException, TimeoutException {
        try {
            return future.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            // Cancel the round that was interrupted. The original request may already have
            // returned input_required, in which case it has a different ID and future.
            if (context.message() instanceof McpCallToolRequest request) {
                try {
                    if (future.cancel(true)) {
                        sendCancellationNotification(request.getId(), "Interrupted", context.invocationContext());
                    }
                } catch (RuntimeException cleanupFailure) {
                    interrupted.addSuppressed(cleanupFailure);
                } finally {
                    pendingOperations.remove(request.getId());
                }
            }
            throw interrupted;
        }
    }

    /**
     * If {@code response} is a task handle ({@code resultType: "task"}, Tasks extension), polls
     * {@code tasks/get} until the task reaches a terminal status and returns the task's outcome as a
     * regular {@code tools/call} response (a JSON-RPC result, or a JSON-RPC error for a failed task).
     * Any other response is returned as is.
     * <p>
     * The wait is bounded by {@code timeoutMillis}. On timeout or interruption the task is cancelled
     * with {@code tasks/cancel}.
     */
    private String awaitTaskResult(String response, long timeoutMillis, McpCallContext originalContext)
            throws ExecutionException, InterruptedException, TimeoutException {
        if (!tasksExtensionEnabled || !"task".equals(getResultType(response))) {
            return response;
        }
        Map<String, Object> handle = McpJson.toMap(response);
        Map<String, Object> handleResult = asMap(handle.get("result"));
        String taskId = handleResult.get("taskId") instanceof String id ? id : null;
        if (taskId == null) {
            throw new RuntimeException("Server returned a task without a taskId");
        }
        Object requestId = handle.get("id");
        long pollIntervalMillis = pollIntervalMillisOf(handleResult, DEFAULT_TASK_POLL_INTERVAL_MILLIS);
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        InvocationContext invocationContext = originalContext.invocationContext();

        try {
            while (true) {
                long remainingMillis = remainingMillis(deadlineNanos);
                if (remainingMillis <= 0) {
                    throw new McpTaskTimeoutException("Timed out waiting for task " + taskId);
                }
                String taskResponse = getTask(taskId, remainingMillis, originalContext);
                Map<String, Object> taskMessage = McpJson.toMap(taskResponse);
                if (taskMessage.get("error") != null) {
                    // e.g. -32602 for an unknown task: surfaced like any protocol error of the tool call
                    return taskResponse;
                }
                Map<String, Object> task = asMap(taskMessage.get("result"));
                Object status = task.get("status");
                if ("completed".equals(status)) {
                    return jsonRpcResponse(requestId, "result", task.get("result"));
                } else if ("failed".equals(status)) {
                    return jsonRpcResponse(requestId, "error", task.get("error"));
                } else if ("cancelled".equals(status)) {
                    throw new RuntimeException("Task " + taskId + " was cancelled by the server");
                } else if ("input_required".equals(status)) {
                    cancelTask(taskId, invocationContext);
                    throw new RuntimeException("Task " + taskId + " requires client input, which is not supported");
                } else if (!"working".equals(status)) {
                    cancelTask(taskId, invocationContext);
                    throw new RuntimeException("Unexpected status of task " + taskId + ": " + status);
                }
                pollIntervalMillis = pollIntervalMillisOf(task, pollIntervalMillis);
                long sleepMillis = Math.min(pollIntervalMillis, remainingMillis(deadlineNanos));
                if (sleepMillis > 0) {
                    Thread.sleep(sleepMillis);
                }
            }
        } catch (TimeoutException | InterruptedException e) {
            cancelTask(taskId, invocationContext);
            throw e;
        }
    }

    private String getTask(String taskId, long timeoutMillis, McpCallContext originalContext)
            throws ExecutionException, InterruptedException, TimeoutException {
        long operationId = idGenerator.getAndIncrement();
        McpGetTaskRequest request = new McpGetTaskRequest(operationId, taskId);
        McpCallContext context =
                new McpCallContext(originalContext.invocationContext(), request, originalContext.mcpParamHeaders());
        applyMeta(request, context);
        CompletableFuture<String> future = executeViaTransport(context);
        try {
            return future.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            throw new McpOperationTimeoutException(operationId, future, timeout);
        } finally {
            pendingOperations.remove(operationId);
        }
    }

    /** Best effort: cancellation is cooperative, and a failure here must not mask the original error. */
    private void cancelTask(String taskId, @Nullable InvocationContext invocationContext) {
        try {
            long operationId = idGenerator.getAndIncrement();
            McpCancelTaskRequest request = new McpCancelTaskRequest(operationId, taskId);
            McpCallContext context = new McpCallContext(invocationContext, request);
            applyMeta(request, context);
            executeViaTransport(context).whenComplete((ignored, error) -> {
                pendingOperations.remove(operationId);
                if (error != null) {
                    log.debug("Cancelling task {} failed", taskId, error);
                }
            });
        } catch (RuntimeException e) {
            log.debug("Cancelling task {} failed", taskId, e);
        }
    }

    private static long remainingMillis(long deadlineNanos) {
        return TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
    }

    private static long pollIntervalMillisOf(Map<String, Object> task, long fallback) {
        return task.get("pollIntervalMs") instanceof Number n && n.longValue() >= 0 ? n.longValue() : fallback;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static String jsonRpcResponse(Object id, String key, Object value) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", id);
        message.put(key, value);
        return McpJson.serialize(message);
    }

    /** Signals that a task did not reach a terminal status in time; it has already been cancelled. */
    private static class McpTaskTimeoutException extends TimeoutException {

        private McpTaskTimeoutException(String message) {
            super(message);
        }
    }

    private void cancelTimedOutOperation(
            TimeoutException timeout,
            long operationId,
            CompletableFuture<?> resultFuture,
            @Nullable InvocationContext invocationContext) {
        long timedOutOperationId = operationId;
        CompletableFuture<?> timedOutResultFuture = resultFuture;
        if (timeout instanceof McpOperationTimeoutException operationTimeout) {
            timedOutOperationId = operationTimeout.operationId;
            timedOutResultFuture = operationTimeout.resultFuture;
        }
        if (timedOutResultFuture != null) {
            timedOutResultFuture.cancel(true);
        }
        pendingOperations.remove(timedOutOperationId);
        if (timeout instanceof McpTaskTimeoutException) {
            // the tools/call itself already completed with a task handle, and the task has been
            // cancelled with tasks/cancel: notifications/cancelled must not be used for tasks
            return;
        }
        sendCancellationNotification(timedOutOperationId, "Timeout", invocationContext);
    }

    private void sendCancellationNotification(
            long operationId, String reason, @Nullable InvocationContext invocationContext) {
        if (shouldSendCancellationNotification()) {
            McpCancellationNotification cancellation = new McpCancellationNotification(operationId, reason);
            McpCallContext cancellationContext = new McpCallContext(invocationContext, cancellation);
            applyMeta(cancellation, cancellationContext);
            transport.sendMessage(cancellation);
        }
    }

    private static class McpOperationTimeoutException extends TimeoutException {

        private final long operationId;
        private final CompletableFuture<?> resultFuture;

        private McpOperationTimeoutException(
                long operationId, CompletableFuture<?> resultFuture, TimeoutException cause) {
            super(cause.getMessage());
            this.operationId = operationId;
            this.resultFuture = resultFuture;
            initCause(cause);
        }
    }

    @Override
    public String key() {
        return key;
    }

    @Override
    public boolean hasExplicitKey() {
        return hasExplicitKey;
    }

    @Override
    public boolean trustsToolHints() {
        return trustToolHints;
    }

    @Override
    public @Nullable String instructions() {
        McpInitializeResult currentInitializeResult = initializeResult;
        if (currentInitializeResult == null || currentInitializeResult.getResult() == null) {
            return null;
        }
        return currentInitializeResult.getResult().getInstructions();
    }

    @Override
    public List<ToolSpecification> listTools() {
        return listTools(null);
    }

    @Override
    public List<ToolSpecification> listTools(InvocationContext invocationContext) {
        assertNotClosed();
        return retrieveWithPossibleCaching(cacheToolList, this::obtainToolList, toolListCache, invocationContext);
    }

    /**
     * Evicts the tool list cache, forcing the next call to
     * {@link #listTools()} to retrieve a fresh list of tools
     * from the MCP server.
     */
    public void evictToolListCache() {
        toolListCache.invalidate();
    }

    @Override
    public ToolExecutionResult executeTool(ToolExecutionRequest executionRequest) {
        return executeTool(executionRequest, null);
    }

    @Override
    public ToolExecutionResult executeTool(ToolExecutionRequest executionRequest, InvocationContext invocationContext) {
        assertNotClosed();
        Map<String, Object> arguments = parseToolArguments(executionRequest);
        long operationId = idGenerator.getAndIncrement();
        String progressToken = progressHandler != null ? String.valueOf(operationId) : null;
        McpCallToolRequest operation =
                new McpCallToolRequest(operationId, executionRequest.name(), arguments, progressToken);
        long timeoutMillis = toolExecutionTimeout.toMillis() == 0 ? Integer.MAX_VALUE : toolExecutionTimeout.toMillis();
        CompletableFuture<String> resultFuture = null;
        String result = null;
        Map<String, String> paramHeaders =
                modernProtocol ? buildMcpParamHeaders(executionRequest.name(), arguments) : null;
        McpCallContext context = new McpCallContext(invocationContext, operation, paramHeaders);
        try {
            notifyListeners(l -> l.beforeExecuteTool(context));
            applyMeta(operation, context);
            resultFuture = executeViaTransport(context);
            result = awaitResponse(context, resultFuture, timeoutMillis);

            final Map<String, Object> finalArguments = arguments;
            result = handleMultiRoundTrip(
                    result,
                    timeoutMillis,
                    context,
                    (retryId, requestState) -> {
                        McpCallToolRequest retryOp =
                                new McpCallToolRequest(retryId, executionRequest.name(), finalArguments, progressToken);
                        ((McpCallToolParams) retryOp.getParams()).setRequestState(requestState);
                        return retryOp;
                    },
                    "tools/call");
            result = awaitTaskResult(result, timeoutMillis, context);
        } catch (TimeoutException timeout) {
            return handleToolTimeout(context, operationId, resultFuture, timeout);
        } catch (ExecutionException e) {
            notifyListeners(l -> l.onExecuteToolError(context, e));
            throw new ToolExecutionException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            RuntimeException re = new RuntimeException(e);
            notifyListeners(l -> l.onExecuteToolError(context, re));
            throw re;
        } catch (RuntimeException e) {
            // e.g. the multi round-trip errors
            notifyListeners(l -> l.onExecuteToolError(context, e));
            throw e;
        } finally {
            pendingOperations.remove(operationId);
        }
        return extractResultAndNotifyListeners(context, result);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Non-blocking: the MCP transport is asynchronous, so this composes the transport's response
     * future — no thread is held while the tool executes on the server. Timeout (including the cancellation
     * notification sent to the server), error mapping and listener notifications mirror
     * {@link #executeTool(ToolExecutionRequest, InvocationContext)}.
     */
    @Override
    public CompletableFuture<ToolExecutionResult> executeToolAsync(
            ToolExecutionRequest executionRequest, InvocationContext invocationContext) {
        return failOnThrow(() -> doExecuteToolAsync(executionRequest, invocationContext));
    }

    private CompletableFuture<ToolExecutionResult> doExecuteToolAsync(
            ToolExecutionRequest executionRequest, InvocationContext invocationContext) {
        assertNotClosed();
        Map<String, Object> arguments = parseToolArguments(executionRequest);
        long operationId = idGenerator.getAndIncrement();
        String progressToken = progressHandler != null ? String.valueOf(operationId) : null;
        McpCallToolRequest operation =
                new McpCallToolRequest(operationId, executionRequest.name(), arguments, progressToken);
        long timeoutMillis = toolExecutionTimeout.toMillis() == 0 ? Integer.MAX_VALUE : toolExecutionTimeout.toMillis();
        Map<String, String> paramHeaders =
                modernProtocol ? buildMcpParamHeaders(executionRequest.name(), arguments) : null;
        McpCallContext context = new McpCallContext(invocationContext, operation, paramHeaders);

        CompletableFuture<String> resultFuture;
        try {
            notifyListeners(l -> l.beforeExecuteTool(context));
            applyMeta(operation, context);
            resultFuture = executeViaTransport(context);
        } catch (Exception e) {
            pendingOperations.remove(operationId);
            notifyListeners(l -> l.onExecuteToolError(context, e));
            return CompletableFuture.failedFuture(e);
        }

        // Caller cancellation can race with a response handler that has already started.
        AtomicBoolean completionHandled = new AtomicBoolean();
        CompletableFuture<ToolExecutionResult> handledFuture = resultFuture
                .orTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .handle((result, error) -> {
                    pendingOperations.remove(operationId);
                    if (!completionHandled.compareAndSet(false, true)) {
                        throw new CancellationException();
                    }
                    if (error != null) {
                        Throwable cause = unwrapCompletionException(error);
                        if (cause instanceof CancellationException) {
                            notifyListeners(l -> l.onExecuteToolError(context, cause));
                            throw (CancellationException) cause;
                        }
                        if (cause instanceof TimeoutException timeout) {
                            return handleToolTimeout(context, operationId, resultFuture, timeout);
                        }
                        notifyListeners(l -> l.onExecuteToolError(context, cause));
                        throw new ToolExecutionException(cause);
                    }
                    return extractResultAndNotifyListeners(context, result);
                });

        handledFuture.whenComplete((result, error) -> {
            if (handledFuture.isCancelled()) {
                boolean notifyCancellation = completionHandled.compareAndSet(false, true);
                try {
                    if (resultFuture.cancel(true)) {
                        pendingOperations.remove(operationId);
                        sendCancellationNotification(operationId, "Cancelled", context.invocationContext());
                    }
                } finally {
                    if (notifyCancellation) {
                        Throwable cause = unwrapCompletionException(error);
                        notifyListeners(l -> l.onExecuteToolError(context, cause));
                    }
                }
            }
        });
        return handledFuture;
    }

    private static Map<String, Object> parseToolArguments(ToolExecutionRequest executionRequest) {
        try {
            String args = executionRequest.arguments();
            if (isNullOrBlank(args)) {
                args = "{}";
            }
            return McpJson.toMap(args);
        } catch (JsonException e) {
            // Reported by a codec that uses the typed exceptions; its type is the information, so
            // it is handed over as-is.
            throw new ToolArgumentsException(e);
        } catch (IllegalArgumentException e) {
            // The Jackson 2 path, where the cause is the JSON library's own exception - which is
            // what ToolArgumentsErrorHandler has always been given for a Java tool too.
            throw new ToolArgumentsException(e.getCause() != null ? e.getCause() : e);
        }
    }

    private ToolExecutionResult handleToolTimeout(
            McpCallContext context, long operationId, CompletableFuture<?> resultFuture, TimeoutException timeout) {
        // cancel before notifying the listeners, so that they see the cancellation as part of the operation
        try {
            cancelTimedOutOperation(timeout, operationId, resultFuture, context.invocationContext());
        } finally {
            notifyListeners(l -> l.onExecuteToolError(context, timeout));
        }
        // built on demand, not once at construction: a custom converter must not be invoked
        // for a tool call that never happened
        return toolResultConverter.convert(
                List.of(Map.of("type", "text", "text", toolExecutionTimeoutErrorMessage)), true);
    }

    private ToolExecutionResult extractResultAndNotifyListeners(McpCallContext context, String finalResult) {
        try {
            ToolExecutionResult toolResult = ToolExecutionHelper.extractResult(finalResult, false, toolResultConverter);
            notifyListeners(finalResult, (l, response) -> l.afterExecuteTool(context, toolResult, response));
            return toolResult;
        } catch (ToolExecutionException e) {
            if (e.errorCode() != null) {
                // protocol error
                notifyListeners(l -> l.onExecuteToolError(context, e));
            } else if (!listeners.isEmpty()) {
                // application-level error (called "Tool Execution Error" in MCP spec)
                // -> we notify the listener with afterExecuteTool. Checked here rather than left
                // to notifyListeners because extracting the result runs the tool result converter,
                // which is the caller's code and must not run for a notification nobody receives.
                ToolExecutionResult errorResult =
                        ToolExecutionHelper.extractResult(finalResult, true, toolResultConverter);
                notifyListeners(finalResult, (l, response) -> l.afterExecuteTool(context, errorResult, response));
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
        return retrieveWithPossibleCaching(
                cacheResourceList, this::obtainResourceList, resourceCache, invocationContext);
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
        String result = null;
        CompletableFuture<String> resultFuture = null;
        notifyListeners(l -> l.beforeResourceGet(context));
        applyMeta(operation, context);
        try {
            resultFuture = executeViaTransport(context);
            result = resultFuture.get(timeoutMillis, TimeUnit.MILLISECONDS);

            result = handleMultiRoundTrip(
                    result,
                    timeoutMillis,
                    context,
                    (retryId, requestState) -> {
                        McpReadResourceRequest retryOp = new McpReadResourceRequest(retryId, uri);
                        ((McpReadResourceParams) retryOp.getParams()).setRequestState(requestState);
                        return retryOp;
                    },
                    "resources/read");
            McpReadResourceResult resourceResult = ResourcesHelper.parseResourceContents(result);
            final String finalResult = result;
            notifyListeners(finalResult, (l, response) -> l.afterResourceGet(context, resourceResult, response));
            return resourceResult;
        } catch (TimeoutException timeout) {
            try {
                cancelTimedOutOperation(timeout, operationId, resultFuture, context.invocationContext());
            } finally {
                notifyListeners(l -> l.onResourceGetError(context, timeout));
            }
            throw new RuntimeException(timeout);
        } catch (ExecutionException e) {
            notifyListeners(l -> l.onResourceGetError(context, e));
            throw new RuntimeException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            RuntimeException re = new RuntimeException(e);
            notifyListeners(l -> l.onResourceGetError(context, re));
            throw re;
        } catch (McpException e) {
            notifyListeners(l -> l.onResourceGetError(context, e));
            throw e;
        } catch (RuntimeException e) {
            // e.g. the multi round-trip errors
            notifyListeners(l -> l.onResourceGetError(context, e));
            throw e;
        } finally {
            pendingOperations.remove(operationId);
        }
    }

    @Override
    public List<McpPrompt> listPrompts() {
        assertNotClosed();
        return retrieveWithPossibleCaching(cachePromptList, this::obtainPromptList, promptCache, null);
    }

    @Override
    public McpGetPromptResult getPrompt(String name, Map<String, Object> arguments) {
        assertNotClosed();
        long operationId = idGenerator.getAndIncrement();
        McpGetPromptRequest operation =
                new McpGetPromptRequest(operationId, name, arguments == null ? Map.of() : arguments);
        McpCallContext context = new McpCallContext(null, operation);
        long timeoutMillis = promptsTimeout.toMillis() == 0 ? Integer.MAX_VALUE : promptsTimeout.toMillis();
        String result = null;
        CompletableFuture<String> resultFuture = null;
        notifyListeners(l -> l.beforePromptGet(context));
        applyMeta(operation, context);
        try {
            resultFuture = executeViaTransport(context);
            result = resultFuture.get(timeoutMillis, TimeUnit.MILLISECONDS);

            final Map<String, Object> finalArguments = arguments == null ? Map.of() : arguments;
            result = handleMultiRoundTrip(
                    result,
                    timeoutMillis,
                    context,
                    (retryId, requestState) -> {
                        McpGetPromptRequest retryOp = new McpGetPromptRequest(retryId, name, finalArguments);
                        ((McpGetPromptParams) retryOp.getParams()).setRequestState(requestState);
                        return retryOp;
                    },
                    "prompts/get");
            McpGetPromptResult promptResult = PromptsHelper.parsePromptContents(result);
            final String finalResult = result;
            notifyListeners(finalResult, (l, response) -> l.afterPromptGet(context, promptResult, response));
            return promptResult;
        } catch (TimeoutException timeout) {
            try {
                cancelTimedOutOperation(timeout, operationId, resultFuture, context.invocationContext());
            } finally {
                notifyListeners(l -> l.onPromptGetError(context, timeout));
            }
            throw new RuntimeException(timeout);
        } catch (ExecutionException e) {
            notifyListeners(l -> l.onPromptGetError(context, e));
            throw new RuntimeException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            RuntimeException re = new RuntimeException(e);
            notifyListeners(l -> l.onPromptGetError(context, re));
            throw re;
        } catch (McpException e) {
            notifyListeners(l -> l.onPromptGetError(context, e));
            throw e;
        } catch (RuntimeException e) {
            // e.g. the multi round-trip errors
            notifyListeners(l -> l.onPromptGetError(context, e));
            throw e;
        } finally {
            pendingOperations.remove(operationId);
        }
    }

    @Override
    public void checkHealth() {
        assertNotClosed();
        transport.checkHealth();
        if (modernProtocol) {
            checkHealthModern();
        } else {
            checkHealthLegacy();
        }
    }

    private void checkHealthModern() {
        long operationId = idGenerator.getAndIncrement();
        McpServerDiscoverRequest request = new McpServerDiscoverRequest(operationId);
        McpServerDiscoverParams params = new McpServerDiscoverParams();
        request.setParams(params);
        McpCallContext context = new McpCallContext(null, request);
        notifyListeners(l -> l.beforePing(context));
        applyMeta(request, context);
        try {
            CompletableFuture<String> resultFuture = executeViaTransport(context);
            String response = resultFuture.get(pingTimeout.toMillis(), TimeUnit.MILLISECONDS);
            McpErrorHelper.checkForErrors(response);
            notifyListeners(l -> l.afterPing(context));
        } catch (McpException e) {
            notifyListeners(l -> l.onPingError(context, e));
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            RuntimeException re = new RuntimeException(e);
            notifyListeners(l -> l.onPingError(context, re));
            throw re;
        } catch (ExecutionException | TimeoutException e) {
            RuntimeException re = new RuntimeException(e);
            notifyListeners(l -> l.onPingError(context, re));
            throw re;
        } finally {
            pendingOperations.remove(operationId);
        }
    }

    private void checkHealthLegacy() {
        long operationId = idGenerator.getAndIncrement();
        McpPingRequest ping = new McpPingRequest(operationId);
        McpCallContext context = new McpCallContext(null, ping);
        notifyListeners(l -> l.beforePing(context));
        applyMeta(ping, context);
        try {
            CompletableFuture<String> resultFuture = executeViaTransport(context);
            resultFuture.get(pingTimeout.toMillis(), TimeUnit.MILLISECONDS);
            notifyListeners(l -> l.afterPing(context));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            RuntimeException re = new RuntimeException(e);
            notifyListeners(l -> l.onPingError(context, re));
            throw re;
        } catch (ExecutionException | TimeoutException e) {
            RuntimeException re = new RuntimeException(e);
            notifyListeners(l -> l.onPingError(context, re));
            throw re;
        } finally {
            pendingOperations.remove(operationId);
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    public void setRoots(final List<McpRoot> roots) {
        if (modernProtocol) {
            throw new UnsupportedOperationException("setRoots is not supported with MCP protocol 2026-07-28 or later");
        }
        this.mcpRoots.set(roots);
        McpRootsListChangedNotification notification = new McpRootsListChangedNotification();
        McpCallContext context = new McpCallContext(null, notification);
        applyMeta(notification, context);
        transport.sendMessage(context);
        notifyListeners(l -> l.onRootsListChanged(context));
    }

    @Override
    public void subscribeToResource(String uri) {
        assertNotClosed();
        if (modernProtocol) {
            throw new UnsupportedOperationException(
                    "subscribeToResource is not supported with MCP 2026-07-28. Use subscribeToResources(List) instead.");
        }
        if (onResourceUpdated == null) {
            log.warn(
                    "Subscribing to MCP resource '{}' but no onResourceUpdated callback was registered. The client will"
                            + "not react to resource update notifications in any way.",
                    uri);
        }
        long operationId = idGenerator.getAndIncrement();
        McpSubscribeResourceRequest operation = new McpSubscribeResourceRequest(operationId, uri);
        McpCallContext context = new McpCallContext(null, operation);
        notifyListeners(l -> l.beforeResourceSubscribe(context));
        applyMeta(operation, context);
        long timeoutMillis = resourcesTimeout.toMillis() == 0 ? Integer.MAX_VALUE : resourcesTimeout.toMillis();
        CompletableFuture<String> resultFuture = null;
        try {
            resultFuture = executeViaTransport(context);
            String result = resultFuture.get(timeoutMillis, TimeUnit.MILLISECONDS);
            McpErrorHelper.checkForErrors(result);
            notifyListeners(l -> l.afterResourceSubscribe(context));
        } catch (TimeoutException timeout) {
            if (resultFuture != null) {
                resultFuture.cancel(true);
            }
            sendCancellationNotification(operationId, "Timeout", context.invocationContext());
            RuntimeException re = new RuntimeException(timeout);
            notifyListeners(l -> l.onResourceSubscribeError(context, re));
            throw re;
        } catch (ExecutionException e) {
            RuntimeException re = new RuntimeException(e);
            notifyListeners(l -> l.onResourceSubscribeError(context, re));
            throw re;
        } catch (McpException e) {
            notifyListeners(l -> l.onResourceSubscribeError(context, e));
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            RuntimeException re = new RuntimeException(e);
            notifyListeners(l -> l.onResourceSubscribeError(context, re));
            throw re;
        } finally {
            pendingOperations.remove(operationId);
        }
    }

    @Override
    public void unsubscribeFromResource(String uri) {
        assertNotClosed();
        if (modernProtocol) {
            throw new UnsupportedOperationException(
                    "unsubscribeFromResource is not supported with MCP 2026-07-28. Use unsubscribeFromResources(long) instead.");
        }
        long operationId = idGenerator.getAndIncrement();
        McpUnsubscribeResourceRequest operation = new McpUnsubscribeResourceRequest(operationId, uri);
        McpCallContext context = new McpCallContext(null, operation);
        notifyListeners(l -> l.beforeResourceUnsubscribe(context));
        applyMeta(operation, context);
        long timeoutMillis = resourcesTimeout.toMillis() == 0 ? Integer.MAX_VALUE : resourcesTimeout.toMillis();
        CompletableFuture<String> resultFuture = null;
        try {
            resultFuture = executeViaTransport(context);
            String result = resultFuture.get(timeoutMillis, TimeUnit.MILLISECONDS);
            McpErrorHelper.checkForErrors(result);
            notifyListeners(l -> l.afterResourceUnsubscribe(context));
        } catch (TimeoutException timeout) {
            if (resultFuture != null) {
                resultFuture.cancel(true);
            }
            sendCancellationNotification(operationId, "Timeout", context.invocationContext());
            RuntimeException re = new RuntimeException(timeout);
            notifyListeners(l -> l.onResourceUnsubscribeError(context, re));
            throw re;
        } catch (ExecutionException e) {
            RuntimeException re = new RuntimeException(e);
            notifyListeners(l -> l.onResourceUnsubscribeError(context, re));
            throw re;
        } catch (McpException e) {
            notifyListeners(l -> l.onResourceUnsubscribeError(context, e));
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            RuntimeException re = new RuntimeException(e);
            notifyListeners(l -> l.onResourceUnsubscribeError(context, re));
            throw re;
        } finally {
            pendingOperations.remove(operationId);
        }
    }

    @Override
    public long subscribeToResources(List<String> uris) {
        assertNotClosed();
        if (!modernProtocol) {
            throw new UnsupportedOperationException("subscribeToResources requires MCP protocol 2026-07-28 or later");
        }

        McpSubscriptionsListenParams.Notifications notifications = new McpSubscriptionsListenParams.Notifications();
        notifications.setResourceSubscriptions(uris);

        long subscriptionId = idGenerator.getAndIncrement();
        McpSubscriptionsListenRequest request = new McpSubscriptionsListenRequest(subscriptionId);
        McpSubscriptionsListenParams params = new McpSubscriptionsListenParams();
        params.setNotifications(notifications);
        request.setParams(params);
        McpCallContext context = new McpCallContext(null, request);
        notifyListeners(l -> l.beforeResourcesSubscribe(context, uris));
        applyMeta(request, context);

        // The server acknowledges the subscription with a separate notification
        // (notifications/subscriptions/acknowledged), correlated by subscription ID.
        // Register a future for it before sending the request, so the ack can never
        // race ahead of us starting to listen for it.
        CompletableFuture<Map<String, Object>> ackFuture = new CompletableFuture<>();
        pendingSubscriptionAcks.put(subscriptionId, ackFuture);

        CompletableFuture<String> streamFuture;
        try {
            streamFuture = executeViaTransport(context);
        } catch (RuntimeException e) {
            pendingSubscriptionAcks.remove(subscriptionId);
            notifyListeners(l -> l.onResourcesSubscribeError(context, e));
            throw e;
        }
        activeSubscriptions.put(subscriptionId, streamFuture);
        streamFuture.whenComplete((result, error) -> {
            pendingOperations.remove(subscriptionId);
            if (error != null) {
                ackFuture.completeExceptionally(error);
                if (!closed) {
                    if (error instanceof CancellationException) {
                        // Expected when the client itself gave up (timeout, unsubscribe, close)
                        log.debug("Resource subscription {} was cancelled", subscriptionId);
                    } else {
                        log.warn("Resource subscription {} failed", subscriptionId, error);
                    }
                    activeSubscriptions.remove(subscriptionId);
                }
            } else if (result != null && result.contains("\"error\"")) {
                try {
                    McpErrorHelper.checkForErrors(result);
                } catch (RuntimeException e) {
                    // Usually an McpException, but a malformed error object yields something else,
                    // and the caller must be unblocked either way
                    ackFuture.completeExceptionally(e);
                }
                if (!closed) {
                    log.warn("Resource subscription {} rejected by server: {}", subscriptionId, errorMessageOf(result));
                    activeSubscriptions.remove(subscriptionId);
                }
            } else {
                if (!ackFuture.isDone()) {
                    // A successful, non-error result means the server ended the subscription gracefully
                    // (see the spec's Graceful Closure). That normally happens long after the
                    // acknowledgement; arriving before it means the server never acknowledged at all.
                    ackFuture.completeExceptionally(
                            new IllegalStateException("The MCP server ended resource subscription " + subscriptionId
                                    + " without ever acknowledging it"));
                }
                if (!closed) {
                    activeSubscriptions.remove(subscriptionId);
                }
            }
        });

        long timeoutMillis = resourcesTimeout.toMillis() == 0 ? Integer.MAX_VALUE : resourcesTimeout.toMillis();
        try {
            Map<String, Object> acknowledgement = ackFuture.get(timeoutMillis, TimeUnit.MILLISECONDS);
            if (!honoursResourceSubscriptions(acknowledgement)) {
                abandonSubscription(subscriptionId, streamFuture, "The server declined the resource subscriptions");
                IllegalStateException e = new IllegalStateException("The MCP server acknowledged subscription "
                        + subscriptionId + " but declined to honour the requested resource subscriptions: " + uris);
                notifyListeners(l -> l.onResourcesSubscribeError(context, e));
                throw e;
            }
            notifyListeners(l -> l.afterResourcesSubscribe(context, subscriptionId, uris));
            return subscriptionId;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            RuntimeException re = cause instanceof RuntimeException runtime ? runtime : new RuntimeException(cause);
            notifyListeners(l -> l.onResourcesSubscribeError(context, re));
            throw re;
        } catch (CancellationException e) {
            // The stream was cancelled before the acknowledgement arrived, e.g. by a concurrent
            // unsubscribeFromResources() or a server-sent notifications/cancelled. CompletableFuture
            // reports this one directly rather than wrapping it in an ExecutionException.
            notifyListeners(l -> l.onResourcesSubscribeError(context, e));
            throw e;
        } catch (TimeoutException e) {
            abandonSubscription(
                    subscriptionId, streamFuture, "Timed out waiting for the server to acknowledge the subscription");
            RuntimeException re = new RuntimeException(e);
            notifyListeners(l -> l.onResourcesSubscribeError(context, re));
            throw re;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            RuntimeException re = new RuntimeException(e);
            notifyListeners(l -> l.onResourcesSubscribeError(context, re));
            throw re;
        } finally {
            pendingSubscriptionAcks.remove(subscriptionId);
        }
    }

    private static boolean honoursResourceSubscriptions(Map<String, Object> acknowledgement) {
        Object params = acknowledgement.get("params");
        Object notifications = params instanceof Map ? ((Map<?, ?>) params).get("notifications") : null;
        Object honoured =
                notifications instanceof Map ? ((Map<?, ?>) notifications).get("resourceSubscriptions") : null;
        return honoured instanceof List<?> list && !list.isEmpty();
    }

    private void abandonSubscription(long subscriptionId, CompletableFuture<String> streamFuture, String reason) {
        activeSubscriptions.remove(subscriptionId);
        streamFuture.cancel(true);
        if (transport.requiresCancellationNotification()) {
            McpCancellationNotification cancellation = new McpCancellationNotification(subscriptionId, reason);
            McpCallContext cancellationContext = new McpCallContext(null, cancellation);
            applyMeta(cancellationContext.message(), cancellationContext);
            transport.sendMessage(cancellationContext.message());
        }
    }

    @Override
    public void unsubscribeFromResources(long subscriptionId) {
        assertNotClosed();
        if (!modernProtocol) {
            throw new UnsupportedOperationException(
                    "unsubscribeFromResources requires MCP protocol 2026-07-28 or later");
        }
        McpCallContext context = null;
        if (transport.requiresCancellationNotification()) {
            McpCancellationNotification cancellation =
                    new McpCancellationNotification(subscriptionId, "Client unsubscribed");
            context = new McpCallContext(null, cancellation);
        }
        final McpCallContext finalContext = context;
        notifyListeners(l -> l.beforeResourcesUnsubscribe(finalContext, subscriptionId));

        CompletableFuture<String> streamFuture = activeSubscriptions.remove(subscriptionId);
        if (streamFuture != null) {
            // Cancel the future, which for HTTP transport propagates to
            // Flow.Subscription.cancel() and closes the SSE stream
            streamFuture.cancel(true);
            // Send notifications/cancelled for transports that need it (e.g. stdio)
            if (context != null) {
                applyMeta(context.message(), context);
                transport.sendMessage(context.message());
            }
        }

        notifyListeners(l -> l.afterResourcesUnsubscribe(finalContext, subscriptionId));
    }

    @Override
    public List<McpResourceTemplate> listResourceTemplates() {
        return listResourceTemplates(null);
    }

    @Override
    public List<McpResourceTemplate> listResourceTemplates(InvocationContext invocationContext) {
        assertNotClosed();
        return retrieveWithPossibleCaching(
                cacheResourceList, this::obtainResourceTemplateList, resourceTemplateCache, invocationContext);
    }

    /**
     * Retrieves a value from the server (in this case, a list of tools/resources/prompts) taking
     * a cache into account, if configured to use one. If the cache was invalidated and an update is needed,
     * it launches a CompletableFuture that represents a running update so that we avoid
     * updating multiple times concurrently. If an update is already running, this method
     * will, instead of starting a new update, join on the existing update and return its result when available.
     *
     * Each cache tracks a generation counter so that an in-flight fetch started before an invalidation
     * (from a list_changed notification or {@link #evictToolListCache()}) cannot overwrite the cache with
     * stale data or clear a newer in-flight fetch.
     */
    private <T> List<T> retrieveWithPossibleCaching(
            boolean useCache,
            BiFunction<InvocationContext, Consumer<List<T>>, List<T>> retriever,
            ListCache<T> cache,
            InvocationContext invocationContext) {
        if (!useCache) {
            return retriever.apply(invocationContext, result -> {});
        }
        StartOrJoin<T> action = cache.getOrStartFetch();
        if (action.cached() != null) {
            return action.cached();
        }
        if (action.owner()) {
            CompletableFuture<List<T>> newUpdate = action.inFlight();
            try {
                // The retriever publishes the result before it notifies the after-list listeners, so that a
                // listener calling the same list operation finds the result (or starts a fetch of its own if
                // the cache was invalidated meanwhile) instead of waiting for the fetch it is running in.
                return retriever.apply(invocationContext, result -> {
                    cache.putIfCurrent(action.generation(), result);
                    newUpdate.complete(result);
                    cache.clearInFlight(newUpdate);
                });
            } catch (Throwable t) {
                newUpdate.completeExceptionally(t);
                throw t;
            } finally {
                cache.clearInFlight(newUpdate);
            }
        }
        try {
            return action.inFlight().join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw e;
        }
    }

    private record StartOrJoin<T>(
            List<T> cached, CompletableFuture<List<T>> inFlight, long generation, boolean owner) {}

    private static final class ListCache<T> {
        private List<T> cached;
        private CompletableFuture<List<T>> inFlight;
        private long generation;

        synchronized List<T> get() {
            return cached;
        }

        synchronized void invalidate() {
            generation++;
            cached = null;
            inFlight = null;
        }

        synchronized StartOrJoin<T> getOrStartFetch() {
            if (cached != null) {
                return new StartOrJoin<>(cached, null, generation, false);
            }
            if (inFlight != null) {
                return new StartOrJoin<>(null, inFlight, generation, false);
            }
            CompletableFuture<List<T>> newUpdate = new CompletableFuture<>();
            inFlight = newUpdate;
            return new StartOrJoin<>(null, newUpdate, generation, true);
        }

        synchronized void putIfCurrent(long expectedGeneration, List<T> value) {
            if (generation == expectedGeneration) {
                cached = value;
            }
        }

        synchronized void clearInFlight(CompletableFuture<List<T>> expected) {
            if (inFlight == expected) {
                inFlight = null;
            }
        }
    }

    private List<ToolSpecification> obtainToolList(
            InvocationContext invocationContext, Consumer<List<ToolSpecification>> publisher) {
        McpCallContext listenerContext =
                new McpCallContext(invocationContext, new McpListToolsRequest(idGenerator.getAndIncrement(), null));
        notifyListeners(l -> l.beforeToolsList(listenerContext));
        try {
            // all pages of the list share one limit, so that many pages cannot add up to more than maxToolSchemaSize
            ToolSpecificationHelper.RefInlining schemaBudget =
                    new ToolSpecificationHelper.RefInlining(maxToolSchemaSize);
            List<ToolSpecification> list = fetchPaginatedList(
                    "tools/list",
                    (id, cursor) -> new McpListToolsRequest(id, cursor),
                    toolExecutionTimeout,
                    invocationContext,
                    result -> {
                        McpListToolsResult.Result parsed = McpJson.deserialize(result, McpListToolsResult.class)
                                .getResult();
                        if (parsed == null) {
                            log.warn("Result does not contain 'result' element: {}", result);
                            throw new IllegalResponseException("Result does not contain 'result' element");
                        }
                        if (parsed.getTools() == null) {
                            log.warn("Result does not contain 'tools' element: {}", result);
                            throw new IllegalResponseException("Result does not contain 'tools' element");
                        }
                        return new McpPage<>(
                                ToolSpecificationHelper.toolSpecificationListFromMcpResponse(
                                        parsed.getTools(), schemaBudget),
                                parsed.getNextCursor());
                    });
            lastFetchedToolList = list;
            publisher.accept(list);
            notifyListeners(l -> l.afterToolsList(listenerContext, list));
            return list;
        } catch (RuntimeException e) {
            notifyListeners(l -> l.onToolsListError(listenerContext, e));
            throw e;
        }
    }

    private List<McpResource> obtainResourceList(
            InvocationContext invocationContext, Consumer<List<McpResource>> publisher) {
        McpCallContext listenerContext =
                new McpCallContext(invocationContext, new McpListResourcesRequest(idGenerator.getAndIncrement(), null));
        notifyListeners(l -> l.beforeResourcesList(listenerContext));
        try {
            List<McpResource> list = fetchPaginatedList(
                    "resources/list",
                    (id, cursor) -> new McpListResourcesRequest(id, cursor),
                    resourcesTimeout,
                    invocationContext,
                    ResourcesHelper::parseResourceRefs);
            publisher.accept(list);
            notifyListeners(l -> l.afterResourcesList(listenerContext, list));
            return list;
        } catch (RuntimeException e) {
            notifyListeners(l -> l.onResourcesListError(listenerContext, e));
            throw e;
        }
    }

    private List<McpResourceTemplate> obtainResourceTemplateList(
            InvocationContext invocationContext, Consumer<List<McpResourceTemplate>> publisher) {
        McpCallContext listenerContext = new McpCallContext(
                invocationContext, new McpListResourceTemplatesRequest(idGenerator.getAndIncrement(), null));
        notifyListeners(l -> l.beforeResourceTemplatesList(listenerContext));
        try {
            List<McpResourceTemplate> list = fetchPaginatedList(
                    "resources/templates/list",
                    (id, cursor) -> new McpListResourceTemplatesRequest(id, cursor),
                    resourcesTimeout,
                    invocationContext,
                    ResourcesHelper::parseResourceTemplateRefs);
            publisher.accept(list);
            notifyListeners(l -> l.afterResourceTemplatesList(listenerContext, list));
            return list;
        } catch (RuntimeException e) {
            notifyListeners(l -> l.onResourceTemplatesListError(listenerContext, e));
            throw e;
        }
    }

    private List<McpPrompt> obtainPromptList(InvocationContext invocationContext, Consumer<List<McpPrompt>> publisher) {
        McpCallContext listenerContext =
                new McpCallContext(invocationContext, new McpListPromptsRequest(idGenerator.getAndIncrement(), null));
        notifyListeners(l -> l.beforePromptsList(listenerContext));
        try {
            List<McpPrompt> list = fetchPaginatedList(
                    "prompts/list",
                    (id, cursor) -> new McpListPromptsRequest(id, cursor),
                    promptsTimeout,
                    invocationContext,
                    PromptsHelper::parsePromptRefs);
            publisher.accept(list);
            notifyListeners(l -> l.afterPromptsList(listenerContext, list));
            return list;
        } catch (RuntimeException e) {
            notifyListeners(l -> l.onPromptsListError(listenerContext, e));
            throw e;
        }
    }

    private void startAutoHealthCheck() {
        if (Boolean.FALSE.equals(autoHealthCheck)) {
            return;
        }
        Runnable healthCheckTask = () -> {
            try {
                checkHealth();
            } catch (Exception e) {
                log.warn("MCP server health check (client key: " + key + ") failed. Attempting to reconnect...", e);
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
                if (closed) {
                    return;
                }
                initialize();
            } catch (Exception e) {
                log.warn("mcp server reconnection failed", e);
            } finally {
                initializationLock.unlock();
            }
        }
    }

    private <T> List<T> fetchPaginatedList(
            String listMethod,
            BiFunction<Long, String, McpClientRequest> requestFactory,
            Duration timeout,
            InvocationContext invocationContext,
            Function<String, McpPage<T>> pageParser) {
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
            String result;
            CompletableFuture<String> resultFuture = null;
            try {
                resultFuture = executeViaTransport(context);
                result = resultFuture.get(remainingNanos, TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                cancelTimedOutOperation(e, operation.getId(), resultFuture, invocationContext);
                throw new RuntimeException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            } catch (ExecutionException e) {
                throw new RuntimeException(e);
            } finally {
                pendingOperations.remove(operation.getId());
            }
            totalSize += result == null ? 0 : result.length();
            if (totalSize > maxListSize) {
                throw new IllegalResponseException("The responses of the MCP server for " + listMethod
                        + " are larger than " + maxListSize + " characters in total. If the server really has that"
                        + " many entries, raise the limit with DefaultMcpClient.Builder.maxListSize(...)");
            }
            // An error response carries no "result", so it has to be raised before anything reads that field.
            McpErrorHelper.checkForErrors(result);
            if (modernProtocol) {
                String resultType = getResultType(result);
                // servers may only send an InputRequiredResult in response to prompts/get, resources/read and
                // tools/call,
                // not in response to a list operation
                if ("input_required".equals(resultType)) {
                    throw new RuntimeException(
                            "Server returned input_required for a list operation, which the client cannot handle");
                }
                if (!"complete".equals(resultType)) {
                    throw new RuntimeException("Unexpected resultType: " + resultType);
                }
            }
            // The items and the cursor come from the same parse; reading the cursor separately
            // meant parsing the whole list response a second time.
            McpPage<T> page = pageParser.apply(result);
            allItems.addAll(page.items());
            cursor = page.nextCursor();
            if (cursor != null && !seenCursors.add(cursor)) {
                throw new IllegalResponseException("The MCP server returned the same cursor twice for " + listMethod
                        + ", so the list would never end");
            }
        } while (cursor != null);
        return allItems;
    }

    private static String errorMessageOf(String response) {
        McpErrorResponse.Error error = errorOf(response);
        return error == null ? "" : error.getMessage();
    }

    private static Integer errorCodeOf(String response) {
        McpErrorResponse.Error error = errorOf(response);
        return error == null ? null : error.getCode();
    }

    private static McpErrorResponse.Error errorOf(String response) {
        if (response == null || response.isBlank()) {
            return null;
        }
        try {
            return McpJson.deserialize(response, McpErrorResponse.class).getError();
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public void close() {
        releaseResources();
        try {
            transport.close();
        } catch (Exception e) {
            log.warn("Cannot close MCP transport", e);
        }
    }

    /** Releases what the client holds besides the transport, and marks it closed. */
    private void releaseResources() {
        closed = true;
        listChangeSubscribeGeneration.incrementAndGet();
        // Cancel list-change subscription
        CompletableFuture<String> listChangeFuture = listChangeSubscriptionFuture;
        if (listChangeFuture != null) {
            listChangeFuture.cancel(true);
        }
        // Unblock any subscribeToResources() call still waiting for a server acknowledgement.
        // This has to happen before the streams are cancelled below, otherwise the cancellation
        // completes those futures first and the caller sees a bare CancellationException instead.
        pendingSubscriptionAcks
                .values()
                .forEach(f -> f.completeExceptionally(new IllegalStateException("MCP client was closed")));
        pendingSubscriptionAcks.clear();
        // Cancel all active resource subscriptions
        activeSubscriptions.values().forEach(f -> f.cancel(true));
        activeSubscriptions.clear();
        if (healthCheckScheduler != null) {
            healthCheckScheduler.shutdownNow();
        }
    }

    private void applyMeta(McpClientMessage message, McpCallContext context) {
        // For modern protocol, inject required _meta fields on every request and notification
        if (modernProtocol) {
            String versionToAdvertise = protocolVersion != null ? protocolVersion : PROTOCOL_VERSION_MODERN;
            if (message instanceof McpClientRequest request) {
                if (request.getParams() == null) {
                    request.setParams(new McpClientParams());
                }
                applyModernMeta(request.getParams(), versionToAdvertise);
            } else if (message instanceof McpClientNotification notification) {
                if (notification.getParams() == null) {
                    notification.setParams(new McpClientParams());
                }
                applyModernMeta(notification.getParams(), versionToAdvertise);
            }
        }

        // Then merge user-supplied meta (existing logic)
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
            request.getParams().setMeta(mergeMeta(request.getParams().getMeta(), meta));
        } else if (message instanceof McpClientNotification notification) {
            if (notification.getParams() == null) {
                notification.setParams(new McpClientParams());
            }
            notification.getParams().setMeta(mergeMeta(notification.getParams().getMeta(), meta));
        }
    }

    /**
     * Merges the user-supplied {@code _meta} entries into the {@code _meta} already present on the
     * message. Entries already set by the client (such as the framework-managed
     * {@code progressToken}) take precedence, so that protocol metadata is never overwritten by the
     * user-supplied values.
     */
    private static Map<String, Object> mergeMeta(Map<String, Object> existing, Map<String, Object> supplied) {
        if (existing == null || existing.isEmpty()) {
            return supplied;
        }
        Map<String, Object> merged = new LinkedHashMap<>(supplied);
        merged.putAll(existing);
        return merged;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> buildMcpParamHeaders(String toolName, Map<String, Object> arguments) {
        List<ToolSpecification> tools = toolListCache.get();
        if (tools == null) {
            // nothing cached: fall back to the list of the last fetch, which is all the caller can know about
            tools = lastFetchedToolList;
        }
        if (tools == null) {
            log.warn(
                    "Executing tool '{}' before the tool list is known, so no Mcp-Param headers can be sent."
                            + " Call listTools() first if the server declares x-mcp-header parameters.",
                    toolName);
            return null;
        }
        ToolSpecification spec = null;
        for (ToolSpecification t : tools) {
            if (t.name().equals(toolName)) {
                spec = t;
                break;
            }
        }
        if (spec == null || spec.metadata() == null) {
            return null;
        }
        Map<List<String>, String> headerMappings =
                (Map<List<String>, String>) spec.metadata().get(McpToolMetadataKeys.MCP_PARAM_HEADERS);
        if (headerMappings == null || headerMappings.isEmpty()) {
            return null;
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<List<String>, String> entry : headerMappings.entrySet()) {
            Object value = resolvePropertyPath(arguments, entry.getKey());
            String headerName = entry.getValue();
            String stringValue;
            if (value instanceof String text) {
                stringValue = text;
            } else if (value instanceof Integer || value instanceof Long) {
                stringValue = String.valueOf(((Number) value).longValue());
            } else if (value instanceof Boolean bool) {
                stringValue = bool ? "true" : "false";
            } else {
                // nulls, floating-point and oversized numbers, objects and arrays are not sent as headers
                continue;
            }
            result.put(headerName, McpHeaderEncoding.encode(stringValue));
        }
        return result.isEmpty() ? null : result;
    }

    private static @Nullable Object resolvePropertyPath(Map<String, Object> root, List<String> path) {
        Object current = root;
        for (String segment : path) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(segment);
        }
        return current;
    }

    private void notifyListeners(Consumer<McpClientListener> action) {
        for (McpClientListener listener : listeners) {
            try {
                action.accept(listener);
            } catch (Exception e) {
                log.warn("MCP client listener threw an exception", e);
            }
        }
    }

    /**
     * Hands every listener the same parsed response. Parsing it inside the per-listener action
     * would re-read the whole response once per listener, and reading it before the check would
     * do that work for the common case of having none.
     */
    private void notifyListeners(String rawResponse, BiConsumer<McpClientListener, Map<String, Object>> action) {
        if (listeners.isEmpty()) {
            return;
        }
        Map<String, Object> response = McpJson.toMap(rawResponse);
        notifyListeners(listener -> action.accept(listener, response));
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
        private Boolean trustToolHints;
        private String clientName;
        private String clientVersion;
        private String protocolVersion;
        private Duration initializationTimeout;
        private Duration protocolDetectionTimeout;
        private Duration toolExecutionTimeout;
        private Duration resourcesTimeout;
        private Duration pingTimeout;
        private Duration promptsTimeout;
        private McpLogMessageHandler logHandler;
        private Duration reconnectInterval;
        private Executor listChangeResubscribeExecutor;
        private Boolean autoHealthCheck;
        private Duration autoHealthCheckInterval;
        private List<McpRoot> roots;
        private Boolean cacheToolList;
        private Boolean cacheResourceList;
        private Boolean cachePromptList;
        private final List<McpClientListener> listeners = new ArrayList<>();
        private McpProgressHandler progressHandler;
        private McpMetaSupplier metaSupplier;
        private BiConsumer<McpClient, String> onResourceUpdated;
        private McpToolResultConverter toolResultConverter;

        private Integer multiRoundTripMaxRetries;
        private Integer maxToolSchemaSize;
        private Integer maxListPages;
        private Integer maxListSize;
        private Boolean tasksExtensionEnabled;
        private Boolean subscribeToToolListChanges;
        private Boolean subscribeToPromptListChanges;
        private Boolean subscribeToResourceListChanges;

        /**
         * Sets the transport protocol to use for communicating with the
         * MCP server. This is a mandatory parameter. A successfully built
         * DefaultMcpClient takes over the resource ownership of this
         * transport and closes it when it is itself closed. When building
         * the client fails, the transport is only stopped: the subprocess,
         * container or connection started for the attempt is released, and
         * the caller keeps owning the transport, which can be given to
         * another attempt or closed.
         */
        public Builder transport(McpTransport transport) {
            this.transport = transport;
            return this;
        }

        /**
         * Sets a unique identifier for the client. If none is provided, a
         * UUID will be automatically generated.
         * <p>
         * {@link McpToolProvider} uses this key for the
         * {@link ToolSource} of tools obtained from this client, but only
         * when it was set here: a generated key changes at every start. So
         * set an explicit key if tool guardrails need to identify the server
         * via {@link ToolSource.Mcp#serverKeys()} or
         * {@link ToolSource.Mcp#involves(String)}, or so that a tool approval
         * that waits across a restart can tell this server from others.
         */
        public Builder key(String key) {
            this.key = key;
            return this;
        }

        /**
         * Sets whether the hints that the MCP server gives about its tools (the tool annotations of the MCP
         * specification, such as {@code readOnlyHint}) can be trusted. The MCP specification says: "clients MUST
         * consider tool annotations to be untrusted unless they come from trusted servers". Set it to {@code true}
         * only for a server you control or trust.
         * <p>
         * {@link McpToolProvider} turns the hints into the {@link AiServiceTool#hints() hints} of the tools only for a
         * client that trusts the hints of its server, so {@link ToolCallPolicy#requireApprovalForSideEffects()}
         * relaxes approval only for the tools of such a client. The hints are in the
         * {@link ToolSpecification#metadata() metadata} of each tool in both cases. The default is {@code false}.
         *
         * @param trustToolHints whether the hints of the MCP server can be trusted
         * @return this builder
         * @see McpClient#trustsToolHints()
         * @since 1.25.0
         */
        @Experimental
        public Builder trustToolHints(boolean trustToolHints) {
            this.trustToolHints = trustToolHints;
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
         * Sets the protocol version. If null or empty (the default), the client detects the
         * server's protocol version, preferring 2026-07-28 over 2025-11-25. If explicitly set
         * to "2026-07-28", modern protocol is forced. If set to "2025-11-25", legacy protocol
         * is forced. Any other value triggers detection but uses the given string when
         * advertising the version to the server.
         * <p>
         * Detection costs one extra round trip at startup: the client sends {@code server/discover}
         * and falls back to the legacy {@code initialize} handshake if the server answers with an
         * error or does not answer within {@link #protocolDetectionTimeout(Duration)}. Setting the
         * version explicitly skips the detection round trip entirely, which is also the way out if
         * a server reacts badly to being sent a method it does not know.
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
         * Sets how long the client waits for the server to answer the {@code server/discover}
         * request that detects which protocol version the server speaks. A server that does not
         * answer within this time is assumed to speak the legacy protocol, and the client falls
         * back to the {@code initialize} handshake.
         * <p>
         * This only applies while the protocol version is being detected, which is the case when
         * no explicit {@link #protocolVersion(String)} is set. It defaults to
         * {@link #initializationTimeout(Duration)}, because a server that is started as a
         * subprocess needs time to boot before it can answer anything, and a detection request
         * that gives up too early makes a modern server look like a legacy one.
         * <p>
         * Lower it if your servers answer quickly and you would rather not wait on one that
         * ignores the request instead of rejecting it.
         */
        public Builder protocolDetectionTimeout(Duration protocolDetectionTimeout) {
            this.protocolDetectionTimeout = protocolDetectionTimeout;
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
         * Executor used to run delayed {@code subscriptions/listen} re-subscribes.
         * The client does not shut this executor down.
         *
         * <p>If unset, {@link DefaultExecutorProvider#getDefaultExecutor()} is used, so a
         * host-registered {@link ExecutorProvider} is honored. The context of the thread
         * that starts the listen (typically {@code initialize()}) is captured with
         * {@link DefaultExecutorProvider#captureContext()} and restored when the
         * re-subscribe runs, which is the same seam
         * {@code StreamableHttpMcpTransport} uses for the subsidiary channel. A
         * {@code McpHeadersSupplier} or {@code McpMetaSupplier} that reads the caller's
         * security identity or tracing span therefore sees that context again.
         *
         * <p>This does not refresh a request-scoped token that has already expired by
         * the time of the retry. A client-level token, or a supplier that can obtain a
         * fresh credential, does not have that limitation.
         */
        public Builder listChangeResubscribeExecutor(Executor listChangeResubscribeExecutor) {
            this.listChangeResubscribeExecutor = listChangeResubscribeExecutor;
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
         * If set to true, the client will cache the resource and resource
         * template lists obtained from the server until it's notified by
         * the server that the resources have changed. If set to false,
         * there is no caching and the client will always fetch the
         * resource list from the server.
         * The default is true.
         */
        public Builder cacheResourceList(boolean cacheResourceList) {
            this.cacheResourceList = cacheResourceList;
            return this;
        }

        /**
         * If set to true, the client will cache the prompt list obtained
         * from the server until it's notified by the server that the
         * prompts have changed. If set to false, there is no caching
         * and the client will always fetch the prompt list from the server.
         * The default is true.
         */
        public Builder cachePromptList(boolean cachePromptList) {
            this.cachePromptList = cachePromptList;
            return this;
        }

        /**
         * Sets a listener to receive MCP client events.
         * A listener is notified before and after each call to the MCP server.
         * Currently, this applies to tool calls, resource retrievals, and prompt retrievals.
         *
         * @deprecated Use {@link #addListener(McpClientListener)} instead.
         */
        @Deprecated
        public Builder listener(McpClientListener listener) {
            this.listeners.add(listener);
            return this;
        }

        /**
         * Adds a listener to receive MCP client events.
         * Multiple listeners can be added; they will all be invoked
         * before and after each call to the MCP server.
         * Currently, this applies to tool calls, resource retrievals, and prompt retrievals.
         */
        public Builder addListener(McpClientListener listener) {
            this.listeners.add(listener);
            return this;
        }

        /**
         * Adds multiple listeners to receive MCP client events.
         * All listeners will be invoked before and after each call to the MCP server.
         * Currently, this applies to tool calls, resource retrievals, and prompt retrievals.
         */
        public Builder addListeners(List<McpClientListener> listeners) {
            this.listeners.addAll(listeners);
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
         * Sets the converter that turns the {@code content[]} items of an MCP tool response into a
         * {@link ToolExecutionResult}. Responses with {@code structuredContent} are handled
         * separately and are not affected by this setting.
         */
        public Builder toolResultConverter(McpToolResultConverter toolResultConverter) {
            this.toolResultConverter = ensureNotNull(toolResultConverter, "toolResultConverter");
            return this;
        }

        /**
         * Sets a callback to be invoked when the server sends a
         * {@code notifications/resources/updated} notification for a
         * subscribed resource. The callback receives the instance
         * of the affected MCP client and the URI of the
         * updated resource.
         */
        public Builder onResourceUpdated(BiConsumer<McpClient, String> onResourceUpdated) {
            this.onResourceUpdated = onResourceUpdated;
            return this;
        }

        /**
         * Sets whether to automatically subscribe to tool list change notifications
         * when using MCP protocol 2026-07-28 or later. Default is true.
         */
        public Builder subscribeToToolListChanges(boolean subscribe) {
            this.subscribeToToolListChanges = subscribe;
            return this;
        }

        /**
         * Sets whether to automatically subscribe to prompt list change notifications
         * when using MCP protocol 2026-07-28 or later. Default is true.
         */
        public Builder subscribeToPromptListChanges(boolean subscribe) {
            this.subscribeToPromptListChanges = subscribe;
            return this;
        }

        /**
         * Sets whether to automatically subscribe to resource list change notifications
         * when using MCP protocol 2026-07-28 or later. Default is true.
         */
        public Builder subscribeToResourceListChanges(boolean subscribe) {
            this.subscribeToResourceListChanges = subscribe;
            return this;
        }

        /**
         * Sets the maximum number of multi round-trip retries for operations
         * that return {@code input_required} (MCP protocol 2026-07-28 or later).
         * The default is 3.
         */
        public Builder multiRoundTripMaxRetries(int multiRoundTripMaxRetries) {
            this.multiRoundTripMaxRetries = multiRoundTripMaxRetries;
            return this;
        }

        /**
         * The maximum size, in characters, that the client adds to the tool input schemas of one tool list
         * (all its pages together) when it inlines the {@code $ref} definitions inside {@code allOf}.
         * Inlining copies the referenced definition each time it is used, so a small schema can expand into
         * millions of schema nodes, use up memory and CPU, and make every request to the model very large.
         * The size is an estimate of the JSON text of the copies: each schema node, its description, property
         * names, required names and enum values.
         * All tools of the list share this limit, in the order the server lists them, also across pages.
         * When the limit is reached, the tool that goes over it, and every later tool of the list
         * that inlines {@code $ref} definitions, is left out of the tool list with a warning in the log.
         * Schemas without such {@code $ref} definitions are not counted.
         * Defaults to 10,000,000.
         * <p>
         * Independently of this limit, a tool is also left out when its input schema nests more than 64
         * {@code $ref} definitions inside {@code allOf}, or is nested more than 500 levels deep while
         * definitions are inlined. Raising this limit does not help in these cases.
         *
         * @param maxToolSchemaSize the maximum size in characters, must be greater than zero;
         *                          {@code null} means the default. {@link #build()} throws an
         *                          {@link IllegalArgumentException} for zero or a negative value.
         * @return this builder
         * @since 1.25.0
         */
        public Builder maxToolSchemaSize(Integer maxToolSchemaSize) {
            this.maxToolSchemaSize = maxToolSchemaSize;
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
         * @since 1.25.1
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
         * @since 1.25.1
         */
        public Builder maxListSize(Integer maxListSize) {
            this.maxListSize = maxListSize;
            return this;
        }

        /**
         * Sets whether the client advertises the MCP Tasks extension
         * ({@code io.modelcontextprotocol/tasks}) to the server, so that a server can answer a
         * {@code tools/call} with a task handle instead of a final result (MCP protocol 2026-07-28
         * or later). The default is false.
         * <p>
         * When enabled, {@link #executeTool(dev.langchain4j.agent.tool.ToolExecutionRequest)}
         * polls {@code tasks/get} until the task reaches a terminal status, honouring the
         * server-provided {@code pollIntervalMs} and {@code toolExecutionTimeout}; on timeout or
         * interruption it sends {@code tasks/cancel}. Tasks that need client input
         * ({@code input_required}) are not supported yet and fail the tool call.
         * This option has no effect on servers using an older protocol version.
         */
        public Builder tasksExtension(boolean enabled) {
            this.tasksExtensionEnabled = enabled;
            return this;
        }

        public DefaultMcpClient build() {
            return new DefaultMcpClient(this);
        }
    }

    private CompletableFuture<String> executeViaTransport(McpCallContext context) {
        return transport.sendRequest(context);
    }

    private CompletableFuture<String> executeViaTransport(McpClientMessage message) {
        return transport.sendRequest(message);
    }

    private CompletableFuture<String> initializeViaTransport(McpInitializeRequest request) {
        return transport.sendInitializeRequest(request);
    }
}
