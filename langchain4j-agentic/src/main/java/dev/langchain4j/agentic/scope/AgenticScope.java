package dev.langchain4j.agentic.scope;

import dev.langchain4j.agentic.declarative.TypedKey;
import dev.langchain4j.agentic.internal.DeferredResponse;
import dev.langchain4j.invocation.LangChain4jManaged;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The AgenticScope class represents a common environment where agents belonging to the same
 * agentic system can share their state.
 * It maintains the state of the computation, tracks agent invocations, and provides
 * methods to allow agents to interact with the shared state.
 * <p>
 * Agents can register their calls, and the context of interactions is stored for later retrieval.
 * The class also provides methods to read and write state, manage agent invocations, and retrieve
 * the context as a conversation.
 */
public interface AgenticScope extends LangChain4jManaged {

    /**
     * Returns the unique memory identifier for this scope. This ID is used to associate the scope
     * with a specific conversation or session, and to look up persisted scopes from a store.
     *
     * @return the memory identifier
     */
    Object memoryId();

    /**
     * Writes a value into the shared state under the given key.
     * If the value is {@code null}, the key is removed from the state.
     *
     * @param key   the state key
     * @param value the value to store, or {@code null} to remove the key
     */
    void writeState(String key, Object value);

    /**
     * Writes a value into the shared state using a strongly typed key.
     * The key's name is derived from the {@link TypedKey} class.
     *
     * @param key   the typed key class
     * @param value the value to store
     * @param <T>   the type of the value
     */
    <T> void writeState(Class<? extends TypedKey<T>> key, T value);

    /**
     * Writes a value into the shared state under the given key only if the key is not already
     * considered present by {@link #hasState(String)}. A key is considered absent when it has
     * no mapping, or its value is a blank string — so this method <em>will</em> overwrite a
     * previously stored blank string.
     * <p>
     * If {@code value} is {@code null} the call is a no-op (unlike {@link #writeState(String, Object)},
     * which removes the key on {@code null}).
     *
     * @param key   the state key
     * @param value the value to store, or {@code null} for no-op
     */
    void writeStateIfAbsent(String key, Object value);

    /**
     * Writes a value into the shared state using a strongly typed key only if the key is not
     * already considered present by {@link #hasState(Class)}. See
     * {@link #writeStateIfAbsent(String, Object)} for the full absence/blank-string semantics.
     *
     * @param key   the typed key class
     * @param value the value to store, or {@code null} for no-op
     * @param <T>   the type of the value
     */
    <T> void writeStateIfAbsent(Class<? extends TypedKey<T>> key, T value);

    /**
     * Writes multiple key-value pairs into the shared state at once.
     *
     * @param newState a map of key-value pairs to store
     */
    void writeStates(Map<String, Object> newState);

    /**
     * Checks whether the shared state contains a non-blank value for the given key.
     *
     * @param key the state key
     * @return {@code true} if the key exists and its value is non-null (and non-blank for strings)
     */
    boolean hasState(String key);

    /**
     * Checks whether the shared state contains a non-blank value for the given typed key.
     *
     * @param key the typed key class
     * @return {@code true} if the key exists and its value is non-null (and non-blank for strings)
     */
    boolean hasState(Class<? extends TypedKey<?>> key);

    /**
     * Reads the value associated with the given key from the shared state.
     * If the value is a {@link dev.langchain4j.agentic.internal.DelayedResponse}, this method
     * blocks until the response is available, unless the response is one that suspends the agentic system until
     * somebody completes it, like the question of a human-in-the-loop step that is not answered yet: this method
     * then throws an {@link AgenticSystemSuspendedException} instead of blocking.
     *
     * @param key the state key
     * @return the value, or {@code null} if the key is not present
     * @throws AgenticSystemSuspendedException if the value is a response, like the question of a human-in-the-loop
     *         step, that is still to be completed
     */
    Object readState(String key);

    /**
     * Reads the value associated with the given key from the shared state,
     * returning a default value if the key is not present.
     * If the value is a {@link dev.langchain4j.agentic.internal.DelayedResponse}, this method
     * blocks until the response is available, unless the response is one that suspends the agentic system until
     * somebody completes it, like the question of a human-in-the-loop step that is not answered yet: this method
     * then throws an {@link AgenticSystemSuspendedException} instead of blocking.
     *
     * @param key          the state key
     * @param defaultValue the value to return if the key is not present
     * @param <T>          the type of the value
     * @return the value, or {@code defaultValue} if the key is not present
     * @throws AgenticSystemSuspendedException if the value is a response, like the question of a human-in-the-loop
     *         step, that is still to be completed
     */
    <T> T readState(String key, T defaultValue);

    /**
     * Reads the value associated with the given typed key from the shared state.
     * The key's name and default value are derived from the {@link TypedKey} class.
     * If the value is a {@link dev.langchain4j.agentic.internal.DelayedResponse}, this method
     * blocks until the response is available, unless the response is one that suspends the agentic system until
     * somebody completes it, like the question of a human-in-the-loop step that is not answered yet: this method
     * then throws an {@link AgenticSystemSuspendedException} instead of blocking.
     *
     * @param key the typed key class
     * @param <T> the type of the value
     * @return the value, or the key's default value if not present
     * @throws AgenticSystemSuspendedException if the value is a response, like the question of a human-in-the-loop
     *         step, that is still to be completed
     */
    <T> T readState(Class<? extends TypedKey<T>> key);

    /**
     * Returns a live view of the entire shared state map.
     * Modifications to this map are reflected in the scope's state. To keep for the next call of a planner, like the
     * blackboard, a value that its agents computed, write it again with {@link #writeState(String, Object)}: putting
     * the same object in this map changes nothing.
     *
     * @return the mutable state map
     */
    Map<String, Object> state();

    /**
     * Returns the conversation context as a human-readable string, optionally filtered
     * by agent names. Each entry shows the user message and the agent's response.
     *
     * @param agentNames the names of the agents to include; if empty, all agents are included
     * @return the conversation context as a formatted string
     */
    String contextAsConversation(String... agentNames);

    /**
     * Returns the conversation context as a human-readable string, optionally filtered
     * by agent instances. Each entry shows the user message and the agent's response.
     *
     * @param agents the agent instances to include; if empty, all agents are included
     * @return the conversation context as a formatted string
     */
    String contextAsConversation(Object... agents);

    /**
     * Returns all agent invocations recorded in this scope, in execution order.
     *
     * @return an unmodifiable list of all agent invocations
     */
    List<AgentInvocation> agentInvocations();

    /**
     * Returns all agent invocations for the agent with the given name.
     *
     * @param agentName the name of the agent
     * @return a list of invocations matching the agent name
     */
    List<AgentInvocation> agentInvocations(String agentName);

    /**
     * Returns all agent invocations for agents of the given type.
     *
     * @param agentType the class of the agent
     * @return a list of invocations matching the agent type
     */
    List<AgentInvocation> agentInvocations(Class<?> agentType);

    /**
     * Completes a {@link DeferredResponse} stored in this scope's state.
     * This is typically called by an external system (e.g., a REST endpoint) to provide
     * a human's response after a process restart or when using a polling/event-driven model.
     * <p>
     * A scope kept in an {@link AgenticScopeStore} is saved with the value before this method returns, so an answer
     * is not lost when the application stops before the agentic system is invoked again. When the store fails, its
     * exception is thrown, and the response is completed in this instance of the scope anyway: calling this method
     * again then returns {@code false}, and the answer is saved with the next save of the scope. Since it can write
     * to the store, this method can block the calling thread.
     *
     * @param responseId the unique identifier of the pending response
     * @param value the value to complete the response with, or {@code null} to complete it with no value,
     *              which removes the key from the state as {@link #writeState(String, Object)} does
     * @return {@code true} if a matching pending response was found and completed
     * @throws IllegalStateException if several responses with that id are pending, under different keys: the id
     *         does not tell which of them the value is for, so none is completed
     */
    default boolean completePendingResponse(String responseId, Object value) {
        return false;
    }

    /**
     * Completes the single {@link DeferredResponse} stored in this scope's state.
     * This is a convenience overload of {@link #completePendingResponse(String, Object)} for the
     * common case where exactly one pending response is expected.
     *
     * @param value the value to complete the response with
     * @return {@code true} if the pending response was found and completed
     * @throws IllegalStateException if there is not exactly one pending response
     */
    default boolean completePendingResponse(Object value) {
        Set<String> ids = pendingResponseIds();
        if (ids.size() != 1) {
            throw new IllegalStateException(
                    "Expected exactly 1 pending response, but found " + ids.size() + ": " + ids);
        }
        return completePendingResponse(ids.iterator().next(), value);
    }

    /**
     * Returns the identifiers of all {@link DeferredResponse} instances stored in this scope's state
     * that have not yet been completed.
     *
     * @return a set of pending response identifiers
     */
    default Set<String> pendingResponseIds() {
        return Set.of();
    }

    /**
     * Returns the checkpoints that led to what this scope holds now, newest first: where to look for one to
     * {@link #rollback(long) roll back} to or to {@link #fork(long, Object) fork}. The first one matching a condition
     * is the last time that it happened.
     * <p>
     * It leaves out, of the whole {@link #history()} of this scope:
     * <ul>
     * <li>the steps discarded by a rollback: the checkpoints saved after the one that the scope was rolled back to, up
     * to the {@link AgenticScopeCheckpoint.Event#ROLLED_BACK} one that records it, which is listed. They are listed
     * again when that rollback is undone, by rolling back to one of them;</li>
     * <li>the checkpoints that a rollback refuses, because the tools of the agents whose results they hold were
     * compensated.</li>
     * </ul>
     *
     * @return the checkpoints of this scope that its store still holds, without the ones above, newest first, or an
     *         empty list when the scope has no history or was evicted
     */
    default List<AgenticScopeCheckpoint> checkpoints() {
        return List.of();
    }

    /**
     * Returns the history of this scope, which is what happened to it in the order it did: the copies of it that its
     * store kept, one for each time it was saved. That is after each agent of its agentic system completed, was
     * skipped or suspended the system, when a call of its root agent ended, and whenever one was asked for with
     * {@link #checkpoint(String)}. The steps discarded by a rollback are in it too, before the
     * {@link AgenticScopeCheckpoint.Event#ROLLED_BACK} checkpoint that records it. {@link #checkpoints()} lists only
     * the ones that led to what the scope holds now.
     * <p>
     * A scope has a history when it has a memory id and the store of its agentic system keeps checkpoints, as an
     * {@link AgenticScopeCheckpointStore} does, for instance the {@link InMemoryAgenticScopeStore}.
     *
     * @return all the checkpoints of this scope that its store still holds, oldest first, or an empty list when the
     *         scope has no history or was evicted
     */
    default List<AgenticScopeCheckpoint> history() {
        return List.of();
    }

    /**
     * Saves this scope now and keeps the saved copy as a checkpoint with the given name, in addition to the ones
     * that the framework saves on its own. It can be called between two calls of the root agent, for instance to
     * save a value just written with {@link #writeState(String, Object)}, or by an agent while it runs: a scope
     * rolled back to a checkpoint asked for by a running agent runs that agent again.
     *
     * @param name the name of the checkpoint, which does not have to be unique: the checkpoints of a scope are told
     *        apart by their {@link AgenticScopeCheckpoint#id() id}
     * @return the checkpoint that was saved
     * @throws IllegalArgumentException if the name is {@code null} or blank
     * @throws IllegalStateException if this scope has no history, see {@link #history()}, or was evicted
     * @throws UnsupportedOperationException if this implementation of {@code AgenticScope} has no checkpoints at all,
     *         which is what this default method throws
     */
    default AgenticScopeCheckpoint checkpoint(String name) {
        throw new UnsupportedOperationException(getClass().getName() + " does not support checkpoints");
    }

    /**
     * Puts this scope back to one of its {@link #checkpoints() checkpoints}: its state, its agent invocations and
     * its context become the ones of that checkpoint, and the chat memories of its agents the ones they had then.
     * The next call of the root agent with the memory id of this scope goes on from there, as a call resuming on a
     * scope saved at that point does after a restart: the agents that had completed by then are not invoked again,
     * and the others are. A value written to the scope between the rollback and that call is the one they read,
     * unless it is under the name of an argument of the root agent, which the call overwrites with its own argument:
     * {@link #resume(Class)} goes on from there too, and leaves that value as it is.
     * After a rollback to a checkpoint that is not in the middle of a call, like the
     * {@link AgenticScopeCheckpoint.Event#CALL_ENDED} one of a previous call, there is nothing to resume, so the
     * next call is a new one: this is how the last answer of a conversation is asked again.
     * <p>
     * The checkpoints saved after the one rolled back to are kept, and the rollback is itself recorded as a
     * {@link AgenticScopeCheckpoint.Event#ROLLED_BACK} checkpoint, so that it can be undone by rolling back to the
     * checkpoint before it in the {@link #history()}.
     * <p>
     * A rollback does not undo what the agents did outside the scope and their chat memories, like the effects of
     * their tools, and does not run the compensating actions of those tools. It does not rewind either a chat
     * memory that is not bound to this scope, like the single chat memory of a typed agent whose method has no
     * {@code @MemoryId} parameter, which is shared by all the scopes.
     * <p>
     * The checkpoints of a call that failed are kept like the others, and a rollback to one of them goes on with
     * that call from there. When the compensating actions of the tools of that call were run, what the agents that
     * had completed did through those tools was undone, while the checkpoint still holds their results and they would
     * not be invoked again: so the checkpoints of that call saved after the first of those tools was executed are
     * refused. The same goes for a call that ended with a result after a tool that failed made it compensate the
     * others. {@link AgenticScopeCheckpoint#compensatedSince()} of the checkpoint that ended the call,
     * {@link AgenticScopeCheckpoint.Event#CALL_FAILED} or {@link AgenticScopeCheckpoint.Event#CALL_ENDED}, is the last
     * that can be rolled back to for those agents to run again. The checkpoints of a call that was suspended after it
     * compensated its tools are not refused.
     * <p>
     * The rolled back scope is saved before the chat memories are written back. When its store fails to save it, or
     * refuses it, the failure is thrown and nothing has changed: neither this scope, nor its copy in the store, nor
     * a chat memory. When a chat memory cannot be written afterwards, its failure is thrown with this scope already
     * rolled back and saved: rolling back to the same checkpoint again writes the chat memories again.
     * <p>
     * It waits for the asynchronous agents of the last call that are still running, and cannot be asked for while a
     * call of the root agent is running on this scope, so not by an agent of that call either, nor by an asynchronous
     * agent that is still running after it, which the rollback would wait for. An agent must not roll back the scope
     * it works on: one that asks for it on the thread it runs on is refused, while what it runs on another thread,
     * like a tool executed concurrently by an executor, is not recognized as its own and waits for it forever. A
     * rollback and a
     * call of the root agent that starts at the same time are not excluded from each other, as an eviction and a
     * call are not: the caller has to start the next call once the rollback has returned. It does not wait for a
     * {@code TokenStream} that the last call returned and that is still open, whose agent adds its answer to the
     * restored chat memory when it completes: consume it first.
     *
     * @param checkpointId the {@link AgenticScopeCheckpoint#id() id} of the checkpoint to roll back to
     * @throws IllegalArgumentException if the store of this scope holds no checkpoint with that id, or if it was
     *         saved by a call that compensated its tools, after the first of them
     * @throws IllegalStateException if this scope has no history, see {@link #history()}, was evicted, or has a
     *         call of its root agent running, or if one of its asynchronous agents still running asks for it on the
     *         thread it runs on
     * @throws UnsupportedOperationException if this implementation of {@code AgenticScope} has no checkpoints at all,
     *         which is what this default method throws
     */
    default void rollback(long checkpointId) {
        throw new UnsupportedOperationException(getClass().getName() + " does not support checkpoints");
    }

    /**
     * Creates another scope of the same agentic system from one of the {@link #checkpoints() checkpoints} of this
     * one, under the given memory id. The new scope has the state, the agent invocations and the context of that
     * checkpoint, and the chat memories that the agents had then, under its own memory id. This scope is left as it
     * is, and can even have a call of the root agent running.
     * <p>
     * A call of the root agent with the new memory id goes on from the checkpoint, as described for
     * {@link #rollback(long)}, and so does the new scope when it is {@link #resume(Class) resumed}, independently
     * from this scope: the two can then be given different inputs and their results compared. The new scope has its
     * own history, which starts with a {@link AgenticScopeCheckpoint.Event#FORKED} checkpoint. A checkpoint that a
     * rollback refuses, because the tools of the agents whose results it holds were compensated, is refused here too,
     * also while the call that compensated them is still running.
     * <p>
     * What the agents hold outside the scope and their chat memories is not copied: the new scope shares with this
     * one a task waited for on a remote agent, and the chat memory of a typed agent whose method has no
     * {@code @MemoryId} parameter.
     * <p>
     * A fork that fails does not exist. It is saved before its chat memories are written, so one that its store
     * cannot save leaves no chat memory under the new memory id, and one whose chat memories cannot all be written
     * is taken out of the store again, with the chat memories already written for it cleared as far as they can
     * still be reached, before the failure is thrown. Until this method returns, whoever uses the new memory id can find
     * the scope without its chat memories.
     *
     * @param checkpointId the {@link AgenticScopeCheckpoint#id() id} of the checkpoint to fork
     * @param newMemoryId the memory id of the new scope. The chat memory stores of the agents should have no messages
     *        under it, like the ones left there by a scope that was evicted: they are replaced or deleted
     * @return the new scope
     * @throws IllegalArgumentException if the store of this scope holds no checkpoint with that id, it was saved by
     *         a call that compensated its tools, after the first of them, the new memory id is
     *         {@code null}, or the agentic system already has a scope with it
     * @throws IllegalStateException if this scope has no history, see {@link #history()}, or was evicted
     * @throws UnsupportedOperationException if this implementation of {@code AgenticScope} has no checkpoints at all,
     *         which is what this default method throws
     */
    default AgenticScope fork(long checkpointId, Object newMemoryId) {
        throw new UnsupportedOperationException(getClass().getName() + " does not support checkpoints");
    }

    /**
     * Resumes the call of the root agent that is in progress on this scope, from what the scope holds: the agentic
     * system does what the next call of its root agent with the memory id of this scope would do, except for its
     * inputs. A call writes its arguments to the scope, over what the scope holds under their names. Here nothing is
     * written, and the agents read what the scope holds: a value written to the scope beforehand is the one they
     * read, also under the name of an argument of the root agent.
     * <p>
     * The call goes on from where the scope is. This is the case of a scope that was {@link #rollback(long) rolled
     * back} to a checkpoint taken in the middle of a call or {@link #fork(long, Object) forked} from one, of one
     * loaded from its store after its call was interrupted, and of one that was suspended and whose pending response
     * was completed. A scope that is still waiting for a response suspends again.
     * <p>
     * A scope with no call in progress has nothing to go on from, and is refused: one whose last call ended, with a
     * result or with a failure, and one rolled back to where no call had started, like a
     * {@link AgenticScopeCheckpoint.Event#CALL_ENDED} checkpoint. Another call is started by calling the root agent,
     * and never by resuming, so that whoever resumes the scopes of an agentic system, like a job recovering the calls
     * interrupted by a crash, does not run again the ones that completed: {@link #hasCallInProgress()} tells them
     * apart.
     * <p>
     * Everything else is as for a call. The function given to {@code beforeCall} for the root agent runs, so a key
     * that it writes whatever the scope holds cannot be edited in this way. The listeners of the root agent are
     * given, as its inputs, what the scope holds under the names of its arguments, and for an untyped agentic
     * system, whose arguments are not told from the rest, the state of the scope. An agent that needs a value that
     * the scope does not hold fails, or is skipped if it is optional, as when the caller gives no value for it.
     * The system runs directly, and not through the object that the root agent is called on, so what intercepts the
     * calls of that object, like a proxy that checks permissions, does not see it.
     * <p>
     * The {@code InvocationParameters} of a call stay with the scope that the call was made on, in memory, and are
     * not saved with it. So a scope resumed in the JVM where its agentic system was called gives its agents the ones
     * of its last call that had some, also after a rollback, while a fork, and a scope loaded from its store, have
     * none, and their agents are given empty ones. A scope is given the ones to resume with by
     * {@link #writeExecutionContext(Class, Object) writeExecutionContext(InvocationParameters.class, parameters)}.
     * <p>
     * It cannot be asked for while a call of the root agent is running on this scope, so not by an agent, a tool or
     * a listener of that call either. As a call does, it first waits for the asynchronous agents of the last call that
     * are still running, so one of them cannot ask for it: on the thread it runs on it is refused, while what it runs
     * on another thread, like a tool executed concurrently by an executor, is not recognized as its own and waits for
     * it forever. Of the resumes that start at the same time only the first one runs, and the others are refused as
     * when a call is running. A resume and a call of the root agent that start at the same time are not excluded
     * from each other: the caller has to start one once the other has returned. It does not wait for a
     * {@code TokenStream} that the last call returned and that is still open: consume it first.
     *
     * @param resultType the type of the result: the one that the agentic method of the root agent returns, or a
     *        supertype of it, like {@code Object.class}. For a method returning a {@link ResultWithAgenticScope} it
     *        is the type of the result held there, and for a primitive either that type or its wrapper. It is
     *        checked before anything runs, unless the agentic system declares no type for its result, as an untyped
     *        one, or declares {@code Object}: the result is then cast once the system has run
     * @return the result of the agentic system: what its agentic method returns, without the scope when that method
     *         returns its result together with it, and {@code null} when it returns nothing
     * @throws IllegalArgumentException if the type is {@code null}, or is not one that the agentic method returns
     * @throws IllegalStateException if this scope has no call in progress, was evicted, is the one of a call made
     *         without a memory id, belongs to no agentic system, like one read from its JSON by hand, or has a call of
     *         its root agent running, or if one of its asynchronous agents still running asks for it on the thread it
     *         runs on
     * @throws AgenticSystemSuspendedException if the agentic system suspends, whatever its agentic method returns
     * @throws ClassCastException if the type could not be checked before the agentic system ran, and its result is
     *         not of that type
     * @throws UnsupportedOperationException if this implementation of {@code AgenticScope} cannot be resumed, which
     *         is what this default method throws
     */
    default <T> T resume(Class<T> resultType) {
        throw new UnsupportedOperationException(getClass().getName() + " does not support being resumed");
    }

    /**
     * Tells whether a call of the root agent is in progress on this scope: one that started and did not end. It is
     * what {@link #resume(Class)} goes on with, and what a call of the root agent with the memory id of this scope
     * resumes instead of starting a new one.
     * <p>
     * A call is in progress from when it starts, before its first agent, which is also when it is saved with its
     * inputs. So one is in progress on the scope of a call that was interrupted, like one loaded from its store after
     * a crash, on a suspended scope, whether its pending response was completed or not, and on a scope
     * {@link #rollback(long) rolled back} to a checkpoint taken in the middle of a call or
     * {@link #fork(long, Object) forked} from one. It is also while the call is still running, when resuming is
     * refused. None is in progress once a call ended, with a result or with a failure, nor on a scope that was just
     * created or was rolled back to where no call had started.
     *
     * @return whether a call of the root agent is in progress on this scope. Always {@code false} for a scope that
     *         belongs to no agentic system or was evicted, and for an implementation of {@code AgenticScope} that
     *         cannot be resumed, which is what this default method returns
     */
    default boolean hasCallInProgress() {
        return false;
    }

    /**
     * Stores non-serializable execution context in this scope, keyed by name.
     * <p>
     * This allows custom {@link dev.langchain4j.agentic.planner.Planner} implementations to store
     * runtime objects that are needed during execution but should not be persisted.
     * The execution context is stored in a {@code transient} map and will not be serialized.
     * <p>
     * This is distinct from {@link #writeState(String, Object)}, which is for serializable
     * agent interaction data that forms part of the conversation state.
     *
     * @param key     the key to use for this context (must not be {@code null})
     * @param context the execution context instance to store (must not be {@code null})
     * @throws IllegalArgumentException if {@code key} or {@code context} is {@code null}
     */
    void writeExecutionContext(String key, Object context);

    /**
     * Stores non-serializable execution context in this scope, using the class name as the key.
     * <p>
     * This is a convenience method that delegates to {@link #writeExecutionContext(String, Object)}
     * using the fully qualified class name as the key.
     *
     * @param type    the class type to use as the key for this context
     * @param context the execution context instance to store
     * @throws IllegalArgumentException if {@code context} is {@code null}
     */
    default void writeExecutionContext(Class<?> type, Object context) {
        writeExecutionContext(type.getName(), context);
    }

    /**
     * Retrieves non-serializable execution context from this scope by key.
     * <p>
     * Returns execution context previously stored via {@link #writeExecutionContext(String, Object)}.
     *
     * @param key the key used to store the execution context
     * @return the execution context instance previously stored for this key, or {@code null} if none exists
     */
    Object executionContext(String key);

    /**
     * Retrieves non-serializable execution context from this scope by key with type-safe casting.
     * <p>
     * Returns execution context previously stored via {@link #writeExecutionContext(String, Object)}.
     *
     * @param key  the key used to store the execution context
     * @param type the expected type of the execution context (for type-safe casting)
     * @param <T>  the type of the execution context
     * @return the execution context instance previously stored for this key, or {@code null} if none exists
     * @throws ClassCastException if the stored context cannot be cast to the expected type
     */
    <T> T executionContextAs(String key, Class<T> type);

    /**
     * Retrieves non-serializable execution context from this scope by type.
     * <p>
     * This is a convenience method that delegates to {@link #executionContextAs(String, Class)}
     * using the fully qualified class name as the key.
     *
     * @param type the class type used as the key for the execution context
     * @param <T>  the type of the execution context
     * @return the execution context instance previously stored for this type, or {@code null} if none exists
     */
    default <T> T executionContextAs(Class<T> type) {
        return executionContextAs(type.getName(), type);
    }
}
