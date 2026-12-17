package dev.langchain4j.agentic.internal;

import dev.langchain4j.Internal;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.LangChain4jManaged;
import java.util.Map;

/**
 * The agent instance of one invocation, as reported to its listeners before and after the invocation. The invoker
 * of the agent puts it, next to the {@code AgenticScope}, in the {@link LangChain4jManaged} parameters of the
 * invocation, so that the tool executions of the agent are reported for the instance that is actually running.
 * <p>
 * This matters for a parallel mapper: each copy of its subagent runs under its own agent id
 * ({@code <agentId>_<index>}), but the tool events are fired by the AI service of the shared subagent, which only
 * knows the plain agent id. Without the instance of the running copy, a listener such as the
 * {@code AgentMonitor} cannot tell the copies apart and drops their tool executions.
 */
@Internal
public final class CurrentAgentInvocation implements LangChain4jManaged {

    private final AgentInstance agent;

    public CurrentAgentInvocation(AgentInstance agent) {
        this.agent = agent;
    }

    public AgentInstance agent() {
        return agent;
    }

    /**
     * @return the name of the argument that holds the item of a parallel mapper, when the invocation running on this
     *         thread is the one of a copy of its subagent, {@code null} otherwise
     */
    static String mappedArgument() {
        CurrentAgentInvocation current = LangChain4jManaged.current(CurrentAgentInvocation.class);
        return current != null && current.agent instanceof MapperAgentInvoker mapper
                ? MapperAgentInvoker.itemArgumentName(mapper)
                : null;
    }

    /**
     * Returns the agent instance a tool execution of {@code agent} must be reported for: the running
     * parallel mapper copy when it is a copy of {@code agent}, also when that copy is invoked again because its
     * asynchronous invocation was lost, and {@code agent} itself otherwise, for instance when the agent was invoked
     * directly, without an invoker, or from inside another agent.
     */
    public static AgentInstance resolve(AgentInstance agent, InvocationContext invocationContext) {
        if (invocationContext == null) {
            return agent;
        }
        Map<Class<? extends LangChain4jManaged>, LangChain4jManaged> managedParameters =
                invocationContext.managedParameters();
        if (managedParameters == null
                || !(managedParameters.get(CurrentAgentInvocation.class) instanceof CurrentAgentInvocation current)) {
            return agent;
        }
        if (current.agent instanceof ReplayedAgentInvoker replayed) {
            return replayed.isReplayOf(agent) ? replayed : agent;
        }
        return current.agent instanceof MapperAgentInvoker mapper && mapper.isCopyOf(agent) ? mapper : agent;
    }
}
