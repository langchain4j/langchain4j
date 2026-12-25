package dev.langchain4j.agentic.internal;

import dev.langchain4j.agentic.agent.MissingArgumentException;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.PendingAsyncInvocation;
import dev.langchain4j.internal.Utils;
import dev.langchain4j.invocation.LangChain4jManaged;
import java.util.HashMap;
import java.util.Map;

/**
 * Wraps an existing {@link AgentInvoker} to inject a specific item from a collection
 * into the agent's invocation arguments. Each instance represents one element of a
 * parallel mapper execution, with a unique name, agentId, and outputKey.
 */
public class MapperAgentInvoker extends AbstractAgentInvoker {

    private final AgentInvoker delegate;
    private final Object item;
    private final String injectionKey;
    private final String instanceName;
    private final String instanceAgentId;
    private final String instanceOutputKey;

    public MapperAgentInvoker(AgentInvoker delegate, Object item, int instanceIndex, String outputKeyPrefix) {
        super(delegate.method(), delegate);
        this.delegate = delegate;
        this.item = item;
        this.injectionKey = itemArgumentName(delegate);
        this.instanceName = delegate.name() + "_" + instanceIndex;
        this.instanceAgentId = delegate.agentId() + "_" + instanceIndex;
        this.instanceOutputKey = outputKeyPrefix + "_" + instanceIndex;
    }

    /**
     * The item is passed to the first argument of the subagent that is not provided by the framework, like its
     * {@link AgenticScope} or its memory id, whose names start with {@code @}, so that such an argument can come first.
     */
    static String itemArgumentName(AgentInvoker delegate) {
        return delegate.arguments().stream()
                .map(AgentArgument::name)
                .filter(name -> !name.startsWith("@"))
                .findFirst()
                .orElse(null);
    }

    @Override
    public String name() {
        return instanceName;
    }

    @Override
    public String agentId() {
        return instanceAgentId;
    }

    @Override
    public String outputKey() {
        return instanceOutputKey;
    }

    /**
     * An instance is created by the planner of its mapper for one item, so it is not in the tree of the agentic
     * system: the agent to invoke again is the one it wraps, with the arguments of the instance, which hold its item.
     */
    @Override
    public PendingAsyncInvocation asyncInvocation(Map<String, Object> arguments, boolean compensated, long order) {
        return new PendingAsyncInvocation(
                Utils.randomUUID(),
                agent.agentId(),
                agentId(),
                name(),
                outputKey(),
                new HashMap<>(arguments),
                compensated,
                order);
    }

    @Override
    public AgentInstance mappedAgent() {
        return delegate;
    }

    @Override
    public AgentInvocationArguments toInvocationArguments(AgenticScope agenticScope) throws MissingArgumentException {
        if (injectionKey == null) {
            return AgentUtil.agentInvocationArguments(agenticScope, arguments());
        }
        return AgentUtil.agentInvocationArguments(agenticScope, arguments(), Map.of(injectionKey, item));
    }

    /**
     * A mapped copy also registers itself as the {@link CurrentAgentInvocation}, so that the tool executions
     * of the shared subagent are reported for this copy and not for the plain subagent.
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
     * Whether this copy runs {@code agent}: the delegate chain ends at the invoker of that agent. The id of this copy
     * itself is never compared, since agent ids are user-chosen names: an id like {@code report_2} can be a sibling
     * agent and not a copy of {@code report}.
     */
    boolean isCopyOf(AgentInstance agent) {
        if (delegate instanceof MapperAgentInvoker mapperDelegate) {
            return mapperDelegate.isCopyOf(agent);
        }
        return delegate instanceof AbstractAgentInvoker invoker && isSameAgent(invoker.agent, agent);
    }

    /**
     * Whether the two are the same agent, with the same id under the same parent. They are not always the same object:
     * {@code agent} can be the proxy of the subagent, an object created for it by an integration, or a copy built
     * again for each scope. The parent is compared because a tool can invoke an agent of another agentic system that
     * has the same id.
     */
    static boolean isSameAgent(AgentInstance candidate, AgentInstance agent) {
        return candidate.agentId().equals(agent.agentId()) && candidate.parent() == agent.parent();
    }
}
