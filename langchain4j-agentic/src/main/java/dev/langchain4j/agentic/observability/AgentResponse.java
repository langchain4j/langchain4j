package dev.langchain4j.agentic.observability;

import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.decision.response.DecisionResponse;
import java.util.Map;
import java.util.UUID;

/**
 * The outcome of an agent invocation, reported to {@link AgentListener#afterAgentInvocation(AgentResponse)}.
 *
 * @param chatRequest the last request sent to the chat model by an AI agent in this invocation, or {@code null}
 *                    for the other kinds of agents and for an AI agent returning a {@code TokenStream}, whose model
 *                    call completes only after the invocation is reported
 * @param chatResponse the last response of the chat model of an AI agent in this invocation, with the token usage
 *                     of all the model calls of the invocation, and their model name only when all of them report
 *                     the same one; {@code null} in the same cases as {@code chatRequest}
 * @param decisionResponse the response of the decision model of a decision agent in this invocation, with its
 *                         answers and their probabilities, or {@code null} for the other kinds of agents
 * @param invocationId the {@link AgentRequest#invocationId() id} of this invocation
 */
public record AgentResponse(
        AgenticScope agenticScope,
        AgentInstance agent,
        Map<String, Object> inputs,
        Object output,
        ChatRequest chatRequest,
        ChatResponse chatResponse,
        DecisionResponse decisionResponse,
        UUID invocationId) {

    AgentResponse(AgenticScope agenticScope, AgentInstance agent, Map<String, Object> inputs) {
        this(agenticScope, agent, inputs, null, null, null, null, null);
    }

    AgentResponse(AgenticScope agenticScope, AgentInstance agent, Map<String, Object> inputs, Object output) {
        this(agenticScope, agent, inputs, output, null, null, null, null);
    }

    public AgentResponse(
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output,
            ChatRequest chatRequest,
            ChatResponse chatResponse,
            DecisionResponse decisionResponse) {
        this(agenticScope, agent, inputs, output, chatRequest, chatResponse, decisionResponse, null);
    }

    public AgentResponse(
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output,
            ChatRequest chatRequest,
            ChatResponse chatResponse) {
        this(agenticScope, agent, inputs, output, chatRequest, chatResponse, null, null);
    }

    AgentResponse(
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output,
            DecisionResponse decisionResponse) {
        this(agenticScope, agent, inputs, output, null, null, decisionResponse, null);
    }

    public String agentName() {
        return agent.name();
    }

    public String agentId() {
        return agent.agentId();
    }
}
