package dev.langchain4j.agentic.internal;

import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.planner.AgentInstance;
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
}
