package dev.langchain4j.agentic.observability;

import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.decision.response.DecisionResponse;
import java.util.Map;
import java.util.Objects;

/**
 * The outcome of an agent invocation, reported to {@link AgentListener#afterAgentInvocation(AgentResponse)}.
 * <p>
 * The constructors not taking an {@link AgentInvocationContext} create one with a fresh id and a {@code null}
 * parent.
 *
 * @param invocationContext the ids of this invocation and of the one that triggered it
 * @param chatRequest the last request sent to the chat model by an AI agent in this invocation, or {@code null}
 *                    for the other kinds of agents and for an AI agent returning a {@code TokenStream}, whose model
 *                    call completes only after the invocation is reported
 * @param chatResponse the last response of the chat model of an AI agent in this invocation, with the token usage
 *                     of all the model calls of the invocation, and their model name only when all of them report
 *                     the same one; {@code null} in the same cases as {@code chatRequest}
 * @param decisionResponse the response of the decision model of a decision agent in this invocation, with its
 *                         answers and their probabilities, or {@code null} for the other kinds of agents
 */
public record AgentResponse(
        AgentInvocationContext invocationContext,
        AgenticScope agenticScope,
        AgentInstance agent,
        Map<String, Object> inputs,
        Object output,
        ChatRequest chatRequest,
        ChatResponse chatResponse,
        DecisionResponse decisionResponse) {

    public AgentResponse {
        Objects.requireNonNull(invocationContext, "invocationContext");
    }

    public AgentResponse(
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output,
            ChatRequest chatRequest,
            ChatResponse chatResponse,
            DecisionResponse decisionResponse) {
        this(
                AgentInvocationContext.root(),
                agenticScope,
                agent,
                inputs,
                output,
                chatRequest,
                chatResponse,
                decisionResponse);
    }

    AgentResponse(AgenticScope agenticScope, AgentInstance agent, Map<String, Object> inputs) {
        this(AgentInvocationContext.root(), agenticScope, agent, inputs);
    }

    AgentResponse(
            AgentInvocationContext invocationContext,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs) {
        this(invocationContext, agenticScope, agent, inputs, null, null, null, null);
    }

    AgentResponse(AgenticScope agenticScope, AgentInstance agent, Map<String, Object> inputs, Object output) {
        this(AgentInvocationContext.root(), agenticScope, agent, inputs, output);
    }

    AgentResponse(
            AgentInvocationContext invocationContext,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output) {
        this(invocationContext, agenticScope, agent, inputs, output, null, null, null);
    }

    public AgentResponse(
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output,
            ChatRequest chatRequest,
            ChatResponse chatResponse) {
        this(AgentInvocationContext.root(), agenticScope, agent, inputs, output, chatRequest, chatResponse, null);
    }

    AgentResponse(
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output,
            DecisionResponse decisionResponse) {
        this(AgentInvocationContext.root(), agenticScope, agent, inputs, output, decisionResponse);
    }

    AgentResponse(
            AgentInvocationContext invocationContext,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output,
            DecisionResponse decisionResponse) {
        this(invocationContext, agenticScope, agent, inputs, output, null, null, decisionResponse);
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
