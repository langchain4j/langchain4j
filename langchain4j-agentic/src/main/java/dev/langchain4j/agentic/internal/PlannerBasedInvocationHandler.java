package dev.langchain4j.agentic.internal;

import static dev.langchain4j.agentic.internal.AgentUtil.agenticSystemDataTypes;
import static dev.langchain4j.agentic.internal.AgentUtil.argumentsFromMethod;
import static dev.langchain4j.agentic.internal.AgentUtil.hasSuspendedResponses;
import static dev.langchain4j.agentic.internal.AgentUtil.rawType;
import static dev.langchain4j.agentic.observability.ComposedAgentListener.composeWithInherited;
import static dev.langchain4j.agentic.observability.ComposedAgentListener.listenerOfType;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.afterAgentInvocation;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.afterAgenticScopeCreated;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.agentError;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.beforeAgentInvocation;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.onAgenticSystemSuspended;

import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.agent.ErrorContext;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.observability.MonitoredAgent;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentCondition;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.ChatMemoryAccessProvider;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgentInvocation;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeRegistry;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.PersistedDecisionAnswers;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.agentic.workflow.impl.ParallelMapperServiceImpl;
import dev.langchain4j.internal.DefaultExecutorProvider;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.invocation.LangChain4jManaged;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.ParameterNameResolver;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

public class PlannerBasedInvocationHandler implements InvocationHandler, InternalAgent {

    /**
     * The prefix of the keys under which the execution states of the planners are saved in the scope.
     */
    static final String EXECUTION_STATE_PREFIX = "__planner_state_";

    private final Executor executor;

    private final Function<AgenticScope, Object> output;

    protected AgentListener agentListener;

    private final Consumer<AgenticScope> beforeCall;

    private final DefaultAgenticScope agenticScope;

    private final Function<ErrorContext, ErrorRecoveryResult> errorHandler;

    private final AtomicReference<AgenticScopeRegistry> agenticScopeRegistry = new AtomicReference<>();

    private final @Nullable AgenticScopeStore agenticScopeStore;

    private final AbstractServiceBuilder<?, ?> service;

    private final Supplier<Planner> plannerSupplier;

    private final Planner defaultPlannerInstance;

    private final Class<?> type;
    private final String name;
    private final String description;
    private final Type outputType;
    private boolean allowStreamingOutput;
    private final String outputKey;
    private final List<AgentArgument> arguments;
    private final List<AgentInstance> subagents;

    private final Supplier<Object> defaultMemoryIdSupplier;

    private String agentId;
    private InternalAgent parent;
    private boolean crossAgentCompensationEnabled;

    public PlannerBasedInvocationHandler(AbstractServiceBuilder<?, ?> service, Supplier<Planner> plannerSupplier) {
        this(service, null, service.name, plannerSupplier, null);

        for (int i = 0; i < service.subagents.size(); i++) {
            service.subagents.get(i).setParent(this, i);
        }
        agenticSystemDataTypes(this);
    }

    private PlannerBasedInvocationHandler(
            AbstractServiceBuilder<?, ?> service,
            InternalAgent parent,
            String agentId,
            Supplier<Planner> plannerSupplier,
            DefaultAgenticScope agenticScope) {
        this.service = service;
        this.agentId = agentId;
        this.output = service.output;
        this.executor = service.executor;
        this.beforeCall = service.beforeCall;
        this.errorHandler = service.errorHandler;
        this.agentListener = service.agentListener;
        this.agenticScopeStore = service.agenticScopeStore;
        this.plannerSupplier = plannerSupplier;
        this.defaultPlannerInstance = plannerSupplier.get();
        this.agenticScope = agenticScope;

        this.type = service.agentServiceClass;
        this.name = service.name;
        this.description = service.description;
        this.outputType = service.agentReturnType();
        this.allowStreamingOutput = UntypedAgent.class.isAssignableFrom(this.type)
                || TokenStream.class.isAssignableFrom(rawType(this.outputType));
        this.outputKey = service.outputKey;
        this.arguments = service.agenticMethod != null ? argumentsFromMethod(service.agenticMethod) : List.of();
        this.subagents =
                service.subagents.stream().map(AgentInstance.class::cast).toList();
        this.defaultMemoryIdSupplier = service.defaultMemoryIdSupplier;
        setParent(parent);
    }

    public AgenticScopeOwner withAgenticScope(DefaultAgenticScope agenticScope) {
        PlannerBasedInvocationHandler newHandler =
                new PlannerBasedInvocationHandler(service, parent, agentId, plannerSupplier, agenticScope);
        if (service.agentInstanceFactory != null) {
            return (AgenticScopeOwner) service.agentInstanceFactory.apply(newHandler);
        }
        return (AgenticScopeOwner) Proxy.newProxyInstance(
                type.getClassLoader(), new Class<?>[] {type, InternalAgent.class, AgenticScopeOwner.class}, newHandler);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Exception {
        AgenticScopeRegistry registry = agenticScopeRegistry();
        if (method.getDeclaringClass() == AgenticScopeOwner.class) {
            return switch (method.getName()) {
                case "withAgenticScope" -> withAgenticScope((DefaultAgenticScope) args[0]);
                case "registry" -> registry;
                default ->
                    throw new UnsupportedOperationException(
                            "Unknown method on AgenticScopeOwner class : " + method.getName());
            };
        }

        if (method.getDeclaringClass() == AgenticScopeAccess.class) {
            return switch (method.getName()) {
                case "getAgenticScope" -> registry.get(args[0]);
                case "evictAgenticScope" -> evictAgenticScope(registry, args[0], false);
                case "deleteAgenticScope" -> evictAgenticScope(registry, args[0], true);
                default ->
                    throw new UnsupportedOperationException(
                            "Unknown method on AgenticScopeAccess class : " + method.getName());
            };
        }

        if (method.getDeclaringClass() == AgentInstance.class || method.getDeclaringClass() == InternalAgent.class) {
            try {
                return method.invoke(this, args);
            } catch (Exception e) {
                throw e.getCause() != null ? (Exception) e.getCause() : e;
            }
        }

        if (method.getDeclaringClass() == MonitoredAgent.class) {
            return listenerOfType(agentListener, AgentMonitor.class);
        }

        if (method.getDeclaringClass() == Object.class) {
            return switch (method.getName()) {
                case "equals" -> proxy == args[0];
                case "toString" -> service.serviceType() + "<" + type.getSimpleName() + ">";
                case "hashCode" -> System.identityHashCode(this);
                default ->
                    throw new UnsupportedOperationException("Unknown method on Object class : " + method.getName());
            };
        }

        if (method.getDeclaringClass() == ChatMemoryAccess.class) {
            Object memoryId = args[0];
            return accessChatMemory(getOrCreateAgenticScope(registry, memoryId), method.getName(), memoryId);
        }

        return executeAgentMethod(registry, method, args);
    }

    private AgenticScopeRegistry agenticScopeRegistry() {
        if (isRootCall() && agenticScopeRegistry.get() == null) {
            agenticScopeRegistry.compareAndSet(null, new AgenticScopeRegistry(type.getName(), agenticScopeStore));
        }
        return agenticScopeRegistry.get();
    }

    /**
     * Evicts the scope with the given memory id from the registry, then the chat memories the agents of this agentic
     * system hold for that memory id: the ones of the AI agents reachable from the agent tree, and the ones of the
     * agents created for the scope only, like the AI agents whose configuration depends on the scope and the planner
     * agent of a supervisor. The scope goes first, so that the listeners see the chat memories intact and a failing
     * chat memory store cannot leave the scope behind; it is looked up in memory only, because a scope that is not
     * there has no agents cached for it, and loading it from its store just to evict it could fail.
     *
     * @param delete whether to clear each chat memory, deleting its messages from its store, before evicting it; the
     *        first failure is rethrown after the other chat memories have been visited. The ones of the agent tree
     *        that it left cached are deleted by a later call, whether the scope still exists or not; the agents
     *        created for the scope only are not reachable once it is evicted, so the messages they could not delete
     *        stay in their store
     */
    private boolean evictAgenticScope(AgenticScopeRegistry registry, Object memoryId, boolean delete) {
        DefaultAgenticScope scope = registry.getInMemory(memoryId);
        boolean evicted = registry.evict(memoryId, agentListener);

        List<ChatMemoryAccess> aiAgents = new ArrayList<>();
        collectAiAgents(subagents, aiAgents);
        if (scope != null) {
            for (Object cachedAgent : scope.cachedAgents()) {
                if (cachedAgent instanceof ChatMemoryAccess chatMemoryAccess) {
                    aiAgents.add(chatMemoryAccess);
                }
            }
        }
        RuntimeException failure = null;
        for (ChatMemoryAccess aiAgent : aiAgents) {
            try {
                evictChatMemory(aiAgent, memoryId, delete);
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
        return evicted;
    }

    private static void collectAiAgents(List<AgentInstance> agents, List<ChatMemoryAccess> aiAgents) {
        for (AgentInstance agent : agents) {
            // the planner-based agents have no chat memory of their own, and the one of a supervisor is reached
            // through the scope: only the AI agents are asked for theirs
            if (agent.topology() == AgenticSystemTopology.AI_AGENT
                    && agent instanceof AgentExecutor executor
                    && executor.agent() instanceof ChatMemoryAccess chatMemoryAccess) {
                aiAgents.add(chatMemoryAccess);
            }
            collectAiAgents(agent.subagents(), aiAgents);
        }
    }

    /**
     * Evicts the chat memory of the given agent for the given memory id, after clearing it when asked, so that its
     * messages leave its store too: {@link ChatMemoryAccess#evictChatMemory} alone only forgets the chat memory
     * object. A chat memory whose clearing fails stays cached. An AI agent configured with a single chat memory,
     * shared by all the memory ids, refuses to evict it and has nothing of this scope to clear: it is skipped.
     */
    private static void evictChatMemory(ChatMemoryAccess chatMemoryAccess, Object memoryId, boolean delete) {
        if (delete) {
            ChatMemory chatMemory = chatMemoryAccess.getChatMemory(memoryId);
            if (chatMemory != null) {
                chatMemory.clear();
            }
        }
        try {
            chatMemoryAccess.evictChatMemory(memoryId);
        } catch (UnsupportedOperationException e) {
            // a single chat memory, not keyed by the memory id: nothing to evict for this scope
        }
    }

    private Object executeAgentMethod(AgenticScopeRegistry registry, Method method, Object[] args) {
        DefaultAgenticScope currentScope = currentAgenticScope(registry, method, args);
        if (isRootCall()) {
            // before writing the inputs of this call to the scope, which the asynchronous agents of the previous
            // call still running could read
            currentScope.rootCallStarted(registry);
        }
        writeAgenticScope(currentScope, method, args);
        beforeCall.accept(currentScope);

        Map<String, Object> namedArgs = isRootCall() ? argToMap(method, args) : null;
        if (isRootCall()) {
            beforeAgentInvocation(agentListener, currentScope, this, namedArgs);
        }

        boolean compensated = compensatesThisInvocation();
        Object result;
        try {
            Planner planner = plannerSupplier.get();
            planner.init(new InitPlanningContext(currentScope, this, subagents));
            result = new PlannerLoop(planner, currentScope, registry, compensated).loop();
        } catch (Exception e) {
            if (compensated) {
                // like a failing tool, a failing agent rolls back only when its invocation compensates: a workflow
                // that does not leaves what a nested workflow that does has done, once that one completed
                currentScope.compensateAll();
            }
            // a failed call is over, and what its agents did was just compensated: its position is not kept, so that
            // the next call on this scope is a new one, whatever its arguments, instead of a resume of this one
            currentScope.writeState(EXECUTION_STATE_PREFIX + agentId(), null);
            if (isRootCall()) {
                agentError(agentListener, currentScope, this, namedArgs, e);
                currentScope.rootCallEnded(registry, agentListener, true);
            }
            throw e;
        }

        if (result instanceof Action action && action.isSuspended()) {
            if (isRootCall()) {
                currentScope.rootCallSuspended(registry, agentListener);
            } else {
                onAgenticSystemSuspended(agentListener, currentScope);
            }
            if (isRootCall() && method.getReturnType().equals(ResultWithAgenticScope.class)) {
                return new ResultWithAgenticScope<>(currentScope, null, true, () ->
                        (ResultWithAgenticScope) executeAgentMethod(registry, method, args));
            }
            throw new AgenticSystemSuspendedException(currentScope);
        }

        Object output = outputKey != null ? currentScope.readState(outputKey) : result;

        if (isRootCall()) {
            afterAgentInvocation(agentListener, currentScope, this, namedArgs, output);
            currentScope.rootCallEnded(registry, agentListener, false);
        }

        return method.getReturnType().equals(ResultWithAgenticScope.class)
                ? new ResultWithAgenticScope<>(currentScope, output)
                : output;
    }

    /**
     * Whether this invocation compensates on error: the tools that its agents execute take part in the cross-agent
     * compensation, and its failure rolls back the tools that did. It does when this workflow compensates on error,
     * or when the invocation that called it does, which the invoker of this workflow tells with the
     * {@link CrossAgentCompensation} marker in the managed parameters of the calling thread.
     * <p>
     * It is decided for each invocation, on the thread that invokes this workflow, and then given to the invocations
     * of its subagents, on whatever thread they run. The parent of this workflow cannot tell it: a workflow can be a
     * subagent of several workflows, and its parent is only the last one that got it. A workflow invoked on its own
     * has no caller, so it only compensates when it is configured to.
     */
    private boolean compensatesThisInvocation() {
        return service.compensateOnError
                || (!isRootCall() && LangChain4jManaged.current(CrossAgentCompensation.class) != null);
    }

    private static Map<String, Object> argToMap(Method method, Object[] args) {
        if (method.getParameterCount() == 1 && Map.class.isAssignableFrom(method.getParameters()[0].getType())) {
            return (Map<String, Object>) args[0];
        }
        if (args == null || args.length == 0) {
            return Map.of();
        }
        Map<String, Object> namedArgs = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            namedArgs.put(ParameterNameResolver.name(method.getParameters()[i]), args[i]);
        }
        return namedArgs;
    }

    @Override
    public String toString() {
        return service.serviceType() + "<" + type.getSimpleName() + ">";
    }

    @Override
    public Class<?> type() {
        return type;
    }

    @Override
    public Class<? extends Planner> plannerType() {
        return defaultPlannerInstance.getClass();
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String agentId() {
        return agentId;
    }

    @Override
    public String description() {
        return description;
    }

    @Override
    public Type outputType() {
        return outputType;
    }

    @Override
    public String outputKey() {
        return outputKey;
    }

    @Override
    public boolean async() {
        return false;
    }

    @Override
    public AgentCondition activationCondition() {
        return service.activationCondition;
    }

    @Override
    public List<AgentArgument> arguments() {
        return arguments;
    }

    @Override
    public AgentInstance parent() {
        return parent;
    }

    @Override
    public boolean compensateOnError() {
        if (service.compensateOnError) return true;
        return parent != null && parent.compensateOnError();
    }

    @Override
    public void enableCrossAgentCompensation() {
        if (crossAgentCompensationEnabled) {
            return;
        }
        crossAgentCompensationEnabled = true;
        subagents.stream().map(InternalAgent.class::cast).forEach(InternalAgent::enableCrossAgentCompensation);
    }

    @Override
    public void setParent(InternalAgent parent) {
        if (parent == null) {
            return;
        }
        this.parent = parent;
        registerInheritedParentListener(parent.listener());
        if (!parent.allowStreamingOutput()) {
            this.allowStreamingOutput = false;
        }
        if (compensateOnError()) {
            enableCrossAgentCompensation();
        }
    }

    @Override
    public void registerInheritedParentListener(AgentListener parentListener) {
        if (parentListener != null && parentListener.inheritedBySubagents()) {
            agentListener = composeWithInherited(agentListener, parentListener);
            subagents().stream()
                    .map(InternalAgent.class::cast)
                    .forEach(agent -> agent.registerInheritedParentListener(parentListener));
        }
    }

    @Override
    public boolean allowStreamingOutput() {
        return allowStreamingOutput;
    }

    @Override
    public boolean allowChatMemory() {
        return !ParallelMapperServiceImpl.SERVICE_TYPE.equals(service.serviceType());
    }

    @Override
    public void appendId(String idSuffix) {
        this.agentId = this.agentId + idSuffix;
    }

    @Override
    public List<AgentInstance> subagents() {
        return subagents;
    }

    @Override
    public AgenticSystemTopology topology() {
        return defaultPlannerInstance.topology();
    }

    @Override
    public <T extends AgentInstance> T as(Class<T> agentInstanceClass) {
        return defaultPlannerInstance.as(agentInstanceClass, this);
    }

    @Override
    public AgentListener listener() {
        return agentListener;
    }

    private class PlannerLoop implements PlannerExecutor {
        private static final String COMPLETED_AGENTS_KEY = "__completedAgents";
        private static final String DONE_KEY = "__done";
        private static final String RESULT_KEY = "__result";
        private static final String PENDING_ASYNC_AGENTS_KEY = "__pendingAsyncAgents";
        private static final String UNANSWERED_AGENT_KEY = "__unansweredAgent";

        private final Planner planner;
        private final DefaultAgenticScope agenticScope;
        private final AgenticScopeRegistry registry;
        private final ReentrantLock lock = new ReentrantLock();
        // the agents of the action in flight that completed: a planner resumed while that action was in flight must
        // not call them again
        private final Set<String> completedAgentIds = new java.util.HashSet<>();
        // the agents of the action in flight that did not notify the planner yet
        private int agentsInFlight;
        // whether the completed agents are the ones restored for the first action of a resumed planner
        private boolean resumingAction;
        // the last agent that completed, if it left a question that a human did not answer yet
        private String unansweredAgentId;
        // whether a subagent suspended: it goes on only in the next call, so this one ends suspended
        private boolean subagentSuspended;

        private volatile Action nextAction = null;
        // whether this invocation compensates on error, which every invocation of its subagents is told
        private final boolean compensated;

        private PlannerLoop(
                Planner planner, DefaultAgenticScope agenticScope, AgenticScopeRegistry registry, boolean compensated) {
            this.planner = planner;
            this.agenticScope = agenticScope;
            this.registry = registry;
            this.compensated = compensated;
        }

        @SuppressWarnings("unchecked")
        public Object loop() {
            if (hasSuspendedResponses(agenticScope)) {
                // called again before the human answered: nothing runs, and the planner, which can need the answer,
                // is not asked
                return planner.suspend();
            }
            Map<String, Object> savedState = agenticScope.readState(executionStateId(), Map.of());
            resubmitPendingAsyncAgents(savedState);
            if (Boolean.TRUE.equals(savedState.get(DONE_KEY))) {
                // the planner had completed when this state was saved: its result is returned without asking it again
                nextAction = savedState.containsKey(RESULT_KEY)
                        ? planner.done(PersistedDecisionAnswers.fromPersisted(savedState.get(RESULT_KEY)))
                        : planner.done();
            } else {
                if (!savedState.isEmpty()) {
                    restoreCompletedAgents(savedState);
                    planner.restoreExecutionState(savedState);
                }
                nextAction = filterCompletedAgents(planner.firstAction(
                        new PlanningContext(agenticScope, null, PlannerBasedInvocationHandler.this)));
            }

            while (true) {
                // once the dispatch of an action returned, the agents it called have all notified the planner, since
                // an asynchronous agent does so when it is submitted: nothing can provide another action anymore
                Action action = nextAction;
                if (action == null) {
                    throw noProgress();
                }
                if (action.isDone()) {
                    break;
                }

                if (hasSuspendedResponses(agenticScope)) {
                    nextAction = planner.suspend();
                    break;
                }

                List<AgentExecutor> agents = ((Action.AgentCallAction) action).agentsToCall();
                if (agents.isEmpty()) {
                    throw noProgress();
                }
                startAction(agents.size());
                nextAction = null;
                if (agents.size() == 1) {
                    agents.get(0).execute(agenticScope, this, compensated);
                } else {
                    parallelExecution(agents);
                }
            }

            if (nextAction != null && nextAction.isSuspended()) {
                return nextAction;
            }

            if (hasSuspendedResponses(agenticScope)) {
                return planner.suspend();
            }

            // Clear execution state when planner is done
            agenticScope.writeState(executionStateId(), null);

            return result();
        }

        /**
         * The first action of a resumed planner, without the agents that had completed already. A planner that had
         * completed with an agent that asked something to a human, like a sequence ending with it, returns that agent
         * again, since its completion could not be saved without the answer: now that the human answered, the planner
         * goes on from the answer, instead of asking the same question again.
         */
        private Action filterCompletedAgents(Action action) {
            if (unansweredAgentId != null
                    && action instanceof Action.AgentCallAction aca
                    && aca.agentsToCall().size() == 1
                    && aca.agentsToCall().get(0).agentId().equals(unansweredAgentId)) {
                AgentExecutor agent = aca.agentsToCall().get(0);
                unansweredAgentId = null;
                resumingAction = false;
                AgentInvocation answered = new AgentInvocation(
                        agent.type(),
                        agent.name(),
                        agent.agentId(),
                        Map.of(),
                        agenticScope.readState(agent.outputKey()));
                return planner.nextAction(
                        new PlanningContext(agenticScope, answered, PlannerBasedInvocationHandler.this));
            }
            if (completedAgentIds.isEmpty()
                    || !(action instanceof Action.AgentCallAction aca)
                    || aca.agentsToCall().size() <= 1) {
                return action;
            }
            List<AgentExecutor> remaining = aca.agentsToCall().stream()
                    .filter(a -> !completedAgentIds.contains(a.agentId()))
                    .toList();
            return remaining.isEmpty() ? planner.done() : new Action.AgentCallAction(remaining);
        }

        private void restoreCompletedAgents(Map<String, Object> savedState) {
            Object completed = savedState.get(COMPLETED_AGENTS_KEY);
            if (completed instanceof List<?> list) {
                for (Object id : list) {
                    completedAgentIds.add(id.toString());
                }
            }
            resumingAction = !completedAgentIds.isEmpty();
            unansweredAgentId = (String) savedState.get(UNANSWERED_AGENT_KEY);
        }

        /**
         * Submits again the asynchronous agents that were still running when the given state was saved, if the scope
         * was loaded from the store since then: their responses are not part of a saved scope, so the agents reading
         * them would otherwise find nothing. A scope that is still the one that submitted them holds their responses,
         * and nothing is submitted. The planner is not notified, since it had already moved past them.
         * <p>
         * Only the subagents of this planner are known here. The asynchronous agents of a nested system that
         * completed before them, whose state went with it, and the instances of a parallel mapper, which are not
         * subagents, are not submitted again, and an agent submitted again reads its arguments from the scope as
         * it is now, not as it was when it was first invoked.
         */
        private void resubmitPendingAsyncAgents(Map<String, Object> savedState) {
            if (savedState.get(PENDING_ASYNC_AGENTS_KEY) instanceof List<?> pendingAgentIds) {
                for (AgentInstance subagent : subagents) {
                    if (pendingAgentIds.contains(subagent.agentId())
                            && agenticScope.asyncResponseLost(subagent.outputKey())) {
                        ((AgentExecutor) subagent).execute(agenticScope, null, compensated);
                    }
                }
            }
        }

        /**
         * Starts an action calling the given number of agents. The agents recorded as completed are the ones of the
         * action in flight only, so they are forgotten, unless this is the first action of a planner resumed while
         * an action was in flight, which they were restored for.
         */
        private void startAction(int agentsToCall) {
            lock.lock();
            try {
                if (resumingAction) {
                    resumingAction = false;
                } else {
                    completedAgentIds.clear();
                }
                agentsInFlight = agentsToCall;
            } finally {
                lock.unlock();
            }
        }

        private IllegalStateException noProgress() {
            return new IllegalStateException("The planner " + planner.getClass().getName() + " of the agent '" + name
                    + "' returned no agent to invoke and did not complete, while none of its agents is running: "
                    + "the agentic system cannot make progress");
        }

        private String executionStateId() {
            return EXECUTION_STATE_PREFIX + agentId();
        }

        private void parallelExecution(List<AgentExecutor> agents) {
            Executor exec = executor != null ? executor : DefaultExecutorProvider.getDefaultExecutor();
            var tasks = agents.stream()
                    .map(agentExecutor ->
                            CompletableFuture.supplyAsync(
                                    () -> agentExecutor.execute(agenticScope, this, compensated), exec))
                    .toArray(CompletableFuture[]::new);
            try {
                CompletableFuture.allOf(tasks).get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                throw new RuntimeException(cause);
            }
        }

        private Object result() {
            Object result = output != null ? output.apply(agenticScope) : nextAction.result();

            if (outputKey != null) {
                if (result != null) {
                    agenticScope.writeState(outputKey, result);
                    return result;
                } else {
                    return agenticScope.readState(outputKey);
                }
            }
            return result;
        }

        /**
         * Tells whether the given result of the planner, saved with its completion, can be read back from a saved
         * scope. A value of a type that is not registered with the {@link AgenticScopeSerializer} would make the
         * saved scope impossible to load, and one that cannot be written at all, like a map containing itself, would
         * fail the invocation when the scope is saved. So the result is taken through the serializer, in the place
         * it is saved in: nested in the execution state, where the answers of decision agents are not converted
         * as the values of the state are, which is why they are converted here.
         */
        private boolean canBeReadBack(Object result) {
            if (result == null || result instanceof String || result instanceof Number || result instanceof Boolean) {
                return true;
            }
            DefaultAgenticScope scratchScope = DefaultAgenticScope.ephemeralAgenticScope();
            scratchScope.writeState(
                    executionStateId(), Map.of(RESULT_KEY, PersistedDecisionAnswers.toPersisted(result)));
            try {
                AgenticScopeSerializer.fromJson(AgenticScopeSerializer.toJson(scratchScope));
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }

        private void saveExecutionState() {
            Map<String, Object> execState = new HashMap<>();
            Action action = nextAction;
            boolean actionCompleted = agentsInFlight == 0;
            if (actionCompleted && action != null && action.isDone() && !action.isSuspended() && resultCanBeSaved(action)) {
                // the planner completed: a call resuming from this state returns its result without asking it again
                execState.put(DONE_KEY, true);
                if (output == null && action.result() != null) {
                    execState.put(RESULT_KEY, PersistedDecisionAnswers.toPersisted(action.result()));
                }
            } else {
                execState.putAll(planner.executionState());
                // once its action completed and the planner chose another one, or suspended by itself, a resumed
                // planner returns a new action, whose agents all have to run, also the ones that the completed action
                // had called already
                boolean choseAnotherAction =
                        actionCompleted && action != null && (!action.isDone() || action.isSuspended());
                if (!choseAnotherAction && !completedAgentIds.isEmpty()) {
                    execState.put(COMPLETED_AGENTS_KEY, new ArrayList<>(completedAgentIds));
                }
                if (unansweredAgentId != null && action != null && action.isDone() && !action.isSuspended()) {
                    // not for a planner that suspended by itself, which knows how to go on from the answer
                    execState.put(UNANSWERED_AGENT_KEY, unansweredAgentId);
                }
            }
            List<String> pendingAsyncAgents = pendingAsyncAgents();
            if (!pendingAsyncAgents.isEmpty()) {
                execState.put(PENDING_ASYNC_AGENTS_KEY, pendingAsyncAgents);
            }
            agenticScope.writeState(executionStateId(), execState.isEmpty() ? null : execState);
        }

        /**
         * Tells whether a saved scope holds what the result of this agentic system is made of: the result of the
         * given action, unless an output function computes it, and the outputs of the subagents. When one of them
         * cannot be saved, like the {@code TokenStream} of a streaming agent, or is still awaited, like the answer
         * of a human, the planner is not recorded as completed, so that a resumed call asks it again.
         */
        private boolean resultCanBeSaved(Action action) {
            if (agenticScope.state().values().stream()
                    .anyMatch(value -> value instanceof DeferredResponse<?> deferred && !deferred.isDone())) {
                return false;
            }
            Object result = action.result();
            if (output == null
                    && (result instanceof DelayedResponse<?>
                            || !DefaultAgenticScope.isSerializable(result)
                            || !canBeReadBack(result))) {
                return false;
            }
            for (AgentInstance subagent : subagents) {
                String subagentOutputKey = subagent.outputKey();
                if (subagentOutputKey != null
                        && !subagentOutputKey.isBlank()
                        && !DefaultAgenticScope.isSerializable(agenticScope.state().get(subagentOutputKey))) {
                    return false;
                }
            }
            return true;
        }

        /**
         * The asynchronous subagents whose response is still pending in the scope, which a saved copy of it does not
         * contain.
         */
        private List<String> pendingAsyncAgents() {
            List<String> pendingAsyncAgents = new ArrayList<>();
            for (AgentInstance subagent : subagents) {
                String subagentOutputKey = subagent.outputKey();
                if (subagent.async()
                        && subagentOutputKey != null
                        && !subagentOutputKey.isBlank()
                        && agenticScope.state().get(subagentOutputKey) instanceof AsyncResponse<?> response
                        && !response.isDone()) {
                    pendingAsyncAgents.add(subagent.agentId());
                }
            }
            return pendingAsyncAgents;
        }

        @Override
        public void onSubagentSuspended() {
            lock.lock();
            try {
                subagentSuspended = true;
                this.nextAction = planner.suspend();
                saveExecutionState();
                if (registry != null) {
                    agenticScope.checkpoint(registry);
                }
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void onSubagentInvoked(AgentInvocation agentInvocation) {
            lock.lock();
            try {
                completedAgentIds.add(agentInvocation.agentId());
                agentsInFlight--;
                unansweredAgentId = leftAQuestion(agentInvocation) ? agentInvocation.agentId() : null;
                Action chosenAction = planner.nextAction(
                        new PlanningContext(agenticScope, agentInvocation, PlannerBasedInvocationHandler.this));
                if (!subagentSuspended) {
                    // otherwise the suspension stays, whatever the agents still running make the planner choose,
                    // and also when the human answered in the meantime
                    this.nextAction = composeActions(this.nextAction, chosenAction);
                }
                saveExecutionState();
                if (registry != null) {
                    agenticScope.checkpoint(registry);
                }
            } finally {
                lock.unlock();
            }
        }

        /**
         * Whether the given invocation of a subagent left a question that a human has still to answer.
         */
        private boolean leftAQuestion(AgentInvocation agentInvocation) {
            return !agentInvocation.skipped()
                    && subagents.stream()
                            .filter(subagent -> subagent.agentId().equals(agentInvocation.agentId()))
                            .map(AgentInstance::outputKey)
                            .anyMatch(key -> key != null
                                    && agenticScope.state().get(key) instanceof SuspendedResponse<?> response
                                    && !response.isDone());
        }

        @Override
        public boolean propagateStreaming() {
            return allowStreamingOutput && planner.terminated();
        }

        private static Action composeActions(Action first, Action second) {
            if (first == null || first.isDone() || isEmptyCall(first)) {
                return second;
            }
            if (second == null || second.isDone() || isEmptyCall(second)) {
                return first;
            }

            List<AgentExecutor> agentsToCall = new ArrayList<>();
            agentsToCall.addAll(((Action.AgentCallAction) first).agentsToCall());
            agentsToCall.addAll(((Action.AgentCallAction) second).agentsToCall());
            return new Action.AgentCallAction(agentsToCall);
        }

        private static boolean isEmptyCall(Action action) {
            return action instanceof Action.AgentCallAction aca
                    && aca.agentsToCall().isEmpty();
        }
    }

    private boolean isRootCall() {
        return this.agenticScope == null;
    }

    private static void writeAgenticScope(DefaultAgenticScope agenticScope, Method method, Object[] args) {
        if (method.getDeclaringClass() == UntypedAgent.class) {
            agenticScope.writeStates((Map<String, Object>) args[0]);
        } else {
            Parameter[] parameters = method.getParameters();
            for (int i = 0; i < parameters.length; i++) {
                int index = i;
                if (InvocationParameters.class.isAssignableFrom(parameters[i].getType())) {
                    if (args[index] != null) {
                        agenticScope.writeExecutionContext(InvocationParameters.class, args[index]);
                    }
                } else {
                    AgentInvoker.optionalParameterName(parameters[i])
                            .ifPresent(argName -> agenticScope.writeState(argName, args[index]));
                }
            }
        }
    }

    private DefaultAgenticScope currentAgenticScope(AgenticScopeRegistry registry, Method method, Object[] args) {
        if (agenticScope != null) {
            return agenticScope;
        }

        Object memoryId = memoryId(method, args);
        DefaultAgenticScope newAgenticScope =
                memoryId != null ? getOrCreateAgenticScope(registry, memoryId) : createEphemeralAgenticScope(registry);
        return newAgenticScope.withErrorHandler(errorHandler);
    }

    private DefaultAgenticScope createEphemeralAgenticScope(AgenticScopeRegistry registry) {
        DefaultAgenticScope agenticScope = registry.createEphemeralAgenticScope();
        afterAgenticScopeCreated(agentListener, agenticScope);
        return agenticScope;
    }

    private DefaultAgenticScope getOrCreateAgenticScope(AgenticScopeRegistry registry, Object memoryId) {
        DefaultAgenticScope agenticScope = registry.get(memoryId);
        if (agenticScope == null) {
            agenticScope = registry.create(memoryId);
            afterAgenticScopeCreated(agentListener, agenticScope);
        }
        return agenticScope;
    }

    private Object memoryId(Method method, Object[] args) {
        Parameter[] parameters = method.getParameters();
        for (int i = 0; i < parameters.length; i++) {
            if (parameters[i].getAnnotation(MemoryId.class) != null) {
                return args[i];
            }
        }
        if (defaultMemoryIdSupplier != null) {
            return defaultMemoryIdSupplier.get();
        }
        return null;
    }

    private Object accessChatMemory(AgenticScope agenticScope, String methodName, Object memoryId) {
        ChatMemoryAccess chatMemoryAccess =
                ((ChatMemoryAccessProvider) defaultPlannerInstance).chatMemoryAccess(agenticScope);
        return switch (methodName) {
            case "getChatMemory" -> chatMemoryAccess.getChatMemory(memoryId);
            case "evictChatMemory" -> chatMemoryAccess.evictChatMemory(memoryId);
            default ->
                throw new UnsupportedOperationException("Unknown method on ChatMemoryAccess class : " + methodName);
        };
    }
}
