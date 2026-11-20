package dev.langchain4j.agentic.observability;

import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import java.util.Map;
import java.util.UUID;

/**
 * The failure of an agent invocation, reported to {@link AgentListener#onAgentInvocationError(AgentInvocationError)}.
 *
 * @param invocationId the {@link AgentRequest#invocationId() id} of the failed invocation, or {@code null} when the
 *                     agent failed before being invoked, for instance because its activation condition threw, in
 *                     which case no {@link AgentRequest} was reported for it
 */
public record AgentInvocationError(
        AgenticScope agenticScope,
        AgentInstance agent,
        Map<String, Object> inputs,
        Throwable error,
        UUID invocationId) {

    public AgentInvocationError(
            AgenticScope agenticScope, AgentInstance agent, Map<String, Object> inputs, Throwable error) {
        this(agenticScope, agent, inputs, error, null);
    }

    public String agentName() {
        return agent.name();
    }

    public String agentId() {
        return agent.agentId();
    }
}
