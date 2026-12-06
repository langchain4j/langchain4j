package dev.langchain4j.agentic.scope;

import dev.langchain4j.agentic.planner.AgenticService;
import dev.langchain4j.agentic.supervisor.SupervisorAgentService;
import java.util.ServiceLoader;

public enum AgenticScopePersister {

    INSTANCE;

    static AgenticScopeStore store;

    AgenticScopePersister() {
        setStore(loadStore());
    }

    private static AgenticScopeStore loadStore() {
        ServiceLoader<AgenticScopeStore> loader =
                ServiceLoader.load(AgenticScopeStore.class);

        for (AgenticScopeStore provider : loader) {
            return provider; // Return the first provider found
        }
        return null; // No provider found
    }

    /**
     * Explicitly set a persistence provider. It is used by every agentic system that has no store of its own, set
     * with {@link AgenticService#agenticScopeStore(AgenticScopeStore)} or
     * {@link SupervisorAgentService#agenticScopeStore(AgenticScopeStore)}.
     */
    public static void setStore(AgenticScopeStore store) {
        AgenticScopePersister.store = store;
    }
}
