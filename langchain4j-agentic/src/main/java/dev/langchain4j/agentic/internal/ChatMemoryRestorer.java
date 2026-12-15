package dev.langchain4j.agentic.internal;

import dev.langchain4j.Internal;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;

/**
 * Implemented by the agents that keep a chat memory for an {@link DefaultAgenticScope}, and by the agentic systems
 * having such agents, so that a scope rolled back to one of its checkpoints, or forked from one, gets the chat
 * memories that were recorded in it.
 */
@Internal
public interface ChatMemoryRestorer {

    /**
     * Makes the chat memory that this agent keeps for the given scope the one recorded in that scope: its messages
     * become the recorded ones, under the memory id of the scope, or under the id recorded for an invocation that used
     * another one, and a chat memory that the scope has no record of is removed. An agentic system does it for its own planner and for each of its agents.
     */
    void restoreChatMemory(DefaultAgenticScope agenticScope);
}
