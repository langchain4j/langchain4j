package dev.langchain4j.agentic.scope;

import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.beforeAgenticScopeDestroyed;
import static dev.langchain4j.agentic.scope.DefaultAgenticScope.ephemeralAgenticScope;

import dev.langchain4j.Internal;
import dev.langchain4j.agentic.observability.AgentListener;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * Singleton registry for managing AgenticScope instances.
 * Provides methods to register, retrieve, and manage AgenticScope objects.
 * Supports persistence through a pluggable store.
 */
@Internal
public class AgenticScopeRegistry {

    private final String agentId;
    private final AgenticScopeStore store;

    private final Map<AgenticScopeKey, DefaultAgenticScope> inMemoryAgenticScope = new ConcurrentHashMap<>();

    public AgenticScopeRegistry(String agentId) {
        this(agentId, null);
    }

    /**
     * @param agentId the name of the type of the root agent, which identifies its scopes in the store together with
     *        their memory ids
     * @param store the store where the scopes are persisted, or {@code null} to use the global store of
     *        {@link AgenticScopePersister}, if there is one
     */
    public AgenticScopeRegistry(String agentId, @Nullable AgenticScopeStore store) {
        this.agentId = agentId;
        this.store = store != null ? store : AgenticScopePersister.store;
    }

    private boolean hasStore() {
        return store != null;
    }

    /**
     * Saves the scope. When the store checks versions, see {@link AgenticScopeStore#checksVersion()}, the scope is
     * saved with the next version, expecting the store to still hold the version this instance was loaded from or
     * last saved as. When the store refuses the save, another instance saved this scope in the meantime, for example
     * by resuming the same call: this instance stops using the scope, which is dropped from memory without being
     * saved again, and the call fails with an {@link AgenticScopeConflictException}. When the save fails with an
     * exception, the scope keeps its version, so that the next save expects the copy still in the store.
     */
    public void update(DefaultAgenticScope agenticScope) {
        if (!hasStore()) {
            return;
        }
        AgenticScopeKey key = new AgenticScopeKey(agentId, agenticScope.memoryId());
        if (!store.checksVersion()) {
            store.save(key, agenticScope);
            return;
        }
        long expectedVersion = agenticScope.version();
        agenticScope.version(expectedVersion + 1);
        boolean saved = false;
        try {
            saved = store.save(key, agenticScope, expectedVersion);
        } finally {
            if (!saved) {
                agenticScope.version(expectedVersion);
            }
        }
        if (!saved) {
            agenticScope.markEvicted();
            inMemoryAgenticScope.remove(key, agenticScope);
            throw new AgenticScopeConflictException(key, expectedVersion);
        }
    }

    public DefaultAgenticScope get(Object memoryId) {
        AgenticScopeKey key = new AgenticScopeKey(agentId, memoryId);
        DefaultAgenticScope agenticScope = inMemoryAgenticScope.get(key);
        if (agenticScope == null && hasStore()) {
            agenticScope = store.load(key)
                    .map(loaded -> {
                        inMemoryAgenticScope.put(key, loaded);
                        return loaded;
                    })
                    .orElse(null);
        }
        return agenticScope;
    }

    /**
     * @return the scope with the given memory id when it is in memory, without loading it from the store
     */
    public DefaultAgenticScope getInMemory(Object memoryId) {
        return inMemoryAgenticScope.get(new AgenticScopeKey(agentId, memoryId));
    }

    public DefaultAgenticScope create(Object memoryId) {
        DefaultAgenticScope agenticScope = new DefaultAgenticScope(
                memoryId, hasStore() ? DefaultAgenticScope.Kind.PERSISTENT : DefaultAgenticScope.Kind.REGISTERED);
        register(agenticScope);
        return agenticScope;
    }

    public DefaultAgenticScope createEphemeralAgenticScope() {
        DefaultAgenticScope agenticScope = ephemeralAgenticScope();
        register(agenticScope);
        return agenticScope;
    }

    private void register(DefaultAgenticScope agenticScope) {
        inMemoryAgenticScope.put(new AgenticScopeKey(agentId, agenticScope.memoryId()), agenticScope);
        update(agenticScope);
    }

    public boolean evict(Object memoryId, AgentListener listener) {
        AgenticScopeKey key = new AgenticScopeKey(agentId, memoryId);
        DefaultAgenticScope agenticScope = inMemoryAgenticScope.remove(key);
        boolean removed = agenticScope != null;
        if (removed) {
            agenticScope.markEvicted();
            beforeAgenticScopeDestroyed(listener, agenticScope);
        }
        if (hasStore()) {
            return store.delete(key) || removed;
        }
        return removed;
    }

    public Set<AgenticScopeKey> getAllAgenticScopeKeysInMemory() {
        return inMemoryAgenticScope.keySet();
    }

    public void clearInMemory() {
        inMemoryAgenticScope.clear();
    }
}
