package dev.langchain4j.agentic.internal;

import dev.langchain4j.agentic.observability.AgentInvocationContext;
import dev.langchain4j.agentic.scope.AgentInvocation;

public interface PlannerExecutor {

    void onSubagentInvoked(AgentInvocation agentInvocation);

    default void onSubagentSuspended() {}

    boolean propagateStreaming();

    /**
     * @return the context of the invocation of this planner, the parent of the invocations of its subagents, or
     *         {@code null} if it is unknown, in which case its subagents are reported as root invocations
     */
    default AgentInvocationContext invocationContext() {
        return null;
    }
}
