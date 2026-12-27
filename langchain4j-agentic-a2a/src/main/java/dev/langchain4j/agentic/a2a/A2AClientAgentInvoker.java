package dev.langchain4j.agentic.a2a;

import static dev.langchain4j.agentic.internal.AgentUtil.agentInvocationArguments;
import static dev.langchain4j.agentic.internal.AgentUtil.argumentsFromMethod;
import static dev.langchain4j.agentic.internal.AgentUtil.untypedAgentInvocationArguments;

import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.agent.MissingArgumentException;
import dev.langchain4j.agentic.internal.AgentInvocationArguments;
import dev.langchain4j.agentic.internal.AgentInvoker;
import dev.langchain4j.agentic.internal.InternalAgent;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentCondition;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.service.ParameterNameResolver;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class A2AClientAgentInvoker implements AgentInvoker {

    private String agentId;
    private final List<AgentArgument> arguments;

    private final A2AClientInstance a2AClientInstance;

    private final Method method;

    private InternalAgent parent;

    public A2AClientAgentInvoker(A2AClientInstance a2AClientInstance, Method method) {
        this.method = method;
        this.a2AClientInstance = a2AClientInstance;
        this.agentId = name();
        this.arguments = arguments(a2AClientInstance);
    }

    /**
     * Builds the argument list for the agent method.
     *
     * <p>All three A2A protocol annotation types ({@link A2ATenantId}, {@link A2AContextId},
     * {@link A2ATaskId}) are marked optional so they resolve gracefully at invocation time:
     * context and task IDs fall back to {@code null} when absent from scope; a tenant arg
     * falls back to its {@code defaultValue} when absent from scope.
     *
     * <p>When a tenant is pre-configured on the client, the tenant arg is mapped to an
     * {@link AgentArgument} carrying the configured value as its {@code defaultValue}.
     * The arg is intentionally kept in the list: removing it would shorten the positional
     * array and cause {@link java.lang.reflect.Method#invoke} to fail with a wrong argument
     * count. The pre-configured value is used at invocation time unless the scope already
     * contains a value for that argument, in which case the scope value takes precedence.
     */
    private List<AgentArgument> arguments(A2AClientInstance a2AClientInstance) {
        if (isUntyped()) {
            return Stream.of(a2AClientInstance.inputKeys())
                    .map(input -> new AgentArgument(Object.class, input))
                    .toList();
        }
        Set<String> tenantArgNames = Stream.of(method.getParameters())
                .filter(p -> p.isAnnotationPresent(A2ATenantId.class) && ParameterNameResolver.hasName(p))
                .map(ParameterNameResolver::name)
                .collect(Collectors.toSet());
        Set<String> optionalProtocolArgs = Stream.concat(
                        tenantArgNames.stream(),
                        Stream.of(method.getParameters())
                                .filter(p -> (p.isAnnotationPresent(A2AContextId.class)
                                                || p.isAnnotationPresent(A2ATaskId.class))
                                        && ParameterNameResolver.hasName(p))
                                .map(ParameterNameResolver::name))
                .collect(Collectors.toSet());
        if (a2AClientInstance.tenant() != null) {
            String configuredTenant = a2AClientInstance.tenant();
            return argumentsFromMethod(method, optionalProtocolArgs).stream()
                    .map(arg -> tenantArgNames.contains(arg.name())
                            ? new AgentArgument(arg.type(), arg.name(), configuredTenant, true, arg.description())
                            : arg)
                    .toList();
        }
        return argumentsFromMethod(method, optionalProtocolArgs);
    }

    @Override
    public String name() {
        return a2AClientInstance.name();
    }

    @Override
    public String agentId() {
        return agentId;
    }

    @Override
    public String description() {
        return a2AClientInstance.description();
    }

    @Override
    public Class<?> type() {
        return Object.class;
    }

    @Override
    public Class<? extends Planner> plannerType() {
        return null;
    }

    @Override
    public Type outputType() {
        return Object.class;
    }

    @Override
    public String outputKey() {
        return a2AClientInstance.outputKey();
    }

    @Override
    public boolean async() {
        return a2AClientInstance.async();
    }

    @Override
    public Method method() {
        return method;
    }

    @Override
    public AgentCondition activationCondition() {
        return a2AClientInstance.activationCondition();
    }

    @Override
    public List<AgentArgument> arguments() {
        return arguments;
    }

    @Override
    public List<AgentInstance> subagents() {
        return List.of();
    }

    @Override
    public AgentInvocationArguments toInvocationArguments(AgenticScope agenticScope) {
        if (isUntyped()) {
            for (AgentArgument argument : arguments) {
                if (!argument.isOptional() && agenticScope.readState(argument.name()) == null) {
                    throw new MissingArgumentException(argument.name());
                }
            }
            return untypedAgentInvocationArguments(agenticScope);
        }
        return agentInvocationArguments(agenticScope, arguments);
    }

    /**
     * A typed agent is invoked again with the arguments it was given, which hold the item of a mapped copy, an
     * untyped one reads them from the scope.
     */
    @Override
    public boolean replaysRecordedArguments() {
        return !isUntyped();
    }

    @Override
    public AgentInvocationArguments toInvocationArguments(
            AgenticScope agenticScope, Map<String, Object> recordedArguments) {
        return isUntyped()
                ? toInvocationArguments(agenticScope)
                : agentInvocationArguments(agenticScope, arguments, recordedArguments);
    }

    private boolean isUntyped() {
        return method.getDeclaringClass() == UntypedAgent.class;
    }

    @Override
    public AgentListener listener() {
        return a2AClientInstance.listener();
    }

    @Override
    public AgenticSystemTopology topology() {
        return a2AClientInstance.topology();
    }

    @Override
    public AgentInstance parent() {
        return parent;
    }

    /**
     * Gives access to the wrapped A2A client agent, for instance to fetch its agent card before the first invocation
     * of the declarative agentic system containing it: {@code subagent.as(A2AClientInstance.class).agentCard()}.
     */
    @Override
    public <T extends AgentInstance> T as(Class<T> agentInstanceClass) {
        if (agentInstanceClass.isInstance(a2AClientInstance)) {
            return agentInstanceClass.cast(a2AClientInstance);
        }
        return AgentInvoker.super.as(agentInstanceClass);
    }

    @Override
    public void setParent(InternalAgent parent) {
        this.parent = parent;
        if (parent != null) {
            registerInheritedParentListener(parent.listener());
        }
    }

    @Override
    public void registerInheritedParentListener(AgentListener parentListener) {
        a2AClientInstance.registerInheritedParentListener(parentListener);
    }

    @Override
    public void appendId(String idSuffix) {
        this.agentId = this.agentId + idSuffix;
    }
}
