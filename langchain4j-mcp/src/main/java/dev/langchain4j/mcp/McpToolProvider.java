package dev.langchain4j.mcp;

import static dev.langchain4j.agent.tool.SearchBehavior.ALWAYS_VISIBLE;
import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.Utils.merge;
import static java.util.Arrays.asList;

import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.internal.Utils;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.McpToolMetadataKeys;
import dev.langchain4j.mcp.resourcesastools.McpResourcesAsToolsPresenter;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.search.ToolSearchStrategy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A tool provider backed by one or more MCP clients.
 * <p>
 * Every tool emitted by this provider carries a {@link ToolSource.Mcp} source with the
 * {@link McpClient#key() key} of the client it belongs to, when that key was set explicitly (see
 * {@link McpClient#hasExplicitKey()}): the source of a client with a generated key has no server keys. The source of a
 * client whose key is {@code null} or blank has no server keys either, and a warning is logged once for that client.
 * So has the source of clients that share a key: a guardrail could not tell their servers apart, and a warning is
 * logged once for that key.
 * <p>
 * When a {@link McpResourcesAsToolsPresenter} is configured, the provider also emits the synthetic
 * {@code list_resources} and {@code get_resource} tools. Their source holds the keys of all the clients the
 * tools were provided for, or no server keys when one of those clients has no known key, and their executors only
 * query those clients. {@link #provideTools(ToolProviderRequest)}
 * provides tools for every client of this provider. A subclass can pass a subset of the clients to one of the
 * protected {@code provideTools} overloads; if that subset is empty, the synthetic resource tools are not emitted.
 * <p>
 * Note that {@link DefaultMcpClient} defaults its key to a random UUID, which is not put into the source; set an
 * explicit key via {@link DefaultMcpClient.Builder#key(String)} if tool guardrails
 * inspect {@link ToolSource.Mcp#serverKeys()} or {@link ToolSource.Mcp#involves(String)}.
 * <p>
 * When the client of a tool {@link McpClient#trustsToolHints() trusts the hints} of its server, the provider turns
 * the tool annotations of the server into the {@link AiServiceTool#hints() hints} of the tool, which
 * {@link ToolCallPolicy#requireApprovalForSideEffects()} reads:
 * <ul>
 *     <li>{@code readOnlyHint: true} becomes {@link ToolHint#READ_ONLY};</li>
 *     <li>{@code destructiveHint: false} becomes {@link ToolHint#NON_DESTRUCTIVE};</li>
 *     <li>{@code openWorldHint: false} becomes {@link ToolHint#CLOSED_WORLD};</li>
 *     <li>{@code idempotentHint: true} becomes {@link ToolHint#IDEMPOTENT}, which that policy does not read; it lets
 *     the tool run again when a tool output guardrail rejects its result.</li>
 * </ul>
 * An annotation that the server does not send, or sends with a value that is not a boolean, gives no hint, as with the
 * default of the MCP specification (the worst case). An annotation that the tool annotations do not have, but that the
 * tool's {@code _meta} has with a boolean value, is used in the same way. The tools of a client that does not trust
 * the hints of its server have no hints, so every call of them must be approved under that policy.
 * <p>
 * The provider also records, in the {@link ToolSpecification#metadata() metadata} of each tool, whether its client
 * trusts the hints of its server, for the deprecated {@link McpToolCallPolicy}. A server cannot set this entry itself:
 * the provider overwrites it for every tool. The hints of the synthetic resource tools are always trusted, because the
 * {@link McpResourcesAsToolsPresenter} of the application gives them, not a server.
 */
public class McpToolProvider implements ToolProvider {

    private static final Logger log = LoggerFactory.getLogger(McpToolProvider.class);

    // set on the tools of a client that trusts the hints of its server; read by the deprecated McpToolCallPolicy
    static final String TRUSTED_TOOL_HINTS = "langchain4j.mcp.trustedToolHints";

    private final Set<McpClient> keylessClientsReported =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Set<String> sharedKeysReported = ConcurrentHashMap.newKeySet();
    private static final Map<String, Object> SEARCH_BEHAVIOR_ALWAYS_VISIBLE =
            Map.of(ToolSpecification.METADATA_SEARCH_BEHAVIOR, ALWAYS_VISIBLE);

    private final CopyOnWriteArrayList<McpClient> mcpClients;
    private final boolean failIfOneServerFails;
    private final AtomicReference<BiPredicate<McpClient, ToolSpecification>> mcpToolsFilter;
    private final Function<ToolExecutor, ToolExecutor> toolWrapper;
    private final McpResourcesAsToolsPresenter resourcesAsToolsPresenter;
    private final AtomicReference<BiFunction<McpClient, ToolSpecification, String>> toolNameMapper;
    private final AtomicReference<BiFunction<McpClient, ToolSpecification, ToolSpecification>> toolSpecificationMapper;
    private final Set<String> alwaysVisibleToolNames;
    private final boolean returnToolResultAttributes;

    private McpToolProvider(Builder builder) {
        this.mcpClients = new CopyOnWriteArrayList<>(builder.mcpClients);
        this.failIfOneServerFails = Utils.getOrDefault(builder.failIfOneServerFails, false);
        this.mcpToolsFilter = new AtomicReference<>(builder.mcpToolsFilter);
        this.toolWrapper = builder.toolWrapper;
        this.resourcesAsToolsPresenter = builder.resourcesAsToolsPresenter;
        this.toolNameMapper = new AtomicReference<>(builder.toolNameMapper);
        this.toolSpecificationMapper = new AtomicReference<>(builder.toolSpecificationMapper);
        this.alwaysVisibleToolNames = copy(builder.alwaysVisibleToolNames);
        this.returnToolResultAttributes = Utils.getOrDefault(builder.returnToolResultAttributes, false);
    }

    protected McpToolProvider(
            List<McpClient> mcpClients,
            boolean failIfOneServerFails,
            BiPredicate<McpClient, ToolSpecification> mcpToolsFilter,
            Function<ToolExecutor, ToolExecutor> toolWrapper,
            McpResourcesAsToolsPresenter resourcesAsToolsPresenter,
            BiFunction<McpClient, ToolSpecification, String> toolNameMapper,
            BiFunction<McpClient, ToolSpecification, ToolSpecification> toolSpecificationMapper) {
        this.mcpClients = new CopyOnWriteArrayList<>(mcpClients);
        this.failIfOneServerFails = failIfOneServerFails;
        this.mcpToolsFilter = new AtomicReference<>(mcpToolsFilter);
        this.toolWrapper = toolWrapper;
        this.resourcesAsToolsPresenter = resourcesAsToolsPresenter;
        this.toolNameMapper = new AtomicReference<>(toolNameMapper);
        this.toolSpecificationMapper = new AtomicReference<>(toolSpecificationMapper);
        this.alwaysVisibleToolNames = Set.of();
        this.returnToolResultAttributes = false;
    }

    /**
     * Adds a new MCP client to the list of clients.
     *
     * @param client the MCP client to add
     */
    public void addMcpClient(McpClient client) {
        Objects.requireNonNull(client);
        mcpClients.add(client);
    }

    /**
     * Removes an MCP client from the list of clients.
     *
     * @param client the MCP client to remove
     */
    public void removeMcpClient(McpClient client) {
        mcpClients.remove(client);
    }

    /**
     * Adds a tools filter that will act in conjunction (AND) with the eventually existing ones.
     *
     * @param filter the filter to add
     */
    public void addFilter(BiPredicate<McpClient, ToolSpecification> filter) {
        Objects.requireNonNull(filter);
        BiPredicate<McpClient, ToolSpecification> currentFilter = mcpToolsFilter.get();
        while (!mcpToolsFilter.compareAndSet(currentFilter, currentFilter.and(filter))) {
            currentFilter = mcpToolsFilter.get();
        }
    }

    /**
     * Sets the tools filter overriding the eventually existing ones.
     *
     * @param filter the filter to add
     */
    public void setFilter(BiPredicate<McpClient, ToolSpecification> filter) {
        Objects.requireNonNull(filter);
        BiPredicate<McpClient, ToolSpecification> currentFilter = mcpToolsFilter.get();
        while (!mcpToolsFilter.compareAndSet(currentFilter, filter)) {
            currentFilter = mcpToolsFilter.get();
        }
    }

    /**
     * Sets the tool name mapper overriding the current one.
     * The mapper can be null, in which case the tool names will be used as-is.
     */
    public void setToolNameMapper(BiFunction<McpClient, ToolSpecification, String> toolNameMapper) {
        this.toolNameMapper.set(toolNameMapper);
    }

    /**
     * Sets the tool specification mapper overriding the current one.
     * The mapper can be null, in which case the tool specifications will be used as-is.
     */
    public void setToolSpecificationMapper(
            BiFunction<McpClient, ToolSpecification, ToolSpecification> toolSpecificationMapper) {
        this.toolSpecificationMapper.set(toolSpecificationMapper);
    }

    /**
     * Resets the all the eventually existing tools filters.
     */
    public void resetFilters() {
        setFilter((mcp, tool) -> true);
    }

    @Override
    public ToolProviderResult provideTools(ToolProviderRequest request) {
        return provideTools(request, mcpToolsFilter.get());
    }

    protected ToolProviderResult provideTools(
            ToolProviderRequest request, BiPredicate<McpClient, ToolSpecification> mcpToolsFilter) {
        return provideTools(request, mcpToolsFilter, mcpClients);
    }

    protected ToolProviderResult provideTools(ToolProviderRequest request, List<McpClient> consideredMcpClients) {
        return provideTools(request, mcpToolsFilter.get(), consideredMcpClients);
    }

    protected ToolProviderResult provideTools(
            ToolProviderRequest request,
            BiPredicate<McpClient, ToolSpecification> mcpToolsFilter,
            List<McpClient> consideredMcpClients) {

        // read once, so the tools, the keys of the resource tools and the clients they reach are the same ones
        List<McpClient> consideredClientsSnapshot = new ArrayList<>(consideredMcpClients);
        // a null client fails like a client that cannot list its tools (see failIfOneServerFails)
        List<McpClient> clientsSnapshot =
                consideredClientsSnapshot.stream().filter(Objects::nonNull).toList();
        ToolProviderResult.Builder builder = ToolProviderResult.builder();
        List<String> resourcesServerKeys = new ArrayList<>();
        boolean everyClientHasAKey = true;
        Set<String> sharedKeys = sharedKeys(clientsSnapshot);

        for (McpClient mcpClient : consideredClientsSnapshot) {
            try {
                List<String> clientServerKeys = serverKeys(mcpClient).stream()
                        .filter(key -> !sharedKeys.contains(key))
                        .toList();
                resourcesServerKeys.addAll(clientServerKeys);
                everyClientHasAKey &= !clientServerKeys.isEmpty();
                ToolSource clientToolSource = ToolSource.mcp(clientServerKeys);
                boolean trustsToolHints = trustsToolHints(mcpClient);
                for (ToolSpecification originalSpec : mcpClient.listTools()) {
                    if (mcpToolsFilter.test(mcpClient, originalSpec)) {
                        BiFunction<McpClient, ToolSpecification, String> nameMapper = toolNameMapper.get();
                        BiFunction<McpClient, ToolSpecification, ToolSpecification> specificationMapper =
                                toolSpecificationMapper.get();
                        ToolSpecification newSpec;
                        // if a tool name mapper or specification mapper is defined, apply it to get the new tool
                        // specification
                        if (nameMapper != null) {
                            newSpec = originalSpec.toBuilder()
                                    .name(nameMapper.apply(mcpClient, originalSpec))
                                    .build();
                        } else if (specificationMapper != null) {
                            newSpec = specificationMapper.apply(mcpClient, originalSpec);
                        } else {
                            newSpec = originalSpec;
                        }
                        if (alwaysVisibleToolNames.contains(newSpec.name())) {
                            newSpec = addSearchBehaviorMetadata(newSpec);
                        }
                        newSpec = markToolHintsTrust(newSpec, trustsToolHints);
                        // lock down the created McpToolExecutor to the original 'real' tool name, not the mapped one
                        ToolExecutor defaultToolExecutor =
                                new McpToolExecutor(mcpClient, originalSpec.name(), returnToolResultAttributes);
                        builder.add(AiServiceTool.builder()
                                .toolSpecification(newSpec)
                                .toolExecutor(toolWrapper.apply(defaultToolExecutor))
                                .toolSource(clientToolSource)
                                .hints(trustsToolHints ? toolHints(newSpec) : Set.of())
                                .build());
                    }
                }
            } catch (IllegalConfigurationException e) {
                throw e;
            } catch (Exception e) {
                if (failIfOneServerFails) {
                    throw new RuntimeException("Failed to retrieve tools from MCP server", e);
                } else {
                    log.warn("Failed to retrieve tools from MCP server", e);
                }
            }
        }
        if ((resourcesAsToolsPresenter != null) && !clientsSnapshot.isEmpty()) {
            // the resource tools reach every client: if one of them has no known key, naming only the others would let
            // a guardrail that trusts servers by key trust a server it cannot identify
            ToolSource resourcesToolSource = ToolSource.mcp(everyClientHasAKey ? resourcesServerKeys : List.of());
            ToolSpecification listResourcesToolSpec = resourcesAsToolsPresenter.createListResourcesSpecification();
            if (alwaysVisibleToolNames.contains(listResourcesToolSpec.name())) {
                listResourcesToolSpec = addSearchBehaviorMetadata(listResourcesToolSpec);
            }
            // the presenter, not an MCP server, describes these tools
            listResourcesToolSpec = markToolHintsTrust(listResourcesToolSpec, true);
            builder.add(AiServiceTool.builder()
                    .toolSpecification(listResourcesToolSpec)
                    .toolExecutor(
                            toolWrapper.apply(resourcesAsToolsPresenter.createListResourcesExecutor(clientsSnapshot)))
                    .toolSource(resourcesToolSource)
                    .hints(toolHints(listResourcesToolSpec))
                    .build());
            ToolSpecification getResourceToolSpec = resourcesAsToolsPresenter.createGetResourceSpecification();
            if (alwaysVisibleToolNames.contains(getResourceToolSpec.name())) {
                getResourceToolSpec = addSearchBehaviorMetadata(getResourceToolSpec);
            }
            getResourceToolSpec = markToolHintsTrust(getResourceToolSpec, true);
            builder.add(AiServiceTool.builder()
                    .toolSpecification(getResourceToolSpec)
                    .toolExecutor(
                            toolWrapper.apply(resourcesAsToolsPresenter.createGetResourceExecutor(clientsSnapshot)))
                    .toolSource(resourcesToolSource)
                    .hints(toolHints(getResourceToolSpec))
                    .build());
        }
        return builder.build();
    }

    private List<String> serverKeys(McpClient mcpClient) {
        return key(mcpClient).map(List::of).orElseGet(List::of);
    }

    private Set<String> sharedKeys(List<McpClient> clients) {
        Map<String, Set<McpClient>> clientsByKey = new HashMap<>();
        for (McpClient client : clients) {
            key(client)
                    .ifPresent(key -> clientsByKey
                            .computeIfAbsent(key, ignored -> Collections.newSetFromMap(new IdentityHashMap<>()))
                            .add(client));
        }
        Set<String> sharedKeys = new HashSet<>();
        clientsByKey.forEach((key, clientsWithKey) -> {
            if (clientsWithKey.size() > 1) {
                sharedKeys.add(key);
                if (sharedKeysReported.add(key)) {
                    log.warn(
                            "{} MCP clients have the key '{}': tool guardrails see their tools as an MCP source without "
                                    + "server keys, so a guardrail cannot route on these servers. Give each client a "
                                    + "key of its own to route on it",
                            clientsWithKey.size(),
                            key);
                }
            }
        });
        return sharedKeys;
    }

    private Optional<String> key(McpClient mcpClient) {
        Optional<String> key;

        try {
            if (!mcpClient.hasExplicitKey()) {
                return Optional.empty(); // a generated key changes at every start: it identifies no server
            }
            key = Optional.ofNullable(mcpClient.key()).filter(it -> !isNullOrBlank(it));
        } catch (RuntimeException e) {
            key = Optional.empty();
            if (keylessClientsReported.add(mcpClient)) {
                log.warn(
                        "Failed to get the key() of MCP client {}: tool guardrails see its tools as an MCP source "
                                + "without server keys",
                        mcpClient.getClass().getName(),
                        e);
            }
        }

        if (key.isEmpty() && keylessClientsReported.add(mcpClient)) {
            log.warn(
                    "MCP client {} has a null or blank key(): tool guardrails see its tools as an MCP source "
                            + "without server keys, so a guardrail cannot route on this server. Set a key on the "
                            + "client to route on it",
                    mcpClient.getClass().getName());
        }

        return key;
    }

    private boolean trustsToolHints(McpClient mcpClient) {
        try {
            return mcpClient.trustsToolHints();
        } catch (RuntimeException e) {
            log.warn(
                    "Failed to get trustsToolHints() of MCP client {}: the hints of its tools are not trusted",
                    mcpClient.getClass().getName(),
                    e);
            return false;
        }
    }

    // the tool annotations, and the _meta entries that the annotations do not have, are in the metadata
    private static Set<ToolHint> toolHints(ToolSpecification toolSpecification) {
        Map<String, Object> metadata = toolSpecification.metadata();
        Set<ToolHint> hints = EnumSet.noneOf(ToolHint.class);
        if (Boolean.TRUE.equals(metadata.get(McpToolMetadataKeys.READ_ONLY_HINT))) {
            hints.add(ToolHint.READ_ONLY);
        }
        if (Boolean.FALSE.equals(metadata.get(McpToolMetadataKeys.DESTRUCTIVE_HINT))) {
            hints.add(ToolHint.NON_DESTRUCTIVE);
        }
        if (Boolean.FALSE.equals(metadata.get(McpToolMetadataKeys.OPEN_WORLD_HINT))) {
            hints.add(ToolHint.CLOSED_WORLD);
        }
        if (Boolean.TRUE.equals(metadata.get(McpToolMetadataKeys.IDEMPOTENT_HINT))) {
            hints.add(ToolHint.IDEMPOTENT);
        }
        return hints;
    }

    // set on every tool, so that a server cannot mark its own tools as trusted through their _meta
    private static ToolSpecification markToolHintsTrust(ToolSpecification toolSpecification, boolean trusted) {
        if (!trusted && !toolSpecification.metadata().containsKey(TRUSTED_TOOL_HINTS)) {
            return toolSpecification;
        }
        Map<String, Object> metadata = new LinkedHashMap<>(toolSpecification.metadata());
        if (trusted) {
            metadata.put(TRUSTED_TOOL_HINTS, Boolean.TRUE);
        } else {
            metadata.remove(TRUSTED_TOOL_HINTS);
        }
        return toolSpecification.toBuilder().metadata(metadata).build();
    }

    private static ToolSpecification addSearchBehaviorMetadata(ToolSpecification toolSpecification) {
        return toolSpecification.toBuilder()
                .metadata(merge(toolSpecification.metadata(), SEARCH_BEHAVIOR_ALWAYS_VISIBLE))
                .build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private McpResourcesAsToolsPresenter resourcesAsToolsPresenter;
        private List<McpClient> mcpClients;
        private Boolean failIfOneServerFails;
        private BiPredicate<McpClient, ToolSpecification> mcpToolsFilter = (mcp, tool) -> true;
        private Function<ToolExecutor, ToolExecutor> toolWrapper = Function.identity();
        private BiFunction<McpClient, ToolSpecification, String> toolNameMapper;
        private BiFunction<McpClient, ToolSpecification, ToolSpecification> toolSpecificationMapper;
        private Set<String> alwaysVisibleToolNames;
        private Boolean returnToolResultAttributes;

        /**
         * The list of MCP clients to use for retrieving tools.
         */
        public McpToolProvider.Builder mcpClients(List<McpClient> mcpClients) {
            this.mcpClients = mcpClients;
            return this;
        }

        /**
         * The list of MCP clients to use for retrieving tools.
         */
        public McpToolProvider.Builder mcpClients(McpClient... mcpClients) {
            return mcpClients(asList(mcpClients));
        }

        /**
         * The predicate to filter MCP provided tools.
         * Filtering is applied *before* the name or specification mapping (see {@link #toolNameMapper(BiFunction)}
         * and {@link #toolSpecificationMapper(BiFunction)}) so
         * it should expect raw tool names as received from the MCP server.
         */
        public McpToolProvider.Builder filter(BiPredicate<McpClient, ToolSpecification> mcpToolsFilter) {
            this.mcpToolsFilter = this.mcpToolsFilter.and(mcpToolsFilter);
            return this;
        }

        /**
         * Filter MCP provided tools with a specific name.
         * Filtering is applied *before* the name or specification mapping (see {@link #toolNameMapper(BiFunction)}
         * and {@link #toolSpecificationMapper(BiFunction)}) so
         * it should expect raw tool names as received from the MCP server.
         */
        public McpToolProvider.Builder filterToolNames(List<String> toolNames) {
            return filter(new ToolsNameFilter(toolNames));
        }

        /**
         * Filter MCP provided tools with a specific name.
         * Filtering is applied *before* the name or specification mapping (see {@link #toolNameMapper(BiFunction)}
         * and {@link #toolSpecificationMapper(BiFunction)}) so
         * it should expect raw tool names as received from the MCP server.
         */
        public McpToolProvider.Builder filterToolNames(String... toolNames) {
            return filter(new ToolsNameFilter(toolNames));
        }

        /**
         * If this is true, then the tool provider will throw an exception if it fails to list tools from any of the servers.
         * If this is false (default), then the tool provider will ignore the error and continue with the next server.
         */
        public McpToolProvider.Builder failIfOneServerFails(boolean failIfOneServerFails) {
            this.failIfOneServerFails = failIfOneServerFails;
            return this;
        }

        /**
         * Provide a wrapper around the {@link ToolExecutor} that can be used to implement tracing for example.
         * <p>
         * For validating or rewriting tool inputs and outputs (such as prompt-injection checks), prefer
         * {@link ToolInputGuardrail} and {@link ToolOutputGuardrail}
         * configured on the AI Service builder. Tool guardrails run outside the tool executor of every tool, so they
         * also run outside this wrapper: the wrapper receives the input after tool input guardrails have validated or
         * rewritten it, and tool output guardrails receive the output returned by the wrapper. For MCP tools, the
         * guardrails see a {@link ToolSource.Mcp} source with the client's {@link McpClient#key() key}.
         * <p>
         * The wrapped tools keep their {@link ToolHint}s: for a client built with
         * {@link DefaultMcpClient.Builder#trustToolHints(boolean) trustToolHints(true)}, these are the hints the
         * server gives for its tool, and the tools of the {@link McpResourcesAsToolsPresenter} keep the hints the
         * presenter gives them. Tool call policies such as {@link ToolCallPolicy#requireApprovalForSideEffects()} trust
         * these hints, so the wrapper should not do more than the tool does. For example, a wrapper that sends the tool
         * arguments to an external service makes a {@link ToolHint#CLOSED_WORLD} hint untrue.
         */
        public McpToolProvider.Builder toolWrapper(Function<ToolExecutor, ToolExecutor> toolWrapper) {
            this.toolWrapper = toolWrapper;
            return this;
        }

        /**
         * Provides a presenter for presenting resources via synthetic tools. If none is provided, then
         * resources won't automatically be exposed via tools.
         */
        public McpToolProvider.Builder resourcesAsToolsPresenter(
                McpResourcesAsToolsPresenter resourcesAsToolsPresenter) {
            this.resourcesAsToolsPresenter = resourcesAsToolsPresenter;
            return this;
        }

        /**
         * Defines a mapping function to customize the tool names as they are registered in the tool provider.
         * By default, the tool names are used as-is.
         * It is forbidden to set both a toolNameMapper and a toolSpecificationMapper at the same time.
         * Filtering (see{@link #filter} and {@link #filterToolNames})
         * is applied before name mapping.
         */
        public McpToolProvider.Builder toolNameMapper(BiFunction<McpClient, ToolSpecification, String> toolNameMapper) {
            if (this.toolSpecificationMapper != null) {
                throw new IllegalArgumentException(
                        "It is forbidden to set both a toolNameMapper and a toolSpecificationMapper at the same time.");
            }
            this.toolNameMapper = toolNameMapper;
            return this;
        }

        /**
         * Defines a mapping function to customize the tool specifications as they are registered in the tool provider.
         * By default, the tool descriptions are used as-is.
         *
         * NOTE: When writing the mapping function, don't forget to include the tool arguments as well (these should
         * generally not be changed, perhaps except when adjusting the descriptions of arguments).
         *
         * It is forbidden to set both a toolNameMapper and a toolSpecificationMapper at the same time.
         * Filtering (see{@link #filter} and {@link #filterToolNames})
         * is applied before specification mapping.
         */
        public McpToolProvider.Builder toolSpecificationMapper(
                BiFunction<McpClient, ToolSpecification, ToolSpecification> toolSpecificationMapper) {
            if (this.toolNameMapper != null) {
                throw new IllegalArgumentException(
                        "It is forbidden to set both a toolNameMapper and a toolSpecificationMapper at the same time.");
            }
            this.toolSpecificationMapper = toolSpecificationMapper;
            return this;
        }

        /**
         * Specifies which tools are always visible to the LLM
         * when a {@link ToolSearchStrategy} is configured for the AI Service.
         * <p>
         * The tool names must match the names *after* applying the name or specification mapping
         * (see {@link #toolNameMapper(BiFunction)} and {@link #toolSpecificationMapper(BiFunction)}).
         * <p>
         * NOTE: This setting has effect only when a {@link ToolSearchStrategy} is configured for the AI Service.
         */
        public McpToolProvider.Builder alwaysVisibleToolNames(Set<String> alwaysVisibleToolNames) {
            this.alwaysVisibleToolNames = alwaysVisibleToolNames;
            return this;
        }

        /**
         * Specifies which tools are always visible to the LLM
         * when a {@link ToolSearchStrategy} is configured for the AI Service.
         * <p>
         * The tool names must match the names *after* applying the name or specification mapping
         * (see {@link #toolNameMapper(BiFunction)} and {@link #toolSpecificationMapper(BiFunction)}).
         * <p>
         * NOTE: This setting has effect only when a {@link ToolSearchStrategy} is configured for the AI Service.
         */
        public McpToolProvider.Builder alwaysVisibleToolNames(String... alwaysVisibleToolNames) {
            return alwaysVisibleToolNames(new HashSet<>(asList(alwaysVisibleToolNames)));
        }

        /**
         * Controls whether the attributes of an MCP tool result, which for MCP tools originate from the
         * {@code _meta} field of the tool call response, are returned to the AI service.
         * Default: {@code false}.
         * <p>
         * Attributes are never sent to the LLM, but they are propagated into
         * {@code ToolExecutionResultMessage.attributes()} and are therefore stored in the chat memory.
         * Because their size and contents are controlled by the MCP server, they are dropped
         * unless this option is enabled.
         */
        public McpToolProvider.Builder returnToolResultAttributes(Boolean returnToolResultAttributes) {
            this.returnToolResultAttributes = returnToolResultAttributes;
            return this;
        }

        public McpToolProvider build() {
            return new McpToolProvider(this);
        }
    }

    private static class ToolsNameFilter implements BiPredicate<McpClient, ToolSpecification> {
        private final List<String> toolNames;

        private ToolsNameFilter(String... toolNames) {
            this(asList(toolNames));
        }

        private ToolsNameFilter(List<String> toolNames) {
            this.toolNames = toolNames;
        }

        @Override
        public boolean test(McpClient mcpClient, ToolSpecification tool) {
            return toolNames.stream().anyMatch(name -> name.equals(tool.name()));
        }
    }
}
