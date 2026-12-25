package dev.langchain4j.agentic.internal;

import static dev.langchain4j.agentic.internal.AgentUtil.AGENTIC_SCOPE_ARG_NAME;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.afterAgentInvocation;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.agentError;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.agentSuspended;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.beforeAgentInvocation;

import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.agent.MissingArgumentException;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentResponse;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeConflictException;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.PendingAsyncInvocation;
import dev.langchain4j.internal.Utils;
import dev.langchain4j.invocation.LangChain4jManaged;
import dev.langchain4j.service.ParameterNameResolver;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public interface AgentInvoker extends AgentInstance, InternalAgent {

    Method method();

    AgentInvocationArguments toInvocationArguments(AgenticScope agenticScope) throws MissingArgumentException;

    /**
     * Tells whether the arguments of an asynchronous invocation of this agent are recorded with the scope, so that
     * the agent runs on them if the invocation is lost and made again, instead of on what the scope holds by then.
     * This is the case of an agent whose method receives its arguments. An agent that is given the scope, or its
     * whole state, reads it itself, so there is nothing to record: it is invoked again on the scope as it is.
     */
    default boolean replaysRecordedArguments() {
        return false;
    }

    /**
     * Builds the arguments of an invocation from the ones recorded for an earlier invocation of this agent, see
     * {@link #replaysRecordedArguments()}. What was not recorded, like the memory id, is read from the scope.
     */
    default AgentInvocationArguments toInvocationArguments(
            AgenticScope agenticScope, Map<String, Object> recordedArguments) throws MissingArgumentException {
        return toInvocationArguments(agenticScope);
    }

    /**
     * The record of an asynchronous invocation of this invoker, which the scope keeps and saves while the agent
     * runs, so that the invocation is made again if it is lost: see {@link PendingAsyncInvocation}. The agent to
     * invoke again is this one, which is found in the tree of the agentic system by its id.
     *
     * @param arguments the arguments of the invocation, by name
     */
    default PendingAsyncInvocation asyncInvocation(Map<String, Object> arguments, boolean compensated, long order) {
        return new PendingAsyncInvocation(
                Utils.randomUUID(),
                agentId(),
                agentId(),
                name(),
                outputKey(),
                replaysRecordedArguments() ? new HashMap<>(arguments) : null,
                compensated,
                order);
    }

    /**
     * Invokes the agent, reports the invocation to its listeners with the response of the model it called, and
     * registers the messages it exchanged in the context of the scope. Everything happens on the calling thread,
     * which for an asynchronous agent is the thread of its executor.
     *
     * @param compensated whether the tools the agent executes during this invocation take part in the cross-agent
     *                    compensation, which the invocation of the workflow invoking the agent decided (see
     *                    {@link CrossAgentCompensation}). The agent cannot tell it: it can be a subagent of several
     *                    workflows, and it only knows the last one that got it.
     * @param invocationId the {@link #newInvocationId() id} of this invocation, carried by all the events notified to
     *                     the listeners for it
     */
    default Object invoke(
            DefaultAgenticScope agenticScope,
            Object agent,
            AgentInvocationArguments args,
            boolean compensated,
            UUID invocationId)
            throws AgentInvocationException {
        AgentListener listener = listener();
        beforeAgentInvocation(listener, agenticScope, this, args.namedArgs(), invocationId);
        AgentModelResponse modelResponse = new AgentModelResponse(agent instanceof InternalAgent ? invocationId : null);
        Object result = internalInvoke(agenticScope, listener, agent, args, modelResponse, compensated, invocationId);
        afterAgentInvocation(
                listener,
                new AgentResponse(
                        agenticScope,
                        this,
                        args.namedArgs(),
                        result,
                        modelResponse.chatRequest(),
                        modelResponse.chatResponse(),
                        modelResponse.decisionResponse(),
                        invocationId));
        agenticScope.registerContext(this, agent, modelResponse.lastUserMessage(), result);
        return result;
    }

    private Object internalInvoke(
            DefaultAgenticScope agenticScope,
            AgentListener listener,
            Object agent,
            AgentInvocationArguments args,
            AgentModelResponse modelResponse,
            boolean compensated,
            UUID invocationId) {
        Map<Class<? extends LangChain4jManaged>, LangChain4jManaged> callerParameters = LangChain4jManaged.current();
        LangChain4jManaged.setCurrent(managedParameters(agenticScope, modelResponse, compensated));
        try {
            return method().invoke(agent, args.positionalArgs());
        } catch (Exception e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException ? e.getCause() : e;
            if (cause instanceof AgenticSystemSuspendedException suspended) {
                agentSuspended(listener, agenticScope, this, args.namedArgs(), invocationId);
                throw suspended;
            }
            if (cause instanceof AgenticScopeConflictException conflict) {
                // a nested agentic system could not save the scope, which another instance saved in the meantime:
                // the call stops, and this is no failure of the agent for an error handler to recover from. The
                // listeners are told, since they were told that the agent was invoked
                agentError(listener, agenticScope, this, args.namedArgs(), conflict);
                throw conflict;
            }
            AgentInvocationException invocationException =
                    new AgentInvocationException("Failed to invoke agent method: " + method(), e);
            agentError(listener, agenticScope, this, args.namedArgs(), invocationException, invocationId);
            throw invocationException;
        } finally {
            LangChain4jManaged.restore(callerParameters);
        }
    }

    /**
     * The {@link LangChain4jManaged} parameters of this invocation: the scope and the model response holder.
     * An invoker that runs a copy of another agent, like {@link MapperAgentInvoker}, or invokes one again, like
     * {@link ReplayedAgentInvoker}, overrides this to also register itself as the {@link CurrentAgentInvocation}.
     */
    default Map<Class<? extends LangChain4jManaged>, LangChain4jManaged> managedParameters(
            DefaultAgenticScope agenticScope, AgentModelResponse modelResponse, boolean compensated) {
        return compensated
                ? Map.of(
                        AgenticScope.class,
                        agenticScope,
                        AgentModelResponse.class,
                        modelResponse,
                        CrossAgentCompensation.class,
                        CrossAgentCompensation.ENABLED)
                : Map.of(AgenticScope.class, agenticScope, AgentModelResponse.class, modelResponse);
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
