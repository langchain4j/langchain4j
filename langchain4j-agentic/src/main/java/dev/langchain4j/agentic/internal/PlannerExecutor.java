package dev.langchain4j.agentic.internal;

import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgentInvocation;

public interface PlannerExecutor {

    /**
     * Notifies that a subagent was invoked, or submitted when it is asynchronous, which is when its planner moves
     * past it.
     *
     * @param settleInvocation what the scope still has to do for that invocation, like tracking the pending one of
     *        an asynchronous agent. An implementation that saves the scope runs it together with the saving of the
     *        state of its planner, so that no saved copy has one without the other: a copy with the state alone
     *        would lose an asynchronous agent when it is resumed, and one with its invocation alone would run it
     *        twice
     */
    void onSubagentInvoked(AgentInvocation agentInvocation, Runnable settleInvocation);

    /**
     * Notifies that the given subagent suspended the agentic system.
     */
    default void onSubagentSuspended(AgentInstance subagent) {}

    boolean propagateStreaming();
}
