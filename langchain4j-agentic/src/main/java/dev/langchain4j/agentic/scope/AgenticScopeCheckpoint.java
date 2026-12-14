package dev.langchain4j.agentic.scope;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * A saved copy of an {@link AgenticScope} that its store kept, instead of replacing it with the next one. The
 * checkpoints of a scope are its history: {@link AgenticScope#checkpoints()} lists them,
 * {@link AgenticScope#rollback(long)} puts the scope back to one of them, and
 * {@link AgenticScope#fork(long, Object)} creates another scope from one of them.
 * <p>
 * A scope has checkpoints only when it has a memory id and the store of its agentic system is an
 * {@link AgenticScopeCheckpointStore}.
 *
 * @param id identifies the checkpoint among the ones of its scope: a number assigned by the framework, growing with
 *        each save of that scope and never used again, also after a rollback
 * @param event what the scope was saved for
 * @param name the name given to a {@link Event#NAMED} checkpoint, otherwise {@code null}
 * @param agentName the name of the agent that the event is about, or {@code null} when the event is about no agent
 * @param agentId the id of that agent, which tells apart the agents having the same name, or {@code null}
 * @param source for a {@link Event#ROLLED_BACK} or a {@link Event#FORKED} checkpoint, the checkpoint that the content
 *        of the scope was taken from, otherwise {@code null}
 * @param createdAt when the checkpoint was saved
 */
public record AgenticScopeCheckpoint(
        long id,
        Event event,
        @Nullable String name,
        @Nullable String agentName,
        @Nullable String agentId,
        @Nullable Source source,
        Instant createdAt) {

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
        /** The checkpoint was asked for with {@link AgenticScope#checkpoint(String)}. */
        NAMED,
        /** The scope was rolled back to another of its checkpoints, which is the {@link #source()}. */
        ROLLED_BACK,
        /** The scope was created as a fork of a checkpoint of another scope, which is the {@link #source()}. */
        FORKED
    }

    /**
     * The checkpoint that the content of a rolled back or forked scope was taken from.
     *
     * @param memoryId the memory id of the scope that the checkpoint belongs to: the scope itself for a rollback, the
     *        scope it was forked from for a fork
     * @param checkpointId the id of that checkpoint
     */
    public record Source(Object memoryId, long checkpointId) {}
}
