package dev.langchain4j.agentic.internal;

import static dev.langchain4j.agentic.observability.ComposedAgentListener.listenerOfType;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.agentError;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.agentSkipped;
import static dev.langchain4j.agentic.scope.DefaultAgenticScope.isSerializable;

import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.agent.MissingArgumentException;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.observability.AgentRequest;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentCondition;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.scope.AgentInvocation;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.PendingAsyncInvocation;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.service.TokenStream;
import java.lang.reflect.Type;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public record AgentExecutor(AgentInvoker agentInvoker, Object agent) implements AgentInstance, InternalAgent {

    private static final Logger LOG = LoggerFactory.getLogger(AgentExecutor.class);

    /**
     * @param compensated whether the tools the agent executes during this invocation take part in the cross-agent
     *                    compensation. The invocation of the workflow that invokes the agent decides it, and gives it
     *                    to each invocation of its subagents, on whatever thread they run (see
     *                    {@link CrossAgentCompensation}).
     */
    public Object execute(DefaultAgenticScope agenticScope, PlannerExecutor planner, boolean compensated) {
        return execute(agenticScope, planner, agentInvoker.async(), compensated);
    }

    /**
     * @param compensated see {@link #execute(DefaultAgenticScope, PlannerExecutor, boolean)}
     */
    public Object syncExecute(DefaultAgenticScope agenticScope, PlannerExecutor planner, boolean compensated) {
        if (agentInvoker.async()) {
            LOG.info("Executing '{}' agent in a sync way even if declared as async", agentInvoker.name());
        }
        return execute(agenticScope, planner, false, compensated);
    }

    private Object execute(
            DefaultAgenticScope agenticScope, PlannerExecutor planner, boolean async, boolean compensated) {
        Object invokedAgent = (agent instanceof AgenticScopeOwner co ? co.withAgenticScope(agenticScope) : agent);
        return internalExecute(agenticScope, invokedAgent, planner, async, compensated);
    }

    private Object handleAgentFailure(
            AgentInvocationException e,
            DefaultAgenticScope agenticScope,
            Object invokedAgent,
            PlannerExecutor planner,
            AgentInvocationArguments args,
            boolean plannerAlreadyNotified,
            boolean compensated) {
        ErrorRecoveryResult recoveryResult = agenticScope.handleError(agentInvoker.name(), e);
        return switch (recoveryResult.type()) {
            case THROW_EXCEPTION -> {
                ActivationConditions.clearActivation(this, agenticScope);
                throw e;
            }
            case RETRY ->
                internalExecute(
                        agenticScope, invokedAgent, plannerAlreadyNotified ? null : planner, false, compensated);
            case RETURN_RESULT -> {
                if (plannerAlreadyNotified) {
                    yield recoveryResult.result();
                }
                agenticScope.registerContext(agentInvoker, invokedAgent, null, recoveryResult.result());
                yield completeAgentInvocation(recoveryResult.result(), agenticScope, planner, args, compensated);
            }
        };
    }

    /**
     * Invokes an asynchronous agent on the thread of its executor. Its failure is reported to the listeners before
     * the error handler runs, so a monitor learns only when the agent completes whether the failure was recovered,
     * with a result or a successful retry, and keeps the execution ongoing until then.
     */
    private Object invokeAsync(
            DefaultAgenticScope agenticScope,
            Object invokedAgent,
            PlannerExecutor planner,
            AgentInvocationArguments args,
            AgentMonitor monitor,
            boolean compensated) {
        boolean failed = false;
        try {
            return agentInvoker.invoke(agenticScope, invokedAgent, args, compensated);
        } catch (AgentInvocationException e) {
            try {
                return handleAgentFailure(e, agenticScope, invokedAgent, planner, args, true, compensated);
            } catch (RuntimeException unrecovered) {
                failed = true;
                throw unrecovered;
            }
        } finally {
            if (monitor != null) {
                monitor.asyncAgentCompleted(agenticScope, agentId(), failed);
            }
        }
    }

    private Object internalExecute(
            DefaultAgenticScope agenticScope,
            Object invokedAgent,
            PlannerExecutor planner,
            boolean async,
            boolean compensated) {
        AgentInvocationArguments args = null;
        try {
            AgentCondition condition = agentInvoker.activationCondition();
            if (condition != null && !ActivationConditions.isActivated(this, agenticScope)) {
                if (!isActive(condition, agenticScope)) {
                    return skip(agenticScope, planner, "activation condition is false: " + condition.description());
                }
                ActivationConditions.markActivated(this, agenticScope);
            }

            try {
                args = agentInvoker.toInvocationArguments(agenticScope);
            } catch (MissingArgumentException e) {
                if (optional()) {
                    return skip(agenticScope, planner, "missing argument '" + e.argumentName() + "'");
                }
                throw e;
            }

            Object response = agentResponse(agenticScope, invokedAgent, planner, args, async, compensated);
            return completeAgentInvocation(response, agenticScope, planner, args, compensated);
        } catch (AgenticSystemSuspendedException e) {
            if (planner != null) {
                planner.onSubagentSuspended(this);
            }
            return null;
        } catch (AgentInvocationException e) {
            return handleAgentFailure(e, agenticScope, invokedAgent, planner, args, false, compensated);
        }
    }

    private boolean isActive(AgentCondition condition, DefaultAgenticScope agenticScope) {
        try {
            return condition.test(agenticScope);
        } catch (RuntimeException e) {
            AgentInvocationException failure =
                    new AgentInvocationException("Activation condition of agent '" + name() + "' failed", e);
            agentError(agentInvoker.listener(), agenticScope, agentInvoker, Map.of(), failure);
            throw failure;
        }
    }

    /**
     * Skips this agent without invoking it: nothing is written to the scope and the response is the current value
     * of the output key. The skip is a plain value also for an async agent, and its invocation is not registered in
     * the scope, but the planner is notified so that it can move on to the next agent.
     */
    private Object skip(DefaultAgenticScope agenticScope, PlannerExecutor planner, String reason) {
        LOG.info("Skipping agent '{}': {}", name(), reason);
        String outputKey = outputKey();
        Object response = outputKey == null || outputKey.isBlank() ? null : agenticScope.readState(outputKey);
        agentSkipped(agentInvoker.listener(), agenticScope, agentInvoker, reason);
        if (planner != null) {
            planner.onSubagentInvoked(new AgentInvocation(type(), name(), agentId(), Map.of(), response, reason));
        }
        return response;
    }

    private Object completeAgentInvocation(
            Object response,
            DefaultAgenticScope agenticScope,
            PlannerExecutor planner,
            AgentInvocationArguments args,
            boolean compensated) {
        ActivationConditions.clearActivation(this, agenticScope);
        String outputKey = agentInvoker.outputKey();
        if (outputKey != null && !outputKey.isBlank()) {
            Object stateValue = response instanceof ResultWithAgenticScope<?> r ? r.result() : response;
            if (planner != null) {
                // a new value for the planners that computed the previous one, unless this agent is an agentic
                // system whose own agents computed it. The planner of this agent records it again as its own
                agenticScope.forgetWhoComputed(outputKey, this::isOrContains);
            }
            agenticScope.settleState(outputKey, stateValue);
        }
        Map<String, Object> namedArgs = args != null ? args.namedArgs() : Map.of();
        AgentInvocation agentInvocation = new AgentInvocation(
                type(), name(), agentId(), namedArgs, isSerializable(response) ? response : "<unknown>");
        agenticScope.registerAgentInvocation(agentInvocation);
        if (response instanceof AsyncResponse<?> asyncResponse) {
            // tracked only now, after the response has been written to the scope, so that the result of an agent
            // completing before that write takes its place anyway, and together with the state of the planner
            // moving past this agent
            PendingAsyncInvocation pending = new PendingAsyncInvocation(
                    agentInvoker.asyncInvocationId(),
                    agentInvoker.asyncReplayTargetId(),
                    agentId(),
                    name(),
                    outputKey,
                    recordedArguments(args),
                    compensated,
                    agenticScope.nextAsyncInvocationOrder());
            if (pending.hasOutputKey()) {
                agenticScope.settleIfCompleted(outputKey, asyncResponse);
            }
            Runnable trackInvocation = () -> agenticScope.asyncPending(pending, asyncResponse);
            if (planner != null) {
                planner.onAsyncSubagentSubmitted(agentInvocation, trackInvocation);
            } else {
                trackInvocation.run();
            }
        } else if (planner != null) {
            planner.onSubagentInvoked(agentInvocation);
        }
        return response;
    }

    private boolean isOrContains(String agentId) {
        return isOrContains(this, agentId);
    }

    private static boolean isOrContains(AgentInstance agent, String agentId) {
        return agentId.equals(agent.agentId())
                || agent.subagents().stream().anyMatch(subagent -> isOrContains(subagent, agentId));
    }

    /**
     * The arguments to record for an asynchronous invocation, so that the agent runs on them if it has to be invoked
     * again. None for an agent that reads the scope itself: it reads it again.
     */
    private Map<String, Object> recordedArguments(AgentInvocationArguments args) {
        return args != null && agentInvoker.replaysRecordedArguments() ? new HashMap<>(args.namedArgs()) : null;
    }

    /**
     * Invokes this agent again for an asynchronous invocation that was lost with the scope instance that submitted
     * it, as a call resuming on a scope loaded from its store finds it. Its planner is not notified: it had moved
     * past the agent when the invocation was recorded. Its tools take part in the cross-agent compensation if they
     * did in the invocation that was lost, which the record tells: the root agent invoking it again is not the
     * agentic system that decided it, when the agent is in a system nested in it.
     *
     * @return whether the agent was submitted: it was not when it was skipped, or when it failed before that and the
     *         error handler provided its result
     */
    public boolean invokeAgain(DefaultAgenticScope agenticScope, PendingAsyncInvocation invocation) {
        return new AgentExecutor(new ReplayedAgentInvoker(agentInvoker, invocation), agent)
                        .execute(agenticScope, null, invocation.compensated())
                instanceof AsyncResponse<?>;
    }

    private Object agentResponse(
            DefaultAgenticScope agenticScope,
            Object invokedAgent,
            PlannerExecutor planner,
            AgentInvocationArguments args,
            boolean async,
            boolean compensated) {
        if (async) {
            // a monitor learns about the submission on this thread, so that it nests the agent under its still
            // ongoing parent also when the executor starts it after that parent completed, while the listeners are
            // notified on the thread of the executor, as for every invocation
            AgentMonitor monitor = listenerOfType(agentInvoker.listener(), AgentMonitor.class);
            if (monitor != null) {
                monitor.asyncAgentSubmitted(new AgentRequest(agenticScope, agentInvoker, args.namedArgs()));
            }
            if (leaf()) {
                // until the scope settles its result, which is when its completion is saved
                agenticScope.stepStarted(agentId());
            }
            return new AsyncResponse<>(
                    () -> invokeAsync(agenticScope, invokedAgent, planner, args, monitor, compensated));
        }

        Object response = agentInvoker.invoke(agenticScope, invokedAgent, args, compensated);
        if (planner != null && response instanceof TokenStream tokenStream) {
            if (planner.propagateStreaming()) {
                return tokenStream;
            }
            // The supervisor (and any non-streaming planner) reads the invocation output
            // immediately. Resolving the stream here yields the completed text instead of
            // DelayedResponse.PENDING ("<pending>") for the next planning turn and LAST result.
            // Wrap a stream failure so handleAgentFailure can recover it, just like a
            // synchronous sub-agent exception.
            try {
                return new StreamingResponse(tokenStream).blockingGet();
            } catch (AgentInvocationException e) {
                throw e;
            } catch (Exception e) {
                AgentInvocationException failure =
                        new AgentInvocationException("Failed to consume TokenStream of agent '" + name() + "'", e);
                agentError(agentInvoker.listener(), agenticScope, agentInvoker, args.namedArgs(), failure);
                throw failure;
            }
        }
        return response;
    }

    @Override
    public Class<?> type() {
        return agentInvoker.type();
    }

    @Override
    public Class<? extends Planner> plannerType() {
        return agentInvoker.plannerType();
    }

    @Override
    public String name() {
        return agentInvoker.name();
    }

    @Override
    public String agentId() {
        return agentInvoker.agentId();
    }

    @Override
    public String description() {
        return agentInvoker.description();
    }

    @Override
    public Type outputType() {
        return agentInvoker.outputType();
    }

    @Override
    public String outputKey() {
        return agentInvoker.outputKey();
    }

    @Override
    public List<AgentArgument> arguments() {
        return agentInvoker.arguments();
    }

    @Override
    public List<AgentInstance> subagents() {
        return agentInvoker.subagents();
    }

    @Override
    public boolean async() {
        return agentInvoker.async();
    }

    @Override
    public boolean optional() {
        return agentInvoker.optional();
    }

    @Override
    public AgentCondition activationCondition() {
        return agentInvoker.activationCondition();
    }

    @Override
    public AgenticSystemTopology topology() {
        return agentInvoker.topology();
    }

    @Override
    public AgentInstance parent() {
        return agentInvoker.parent();
    }

    @Override
    public void setParent(InternalAgent parent) {
        agentInvoker.setParent(parent);
    }

    @Override
    public boolean compensateOnError() {
        return agentInvoker.compensateOnError();
    }

    @Override
    public void enableCrossAgentCompensation() {
        agentInvoker.enableCrossAgentCompensation();
    }

    @Override
    public void registerInheritedParentListener(AgentListener parentListener) {
        agentInvoker.registerInheritedParentListener(parentListener);
    }

    @Override
    public void appendId(final String idSuffix) {
        agentInvoker.appendId(idSuffix);
    }

    @Override
    public AgentListener listener() {
        return agentInvoker.listener();
    }

    @Override
    public <T extends AgentInstance> T as(Class<T> agentInstanceClass) {
        return agentInvoker.as(agentInstanceClass);
    }

    void setParent(InternalAgent parent, int index) {
        setParent(parent);
        propagateParentIndex(agentInvoker, index);
    }

    private void propagateParentIndex(InternalAgent agent, int index) {
        agent.appendId("$" + index);
        for (AgentInstance subagent : agent.subagents()) {
            if (subagent instanceof InternalAgent internalAgent) {
                propagateParentIndex(internalAgent, index);
            }
        }
    }
}
