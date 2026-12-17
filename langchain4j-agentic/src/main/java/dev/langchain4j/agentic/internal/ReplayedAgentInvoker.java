package dev.langchain4j.agentic.internal;

import dev.langchain4j.agentic.agent.MissingArgumentException;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.PendingAsyncInvocation;
import dev.langchain4j.invocation.LangChain4jManaged;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Wraps the {@link AgentInvoker} of an agent to invoke it again for an asynchronous invocation that was lost, with
 * the name, the id and the output key that the invocation had, and with the arguments it was given. When it fails and
 * the error handler retries it, it reads its arguments from the scope, as the retry of any invocation does.
 */
final class ReplayedAgentInvoker extends AbstractAgentInvoker {

    private final AgentInvoker delegate;
    private final PendingAsyncInvocation invocation;
    // whether the recorded arguments were used: on the thread submitting the agent, while a retry is on its own one
    private volatile boolean invoked;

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
    public String asyncInvocationId() {
        return invocation.id();
    }

    @Override
    public boolean replaysRecordedArguments() {
        return invocation.arguments() != null;
    }

    /**
     * The recorded arguments the first time, then the ones that are in the scope, where an error handler may have
     * fixed them before retrying. A mapped copy is given its item every time, since only its record has it. An
     * invocation with no recorded arguments is the one of an agent that reads the scope itself, which it does again
     * on the scope as it is now.
     */
    @Override
    public AgentInvocationArguments toInvocationArguments(AgenticScope agenticScope) throws MissingArgumentException {
        if (invocation.arguments() == null) {
            return delegate.toInvocationArguments(agenticScope);
        }
        Map<String, Object> recorded = invoked ? recordedItem() : invocation.arguments();
        invoked = true;
        return delegate.toInvocationArguments(agenticScope, recorded);
    }

    private Map<String, Object> recordedItem() {
        boolean mappedCopy = !invocation.targetAgentId().equals(invocation.agentId());
        String item = mappedCopy ? MapperAgentInvoker.itemArgumentName(delegate) : null;
        return item != null && invocation.arguments().containsKey(item)
                ? Collections.singletonMap(item, invocation.arguments().get(item))
                : Map.of();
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
