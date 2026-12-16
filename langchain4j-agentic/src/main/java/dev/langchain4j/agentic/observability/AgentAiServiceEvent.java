package dev.langchain4j.agentic.observability;

import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.invocation.LangChain4jManaged;
import dev.langchain4j.observability.api.event.AiServiceEvent;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Notifies an event fired by the AI Service of an LLM-based agent, like a request sent to the model, the response
 * received from it or the execution of a tool, together with the agent that the AI Service belongs to.
 */
public final class AgentAiServiceEvent {

    private final AgentInstance agent;
    private final AiServiceEvent aiServiceEvent;
    private final UUID agentInvocationId;

    /**
     * @param agent the agent whose AI Service fired the event
     * @param aiServiceEvent the event fired by the AI Service
     */
    public AgentAiServiceEvent(AgentInstance agent, AiServiceEvent aiServiceEvent) {
        this(agent, aiServiceEvent, null);
    }

    /**
     * @param agent the agent whose AI Service fired the event
     * @param aiServiceEvent the event fired by the AI Service
     * @param agentInvocationId the {@link AgentRequest#invocationId() id} of the invocation of the agent that the AI
     *                          Service runs for, or {@code null}
     */
    public AgentAiServiceEvent(AgentInstance agent, AiServiceEvent aiServiceEvent, UUID agentInvocationId) {
        this.agent = agent;
        this.aiServiceEvent = aiServiceEvent;
        this.agentInvocationId = agentInvocationId;
    }

    public AgentInstance agent() {
        return agent;
    }

    public AiServiceEvent aiServiceEvent() {
        return aiServiceEvent;
    }

    /**
     * Returns the {@link AgentRequest#invocationId() id} of the invocation of the agent that the AI Service runs for,
     * as opposed to the id of the AI Service invocation itself, which is the {@code invocationId()} of the
     * {@link AiServiceEvent#invocationContext() invocation context} of the event. It is {@code null} when the AI
     * Service does not run for an invocation of this agent, for instance when the agent is called directly from the
     * code of another agent rather than invoked by the agentic system. An agent called again from one of its own tools
     * runs that call on the same handler, so its events carry the id of the outer invocation.
     */
    public UUID agentInvocationId() {
        return agentInvocationId;
    }

    public AgenticScope agenticScope() {
        Map<Class<? extends LangChain4jManaged>, LangChain4jManaged> managedParameters =
                aiServiceEvent.invocationContext().managedParameters();
        return managedParameters == null ? null : (AgenticScope) managedParameters.get(AgenticScope.class);
    }

    public String agentName() {
        return agent.name();
    }

    public String agentId() {
        return agent.agentId();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof AgentAiServiceEvent that
                && Objects.equals(agent, that.agent)
                && Objects.equals(aiServiceEvent, that.aiServiceEvent)
                && Objects.equals(agentInvocationId, that.agentInvocationId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(agent, aiServiceEvent, agentInvocationId);
    }

    @Override
    public String toString() {
        return "AgentAiServiceEvent{agentName='" + (agent == null ? null : agent.name()) + "', eventClass="
                + (aiServiceEvent == null ? null : aiServiceEvent.eventClass().getSimpleName()) + "}";
    }
}
