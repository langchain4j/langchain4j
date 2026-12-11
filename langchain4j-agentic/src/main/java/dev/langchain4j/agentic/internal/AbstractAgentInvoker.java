package dev.langchain4j.agentic.internal;

import dev.langchain4j.agentic.planner.AgentCondition;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Objects;
import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.agent.MissingArgumentException;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;

public abstract class AbstractAgentInvoker implements AgentInvoker, InternalAgent {
    protected final Method method;
    protected final InternalAgent agent;
    // the workflow invoking the agent with this invoker, while the agent only knows the last workflow that got it
    private InternalAgent parent;

    protected AbstractAgentInvoker(Method method, InternalAgent agent) {
        this.method = method;
        this.agent = agent;
    }

    @Override
    public Class<?> type() {
        return agent.type();
    }

    @Override
    public Class<? extends Planner> plannerType() {
        return agent.plannerType();
    }

    @Override
    public String name() {
        return agent.name();
    }

    @Override
    public String agentId() {
        return agent.agentId();
    }

    @Override
    public String description() {
        return agent.description();
    }

    @Override
    public Type outputType() {
        return agent.outputType();
    }

    @Override
    public String outputKey() {
        return agent.outputKey();
    }

    @Override
    public List<AgentArgument> arguments() {
        return agent.arguments();
    }

    @Override
    public List<AgentInstance> subagents() {
        return agent.subagents();
    }

    @Override
    public boolean async() {
        return agent.async();
    }

    @Override
    public boolean optional() {
        return agent.optional();
    }

    @Override
    public AgentCondition activationCondition() {
        return agent.activationCondition();
    }

    @Override
    public AgentInvocationArguments toInvocationArguments(AgenticScope agenticScope) throws MissingArgumentException {
        return AgentUtil.agentInvocationArguments(agenticScope, arguments());
    }

    @Override
    public Object invoke(final DefaultAgenticScope agenticScope, final Object agent, final AgentInvocationArguments args) throws AgentInvocationException {
        return AgentInvoker.super.invoke(agenticScope, agent, args);
    }

    @Override
    public AgentListener listener() {
        return agent.listener();
    }

    @Override
    public AgenticSystemTopology topology() {
        return agent.topology();
    }

    @Override
    public Method method() {
        return method;
    }

    @Override
    public AgentInstance parent() {
        return agent.parent();
    }

    @Override
    public <T extends AgentInstance> T as(Class<T> agentInstanceClass) {
        return agent.as(agentInstanceClass);
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == this) return true;
        if (obj == null || obj.getClass() != this.getClass()) return false;
        var that = (AbstractAgentInvoker) obj;
        return Objects.equals(this.method, that.method) &&
                Objects.equals(this.agent, that.agent);
    }

    @Override
    public int hashCode() {
        return Objects.hash(method, agent);
    }

    @Override
    public String toString() {
        return "MethodAgentInvoker[" +
                "method=" + method + ", " +
                "agentInstance=" + agent + ']';
    }

    @Override
    public boolean compensateOnError() {
        return agent.compensateOnError();
    }

    @Override
    public boolean compensatedByParent() {
        if (parent != null) {
            return parent.compensateOnError();
        }
        // an invoker wrapping another one, like the one of an item of a parallel mapper, has no parent of its own
        return agent instanceof AgentInvoker invoker ? invoker.compensatedByParent() : agent.compensateOnError();
    }

    @Override
    public void enableCrossAgentCompensation() {
        agent.enableCrossAgentCompensation();
    }

    @Override
    public void setParent(InternalAgent parent) {
        this.parent = parent;
        agent.setParent(parent);
    }

    @Override
    public void registerInheritedParentListener(AgentListener parentListener) {
        agent.registerInheritedParentListener(parentListener);
    }

    @Override
    public void appendId(String idSuffix) {
        agent.appendId(idSuffix);
    }
}
