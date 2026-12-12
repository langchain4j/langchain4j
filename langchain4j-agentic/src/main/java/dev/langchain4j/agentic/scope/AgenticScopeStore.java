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
 */
public interface AgenticScopeStore {

    /**
     * Saves or updates a AgenticScope instance.
     *
     * @param agenticScope the AgenticScope to persist
     * @return true if the operation was successful
     */
    boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope);

    /**
     * Loads a AgenticScope by its ID.
     *
     * @param key the ID of the AgenticScope to load
     * @return an Optional containing the AgenticScope if found, empty otherwise
     */
    Optional<DefaultAgenticScope> load(AgenticScopeKey key);

    /**
     * Deletes a AgenticScope by its ID.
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
