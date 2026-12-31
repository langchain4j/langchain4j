package dev.langchain4j.agentic.scope;

import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.afterAgenticScopeCreated;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.afterAgenticScopeRolledBack;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.beforeAgenticScopeDestroyed;
import static dev.langchain4j.agentic.scope.DefaultAgenticScope.ephemeralAgenticScope;

import dev.langchain4j.Internal;
import dev.langchain4j.agentic.agent.ErrorContext;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Singleton registry for managing AgenticScope instances.
 * Provides methods to register, retrieve, and manage AgenticScope objects.
 * Supports persistence through a pluggable store.
 */
@Internal
public class AgenticScopeRegistry {

    /**
     * What a registry needs from the agentic system it belongs to, in order to roll back and to fork its scopes: the
     * listener to notify, and the chat memories of the agents.
     */
    public interface Owner {

        /**
         * @return the listener of the root agent, or {@code null} when it has none
         */
        AgentListener listener();

        /**
         * Makes the chat memories that the agents of the system keep for the given scope the ones recorded in it.
         */
        void restoreChatMemories(DefaultAgenticScope agenticScope);

        /**
         * @return the keys under which a call of the root agent writes the memory id it is given: a fork of a scope
         *         has its own memory id there
         */
        Set<String> memoryIdKeys();

        /**
         * @return what the root agent does about the failure of one of its agents, or {@code null} when it was
         *         given no error handler
         */
        @Nullable
        Function<ErrorContext, ErrorRecoveryResult> errorHandler();

        /**
         * @return whether the given scope holds the position of a call of the root agent that did not end, see
         *         {@link AgenticScope#hasCallInProgress()}
         */
        boolean hasCallInProgress(DefaultAgenticScope agenticScope);

        /**
         * Makes the call of the root agent that is in progress on the given scope go on, with the inputs that the
         * scope holds in place of the arguments of a call: see {@link AgenticScope#resume(Class)}.
         */
        <T> T resume(DefaultAgenticScope agenticScope, Class<T> resultType);
    }

    private final String agentId;
    private final AgenticScopeStore store;
    private final @Nullable Owner owner;

    private final Map<AgenticScopeKey, DefaultAgenticScope> inMemoryAgenticScope = new ConcurrentHashMap<>();

    public AgenticScopeRegistry(String agentId) {
        this(agentId, null);
    }

    /**
     * @param agentId what identifies the scopes of the root agent in the store, together with their memory ids: the
     *        name of its type or, for an untyped agentic system, its name
     * @param store the store where the scopes are persisted, or {@code null} to use the global store of
     *        {@link AgenticScopePersister}, if there is one
     */
    public AgenticScopeRegistry(String agentId, @Nullable AgenticScopeStore store) {
        this(agentId, store, null);
    }

    /**
     * @param agentId what identifies the scopes of the root agent in the store, together with their memory ids: the
     *        name of its type or, for an untyped agentic system, its name
     * @param store the store where the scopes are persisted, or {@code null} to use the global store of
     *        {@link AgenticScopePersister}, if there is one
     * @param owner the agentic system that this registry belongs to, or {@code null} for a registry without one,
     *        whose scopes are rolled back and forked without notifying a listener and without their chat memories
     */
    public AgenticScopeRegistry(String agentId, @Nullable AgenticScopeStore store, @Nullable Owner owner) {
        this.agentId = agentId;
        this.store = store != null ? store : AgenticScopePersister.store;
        this.owner = owner;
    }

    /**
     * @return whether this registry belongs to an agentic system, which its scopes can be resumed on
     */
    boolean hasOwner() {
        return owner != null;
    }

    /**
     * @return whether a call of the root agent is in progress on the given scope, see
     *         {@link AgenticScope#hasCallInProgress()}: never for a registry that belongs to no agentic system
     */
    boolean hasCallInProgress(DefaultAgenticScope agenticScope) {
        return owner != null && owner.hasCallInProgress(agenticScope);
    }

    /**
     * Resumes the agentic system of this registry from the given scope, see {@link AgenticScope#resume(Class)}. The
     * caller checked that the registry belongs to one.
     */
    <T> T resume(DefaultAgenticScope agenticScope, Class<T> resultType) {
        return owner.resume(agenticScope, resultType);
    }

    /**
     * @return whether the scopes of this registry that have a memory id are saved in a store
     */
    public boolean hasStore() {
        return store != null;
    }

    /**
     * @return whether the scopes of this registry have a history: their store keeps the copies it is given as
     *         checkpoints
     */
    public boolean keepsCheckpoints() {
        return store instanceof AgenticScopeCheckpointStore;
    }

    /**
     * @return whether the chat memories of the agents are recorded in the scopes of this registry that have a history
     */
    boolean recordsChatMemories() {
        return store instanceof AgenticScopeCheckpointStore checkpointStore && checkpointStore.recordsChatMemories();
    }

    /**
     * Saves the given scope in the store, if there is one. For a persistent scope in a store that keeps checkpoints,
     * the saved copy is kept as a checkpoint describing what the scope was saved for.
     * <p>
     * When the store checks versions, see {@link AgenticScopeStore#checksVersion()}, the scope is saved with the next
     * version, expecting the store to still hold the version this instance was loaded from or last saved as. When
     * the store refuses the save, another instance saved this scope in the meantime, for example by resuming the
     * same call: this instance stops using the scope, which is dropped from memory without being saved again, and
     * the call fails with an {@link AgenticScopeConflictException}. When the save fails with an exception, the scope
     * keeps its version, so that the next save expects the copy still in the store.
     * <p>
     * A store that does not check versions has nothing to refuse: when its
     * {@link AgenticScopeStore#save(AgenticScopeKey, DefaultAgenticScope)} returns false it did not save the scope,
     * which is a failure of the save like an exception of the store, and no conflict.
     *
     * @return the checkpoint that was saved, or {@code null} when the scope has no history
     * @throws IllegalStateException if the store tells that it did not save the scope
     */
    AgenticScopeCheckpoint save(
            DefaultAgenticScope agenticScope,
            Event event,
            @Nullable String name,
            @Nullable String agentName,
            @Nullable String agentId,
            AgenticScopeCheckpoint.@Nullable Source source) {
        if (!hasStore()) {
            return null;
        }
        AgenticScopeKey key = new AgenticScopeKey(this.agentId, agenticScope.memoryId());
        AgenticScopeCheckpointStore checkpointStore =
                store instanceof AgenticScopeCheckpointStore keeping && agenticScope.isPersistent() ? keeping : null;
        AgenticScopeCheckpoint checkpoint = checkpointStore == null
                ? null
                : AgenticScopeCheckpoint.builder()
                        .id(agenticScope.nextCheckpointId())
                        .event(event)
                        .name(name)
                        .agentName(agentName)
                        .agentId(agentId)
                        .source(source)
                        .compensatedSince(endsTheRootCall(event) ? agenticScope.compensatedSince() : null)
                        .createdAt(Instant.now())
                        .build();
        if (!store.checksVersion()) {
            if (checkpoint == null) {
                if (!store.save(key, agenticScope)) {
                    throw new IllegalStateException("AgenticScope '" + key.memoryId() + "' of agent '" + key.agentId()
                            + "' was not saved: the save method of its store " + store.getClass().getName()
                            + " returned false");
                }
            } else {
                checkpointStore.saveCheckpoint(key, checkpoint, agenticScope);
            }
            return checkpoint;
        }
        long expectedVersion = agenticScope.version();
        agenticScope.version(expectedVersion + 1);
        boolean saved = false;
        try {
            saved = checkpoint == null
                    ? store.save(key, agenticScope, expectedVersion)
                    : checkpointStore.saveCheckpoint(key, checkpoint, agenticScope, expectedVersion);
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
        return checkpoint;
    }

    /**
     * @return whether the given event is the one a call of the root agent ends with, whose checkpoint tells what that
     *         call compensated
     */
    private static boolean endsTheRootCall(Event event) {
        return event == Event.CALL_ENDED || event == Event.CALL_FAILED;
    }

    /**
     * @return all the checkpoints that the store holds for the given scope, oldest first, or an empty list when the
     *         scope has no history
     */
    List<AgenticScopeCheckpoint> history(DefaultAgenticScope agenticScope) {
        return store instanceof AgenticScopeCheckpointStore checkpointStore && agenticScope.isPersistent()
                ? checkpointStore.checkpoints(new AgenticScopeKey(agentId, agenticScope.memoryId())).stream()
                        .sorted(Comparator.comparingLong(AgenticScopeCheckpoint::id))
                        .toList()
                : List.of();
    }

    /**
     * Walks the history of the given scope back from its last checkpoint. One recording a rollback holds the content of
     * its source, so what led to it is what led to that source, and the checkpoints between the two were discarded.
     *
     * @return the checkpoints that led to what the given scope holds now and that it can be rolled back to, newest
     *         first, or an empty list when the scope has no history
     */
    List<AgenticScopeCheckpoint> checkpoints(DefaultAgenticScope agenticScope) {
        // read before the history, which tells the same once the call that compensated has ended
        Long compensatedByRunningCall = agenticScope.compensatedSinceByRunningCall();
        List<AgenticScopeCheckpoint> history = history(agenticScope);
        // they are few, while the history is long: each checkpoint is compared with them only
        List<AgenticScopeCheckpoint> compensations = history.stream()
                .filter(checkpoint -> checkpoint.compensatedSince() != null)
                .toList();
        List<AgenticScopeCheckpoint> checkpoints = new ArrayList<>();
        long lastNotDiscarded = Long.MAX_VALUE;
        for (int i = history.size() - 1; i >= 0; i--) {
            AgenticScopeCheckpoint checkpoint = history.get(i);
            if (checkpoint.id() > lastNotDiscarded) {
                continue;
            }
            if (compensatedBy(compensations, checkpoint.id()) == null
                    && (compensatedByRunningCall == null || checkpoint.id() <= compensatedByRunningCall)) {
                checkpoints.add(checkpoint);
            }
            if (checkpoint.event() == Event.ROLLED_BACK && checkpoint.source() != null) {
                lastNotDiscarded = checkpoint.source().checkpointId();
            }
        }
        return List.copyOf(checkpoints);
    }

    /**
     * Rolls the given scope back to one of its checkpoints, see {@link AgenticScope#rollback(long)}. The caller
     * checked that the scope has a history. The listener is told as soon as the rollback is saved, since a chat
     * memory that cannot be written afterwards does not undo it.
     */
    void rollback(DefaultAgenticScope agenticScope, long checkpointId) {
        DefaultAgenticScope content = loadCheckpoint(
                agenticScope,
                checkpointId,
                "roll back the AgenticScope '" + agenticScope.memoryId() + "' to its checkpoint " + checkpointId);
        AgenticScopeCheckpoint checkpoint = agenticScope.rolledBackTo(content, checkpointId);
        afterAgenticScopeRolledBack(listener(), agenticScope, checkpoint);
        restoreChatMemories(agenticScope);
    }

    /**
     * Creates a scope from a checkpoint of the given one, under another memory id, see
     * {@link AgenticScope#fork(long, Object)}. The caller checked that the scope has a history.
     */
    DefaultAgenticScope fork(DefaultAgenticScope origin, long checkpointId, Object newMemoryId) {
        if (newMemoryId == null) {
            throw new IllegalArgumentException("The memory id of a forked AgenticScope cannot be null");
        }
        DefaultAgenticScope content = loadCheckpoint(
                origin,
                checkpointId,
                "fork the AgenticScope '" + origin.memoryId() + "' from its checkpoint " + checkpointId);
        DefaultAgenticScope fork = DefaultAgenticScope.forkOf(
                content, newMemoryId, owner == null ? Set.of() : owner.memoryIdKeys());
        AgenticScopeKey forkKey = new AgenticScopeKey(agentId, newMemoryId);
        if (store.load(forkKey).isPresent() || inMemoryAgenticScope.putIfAbsent(forkKey, fork) != null) {
            throw new IllegalArgumentException("Cannot fork the AgenticScope '" + origin.memoryId() + "' as '"
                    + newMemoryId + "': the agentic system already has a scope with that memory id");
        }
        fork.attach(this);
        boolean saved = false;
        try {
            // saved before its chat memories are written: a fork that the store does not take, also because another
            // instance just saved a scope with that memory id, does not exist and leaves no chat memory behind
            fork.savedAsForkOf(AgenticScopeCheckpoint.Source.from(origin.memoryId(), checkpointId));
            saved = true;
        } finally {
            if (!saved) {
                inMemoryAgenticScope.remove(forkKey, fork);
            }
        }
        try {
            restoreChatMemories(fork);
        } catch (RuntimeException e) {
            takeBack(fork, forkKey, e);
            throw e;
        }
        afterAgenticScopeCreated(listener(), fork);
        return fork;
    }

    /**
     * Takes back a fork whose chat memories could not all be written: a fork that failed does not exist, so it
     * leaves the memory and the store, and the chat memories that were written for it are cleared. What fails while
     * doing so is added to the failure that made the fork fail.
     */
    private void takeBack(DefaultAgenticScope fork, AgenticScopeKey forkKey, RuntimeException failure) {
        fork.markEvicted();
        inMemoryAgenticScope.remove(forkKey, fork);
        try {
            store.delete(forkKey);
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
        try {
            fork.forgetRecordedChatMemories();
            restoreChatMemories(fork);
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

    /**
     * Loads the content of a checkpoint that a call will go on from.
     *
     * @param operation what the checkpoint is loaded for, to say what cannot be done when it is refused
     */
    private DefaultAgenticScope loadCheckpoint(DefaultAgenticScope agenticScope, long checkpointId, String operation) {
        AgenticScopeCheckpointStore checkpointStore = (AgenticScopeCheckpointStore) store;
        AgenticScopeKey key = new AgenticScopeKey(agentId, agenticScope.memoryId());
        // read before the history, which tells the same once the call that compensated has ended
        Long compensatedByRunningCall = agenticScope.compensatedSinceByRunningCall();
        Optional<DefaultAgenticScope> loaded = checkpointStore.loadCheckpoint(key, checkpointId);
        // read after the checkpoint, so that the one guarding it cannot have been discarded after it was checked
        List<AgenticScopeCheckpoint> history = history(agenticScope);
        if (loaded.isEmpty() || history.stream().noneMatch(checkpoint -> checkpoint.id() == checkpointId)) {
            throw new IllegalArgumentException("The AgenticScope '" + agenticScope.memoryId()
                    + "' has no checkpoint with id " + checkpointId + ": its store holds the checkpoints "
                    + history.stream().map(AgenticScopeCheckpoint::id).toList());
        }
        DefaultAgenticScope content = loaded.get();
        checkNotCompensated(history, checkpointId, compensatedByRunningCall, operation);
        content.attach(this);
        return content;
    }

    /**
     * Refuses a checkpoint holding the result of an agent whose tools were compensated: the call that goes on from
     * there would not invoke that agent again, while what its tools did was undone. The checkpoint that ended the
     * call tells it, and the scope itself for as long as that call is running.
     *
     * @param compensatedByRunningCall what {@link DefaultAgenticScope#compensatedSinceByRunningCall()} returned
     */
    private static void checkNotCompensated(
            List<AgenticScopeCheckpoint> history, long checkpointId, Long compensatedByRunningCall, String operation) {
        AgenticScopeCheckpoint end = compensatedBy(history, checkpointId);
        if (end == null && (compensatedByRunningCall == null || checkpointId <= compensatedByRunningCall)) {
            return;
        }
        long compensatedSince = end != null ? end.compensatedSince() : compensatedByRunningCall;
        // the scope may have had none, and the store may have discarded it
        boolean hasOneBeforeTheTools = history.stream().anyMatch(checkpoint -> checkpoint.id() == compensatedSince);
        String compensated = "the tools that its agents had called"
                + (hasOneBeforeTheTools ? " after the checkpoint " + compensatedSince : "")
                + " were compensated. The agents that had completed would not be"
                + " invoked again, while what their tools did was undone.";
        if (end == null) {
            throw new IllegalArgumentException("Cannot " + operation + ": the call that it belongs to is still"
                    + " running, and " + compensated
                    + (hasOneBeforeTheTools
                            ? " Use the checkpoint " + compensatedSince + ", saved before those tools were called."
                            : ""));
        }
        throw new IllegalArgumentException("Cannot " + operation + ": the call that it belongs to "
                + (end.event() == Event.CALL_FAILED ? "failed" : "ended") + ", at the checkpoint " + end.id()
                + ", and " + compensated + " Use the checkpoint "
                + (hasOneBeforeTheTools
                        ? compensatedSince + ", saved before those tools were called, or the checkpoint " + end.id()
                                + ","
                        : end.id())
                + " to start a new call.");
    }

    /**
     * @return the checkpoint that ended the call that compensated the tools of an agent whose result the given
     *         checkpoint can hold, or {@code null} when there is none
     */
    private static AgenticScopeCheckpoint compensatedBy(List<AgenticScopeCheckpoint> history, long checkpointId) {
        return history.stream()
                .filter(end -> end.compensatedSince() != null
                        && end.compensatedSince() < checkpointId
                        && checkpointId < end.id())
                .findFirst()
                .orElse(null);
    }

    private void restoreChatMemories(DefaultAgenticScope agenticScope) {
        if (owner != null && recordsChatMemories()) {
            owner.restoreChatMemories(agenticScope);
        }
    }

    private AgentListener listener() {
        return owner == null ? null : owner.listener();
    }

    /**
     * @return what the error handler of the agentic system that this registry belongs to does about the given
     *         failure of an agent, which is to rethrow it when there is no such handler
     */
    ErrorRecoveryResult handleError(ErrorContext errorContext) {
        Function<ErrorContext, ErrorRecoveryResult> errorHandler = owner == null ? null : owner.errorHandler();
        return errorHandler == null ? ErrorRecoveryResult.throwException() : errorHandler.apply(errorContext);
    }

    public DefaultAgenticScope get(Object memoryId) {
        AgenticScopeKey key = new AgenticScopeKey(agentId, memoryId);
        DefaultAgenticScope agenticScope = inMemoryAgenticScope.get(key);
        if (agenticScope == null && hasStore()) {
            agenticScope = store.load(key)
                    .map(loaded -> {
                        loaded.attach(this);
                        // another call can have loaded it in the meantime: they have to work on the same instance
                        DefaultAgenticScope alreadyLoaded = inMemoryAgenticScope.putIfAbsent(key, loaded);
                        return alreadyLoaded != null ? alreadyLoaded : loaded;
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
        agenticScope.attachNew(this);
        inMemoryAgenticScope.put(new AgenticScopeKey(agentId, agenticScope.memoryId()), agenticScope);
        save(agenticScope, Event.CREATED, null, null, null, null);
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
