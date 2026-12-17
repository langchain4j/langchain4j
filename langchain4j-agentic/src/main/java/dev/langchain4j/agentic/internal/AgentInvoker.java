package dev.langchain4j.agentic.internal;

import static dev.langchain4j.agentic.internal.AgentUtil.AGENTIC_SCOPE_ARG_NAME;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.afterAgentInvocation;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.agentError;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.beforeAgentInvocation;

import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.agent.MissingArgumentException;
import dev.langchain4j.agentic.observability.AgentInvocationContext;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentResponse;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.invocation.LangChain4jManaged;
import dev.langchain4j.service.ParameterNameResolver;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface AgentInvoker extends AgentInstance, InternalAgent {

    Method method();

    AgentInvocationArguments toInvocationArguments(AgenticScope agenticScope) throws MissingArgumentException;

    /**
     * Resolves the arguments of the invocation about to start with the given context. An invoker that reports a
     * failure while doing so, before the agent is invoked, overrides this method to report it under that invocation.
     *
     * @param invocationContext the context of the invocation the arguments are resolved for
     */
    default AgentInvocationArguments toInvocationArguments(
            AgenticScope agenticScope, AgentInvocationContext invocationContext) throws MissingArgumentException {
        return toInvocationArguments(agenticScope);
    }

    /**
     * Invokes the agent as a new invocation, child of the one running on the calling thread, if any, and taking part
     * in the cross-agent compensation if that one does.
     *
     * @deprecated the agentic framework no longer calls this method, so overriding it has no effect: implementors
     *             customizing the invocation must override
     *             {@link #invoke(DefaultAgenticScope, Object, AgentInvocationArguments, AgentInvocationContext, boolean)}
     *             instead, and callers should use it, passing the context of this invocation
     */
    @Deprecated
    default Object invoke(DefaultAgenticScope agenticScope, Object agent, AgentInvocationArguments args)
            throws AgentInvocationException {
        return invoke(
                agenticScope,
                agent,
                args,
                AgentInvocationContext.childOfCurrent(),
                LangChain4jManaged.current(CrossAgentCompensation.class) != null);
    }

    /**
     * Invokes the agent, reports the invocation to its listeners with the response of the model it called, and
     * registers the messages it exchanged in the context of the scope. Everything happens on the calling thread,
     * which for an asynchronous agent is the thread of its executor.
     *
     * @param invocationContext the context of this invocation, reported to the listeners and made available to the
     *                          agent method through {@link LangChain4jManaged}, so that a nested planner uses it as
     *                          the parent of its subagents
     * @param compensated whether the tools the agent executes during this invocation take part in the cross-agent
     *                    compensation, which the invocation of the workflow invoking the agent decided (see
     *                    {@link CrossAgentCompensation}). The agent cannot tell it: it can be a subagent of several
     *                    workflows, and it only knows the last one that got it.
     */
    default Object invoke(
            DefaultAgenticScope agenticScope,
            Object agent,
            AgentInvocationArguments args,
            AgentInvocationContext invocationContext,
            boolean compensated)
            throws AgentInvocationException {
        AgentListener listener = listener();
        beforeAgentInvocation(invocationContext, listener, agenticScope, this, args.namedArgs());
        AgentModelResponse modelResponse = new AgentModelResponse();
        Object result =
                internalInvoke(agenticScope, listener, agent, args, modelResponse, invocationContext, compensated);
        afterAgentInvocation(
                listener,
                new AgentResponse(
                        invocationContext,
                        agenticScope,
                        this,
                        args.namedArgs(),
                        result,
                        modelResponse.chatRequest(),
                        modelResponse.chatResponse(),
                        modelResponse.decisionResponse()));
        agenticScope.registerContext(this, agent, modelResponse.lastUserMessage(), result);
        return result;
    }

    private Object internalInvoke(
            DefaultAgenticScope agenticScope,
            AgentListener listener,
            Object agent,
            AgentInvocationArguments args,
            AgentModelResponse modelResponse,
            AgentInvocationContext invocationContext,
            boolean compensated) {
        Map<Class<? extends LangChain4jManaged>, LangChain4jManaged> callerParameters = LangChain4jManaged.current();
        LangChain4jManaged.setCurrent(managedParameters(agenticScope, modelResponse, invocationContext, compensated));
        try {
            return method().invoke(agent, args.positionalArgs());
        } catch (Exception e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException ? e.getCause() : e;
            if (cause instanceof AgenticSystemSuspendedException suspended) {
                throw suspended;
            }
            AgentInvocationException invocationException =
                    new AgentInvocationException("Failed to invoke agent method: " + method(), e);
            agentError(invocationContext, listener, agenticScope, this, args.namedArgs(), invocationException);
            throw invocationException;
        } finally {
            LangChain4jManaged.restore(callerParameters);
        }
    }

    /**
     * The {@link LangChain4jManaged} parameters of this invocation: the scope, the model response holder and the
     * invocation context, plus the {@link CrossAgentCompensation} marker when the invocation is compensated.
     * An invoker that runs a copy of another agent, like {@link MapperAgentInvoker}, overrides this to also
     * register itself as the {@link CurrentAgentInvocation}.
     */
    default Map<Class<? extends LangChain4jManaged>, LangChain4jManaged> managedParameters(
            DefaultAgenticScope agenticScope,
            AgentModelResponse modelResponse,
            AgentInvocationContext invocationContext,
            boolean compensated) {
        return compensated
                ? Map.of(
                        AgenticScope.class,
                        agenticScope,
                        AgentModelResponse.class,
                        modelResponse,
                        AgentInvocationContext.class,
                        invocationContext,
                        CrossAgentCompensation.class,
                        CrossAgentCompensation.ENABLED)
                : Map.of(
                        AgenticScope.class,
                        agenticScope,
                        AgentModelResponse.class,
                        modelResponse,
                        AgentInvocationContext.class,
                        invocationContext);
    }

    static AgentInvoker fromSpec(AgentSpecsProvider spec, Method agenticMethod, String name) {
        List<AgentArgument> arguments = spec.arguments() != null
                ? spec.arguments()
                : List.of(new AgentArgument(AgenticScope.class, AGENTIC_SCOPE_ARG_NAME));
        InternalAgent agentInstance = new NonAiAgentInstance(
                agenticMethod.getDeclaringClass(),
                name,
                spec.description(),
                agenticMethod.getGenericReturnType(),
                spec.outputKey(),
                spec.async(),
                arguments,
                spec.listener(),
                spec.activationCondition());
        return new SpecAgentInvoker(agenticMethod, agentInstance);
    }

    static AgentInvoker fromMethod(InternalAgent agent, Method method) {
        if (method.getDeclaringClass() == UntypedAgent.class) {
            return new UntypedAgentInvoker(method, agent);
        }

        return new MethodAgentInvoker(method, agent);
    }

    static String parameterName(Parameter parameter) {
        return optionalParameterName(parameter)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Parameter name not specified and no @V or @K annotation present: " + parameter));
    }

    static Optional<String> optionalParameterName(Parameter parameter) {
        return Optional.ofNullable(ParameterNameResolver.name(parameter));
    }
}
