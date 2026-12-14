package dev.langchain4j.agentic.internal;

import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgentInvocation;

public interface PlannerExecutor {

    void onSubagentInvoked(AgentInvocation agentInvocation);

    /**
     * Notifies that an asynchronous subagent was submitted, which is when its planner moves past it, with the
     * action that makes the scope track its pending invocation. An implementation that saves the scope runs that
     * action together with the saving of the state of its planner, so that no saved copy has one without the other:
     * a copy with the state alone would lose the agent when it is resumed, and one with the invocation alone would
     * run it twice.
     */
    default void onAsyncSubagentSubmitted(AgentInvocation agentInvocation, Runnable trackInvocation) {
        trackInvocation.run();
        onSubagentInvoked(agentInvocation);
    }

    /**
     * Notifies that the given subagent suspended the agentic system.
     */
    default void onSubagentSuspended(AgentInstance subagent) {}

    boolean propagateStreaming();
}
