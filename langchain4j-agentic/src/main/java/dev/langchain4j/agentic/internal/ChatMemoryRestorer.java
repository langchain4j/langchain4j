package dev.langchain4j.agentic.internal;

import dev.langchain4j.Internal;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;

/**
 * Gives an agent the chat memory recorded for it in a scope that was rolled back to one of its checkpoints, or forked
 * from one. The ones of the agents of an agentic system are in {@link InternalAgent#chatMemoryRestorers}.
 */
@Internal
public interface ChatMemoryRestorer {

    /**
     * @return the id that the chat memory of the agent is recorded under in the scope
     */
    String agentId();

    /**
     * Makes the chat memory that this agent keeps for the given scope the one recorded in that scope: its messages
     * become the recorded ones, under the memory id of the scope, or under the id recorded for an invocation that used
     * another one, and a chat memory that the scope has no record of is removed.
     */
    void restoreChatMemory(DefaultAgenticScope agenticScope);
}
