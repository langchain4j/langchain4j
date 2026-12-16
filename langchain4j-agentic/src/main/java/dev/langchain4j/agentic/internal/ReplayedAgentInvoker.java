package dev.langchain4j.agentic.internal;

import dev.langchain4j.agentic.agent.MissingArgumentException;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.PendingAsyncInvocation;
import dev.langchain4j.invocation.LangChain4jManaged;
import java.util.HashMap;
import java.util.Map;

/**
 * Wraps the {@link AgentInvoker} of an agent to invoke it again for an asynchronous invocation that was lost, with
 * the name, the id and the output key that the invocation had, and with the arguments it was given.
 */
final class ReplayedAgentInvoker extends AbstractAgentInvoker {

    private final AgentInvoker delegate;
    private final PendingAsyncInvocation invocation;

    ReplayedAgentInvoker(AgentInvoker delegate, PendingAsyncInvocation invocation) {
        super(delegate.method(), delegate);
        this.delegate = delegate;
        this.invocation = invocation;
    }

    @Override
    public String name() {
        return invocation.agentName();
    }

    @Override
    public String agentId() {
        return invocation.agentId();
    }

    @Override
    public String outputKey() {
        return invocation.outputKey();
    }

    @Override
    public String asyncReplayTargetId() {
        return invocation.targetAgentId();
    }

    @Override
    public boolean replaysRecordedArguments() {
        return invocation.arguments() != null;
    }

    /**
     * An invocation with no recorded arguments is the one of an agent that reads the scope itself, which it does
     * again on the scope as it is now.
     */
    @Override
    public AgentInvocationArguments toInvocationArguments(AgenticScope agenticScope) throws MissingArgumentException {
        return invocation.arguments() == null
                ? delegate.toInvocationArguments(agenticScope)
                : delegate.toInvocationArguments(agenticScope, invocation.arguments());
    }

    /**
     * Registers itself as the {@link CurrentAgentInvocation}, as a {@link MapperAgentInvoker} does: when the
     * invocation that was lost was the one of a mapped copy, this is that copy, with its agent id.
     */
    @Override
    public Map<Class<? extends LangChain4jManaged>, LangChain4jManaged> managedParameters(
            DefaultAgenticScope agenticScope, AgentModelResponse modelResponse, boolean compensated) {
        Map<Class<? extends LangChain4jManaged>, LangChain4jManaged> managedParameters =
                new HashMap<>(super.managedParameters(agenticScope, modelResponse, compensated));
        managedParameters.put(CurrentAgentInvocation.class, new CurrentAgentInvocation(this));
        return managedParameters;
    }

    /**
     * Whether this invokes {@code agent} again, see {@link MapperAgentInvoker#isCopyOf(AgentInstance)}.
     */
    boolean isReplayOf(AgentInstance agent) {
        return delegate instanceof AbstractAgentInvoker invoker && MapperAgentInvoker.isSameAgent(invoker.agent, agent);
    }
}
