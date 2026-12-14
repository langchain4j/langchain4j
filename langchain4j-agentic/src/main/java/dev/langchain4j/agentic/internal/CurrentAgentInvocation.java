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
     * Returns the agent instance a tool execution of {@code agent} must be reported for: the instance running in
     * {@code invocationContext} when it is a parallel mapper copy of {@code agent}, whose agent id is the plain
     * one followed by one {@code _<index>} suffix per mapper level, and {@code agent} itself otherwise, for
     * instance when the agent was invoked directly, without an invoker, or from inside another agent.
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
        AgentInstance running = current.agent();
        if (running == agent || isMapperCopyOf(running.agentId(), agent.agentId())) {
            return running;
        }
        return agent;
    }

    private static boolean isMapperCopyOf(String runningAgentId, String agentId) {
        if (runningAgentId == null || agentId == null || !runningAgentId.startsWith(agentId + "_")) {
            return false;
        }
        String suffix = runningAgentId.substring(agentId.length());
        return suffix.matches("(_[0-9]+)+");
    }
}
