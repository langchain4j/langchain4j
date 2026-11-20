package dev.langchain4j.agentic.internal;

import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import java.util.List;
import java.util.UUID;

public interface InternalAgent extends AgentInstance {

    void setParent(InternalAgent parent);

    void registerInheritedParentListener(AgentListener parentListener);

    void appendId(String idSuffix);

    default void setAgentId(String agentId) {}

    AgentListener listener();

    /**
     * Returns the id of a new invocation of this agent, or {@code null} when it has no listener to notify of it.
     */
    default UUID newInvocationId() {
        return listener() == null ? null : UUID.randomUUID();
    }

    default boolean allowStreamingOutput() {
        throw new UnsupportedOperationException();
    }

    default boolean allowChatMemory() {
        return true;
    }

    default boolean compensateOnError() {
        return false;
    }

    default void enableCrossAgentCompensation() {}

    /**
     * @return this agent when it is asked for as an {@code InternalAgent}. The object that an integration creates for
     *         an agent delegates this method to the agent it was created for, so it answers with that one
     */
    @Override
    default <T extends AgentInstance> T as(Class<T> agentInstanceClass) {
        return agentInstanceClass == InternalAgent.class
                ? agentInstanceClass.cast(this)
                : AgentInstance.super.as(agentInstanceClass);
    }

    /**
     * Returns what gives this agent, or the agents that it is made of, the chat memories recorded in the given scope.
     * The default implementation is the one of an agent without a chat memory, which has none, and of the object
     * that an integration creates for an agent, which has the ones of the agent it was created for: an integration
     * does not have to implement this method.
     */
    default List<ChatMemoryRestorer> chatMemoryRestorers(DefaultAgenticScope agenticScope) {
        InternalAgent agent = as(InternalAgent.class);
        return agent == this ? List.of() : agent.chatMemoryRestorers(agenticScope);
    }
}
