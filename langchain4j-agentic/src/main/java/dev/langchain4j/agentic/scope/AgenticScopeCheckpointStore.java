package dev.langchain4j.agentic.scope;

import java.util.List;
import java.util.Optional;

/**
 * An {@link AgenticScopeStore} that keeps the copies of a scope it is given, as its
 * {@link AgenticScopeCheckpoint checkpoints}, instead of only the latest one. A scope saved in such a store has a
 * history, which {@link AgenticScope#history()} lists, and can be rolled back to a checkpoint or forked from one.
 * <p>
 * For a store of this kind the framework calls {@link #saveCheckpoint} wherever it calls
 * {@link AgenticScopeStore#save} for another one, so each step of an agentic system is one write. The scope of an
 * agentic system without a memory id, which is deleted when its call ends, is the exception: it is saved with
 * {@link AgenticScopeStore#save}, and has no history. When the store
 * {@link #checksVersion() checks versions}, that is the {@code saveCheckpoint} taking the expected version.
 * {@link AgenticScopeStore#delete} also deletes the checkpoints of the scope.
 * <p>
 * The store decides how many checkpoints it keeps. One that it discarded is no longer returned by
 * {@link #checkpoints}, and cannot be loaded. A store that has to discard should keep the checkpoints that are most
 * useful to go back to for the longest: the ones saved for an agent go first, then the ones saved for a call of the
 * root agent or for the scope itself (when it was created, suspended, rolled back or forked), and the
 * {@link AgenticScopeCheckpoint.Event#NAMED named} ones last. When it saves a
 * {@link AgenticScopeCheckpoint.Event#ROLLED_BACK} checkpoint it should not discard the one that its
 * {@link AgenticScopeCheckpoint#source() source} names: the scope is rolled back to that one again when a chat memory
 * could not be written the first time. And it should not discard a {@code ROLLED_BACK} checkpoint before the ones
 * saved between its source and itself: without it nothing tells that the rollback discarded those steps, and
 * {@link AgenticScope#checkpoints()} lists them again. The same goes for the checkpoint that ended a call,
 * {@link AgenticScopeCheckpoint.Event#CALL_ENDED} or {@link AgenticScopeCheckpoint.Event#CALL_FAILED}, and the ones
 * saved between its {@link AgenticScopeCheckpoint#compensatedSince()} and itself: without it the scope can be rolled
 * back to them.
 * <p>
 * The ids of the checkpoints are counted by each instance of a scope. Two instances of an application working on the
 * same scope at once can give the same id to different checkpoints, unless the store
 * {@link #checksVersion() checks versions}, which stops the second one.
 * <p>
 * Like any store it must be thread-safe, see {@link AgenticScopeStore}.
 */
public interface AgenticScopeCheckpointStore extends AgenticScopeStore {

    /**
     * Saves the given scope as the one that {@link #load} returns for its key, and keeps it as the given checkpoint,
     * in one operation. The scope goes on changing after this call, so the store has to keep a copy of it as it is
     * now, for instance its JSON from {@link AgenticScopeSerializer#toJson}, and not the given instance.
     *
     * @param key the key of the scope
     * @param checkpoint what identifies and describes the copy to keep
     * @param agenticScope the scope to save
     */
    void saveCheckpoint(AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope);

    /**
     * Saves the given scope and keeps it as the given checkpoint, in one operation, only if the copy that
     * {@link #load} returns for its key still has the given version. Called instead of
     * {@link #saveCheckpoint(AgenticScopeKey, AgenticScopeCheckpoint, DefaultAgenticScope)} when
     * {@link #checksVersion()} is true, as {@link #save(AgenticScopeKey, DefaultAgenticScope, long)} is called
     * instead of {@link #save(AgenticScopeKey, DefaultAgenticScope)}, and with the same contract: the scope already
     * carries its new version, which is {@code expectedVersion + 1}, and a store that does not save it returns
     * false, keeping no checkpoint of it.
     * <p>
     * A store that checks versions has to implement this method. The default implementation cannot check anything,
     * and a store checking the versions with {@link #save(AgenticScopeKey, DefaultAgenticScope, long)} only would
     * save every scope that has a history without the check it promises: so for a store whose
     * {@link #checksVersion()} is true the default implementation fails. For another one, which the framework
     * never calls this method for, it calls
     * {@link #saveCheckpoint(AgenticScopeKey, AgenticScopeCheckpoint, DefaultAgenticScope)} and returns true.
     *
     * @param key the key of the scope
     * @param checkpoint what identifies and describes the copy to keep
     * @param agenticScope the scope to save
     * @param expectedVersion the version of the copy in the store that this scope was loaded from or last saved as,
     *        0 when it was never saved
     * @return true if the scope was saved, false if the copy in the store has another version
     * @throws UnsupportedOperationException if this store checks versions and does not implement this method
     */
    default boolean saveCheckpoint(
            AgenticScopeKey key,
            AgenticScopeCheckpoint checkpoint,
            DefaultAgenticScope agenticScope,
            long expectedVersion) {
        if (checksVersion()) {
            throw new UnsupportedOperationException("The AgenticScopeCheckpointStore "
                    + getClass().getName() + " checks versions, since its checksVersion() returns true, but it"
                    + " does not implement saveCheckpoint(AgenticScopeKey, AgenticScopeCheckpoint,"
                    + " DefaultAgenticScope, long): the AgenticScope '" + key.memoryId()
                    + "' would be saved without checking that the store still holds its version " + expectedVersion);
        }
        saveCheckpoint(key, checkpoint, agenticScope);
        return true;
    }

    /**
     * Tells whether the scopes saved in this store record the chat memories of their agents, so that a rollback and a
     * fork give each agent the conversation it had at the checkpoint. True by default. Every checkpoint then keeps a
     * copy of those conversations, also after the {@code ChatMemoryStore} of an agent deleted them, which the rules on
     * personal data of an application may not allow. When this is false, a rollback leaves the chat memories as they
     * are, with the messages of the discarded steps, and the agents of a fork start without a conversation. The
     * conversation that a supervisor using its default chat memory saves with its position is left out too, so when it
     * is resumed after a restart it goes on without it.
     * <p>
     * It is only about the chat memories. The state, the agent invocations and the context of a scope are always
     * saved, and they hold what the agents were given and what they answered.
     *
     * @return true if the chat memories of the agents are saved with the checkpoints
     */
    default boolean recordsChatMemories() {
        return true;
    }

    /**
     * Lists all the checkpoints of a scope, with all the values they were saved with. Two of them matter to the
     * framework: the {@link AgenticScopeCheckpoint#source()} of a rollback tells which steps it discarded, and
     * {@link AgenticScopeCheckpoint#compensatedSince()} is what makes a rollback or a fork refuse the checkpoints
     * holding the results of agents whose tools were compensated: without it, or once the store discarded the
     * checkpoint having it, which is the one that ended their call, they are not refused.
     *
     * @param key the key of a scope
     * @return the checkpoints that the store still holds for that scope, in any order, since the framework sorts them
     *         by their id, or an empty list when it holds none
     */
    List<AgenticScopeCheckpoint> checkpoints(AgenticScopeKey key);

    /**
     * Loads the copy of a scope kept as a checkpoint.
     *
     * @param key the key of the scope
     * @param checkpointId the {@link AgenticScopeCheckpoint#id() id} of the checkpoint
     * @return a new instance of the scope as it was saved for that checkpoint, for instance read with
     *         {@link AgenticScopeSerializer#fromJson}, or empty when the store holds no such checkpoint
     */
    Optional<DefaultAgenticScope> loadCheckpoint(AgenticScopeKey key, long checkpointId);
}
