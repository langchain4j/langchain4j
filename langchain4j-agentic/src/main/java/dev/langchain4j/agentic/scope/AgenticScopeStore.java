package dev.langchain4j.agentic.scope;

import dev.langchain4j.agentic.planner.AgenticService;
import dev.langchain4j.agentic.supervisor.SupervisorAgentService;
import java.util.Optional;
import java.util.Set;

/**
 * Service Provider Interface for AgenticScope persistence.
 * Implementations must provide ways to store and retrieve AgenticScope instances.
 * <p>
 * A store can be set for all the agentic systems of an application, with
 * {@link AgenticScopePersister#setStore(AgenticScopeStore)} or through the Java Service Provider interface, or for a
 * single agentic system, on the builder of its root agent with
 * {@link AgenticService#agenticScopeStore(AgenticScopeStore)} or
 * {@link SupervisorAgentService#agenticScopeStore(AgenticScopeStore)}.
 * <p>
 * A store is called by all the invocations of the agentic systems using it, also by concurrent ones, and by the
 * asynchronous agents saving their results on the threads of their executor, also after the invocation has
 * returned. So it must be thread-safe, and must not depend on the context of the thread invoking the agentic system.
 * <p>
 * A scope is saved after each agent of the root agentic system completed, was skipped or suspended it, and when a call
 * of the root agent ends. Each time the store is given the whole scope, so an agentic system of many steps calls
 * {@link #save} as many times. An agentic system nested in the root one is one of its agents, so the scope is saved
 * when it completes, and not after its own agents.
 * <p>
 * A store that also implements {@link AgenticScopeCheckpointStore} keeps those copies instead of only the latest
 * one, which gives its scopes a history. Such a store is also given a copy after each agent of the nested agentic
 * systems, at any depth. The {@link InMemoryAgenticScopeStore} is one.
 */
public interface AgenticScopeStore {

    /**
     * Saves or updates a AgenticScope instance.
     * <p>
     * A store that cannot save the scope tells it by throwing an exception or by returning false. Both are a failure
     * of the save for the framework: it does not go on as if the scope was saved, and what was saving it fails, like
     * the call of the agentic system after one of its agents completed.
     *
     * @param agenticScope the AgenticScope to persist
     * @return true if the scope was saved, false if it was not
     */
    boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope);

    /**
     * Tells whether this store checks the version of the scopes it saves, with
     * {@link #save(AgenticScopeKey, DefaultAgenticScope, long)}, so that two instances of an application resuming the
     * same call do not both go on with it: the first one to save wins, and the call of the other one fails with an
     * {@link AgenticScopeConflictException}. False by default: the scopes are saved with
     * {@link #save(AgenticScopeKey, DefaultAgenticScope)}, the last save wins, and their saved copy has no version.
     *
     * @return true if this store implements {@link #save(AgenticScopeKey, DefaultAgenticScope, long)} with a version
     *         check
     */
    default boolean checksVersion() {
        return false;
    }

    /**
     * Saves or updates a AgenticScope instance only if the copy in the store still has the given version. Called
     * instead of {@link #save(AgenticScopeKey, DefaultAgenticScope)} when {@link #checksVersion()} is true.
     * <p>
     * The scope to save already carries its new version, {@link DefaultAgenticScope#version()}, which is
     * {@code expectedVersion + 1}. The store saves the scope, atomically, only when the copy it holds has
     * {@code expectedVersion}, or when it holds none and {@code expectedVersion} is 0, and returns false otherwise.
     * The default implementation does not check the version: it calls
     * {@link #save(AgenticScopeKey, DefaultAgenticScope)} and returns true.
     *
     * @param key the key of the AgenticScope
     * @param agenticScope the AgenticScope to persist
     * @param expectedVersion the version of the copy in the store that this scope was loaded from or last saved as,
     *        0 when it was never saved
     * @return true if the scope was saved, false if the copy in the store has another version
     */
    default boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope, long expectedVersion) {
        save(key, agenticScope);
        return true;
    }

    /**
     * Loads a AgenticScope by its ID.
     *
     * @param key the ID of the AgenticScope to load
     * @return an Optional containing the AgenticScope if found, empty otherwise
     */
    Optional<DefaultAgenticScope> load(AgenticScopeKey key);

    /**
     * Deletes a AgenticScope by its ID. An {@link AgenticScopeCheckpointStore} deletes its checkpoints with it.
     *
     * @param key the ID of the AgenticScope to delete
     * @return true if the AgenticScope was found and deleted
     */
    boolean delete(AgenticScopeKey key);

    /**
     * Gets all available AgenticScope .
     *
     * @return a Set of all AgenticScope keys in the persistence store
     */
    Set<AgenticScopeKey> getAllKeys();
}
