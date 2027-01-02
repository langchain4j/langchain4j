package dev.langchain4j.agentic.scope;

import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;

import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An {@link AgenticScopeCheckpointStore} keeping the scopes and their checkpoints in memory, as JSON. It gives an
 * agentic system a history of its scopes, to list, roll back and fork, without a database: for development, tests,
 * and applications that do not need their scopes to outlive the JVM.
 * <p>
 * The scopes are serialized with {@link AgenticScopeSerializer}, so a domain object in the state of a scope has to
 * be registered with it, as for any store keeping JSON.
 * <p>
 * It keeps at most a given number of checkpoints for each scope, {@value #DEFAULT_MAX_CHECKPOINTS_PER_SCOPE} by
 * default. When a scope has more, it discards the oldest one saved for an agent, then the oldest one saved for a
 * call of the root agent or for the scope itself (when it was created, suspended, rolled back or forked), and a
 * {@link Event#NAMED named} one only when no other is left. A checkpoint that records a rollback is kept as long as one
 * of the steps that the rollback discarded, and the one that ended a call that compensated the tools of its agents as
 * long as one of those that cannot be rolled back to because of it. The checkpoint that a scope is being rolled back to
 * is discarded last of all.
 * <p>
 * The number of scopes is not limited: a scope is kept, with its checkpoints, until it is evicted.
 */
public class InMemoryAgenticScopeStore implements AgenticScopeCheckpointStore {

    /** How many checkpoints are kept for each scope by a store created with the constructor without arguments. */
    public static final int DEFAULT_MAX_CHECKPOINTS_PER_SCOPE = 100;

    private final int maxCheckpointsPerScope;
    private final boolean recordsChatMemories;
    private final Map<AgenticScopeKey, SavedScope> scopes = new ConcurrentHashMap<>();

    /** Creates a store keeping {@value #DEFAULT_MAX_CHECKPOINTS_PER_SCOPE} checkpoints for each scope. */
    public InMemoryAgenticScopeStore() {
        this(DEFAULT_MAX_CHECKPOINTS_PER_SCOPE);
    }

    /**
     * @param maxCheckpointsPerScope how many checkpoints are kept for each scope, at least one
     */
    public InMemoryAgenticScopeStore(int maxCheckpointsPerScope) {
        this(builder().maxCheckpointsPerScope(maxCheckpointsPerScope));
    }

    private InMemoryAgenticScopeStore(Builder builder) {
        this.maxCheckpointsPerScope = ensureGreaterThanZero(builder.maxCheckpointsPerScope, "maxCheckpointsPerScope");
        this.recordsChatMemories = builder.recordsChatMemories;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builds an {@link InMemoryAgenticScopeStore}. What is not set is as in a store created with the constructor
     * without arguments.
     */
    public static final class Builder {

        private int maxCheckpointsPerScope = DEFAULT_MAX_CHECKPOINTS_PER_SCOPE;
        private boolean recordsChatMemories = true;

        private Builder() {}

        /**
         * @param maxCheckpointsPerScope how many checkpoints are kept for each scope, at least one.
         *        {@value InMemoryAgenticScopeStore#DEFAULT_MAX_CHECKPOINTS_PER_SCOPE} by default
         */
        public Builder maxCheckpointsPerScope(int maxCheckpointsPerScope) {
            this.maxCheckpointsPerScope = maxCheckpointsPerScope;
            return this;
        }

        /**
         * @param recordsChatMemories whether the chat memories of the agents are saved with the checkpoints, see
         *        {@link InMemoryAgenticScopeStore#recordsChatMemories()}. True by default
         */
        public Builder recordsChatMemories(boolean recordsChatMemories) {
            this.recordsChatMemories = recordsChatMemories;
            return this;
        }

        public InMemoryAgenticScopeStore build() {
            return new InMemoryAgenticScopeStore(this);
        }
    }

    @Override
    public boolean recordsChatMemories() {
        return recordsChatMemories;
    }

    @Override
    public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
        String json = AgenticScopeSerializer.toJson(agenticScope);
        scopes.compute(key, (k, saved) -> (saved == null ? new SavedScope() : saved).withLatest(json));
        return true;
    }

    @Override
    public void saveCheckpoint(
            AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope) {
        String json = AgenticScopeSerializer.toJson(agenticScope);
        scopes.compute(key, (k, saved) -> (saved == null ? new SavedScope() : saved)
                .withCheckpoint(new SavedCheckpoint(checkpoint, json), maxCheckpointsPerScope));
    }

    @Override
    public Optional<DefaultAgenticScope> load(AgenticScopeKey key) {
        SavedScope saved = scopes.get(key);
        return saved == null ? Optional.empty() : Optional.of(AgenticScopeSerializer.fromJson(saved.latest));
    }

    @Override
    public boolean delete(AgenticScopeKey key) {
        return scopes.remove(key) != null;
    }

    @Override
    public Set<AgenticScopeKey> getAllKeys() {
        return Set.copyOf(scopes.keySet());
    }

    @Override
    public List<AgenticScopeCheckpoint> checkpoints(AgenticScopeKey key) {
        SavedScope saved = scopes.get(key);
        return saved == null
                ? List.of()
                : saved.checkpoints.stream().map(SavedCheckpoint::checkpoint).toList();
    }

    @Override
    public Optional<DefaultAgenticScope> loadCheckpoint(AgenticScopeKey key, long checkpointId) {
        SavedScope saved = scopes.get(key);
        if (saved == null) {
            return Optional.empty();
        }
        return saved.checkpoints.stream()
                .filter(savedCheckpoint -> savedCheckpoint.checkpoint().id() == checkpointId)
                .findFirst()
                .map(savedCheckpoint -> AgenticScopeSerializer.fromJson(savedCheckpoint.json()));
    }

    private record SavedCheckpoint(AgenticScopeCheckpoint checkpoint, String json) {}

    /**
     * What is kept for a scope. It is immutable, and replaced as a whole when the scope is saved, so that a reader
     * never sees it half updated.
     */
    private record SavedScope(String latest, List<SavedCheckpoint> checkpoints) {

        SavedScope() {
            this(null, List.of());
        }

        SavedScope withLatest(String json) {
            return new SavedScope(json, checkpoints);
        }

        SavedScope withCheckpoint(SavedCheckpoint checkpoint, int maxCheckpoints) {
            List<SavedCheckpoint> kept = new ArrayList<>(checkpoints);
            kept.add(checkpoint);
            while (kept.size() > maxCheckpoints) {
                kept.remove(firstToDiscard(kept));
            }
            return new SavedScope(checkpoint.json(), List.copyOf(kept));
        }

        /**
         * The oldest checkpoint of the kind that is discarded first, among the kinds that the list has. The last
         * one, which was just saved, is not a candidate: it is the state of the scope. Neither is one that guards
         * another one of the list. When the last one records a rollback, the checkpoint that the scope was rolled
         * back to is kept as long as there is another one to discard. The others can then all be guards, of it and of
         * each other: the newest one goes, since the rollback just saved guards the rest.
         */
        private static SavedCheckpoint firstToDiscard(List<SavedCheckpoint> checkpoints) {
            AgenticScopeCheckpoint saved = checkpoints.get(checkpoints.size() - 1).checkpoint();
            List<SavedCheckpoint> candidates = checkpoints.subList(0, checkpoints.size() - 1);
            // the ones that can guard are few: the others are not compared with every checkpoint of the list
            return candidates.stream()
                    .filter(candidate -> !isSourceOf(saved, candidate.checkpoint())
                            && (guardedSince(candidate.checkpoint()) == null
                                    || candidates.stream()
                                            .noneMatch(other -> guards(candidate.checkpoint(), other.checkpoint()))))
                    .min(Comparator.comparingInt(SavedScope::retention))
                    .orElseGet(() -> candidates.get(candidates.size() - 1));
        }

        /**
         * Whether the first checkpoint is what tells that the second one was discarded by a rollback, or that it
         * cannot be rolled back to since it can hold the result of an agent whose tools were compensated. Without the
         * first one, the scope would list the second one again, and roll back to it.
         */
        private static boolean guards(AgenticScopeCheckpoint guard, AgenticScopeCheckpoint checkpoint) {
            Long since = guardedSince(guard);
            return since != null && since < checkpoint.id() && checkpoint.id() < guard.id();
        }

        /**
         * @return the id of the checkpoint after which the given one guards the others, up to itself, or {@code null}
         *         when it guards nothing
         */
        private static Long guardedSince(AgenticScopeCheckpoint guard) {
            return guard.event() == Event.ROLLED_BACK && guard.source() != null
                    ? Long.valueOf(guard.source().checkpointId())
                    : guard.compensatedSince();
        }

        private static boolean isSourceOf(AgenticScopeCheckpoint rollback, AgenticScopeCheckpoint checkpoint) {
            return rollback.event() == Event.ROLLED_BACK
                    && rollback.source() != null
                    && rollback.source().checkpointId() == checkpoint.id();
        }

        /**
         * How long a checkpoint is kept, compared to the others: the checkpoints saved for an agent are many and
         * close to each other, while the ones saved for a call are where a caller goes back to in order to run a
         * call again, and a named one was asked for.
         */
        private static int retention(SavedCheckpoint checkpoint) {
            Event event = checkpoint.checkpoint().event();
            return switch (event) {
                case AGENT_COMPLETED, AGENT_SKIPPED, ASYNC_COMPLETED -> 0;
                case CREATED, SUSPENDED, RESPONSE_COMPLETED, CALL_STARTED, CALL_ENDED, CALL_FAILED, ROLLED_BACK, FORKED ->
                    1;
                case NAMED -> 2;
            };
        }
    }
}
