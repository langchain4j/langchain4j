package dev.langchain4j.agentic.planner;

import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.agent.ErrorContext;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.declarative.AgenticScopeStoreSupplier;
import dev.langchain4j.agentic.declarative.TypedKey;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpointStore;
import dev.langchain4j.agentic.scope.AgenticScopePersister;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import java.util.Collection;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/**
 * Fluent builder interface for configuring and assembling an agentic service
 * composed of one or more sub-agents orchestrated by a planner.
 *
 * @param <T> the self-referencing builder type (for fluent chaining)
 * @param <A> the type of the built agent proxy
 */
public interface AgenticService<T, A> {

    /**
     * Builds the agentic service, returning a proxy that can be invoked to
     * execute the configured workflow.
     *
     * @return the built agent proxy
     */
    A build();

    /**
     * Sets the sub-agents that participate in this agentic workflow.
     *
     * @param agents the sub-agents to orchestrate
     * @return this builder for fluent chaining
     */
    T subAgents(Object... agents);

    /**
     * Sets the sub-agents that participate in this agentic workflow.
     *
     * @param agents a collection of sub-agents to orchestrate
     * @return this builder for fluent chaining
     */
    T subAgents(Collection<?> agents);

    /**
     * Registers a callback invoked before each agent call, allowing inspection
     * or modification of the {@link AgenticScope} (e.g. to inject variables).
     *
     * @param beforeCall the callback to invoke before each call
     * @return this builder for fluent chaining
     */
    T beforeCall(Consumer<AgenticScope> beforeCall);

    /**
     * Sets the name of this agentic service. If not provided, the method name
     * of the agent interface is used. An untyped agentic system, built without an agent interface, is named after
     * its kind by default, like {@code Sequential}, and its name is also what identifies its scopes in an
     * {@link AgenticScopeStore}: see {@link #agenticScopeStore(AgenticScopeStore)}.
     *
     * @param name the name of the agentic service
     * @return this builder for fluent chaining
     */
    T name(String name);

    /**
     * Sets the description of this agentic service. The description should be
     * clear enough for a language model to understand the agent's purpose.
     *
     * @param description the description of the agentic service
     * @return this builder for fluent chaining
     */
    T description(String description);

    /**
     * Sets the key under which the final output of this workflow is stored
     * in the {@link AgenticScope}.
     *
     * @param outputKey the name of the output variable
     * @return this builder for fluent chaining
     */
    T outputKey(String outputKey);

    /**
     * Sets a strongly typed key for the output variable, enforcing type safety
     * when retrieving the result from the {@link AgenticScope}. Use this as an
     * alternative to {@link #outputKey(String)}.
     *
     * @param outputKey the class representing the typed output variable
     * @return this builder for fluent chaining
     */
    T outputKey(Class<? extends TypedKey<?>> outputKey);

    /**
     * Sets a custom function to extract the final output from the
     * {@link AgenticScope} at the end of the workflow. Use this when the
     * output requires transformation or aggregation beyond a simple key lookup.
     *
     * @param output a function that receives the scope and returns the output
     * @return this builder for fluent chaining
     */
    T output(Function<AgenticScope, Object> output);

    /**
     * Registers an error handler that is invoked when a sub-agent fails. The
     * handler receives an {@link ErrorContext} and returns an
     * {@link ErrorRecoveryResult} indicating whether to propagate the exception,
     * retry the failed agent, or return a fallback result.
     *
     * @param errorHandler the error handling function
     * @return this builder for fluent chaining
     */
    T errorHandler(Function<ErrorContext, ErrorRecoveryResult> errorHandler);

    /**
     * Enables or disables cross-agent compensation. When enabled and any agent
     * in the hierarchy fails, all previously successful tool invocations that
     * have a compensating action (a {@code @CompensateFor} method
     * or one set on the tool's {@code AiServiceTool}) are compensated in reverse
     * chronological order, making the workflow's side effects atomic.
     * Defaults to {@code false}.
     * <p>
     * It covers every agent that an invocation of this agentic system invokes, also through the agentic systems
     * nested in it, which do not need to enable it themselves. An agent or an agentic system that is also a subagent
     * of others is compensated only when it is invoked from one that enabled it, or when it enabled it itself.
     *
     * @param compensateOnError whether to enable cross-agent compensation
     * @return this builder for fluent chaining
     */
    T compensateOnError(boolean compensateOnError);

    /**
     * Sets the condition under which this agentic service runs when it is invoked as a subagent of another agentic
     * system. When the condition is false the service is skipped: none of its subagents is invoked and nothing is
     * written to the {@link AgenticScope}. The condition is ignored when this service is invoked directly. It can
     * be evaluated more than once, so it must be free of side effects.
     *
     * @param activationCondition the predicate deciding whether this agentic service runs
     * @return this builder for fluent chaining
     */
    T activationCondition(Predicate<AgenticScope> activationCondition);

    /**
     * Sets the condition under which this agentic service runs when it is invoked as a subagent of another agentic
     * system. When the condition is false the service is skipped: none of its subagents is invoked and nothing is
     * written to the {@link AgenticScope}. The condition is ignored when this service is invoked directly. It can
     * be evaluated more than once, so it must be free of side effects.
     *
     * @param description a human-readable description of the condition, used in logs, listeners and reports
     * @param activationCondition the predicate deciding whether this agentic service runs
     * @return this builder for fluent chaining
     */
    T activationCondition(String description, Predicate<AgenticScope> activationCondition);

    /**
     * Registers an {@link AgentListener} to observe agent invocations, tool
     * executions, and lifecycle events within this agentic service.
     *
     * @param listeners the listener to register
     * @return this builder for fluent chaining
     */
    T listener(AgentListener listeners);

    /**
     * Sets the store where the {@link AgenticScope}s of this agentic system are persisted, in place of the one set
     * globally through {@link AgenticScopePersister}. When it is not set, or set to {@code null}, the global
     * store is used, if there is one. Only the scopes of the invocations with a memory ID, like the one of a
     * {@code @MemoryId} parameter of the agent method, or of the {@link UntypedAgent#MEMORY_ID_KEY} entry of the
     * input of an untyped system, are kept in the store: the scope of a stateless invocation is discarded when the
     * invocation ends.
     * <p>
     * The scopes of an agentic system are identified in the store by the type of its agent interface, together with
     * their memory ids. An untyped system has no interface of its own, so it is identified by its
     * {@link #name(String) name}: it must be given one before it is invoked with a memory ID and a store, a call
     * that is otherwise refused, and two untyped systems with the same name share their scopes.
     * <p>
     * The store is used when this agentic system is invoked directly. When it runs as a subagent of another agentic
     * system it works on the scope of that system, persisted in the store of the root one, and the store set here
     * is not used.
     * <p>
     * The scope is saved after each agent of the system, so the store is called once for each of them, with the whole
     * scope. A store that keeps those copies, which is an {@link AgenticScopeCheckpointStore} like the
     * {@link InMemoryAgenticScopeStore}, gives the scopes a history: {@link AgenticScope#history()} lists it, and a
     * scope can be rolled back to one of its checkpoints or forked from one. Such a store is also called once for each
     * agent of the agentic systems nested in this one, at any depth, and its scopes also record the chat memories of
     * the agents, so that these follow a rollback or a fork.
     * <p>
     * In the declarative API it is the store returned by a method annotated with {@link AgenticScopeStoreSupplier}.
     *
     * @param agenticScopeStore the store of the scopes of this agentic system
     * @return this builder for fluent chaining
     */
    T agenticScopeStore(@Nullable AgenticScopeStore agenticScopeStore);
}
