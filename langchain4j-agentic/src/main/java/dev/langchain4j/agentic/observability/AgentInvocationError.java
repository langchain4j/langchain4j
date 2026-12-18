package dev.langchain4j.agentic.observability;

import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import java.util.Map;
import java.util.Objects;

/**
 * The failure of an agent invocation, reported to {@link AgentListener#onAgentInvocationError(AgentInvocationError)}.
 * <p>
 * The constructors not taking an {@link AgentInvocationContext} create one with a fresh id and a {@code null}
 * parent.
 *
 * @param invocationContext the ids of this invocation and of the one that triggered it
 */
public record AgentInvocationError(
        AgentInvocationContext invocationContext,
        AgenticScope agenticScope,
        AgentInstance agent,
        Map<String, Object> inputs,
        Throwable error) {

    public AgentInvocationError {
        Objects.requireNonNull(invocationContext, "invocationContext");
    }

    public AgentInvocationError(
            AgenticScope agenticScope, AgentInstance agent, Map<String, Object> inputs, Throwable error) {
        this(AgentInvocationContext.root(), agenticScope, agent, inputs, error);
    }

    /**
     * @return the unique id of this invocation, the same for its {@link AgentRequest}, {@link AgentResponse} and
     *         {@link AgentInvocationError}; a retry is a new invocation with a new id
     */
    public String invocationId() {
        return invocationContext.invocationId();
    }

    /**
     * @return the id of the invocation of the workflow or pattern that invoked the agent, or of the agent running
     *         on the calling thread when a root agent is invoked on the thread of another agent, for instance
     *         from a tool run on that agent's thread; {@code null} for a root invocation with no enclosing invocation
     */
    public String parentInvocationId() {
        return invocationContext.parentInvocationId();
    }

    public String agentName() {
        return agent.name();
    }

    public String agentId() {
        return agent.agentId();
    }
}
