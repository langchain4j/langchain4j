package dev.langchain4j.agentic.internal;

import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.agentError;

import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.agent.MissingArgumentException;
import dev.langchain4j.agentic.observability.AgentInvocationContext;
import dev.langchain4j.agentic.scope.AgenticScope;

/**
 * Invokes a non-AI agent method having parameters provided by a
 * {@link dev.langchain4j.agentic.declarative.SupplierParameterResolver}: its agent arguments are read from the
 * {@link AgenticScope} as usual, and the resolved values are added to the positional arguments only.
 */
final class ResolvedParametersAgentInvoker extends AbstractAgentInvoker {

    private final ResolvedParameters parameters;

    ResolvedParametersAgentInvoker(InternalAgent agent, ResolvedParameters parameters) {
        super(parameters.method(), agent);
        this.parameters = parameters;
    }

    @Override
    public AgentInvocationArguments toInvocationArguments(AgenticScope agenticScope) throws MissingArgumentException {
        return toInvocationArguments(agenticScope, AgentInvocationContext.childOfCurrent());
    }

    /**
     * Resolves the parameters before the invocation, reporting a failure as a failed invocation of the agent, with
     * the context of the invocation about to start, so that it reaches the listeners as well as the error handler.
     */
    @Override
    public AgentInvocationArguments toInvocationArguments(
            AgenticScope agenticScope, AgentInvocationContext invocationContext) throws MissingArgumentException {
        AgentInvocationArguments agentArguments = AgentUtil.agentInvocationArguments(agenticScope, arguments());
        Object[] positionalArgs;
        try {
            positionalArgs = parameters.arguments(agentArguments.positionalArgs());
        } catch (RuntimeException e) {
            AgentInvocationException failure =
                    new AgentInvocationException("Failed to resolve the parameters of agent '" + name() + "'", e);
            agentError(invocationContext, listener(), agenticScope, this, agentArguments.namedArgs(), failure);
            throw failure;
        }
        return new AgentInvocationArguments(agentArguments.namedArgs(), positionalArgs);
    }

    @Override
    public String toString() {
        return "ResolvedParametersAgentInvoker[" + "method=" + method + ", " + "agent=" + agent + ']';
    }
}
