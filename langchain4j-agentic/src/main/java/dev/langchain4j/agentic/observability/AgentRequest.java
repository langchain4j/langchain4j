package dev.langchain4j.agentic.observability;

import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import java.util.Map;
import java.util.UUID;

/**
 * The start of an agent invocation, reported to {@link AgentListener#beforeAgentInvocation(AgentRequest)}.
 *
 * @param invocationId identifies this invocation of the agent: the {@link AgentResponse}, {@link AgentInvocationError}
 *                     or {@link AgentInvocationSuspended} ending it, and the {@link AgentAiServiceEvent}s and
 *                     {@link PlannerModelResponse}s reported while it runs, carry the same one
 */
public record AgentRequest(
        AgenticScope agenticScope, AgentInstance agent, Map<String, Object> inputs, UUID invocationId) {

    public AgentRequest(AgenticScope agenticScope, AgentInstance agent, Map<String, Object> inputs) {
        this(agenticScope, agent, inputs, null);
    }

    public String agentName() {
        return agent.name();
    }

    public String agentId() {
        return agent.agentId();
    }
}
