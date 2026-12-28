package dev.langchain4j.agentic.internal;

import static dev.langchain4j.agentic.internal.AgentUtil.agenticSystemDataTypes;
import static dev.langchain4j.agentic.internal.AgentUtil.argumentsFromMethod;
import static dev.langchain4j.agentic.internal.AgentUtil.hasSuspendedResponses;
import static dev.langchain4j.agentic.internal.AgentUtil.rawType;
import static dev.langchain4j.agentic.internal.AgentUtil.untypedAgentMemoryId;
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
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.ChatMemoryAccessProvider;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgentInvocation;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.AgenticScopeRegistry;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.PendingAsyncInvocation;
import dev.langchain4j.agentic.scope.PersistedDecisionAnswers;
import dev.langchain4j.agentic.scope.RecordedChatMemory;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class PlannerBasedInvocationHandler implements InvocationHandler, InternalAgent {

    private static final Logger LOG = LoggerFactory.getLogger(PlannerBasedInvocationHandler.class);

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
    private final boolean nameGiven;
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
        this.nameGiven = service.nameGiven();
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
            agenticScopeRegistry.compareAndSet(
                    null, new AgenticScopeRegistry(registryId(), agenticScopeStore, new RegistryOwner()));
        }
        return agenticScopeRegistry.get();
    }

    /**
     * @return what identifies the scopes of this agentic system in their store, together with their memory ids: the
     *         name of its type or, for an untyped system, which has the type of all the other ones, its name
     */
    private String registryId() {
        return type == UntypedAgent.class ? name : type.getName();
    }

    /**
     * Refuses a call with a memory id of an untyped agentic system that was not given a name, when its scope would
     * be saved in a store: under its default name, which every other unnamed system of that kind has too, the two
     * systems would read and overwrite the scope of each other.
     */
    private void checkStoredScopesHaveANameOfTheirOwn(AgenticScopeRegistry registry) {
        if (type == UntypedAgent.class && !nameGiven && registry.hasStore()) {
            throw new AgenticSystemConfigurationException("Cannot invoke the untyped agentic system '" + name
                    + "' with a memory id: its AgenticScope would be saved in the store under the name of the system"
                    + " and that memory id, and '" + name + "' is the default name of every untyped system of its"
                    + " kind. Give the system a name of its own with name(...) on its builder.");
        }
    }

    /**
     * What the registry of this agentic system, when it is the root one, needs from it to roll back and to fork its
     * scopes.
     */
    private final class RegistryOwner implements AgenticScopeRegistry.Owner {

        @Override
        public AgentListener listener() {
            return agentListener;
        }

        /**
         * Agents given the same chat memory store share one conversation there, under the memory id of the scope. So
         * the chat memories that the scope has no record of are cleared first, and the others are written in the
         * order they were recorded: the last one has the messages of all of them. One that fails does not stop the
         * others: the first failure is rethrown once they have all been visited.
         */
        @Override
        public void restoreChatMemories(DefaultAgenticScope agenticScope) {
            List<ChatMemoryRestorer> restorers = chatMemoryRestorers(agenticScope).stream()
                    .sorted(Comparator.comparingLong(restorer -> {
                        RecordedChatMemory recorded = agenticScope.recordedChatMemory(restorer.agentId());
                        return recorded == null ? 0 : recorded.order();
                    }))
                    .toList();
            RuntimeException failure = null;
            for (ChatMemoryRestorer restorer : restorers) {
                try {
                    restorer.restoreChatMemory(agenticScope);
                } catch (RuntimeException e) {
                    if (failure == null) {
                        failure = e;
                    } else if (failure != e) {
                        failure.addSuppressed(e);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public Set<String> memoryIdKeys() {
            Set<String> keys = new HashSet<>();
            if (UntypedAgent.class.isAssignableFrom(type)) {
                // written to the state with the rest of the input
                keys.add(UntypedAgent.MEMORY_ID_KEY);
            }
            for (Method method : type.getMethods()) {
                for (Parameter parameter : method.getParameters()) {
                    if (parameter.isAnnotationPresent(MemoryId.class)) {
                        AgentInvoker.optionalParameterName(parameter).ifPresent(keys::add);
                    }
                }
            }
            return keys;
        }
    }

    /**
     * The chat memories that this agentic system keeps for the given scope: the one of the agent of its planner, like
     * the planner agent of a supervisor, and the ones of its agents, each in the instance that works on that scope.
     */
    @Override
    public List<ChatMemoryRestorer> chatMemoryRestorers(DefaultAgenticScope agenticScope) {
        List<ChatMemoryRestorer> restorers = new ArrayList<>();
        if (defaultPlannerInstance instanceof ChatMemoryAccessProvider chatMemoryAccessProvider
                && chatMemoryAccessProvider.chatMemoryAccess(agenticScope) instanceof ChatMemoryRestorer restorer) {
            restorers.add(restorer);
        }
        for (AgentInstance subagent : subagents) {
            if (!(subagent instanceof AgentExecutor executor)) {
                continue;
            }
            Object agent = executor.agent();
            if (subagent.topology() == AgenticSystemTopology.AI_AGENT
                    && agent instanceof AgenticScopeOwner scopeOwner) {
                // an AI agent that is built for each scope keeps its chat memory in the instance of that scope
                agent = scopeOwner.withAgenticScope(agenticScope);
            }
            if (agent instanceof InternalAgent internalAgent) {
                restorers.addAll(internalAgent.chatMemoryRestorers(agenticScope));
            }
        }
        return restorers;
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
            // before the call starts, so that one that is refused leaves the scope as it found it
            checkNoArgumentAnswersAPendingResponse(currentScope, method, args);
        }
        try {
            return executeAgentMethod(registry, method, args, currentScope);
        } finally {
            if (isRootCall()) {
                // however the call ended, also in a way that the scope is not told about, like a failure before its
                // first agent or an error that is not an exception
                currentScope.rootCallOver();
            }
        }
    }

    private Object executeAgentMethod(
            AgenticScopeRegistry registry, Method method, Object[] args, DefaultAgenticScope currentScope) {
        // a call finding the state of its planner in the scope resumes one that was interrupted or suspended
        boolean interruptedCall = currentScope.hasState(EXECUTION_STATE_PREFIX + agentId());
        List<PendingAsyncInvocation> lostAsyncInvocations = List.of();
        if (isRootCall()) {
            // before writing the inputs of this call to the scope, which the asynchronous agents of the previous
            // call could read: the ones still running, and the ones that were lost and are invoked again
            currentScope.rootCallStarted();
            // again, for the question that an asynchronous agent of the previous call left while this one waited
            // for it
            checkNoArgumentAnswersAPendingResponse(currentScope, method, args);
            if (interruptedCall) {
                // the ones of the interrupted call are found before its inputs are written again, since one of them
                // can be under the output key of an agent that was lost, which would look completed
                lostAsyncInvocations = currentScope.lostAsyncInvocations();
            } else {
                invokeAgainAsyncAgentsOfThePreviousCall(currentScope);
            }
        }
        writeAgenticScope(currentScope, method, args);
        boolean suspendedBeforeCall = false;
        try {
            beforeCall.accept(currentScope);
        } catch (AgenticSystemSuspendedException e) {
            // it read a response that is still to be completed, as when the call is made again before the answer:
            // the call suspends as it does then, without asking its planner
            suspendedBeforeCall = true;
        }

        Map<String, Object> namedArgs = isRootCall() ? argToMap(method, args) : null;
        if (isRootCall()) {
            beforeAgentInvocation(agentListener, currentScope, this, namedArgs);
        }

        boolean compensated = compensatesThisInvocation();
        Object result;
        try {
            // they go on while this call does, as they did while the interrupted one was running
            lostAsyncInvocations.forEach(invocation -> invokeAgainLostAsyncAgent(currentScope, invocation));
            if (suspendedBeforeCall) {
                result = defaultPlannerInstance.suspend();
            } else {
                PlannerLoop loop = plannerLoop(currentScope, compensated);
                result = loop.loop();
                while (loop.answeredWhileSuspending()) {
                    // nothing is left for the caller to answer: this call goes on from the answer, as the next one
                    // would
                    loop = plannerLoop(currentScope, compensated);
                    result = loop.loop();
                }
            }
        } catch (AgenticSystemSuspendedException e) {
            // the planner read a response that is still to be completed before any of its agents could, like a
            // condition testing, for its first action, the question that an asynchronous agent left in the
            // meantime: this is no failure of the call, which suspends with its position left as it was saved,
            // for the call resuming it to ask the planner again
            result = defaultPlannerInstance.suspend();
        } catch (Exception e) {
            if (compensated) {
                // like a failing tool, a failing agent rolls back only when its invocation compensates: a workflow
                // that does not leaves what a nested workflow that does has done, once that one completed
                currentScope.compensateAll();
            }
            // a failed call is over, and what its agents did was just compensated: its position is not kept, so that
            // the next call on this scope is a new one, whatever its arguments, instead of a resume of this one
            forgetExecutionStates(currentScope);
            if (isRootCall()) {
                agentError(agentListener, currentScope, this, namedArgs, e);
                currentScope.rootCallEnded(agentListener, true);
            }
            throw e;
        }

        if (result instanceof Action action && action.isSuspended()) {
            if (isRootCall()) {
                currentScope.rootCallSuspended(agentListener);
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
            currentScope.rootCallEnded(agentListener, false);
        }

        return method.getReturnType().equals(ResultWithAgenticScope.class)
                ? new ResultWithAgenticScope<>(currentScope, output)
                : output;
    }

    /**
     * @return a loop for a new planner, which goes on from the position saved in the scope, if any
     */
    private PlannerLoop plannerLoop(DefaultAgenticScope agenticScope, boolean compensated) {
        Planner planner = plannerSupplier.get();
        planner.init(new InitPlanningContext(agenticScope, this, subagents));
        return new PlannerLoop(planner, agenticScope, compensated);
    }

    /**
     * Refuses a call of the root agent having an argument that would be written over a response that the scope is
     * still waiting for, like the answer of a human-in-the-loop step whose output key has the name of that argument:
     * the argument would be taken for the answer, and an approval given just by calling the agent again. The call
     * is refused before it starts: it is not counted as running, it does not wait for the asynchronous agents of the
     * previous call, and nothing is written to the scope or dropped from it.
     * <p>
     * A question that an asynchronous agent of the previous call, still running, has not left yet is not there to be
     * seen then, so this is checked again once the call has started, which waits for those agents, and before its
     * arguments are written to the scope.
     */
    private void checkNoArgumentAnswersAPendingResponse(
            DefaultAgenticScope agenticScope, Method method, Object[] args) {
        Set<String> argumentNames = new HashSet<>();
        if (method.getDeclaringClass() == UntypedAgent.class) {
            argumentNames.addAll(((Map<String, Object>) args[0]).keySet());
        } else {
            for (Parameter parameter : method.getParameters()) {
                if (!InvocationParameters.class.isAssignableFrom(parameter.getType())) {
                    AgentInvoker.optionalParameterName(parameter).ifPresent(argumentNames::add);
                }
            }
        }
        for (String argumentName : argumentNames) {
            if (agenticScope.state().get(argumentName) instanceof DeferredResponse<?> pending && !pending.isDone()) {
                throw new IllegalStateException("Cannot invoke the agent '" + name + "' on the AgenticScope '"
                        + agenticScope.memoryId() + "' with the argument '" + argumentName
                        + "': the scope holds under that name the pending response '" + pending.responseId()
                        + "', which is still waiting for its answer, and the argument would be taken for it. Give"
                        + " the answer with completePendingResponse(\"" + pending.responseId() + "\", ...), on the"
                        + " AgenticScope or on the suspended result, before invoking the agent again, or use"
                        + " different names for the argument and for the output key of the agent waiting for the"
                        + " answer.");
            }
        }
    }

    /**
     * Removes from the scope the position of this agentic system, which is over, and whatever is left of the ones of
     * the systems nested in it. A call resumed inside a nested system, after a rollback or an interruption, can take
     * another way, for instance since it was given another input: the position of that nested system would make a later
     * invocation of it start in the middle, without testing its activation condition.
     */
    private void forgetExecutionStates(DefaultAgenticScope agenticScope) {
        agenticScope.withoutBeingSaved(() -> {
            agenticScope.writeState(EXECUTION_STATE_PREFIX + agentId(), null);
            forgetExecutionStates(agenticScope, subagents);
        });
    }

    private static void forgetExecutionStates(DefaultAgenticScope agenticScope, List<AgentInstance> agents) {
        for (AgentInstance agent : agents) {
            if (!agent.leaf()) {
                agenticScope.writeState(EXECUTION_STATE_PREFIX + agent.agentId(), null);
                ActivationConditions.clearActivation(agent, agenticScope);
                forgetExecutionStates(agenticScope, agent.subagents());
            }
        }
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

    /**
     * Invokes again the asynchronous agents of the previous call that the scope lost, for a new call, which waits for
     * them before it starts, as it waits for the ones of the previous call still running when nothing was lost.
     * They are invoked one at a time: this call did not start yet, so an {@link AgentMonitor} has nothing to nest
     * them under, and records each of them as an execution of its own.
     */
    private void invokeAgainAsyncAgentsOfThePreviousCall(DefaultAgenticScope agenticScope) {
        for (PendingAsyncInvocation invocation : agenticScope.lostAsyncInvocations()) {
            invokeAgainLostAsyncAgent(agenticScope, invocation);
            agenticScope.awaitAsyncAgentsInvokedAgain();
        }
    }

    /**
     * Invokes again an asynchronous agent whose invocation the scope recorded and whose response it lost, which is
     * the case of a scope loaded from its store while the agent was running: wherever the agent is in this agentic
     * system, and whether the call that submitted it is the one being resumed or one that had ended. An agent that
     * is not submitted again, because it is not in the system anymore, is skipped, or fails before it starts, is not
     * pending anymore: its record is dropped, or every later call would try again, and could fail for it.
     */
    private void invokeAgainLostAsyncAgent(DefaultAgenticScope agenticScope, PendingAsyncInvocation invocation) {
        AgentExecutor agent = findAgent(subagents, invocation.targetAgentId());
        if (agent == null) {
            LOG.warn(
                    "The asynchronous agent '{}' (id '{}'), which was running when the AgenticScope '{}' was"
                            + " saved, is not an agent of '{}' anymore: it is not invoked again",
                    invocation.agentName(),
                    invocation.targetAgentId(),
                    agenticScope.memoryId(),
                    name);
            agenticScope.dropAsyncInvocation(invocation);
            return;
        }
        try {
            if (agent.invokeAgain(agenticScope, invocation)) {
                return;
            }
            LOG.warn(
                    "The asynchronous agent '{}' (id '{}'), which was running when the AgenticScope '{}' was"
                            + " saved, was invoked again and was not submitted, because it was skipped or because the"
                            + " error handler provided its result: it is not pending anymore",
                    invocation.agentName(),
                    invocation.agentId(),
                    agenticScope.memoryId());
        } catch (RuntimeException e) {
            LOG.warn(
                    "The asynchronous agent '{}' (id '{}'), which was running when the AgenticScope '{}' was"
                            + " saved, failed before it could be submitted again: it is not pending anymore, and the"
                            + " call goes on without its result",
                    invocation.agentName(),
                    invocation.agentId(),
                    agenticScope.memoryId(),
                    e);
        }
        agenticScope.dropAsyncInvocation(invocation);
    }

    private static AgentExecutor findAgent(List<AgentInstance> agents, String agentId) {
        for (AgentInstance agent : agents) {
            if (agent instanceof AgentExecutor executor && agentId.equals(agent.agentId())) {
                return executor;
            }
            AgentExecutor found = findAgent(agent.subagents(), agentId);
            if (found != null) {
                return found;
            }
        }
        return null;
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
        return agentInstanceClass == InternalAgent.class
                ? agentInstanceClass.cast(this)
                : defaultPlannerInstance.as(agentInstanceClass, this);
    }

    @Override
    public AgentListener listener() {
        return agentListener;
    }

    private class PlannerLoop implements PlannerExecutor {
        private static final String COMPLETED_AGENTS_KEY = "__completedAgents";
        private static final String DONE_KEY = "__done";
        private static final String RESULT_KEY = "__result";
        private static final String CALL_STARTED_KEY = "__callStarted";
        // where 1.25.0 saved the ids of the asynchronous subagents that were still running
        private static final String PENDING_ASYNC_AGENTS_OF_1_25_KEY = "__pendingAsyncAgents";
        private static final String UNANSWERED_AGENT_KEY = "__unansweredAgent";

        private final Planner planner;
        private final DefaultAgenticScope agenticScope;
        private final ReentrantLock lock = new ReentrantLock();
        // the agents of the action in flight that completed: a planner resumed while that action was in flight must
        // not call them again
        private final Set<String> completedAgentIds = new java.util.HashSet<>();
        // the agents of the action in flight that did not notify the planner yet
        private int agentsInFlight;
        // the last agent that completed, if it left a question that a human did not answer yet
        private String unansweredAgentId;
        // whether a subagent suspended: it goes on only once the agents still running completed
        private boolean subagentSuspended;
        // how many of the responses that the scope waited for had been completed when this loop started
        private final int answeredResponsesAtStart;
        // the last invocation of a subagent that the planner was notified of
        private AgentInvocation lastInvocation;
        // whether the last action called one agent only, which a resumed planner that had completed returns again
        private boolean singleAgentAction;
        // the responses that the scope was waiting for when this loop last saved it
        private Set<String> pendingWhenSaved = Set.of();

        private volatile Action nextAction = null;
        // whether this invocation compensates on error, which every invocation of its subagents is told
        private final boolean compensated;

        private PlannerLoop(Planner planner, DefaultAgenticScope agenticScope, boolean compensated) {
            this.planner = planner;
            this.agenticScope = agenticScope;
            this.compensated = compensated;
            this.answeredResponsesAtStart = agenticScope.answeredResponses();
        }

        @SuppressWarnings("unchecked")
        public Object loop() {
            if (hasSuspendedResponses(agenticScope)) {
                // called again before the human answered: no agent of this planner runs, and the planner, which can
                // need the answer, is not asked
                return planner.suspend();
            }
            Map<String, Object> savedState = agenticScope.readState(executionStateId(), Map.of());
            warnAboutAsyncAgentsSavedBy125(savedState);
            if (savedState.containsKey(CALL_STARTED_KEY)) {
                // it only tells that the call had started, which the caller of this loop needs to know: there is
                // nothing to restore
                savedState = Map.of();
            }
            if (Boolean.TRUE.equals(savedState.get(DONE_KEY))) {
                // the planner had completed when this state was saved: its result is returned without asking it again
                nextAction = savedState.containsKey(RESULT_KEY)
                        ? planner.done(PersistedDecisionAnswers.fromPersisted(savedState.get(RESULT_KEY)))
                        : planner.done();
            } else {
                if (!savedState.isEmpty()) {
                    restoreCompletedAgents(savedState);
                    planner.restoreExecutionState(savedState);
                } else {
                    // a new run: the values that the agents of this planner computed in its previous runs, which
                    // it recorded as such, would make a planner deciding from what the scope holds find its work
                    // already done
                    agenticScope.forgetComputedKeys(agentId());
                }
                nextAction = filterCompletedAgents(planner.firstAction(
                        new PlanningContext(agenticScope, null, PlannerBasedInvocationHandler.this)));
                if (savedState.isEmpty()) {
                    // without waiting for an agent to complete: an agentic system nested in this one saves the
                    // scope at each of its own steps, and a planner resumed from the first of those copies would
                    // otherwise choose again, possibly another agent than the one whose state is saved there
                    writeExecutionState(new HashMap<>(planner.executionState()));
                }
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
                    saveQuestionLeftLater();
                    nextAction = planner.suspend();
                    break;
                }

                List<AgentExecutor> agents = ((Action.AgentCallAction) action).agentsToCall();
                if (agents.isEmpty()) {
                    throw noProgress();
                }
                actionInFlight(agents.size());
                singleAgentAction = agents.size() == 1;
                nextAction = null;
                if (agents.size() == 1) {
                    agents.get(0).execute(agenticScope, this, compensated);
                } else {
                    parallelExecution(agents);
                }
                // the agents recorded as completed are the ones of the action in flight only, also when they were
                // restored for the first action of a resumed planner
                actionInFlight(0);
            }

            if (nextAction != null && nextAction.isSuspended()) {
                return nextAction;
            }

            if (hasSuspendedResponses(agenticScope)) {
                saveQuestionLeftLater();
                return planner.suspend();
            }

            // Clear execution state when planner is done
            Object position = agenticScope.state().get(executionStateId());
            forgetExecutionStates(agenticScope);

            try {
                return result();
            } catch (AgenticSystemSuspendedException e) {
                // the result is, or is computed from, a response that is still to be completed, like the question
                // left by an asynchronous agent that was still running: the planner is not done yet for a call
                // resuming the system, which finds its position again
                agenticScope.writeState(executionStateId(), position);
                saveQuestionLeftLater();
                return planner.suspend();
            }
        }

        /**
         * Called when this loop is about to return because the scope is waiting for an answer. An agent that leaves
         * a question usually does it before it notifies the planner, which is when the loop records it as the agent
         * to be answered and saves the scope, with the question. An asynchronous agent notifies the planner when it
         * is submitted and leaves its question later, at any moment, so both are checked again here.
         * <p>
         * When the planner had completed after calling one agent, that agent is recorded as the one that the resumed
         * planner, which returns it again, is asked about instead of invoking it: it is the one that left the
         * question, or one that completed while the question was still to be left, like an agentic system whose
         * asynchronous agent left it afterwards. And the scope is saved if it was not since the question is there,
         * so that a scope loaded from its store holds the question instead of an asynchronous agent to invoke
         * again: for the agent of this system that left the question, or for none, when it is one of a system
         * nested in this one, whose loop had ended by then.
         */
        private void saveQuestionLeftLater() {
            lock.lock();
            try {
                boolean saved = pendingWhenSaved.containsAll(agenticScope.pendingResponseIds());
                Action action = nextAction;
                if (action != null
                        && action.isDone()
                        && singleAgentAction
                        && lastInvocation != null
                        && !lastInvocation.skipped()) {
                    // added to the position saved when the planner was last notified
                    Map<String, Object> position =
                            new HashMap<>(agenticScope.readState(executionStateId(), Map.<String, Object>of()));
                    if (!position.containsKey(UNANSWERED_AGENT_KEY)) {
                        position.remove(CALL_STARTED_KEY);
                        position.put(UNANSWERED_AGENT_KEY, lastInvocation.agentId());
                        writeExecutionState(position);
                        saved = false;
                    }
                }
                if (!saved) {
                    AgentInstance asker = subagents.stream()
                            .filter(this::awaitsAnswer)
                            .findFirst()
                            .orElse(null);
                    saveStep(
                            Event.SUSPENDED,
                            asker == null ? null : asker.name(),
                            asker == null ? null : asker.agentId());
                }
            } finally {
                lock.unlock();
            }
        }

        /**
         * Writes the given state to the scope. When it is empty, like the one of a parallel planner none of whose
         * agents completed, the root agent writes that its call started instead: a copy of the scope saved in the
         * meantime by a system nested in it would otherwise look like the one of a scope between two calls, and the
         * call resuming from it would take itself for a new one.
         */
        private void writeExecutionState(Map<String, Object> execState) {
            if (execState.isEmpty() && isRootCall()) {
                execState.put(CALL_STARTED_KEY, true);
            }
            agenticScope.writeState(executionStateId(), execState.isEmpty() ? null : execState);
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
                // the planner chooses another action: the agents restored as completed are the ones of the action
                // that this agent ended
                completedAgentIds.clear();
                String answerKey = agent.outputKey();
                AgentInvocation answered = new AgentInvocation(
                        agent.type(),
                        agent.name(),
                        agent.agentId(),
                        recordedInput(agent.agentId()),
                        answerKey == null || answerKey.isBlank() ? null : agenticScope.readState(answerKey));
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

        /**
         * @return the input of the last invocation of the given agent, as the scope recorded it when the agent
         *         completed
         */
        private Map<String, Object> recordedInput(String agentId) {
            Map<String, Object> input = Map.of();
            for (AgentInvocation invocation : agenticScope.agentInvocations()) {
                if (agentId.equals(invocation.agentId())) {
                    input = invocation.input();
                }
            }
            return input;
        }

        /**
         * A scope saved by 1.25.0 only names the asynchronous subagents that were still running, in the state of
         * their planner, and that version invoked them again when it resumed the call. This one records their
         * invocations in the scope with their arguments, which that scope does not have, so they are not invoked
         * again and nothing writes their results: the call that is resumed is told why it does not find them.
         */
        private void warnAboutAsyncAgentsSavedBy125(Map<String, Object> savedState) {
            if (savedState.get(PENDING_ASYNC_AGENTS_OF_1_25_KEY) instanceof List<?> pendingAgentIds) {
                List<String> lost = subagents.stream()
                        .filter(subagent -> pendingAgentIds.contains(subagent.agentId())
                                && !agenticScope.state().containsKey(subagent.outputKey()))
                        .map(subagent -> "'" + subagent.name() + "' (output key '" + subagent.outputKey() + "')")
                        .toList();
                if (!lost.isEmpty()) {
                    LOG.warn(
                            "AgenticScope '{}' was saved by LangChain4j 1.25.0 while the asynchronous agents {} of"
                                    + " '{}' were still running. Their invocations are not in a scope saved by that"
                                    + " version, so they are not invoked again by the call that is resumed, and their"
                                    + " output keys have no value: write those values to the scope before the call"
                                    + " reads them, or evict the scope and start the call again.",
                            agenticScope.memoryId(),
                            lost,
                            name);
                }
            }
        }

        private void restoreCompletedAgents(Map<String, Object> savedState) {
            Object completed = savedState.get(COMPLETED_AGENTS_KEY);
            if (completed instanceof List<?> list) {
                for (Object id : list) {
                    completedAgentIds.add(id.toString());
                }
            }
            unansweredAgentId = (String) savedState.get(UNANSWERED_AGENT_KEY);
        }

        /**
         * Starts an action calling the given number of agents, or ends it when there is none left to call: the
         * agents of an action that ended are not recorded as completed anymore.
         */
        private void actionInFlight(int agentsToCall) {
            lock.lock();
            try {
                agentsInFlight = agentsToCall;
                if (agentsToCall == 0) {
                    completedAgentIds.clear();
                }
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
            Executor exec = DefaultExecutorProvider.contextAwareExecutor(
                    executor != null ? executor : DefaultExecutorProvider.getDefaultExecutor());
            var tasks = agents.stream()
                    .map(agentExecutor -> CompletableFuture.supplyAsync(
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
                    agenticScope.settleState(outputKey, result);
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
            if (actionCompleted
                    && action != null
                    && action.isDone()
                    && !action.isSuspended()
                    && resultCanBeSaved(action)) {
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
            writeExecutionState(execState);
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
                        && !DefaultAgenticScope.isSerializable(
                                agenticScope.state().get(subagentOutputKey))) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Whether this loop ended suspended by a subagent, and the answer that the scope was waiting for arrived
         * since it started, for instance while other agents were still running: nothing is pending anymore, so the
         * agentic system can go on. A planner that suspended by itself, with nothing awaited, returns to its caller.
         */
        private boolean answeredWhileSuspending() {
            return subagentSuspended
                    && !hasSuspendedResponses(agenticScope)
                    && agenticScope.answeredResponses() != answeredResponsesAtStart;
        }

        @Override
        public void onSubagentSuspended(AgentInstance subagent) {
            lock.lock();
            try {
                subagentSuspended = true;
                this.nextAction = planner.suspend();
                saveExecutionState();
                saveStep(Event.SUSPENDED, subagent.name(), subagent.agentId());
            } finally {
                lock.unlock();
            }
        }

        /**
         * The invocation is settled together with the saving of the state of the planner, which moved past that
         * agent, so that every saved copy of the scope has both or none.
         */
        @Override
        public void onSubagentInvoked(AgentInvocation agentInvocation, Runnable settleInvocation) {
            boolean settled = false;
            lock.lock();
            try {
                completedAgentIds.add(agentInvocation.agentId());
                agentsInFlight--;
                lastInvocation = agentInvocation;
                unansweredAgentId = leftAQuestion(agentInvocation) ? agentInvocation.agentId() : null;
                Action chosenAction = planner.nextAction(
                        new PlanningContext(agenticScope, agentInvocation, PlannerBasedInvocationHandler.this));
                if (!subagentSuspended) {
                    // otherwise the suspension stays, whatever the agents still running make the planner choose,
                    // and also when the human answered in the meantime
                    this.nextAction = composeActions(this.nextAction, chosenAction);
                }
                settled = true;
                agenticScope.withoutBeingSaved(() -> {
                    settleInvocation.run();
                    saveExecutionState();
                });
                saveStep(savedFor(agentInvocation), agentInvocation.agentName(), agentInvocation.agentId());
            } finally {
                lock.unlock();
                if (!settled) {
                    // the planner failed: what the agent left in the scope has to be settled anyway
                    settleInvocation.run();
                }
            }
        }

        /**
         * Saves the scope after a step of this agentic system. The steps of a nested one are saved only when the
         * scope has a history, which is what its checkpoints are for: a store that keeps only the latest copy is
         * given one after each agent of the root system, and so once a nested system completes, instead of one more
         * write for each agent at every depth.
         */
        private void saveStep(Event event, String agentName, String agentId) {
            // taken before saving: a question arriving in between is then saved once more, instead of never
            pendingWhenSaved = agenticScope.pendingResponseIds();
            if (isRootCall() || agenticScope.hasHistory()) {
                agenticScope.save(event, agentName, agentId);
            }
        }

        /**
         * What the scope is saved for after the given invocation of a subagent: the agent was skipped, it left a
         * response that suspends the agentic system, like a human-in-the-loop step waiting for its answer, or it
         * completed.
         */
        private Event savedFor(AgentInvocation agentInvocation) {
            if (agentInvocation.skipped()) {
                return Event.AGENT_SKIPPED;
            }
            return leftAQuestion(agentInvocation) ? Event.SUSPENDED : Event.AGENT_COMPLETED;
        }

        /**
         * Whether the given invocation of a subagent left a question that a human has still to answer.
         */
        private boolean leftAQuestion(AgentInvocation agentInvocation) {
            return !agentInvocation.skipped()
                    && subagents.stream()
                            .filter(subagent -> subagent.agentId().equals(agentInvocation.agentId()))
                            .anyMatch(this::awaitsAnswer);
        }

        /**
         * Whether the output key of the given subagent holds a question that a human has still to answer.
         */
        private boolean awaitsAnswer(AgentInstance subagent) {
            String key = subagent.outputKey();
            return key != null
                    && agenticScope.state().get(key) instanceof SuspendedResponse<?> response
                    && !response.isDone();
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

    /**
     * Writes the input of this invocation to the scope. The one of the root agent comes from its caller, so its
     * values are new ones for every planner of the agentic system, also when the caller gives back a value that one
     * of them had computed. The one of a nested system was read from the scope, so it is not written back: an agent
     * running in parallel can have written a newer value since. Only what the scope does not have is written there,
     * like the default value of an argument, and the item that a parallel mapper gives to each copy of the system.
     * The arguments that its method declares are values for its own planner to start from, while an untyped one is
     * given the whole state, which says nothing about any of them.
     */
    private void writeAgenticScope(DefaultAgenticScope agenticScope, Method method, Object[] args) {
        if (method.getDeclaringClass() == UntypedAgent.class) {
            if (isRootCall()) {
                agenticScope.writeStates((Map<String, Object>) args[0]);
            }
            return;
        }
        String mappedArgument = CurrentAgentInvocation.mappedArgument();
        Parameter[] parameters = method.getParameters();
        for (int i = 0; i < parameters.length; i++) {
            int index = i;
            if (InvocationParameters.class.isAssignableFrom(parameters[i].getType())) {
                if (args[index] != null) {
                    agenticScope.writeExecutionContext(InvocationParameters.class, args[index]);
                }
            } else {
                AgentInvoker.optionalParameterName(parameters[i]).ifPresent(argName -> {
                    if (isRootCall()) {
                        agenticScope.writeState(argName, args[index]);
                    } else {
                        agenticScope.forgetWhoComputed(argName, plannerAgentId -> !plannerAgentId.equals(agentId()));
                        if (argName.equals(mappedArgument)) {
                            agenticScope.settleState(argName, args[index]);
                        } else {
                            agenticScope.settleReadValue(argName, null, args[index]);
                        }
                    }
                });
            }
        }
    }

    private DefaultAgenticScope currentAgenticScope(AgenticScopeRegistry registry, Method method, Object[] args) {
        if (agenticScope != null) {
            return agenticScope;
        }

        Object memoryId = memoryId(method, args);
        if (memoryId != null) {
            checkStoredScopesHaveANameOfTheirOwn(registry);
        }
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
        if (method.getDeclaringClass() == UntypedAgent.class) {
            // an untyped agent has no parameter to annotate: its memory id is an entry of its input
            Object memoryId = untypedAgentMemoryId((Map<String, Object>) args[0]);
            if (memoryId != null) {
                return memoryId;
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
