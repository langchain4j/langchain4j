package dev.langchain4j.agentic.scope;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import java.time.Instant;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Describes a saved copy of an {@link AgenticScope} that its store kept, instead of replacing it with the next one. The
 * checkpoints of a scope are its history: {@link AgenticScope#history()} lists them all,
 * {@link AgenticScope#checkpoints()} the ones that led to what the scope holds now,
 * {@link AgenticScope#rollback(long)} puts the scope back to one of them, and
 * {@link AgenticScope#fork(long, Object)} creates another scope from one of them.
 * <p>
 * A scope has checkpoints only when it has a memory id and the store of its agentic system is an
 * {@link AgenticScopeCheckpointStore}. The framework creates them, and a store that writes them to a durable storage
 * creates them again with the {@link #builder() builder} when it reads them.
 */
public final class AgenticScopeCheckpoint {

    private final long id;
    private final Event event;
    private final @Nullable String name;
    private final @Nullable String agentName;
    private final @Nullable String agentId;
    private final @Nullable Source source;
    private final @Nullable Long compensatedSince;
    private final Instant createdAt;

    private AgenticScopeCheckpoint(Builder builder) {
        this.id = ensureNotNull(builder.id, "id");
        this.event = ensureNotNull(builder.event, "event");
        this.name = builder.name;
        this.agentName = builder.agentName;
        this.agentId = builder.agentId;
        this.source = builder.source;
        this.compensatedSince = builder.compensatedSince;
        this.createdAt = ensureNotNull(builder.createdAt, "createdAt");
    }

    /**
     * @return what identifies the checkpoint among the ones of its scope: a number assigned by the framework, growing
     *         with each save of that scope and not used again, also after a rollback
     */
    public long id() {
        return id;
    }

    /**
     * @return what the scope was saved for
     */
    public Event event() {
        return event;
    }

    /**
     * @return the name given to a {@link Event#NAMED} checkpoint, otherwise {@code null}
     */
    public @Nullable String name() {
        return name;
    }

    /**
     * @return the name of the agent that the event is about, or {@code null} when the event is about no agent
     */
    public @Nullable String agentName() {
        return agentName;
    }

    /**
     * @return the id of the agent that the event is about, which tells apart the agents having the same name, or
     *         {@code null}
     */
    public @Nullable String agentId() {
        return agentId;
    }

    /**
     * @return for a {@link Event#ROLLED_BACK} or a {@link Event#FORKED} checkpoint, the checkpoint that the content of
     *         the scope was taken from, otherwise {@code null}
     */
    public @Nullable Source source() {
        return source;
    }

    /**
     * Tells, for the checkpoint that ended a call of the root agent, {@link Event#CALL_ENDED} or
     * {@link Event#CALL_FAILED}, that the compensating actions of tools that the agents of that call had executed
     * were run. The checkpoints saved after the returned one and before this one can hold the results of those
     * agents, whose effects were undone, so the scope is neither rolled back to them nor forked from them: see
     * {@link AgenticScope#rollback(long)}.
     *
     * @return the id of the last checkpoint saved before the first of those tools was executed, 0 when the scope had
     *         none, because it was last saved before its store kept checkpoints, or {@code null} when no tool was
     *         compensated and for the other events
     */
    public @Nullable Long compensatedSince() {
        return compensatedSince;
    }

    /**
     * @return when the checkpoint was saved
     */
    public Instant createdAt() {
        return createdAt;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        return object instanceof AgenticScopeCheckpoint that
                && id == that.id
                && event == that.event
                && Objects.equals(name, that.name)
                && Objects.equals(agentName, that.agentName)
                && Objects.equals(agentId, that.agentId)
                && Objects.equals(source, that.source)
                && Objects.equals(compensatedSince, that.compensatedSince)
                && createdAt.equals(that.createdAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, event, name, agentName, agentId, source, compensatedSince, createdAt);
    }

    @Override
    public String toString() {
        return "AgenticScopeCheckpoint{id=" + id + ", event=" + event + ", name=" + name + ", agentName=" + agentName
                + ", agentId=" + agentId + ", source=" + source + ", compensatedSince=" + compensatedSince
                + ", createdAt=" + createdAt + "}";
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builds a checkpoint. Its id, its event and the instant it was created at are required.
     */
    public static final class Builder {

        private Long id;
        private Event event;
        private String name;
        private String agentName;
        private String agentId;
        private Source source;
        private Long compensatedSince;
        private Instant createdAt;

        private Builder() {}

        public Builder id(long id) {
            this.id = id;
            return this;
        }

        public Builder event(Event event) {
            this.event = event;
            return this;
        }

        public Builder name(@Nullable String name) {
            this.name = name;
            return this;
        }

        public Builder agentName(@Nullable String agentName) {
            this.agentName = agentName;
            return this;
        }

        public Builder agentId(@Nullable String agentId) {
            this.agentId = agentId;
            return this;
        }

        public Builder source(@Nullable Source source) {
            this.source = source;
            return this;
        }

        public Builder compensatedSince(@Nullable Long compensatedSince) {
            this.compensatedSince = compensatedSince;
            return this;
        }

        public Builder createdAt(Instant createdAt) {
            this.createdAt = createdAt;
            return this;
        }

        public AgenticScopeCheckpoint build() {
            return new AgenticScopeCheckpoint(this);
        }
    }

    /**
     * What a scope was saved for.
     */
    public enum Event {
        /** The scope was created, and is still empty: the arguments of its first call are not in it yet. */
        CREATED,
        /**
         * An agent completed, at any depth of the agentic system. A nested agentic system has a checkpoint of its
         * own when it completes, after the ones of its agents. An asynchronous agent has this checkpoint when it is
         * submitted, with its result still pending.
         */
        AGENT_COMPLETED,
        /** An agent was skipped, because its activation condition was false or one of its arguments was missing. */
        AGENT_SKIPPED,
        /**
         * An agent suspended the agentic system, for instance a human-in-the-loop step waiting for its answer: the
         * checkpoint holds its pending response. When that agent is in a nested agentic system, the nested system
         * suspends in turn and has a checkpoint of this kind too.
         */
        SUSPENDED,
        /** A call of the root agent ended with a result. */
        CALL_ENDED,
        /** A call of the root agent ended with a failure. */
        CALL_FAILED,
        /** An asynchronous or streaming agent completed after the call of the root agent that started it ended. */
        ASYNC_COMPLETED,
        /**
         * A response that the scope was waiting for was completed with
         * {@link AgenticScope#completePendingResponse(String, Object)}, like the answer of a human-in-the-loop step:
         * the checkpoint holds the answer in the place of the pending response.
         */
        RESPONSE_COMPLETED,
        /** The checkpoint was asked for with {@link AgenticScope#checkpoint(String)}. */
        NAMED,
        /** The scope was rolled back to another of its checkpoints, which is the {@link #source()}. */
        ROLLED_BACK,
        /** The scope was created as a fork of a checkpoint of another scope, which is the {@link #source()}. */
        FORKED,
        /**
         * A call of the root agent started: the checkpoint holds the inputs of the call, and nothing of its agents
         * yet. A call that goes on with one in progress, instead of starting, has none. It is the last of the
         * constants because it was added after the others were released, and not for what it means.
         */
        CALL_STARTED
    }

    /**
     * The checkpoint that the content of a rolled back or forked scope was taken from.
     */
    public static final class Source {

        private final Object memoryId;
        private final long checkpointId;

        private Source(Object memoryId, long checkpointId) {
            this.memoryId = ensureNotNull(memoryId, "memoryId");
            this.checkpointId = checkpointId;
        }

        /**
         * @param memoryId the memory id of the scope that the checkpoint belongs to
         * @param checkpointId the id of that checkpoint
         */
        public static Source from(Object memoryId, long checkpointId) {
            return new Source(memoryId, checkpointId);
        }

        /**
         * @return the memory id of the scope that the checkpoint belongs to: the scope itself for a rollback, the scope
         *         it was forked from for a fork
         */
        public Object memoryId() {
            return memoryId;
        }

        /**
         * @return the id of that checkpoint
         */
        public long checkpointId() {
            return checkpointId;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            return object instanceof Source that
                    && checkpointId == that.checkpointId
                    && memoryId.equals(that.memoryId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(memoryId, checkpointId);
        }

        @Override
        public String toString() {
            return "Source{memoryId=" + memoryId + ", checkpointId=" + checkpointId + "}";
        }
    }
}
