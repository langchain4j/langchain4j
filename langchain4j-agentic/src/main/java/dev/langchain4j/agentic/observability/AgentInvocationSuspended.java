package dev.langchain4j.agentic.observability;

import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Notifies that an agent invocation ended because it suspended the agentic system, waiting for a human in the loop: it
 * ends the invocation started by the {@link AgentRequest} with the same {@link #invocationId() id}, and resuming the
 * system starts new invocations.
 */
public final class AgentInvocationSuspended {

    private final AgenticScope agenticScope;
    private final AgentInstance agent;
    private final Map<String, Object> inputs;
    private final UUID invocationId;

    /**
     * @param agenticScope the scope of the suspended agentic system
     * @param agent the agent whose invocation is suspended
     * @param inputs the inputs of the suspended invocation
     * @param invocationId the {@link AgentRequest#invocationId() id} of the suspended invocation
     */
    public AgentInvocationSuspended(
            AgenticScope agenticScope, AgentInstance agent, Map<String, Object> inputs, UUID invocationId) {
        this.agenticScope = agenticScope;
        this.agent = agent;
        this.inputs = inputs;
        this.invocationId = invocationId;
    }

    public AgenticScope agenticScope() {
        return agenticScope;
    }

    public AgentInstance agent() {
        return agent;
    }

    public Map<String, Object> inputs() {
        return inputs;
    }

    public UUID invocationId() {
        return invocationId;
    }

    public String agentName() {
        return agent.name();
    }

    public String agentId() {
        return agent.agentId();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof AgentInvocationSuspended that
                && Objects.equals(agenticScope, that.agenticScope)
                && Objects.equals(agent, that.agent)
                && Objects.equals(inputs, that.inputs)
                && Objects.equals(invocationId, that.invocationId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(agenticScope, agent, inputs, invocationId);
    }

    @Override
    public String toString() {
        return "AgentInvocationSuspended{agentName='" + (agent == null ? null : agent.name()) + "', invocationId="
                + invocationId + "}";
    }
}
