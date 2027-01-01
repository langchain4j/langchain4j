package dev.langchain4j.agentic.internal;

import static dev.langchain4j.agentic.internal.AgentUtil.agenticSystemDataTypes;
import static dev.langchain4j.agentic.internal.AgentUtil.argToMap;
import static dev.langchain4j.agentic.internal.AgentUtil.argumentsFromMethod;
import static dev.langchain4j.agentic.internal.AgentUtil.boxed;
import static dev.langchain4j.agentic.internal.AgentUtil.hasSuspendedResponses;
import static dev.langchain4j.agentic.internal.AgentUtil.rawType;
import static dev.langchain4j.agentic.internal.AgentUtil.untypedAgentInvocationArguments;
import static dev.langchain4j.agentic.internal.AgentUtil.untypedAgentMemoryId;
import static dev.langchain4j.agentic.internal.AgentUtil.withDescendants;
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
import dev.langchain4j.agentic.scope.AgenticScopeRegistry;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.PendingAsyncInvocation;
import dev.langchain4j.agentic.scope.RecordedChatMemory;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.PersistedDecisionAnswers;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.agentic.workflow.impl.ParallelMapperServiceImpl;
import dev.langchain4j.internal.DefaultExecutorProvider;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.invocation.LangChain4jManaged;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.service.MemoryId;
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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

public class PlannerBasedInvocationHandler implements InvocationHandler, InternalAgent, AgenticScopeRegistry.Owner {

    private static final Logger LOG = LoggerFactory.getLogger(PlannerBasedInvocationHandler.class);

    /**
     * The prefix of the keys under which the execution states of the planners are saved in the scope.
     */
    static final String EXECUTION_STATE_PREFIX = "__planner_state_";

    private final AbstractServiceBuilder<?, ?> service;

    private final Supplier<Planner> plannerSupplier;

    private final Planner defaultPlannerInstance;

    // what the builder was configured with when the agentic system was built, which a change made to the builder
    // afterwards does not reach
    private final String name;
    private final boolean nameGiven;
    private final String description;
    private final String outputKey;
    private final Function<AgenticScope, Object> output;
    private final Consumer<AgenticScope> beforeCall;
    private final Function<ErrorContext, ErrorRecoveryResult> errorHandler;
    private final Executor executor;
    private final @Nullable AgenticScopeStore agenticScopeStore;
    private final Supplier<Object> defaultMemoryIdSupplier;

    private final List<AgentArgument> arguments;
    private final List<AgentInstance> subagents;

    /**
     * The scope that this handler works on, when it was created for an invocation of its agentic system as a
     * subagent, or {@code null} for the one that the system was built with: the root agent, which works on the scope
     * of each call.
     */
    private final DefaultAgenticScope agenticScope;

    private final AtomicReference<AgenticScopeRegistry> agenticScopeRegistry = new AtomicReference<>();

    private AgentListener agentListener;
    private boolean allowStreamingOutput;
    private String agentId;
    private InternalAgent parent;

    public PlannerBasedInvocationHandler(AbstractServiceBuilder<?, ?> service, Supplier<Planner> plannerSupplier) {
        this.service = service;
        this.plannerSupplier = plannerSupplier;
        this.defaultPlannerInstance = plannerSupplier.get();
        this.name = service.name;
        this.nameGiven = service.nameGiven();
        this.description = service.description;
        this.outputKey = service.outputKey;
        this.output = service.output;
        this.beforeCall = service.beforeCall;
        this.errorHandler = service.errorHandler;
        this.executor = service.executor;
        this.agenticScopeStore = service.agenticScopeStore;
        this.defaultMemoryIdSupplier = service.defaultMemoryIdSupplier;
        this.arguments = service.agenticMethod != null ? argumentsFromMethod(service.agenticMethod) : List.of();
        this.subagents = List.copyOf(service.subagents);
        this.agenticScope = null;
        this.agentListener = service.agentListener;
        this.allowStreamingOutput = hasStreamingOutput();
        this.agentId = service.name;

        for (int i = 0; i < service.subagents.size(); i++) {
            service.subagents.get(i).setParent(this, i);
        }
        agenticSystemDataTypes(this);
    }

    /**
     * The handler of an invocation of the given agentic system, as a subagent, on the given scope. What the system
     * inherits from its parent is taken from the parent again instead of from the original, which has what it
     * inherited from all of them when the system was given to several parents, and is not passed on to the subagents,
     * which have it since the system was built.
     */
    private PlannerBasedInvocationHandler(PlannerBasedInvocationHandler original, DefaultAgenticScope agenticScope) {
        this.service = original.service;
        this.plannerSupplier = original.plannerSupplier;
        this.defaultPlannerInstance = original.defaultPlannerInstance;
        this.name = original.name;
        this.nameGiven = original.nameGiven;
        this.description = original.description;
        this.outputKey = original.outputKey;
        this.output = original.output;
        this.beforeCall = original.beforeCall;
        this.errorHandler = original.errorHandler;
        this.executor = original.executor;
        this.agenticScopeStore = original.agenticScopeStore;
        this.defaultMemoryIdSupplier = original.defaultMemoryIdSupplier;
        this.arguments = original.arguments;
        this.subagents = original.subagents;
        this.agenticScope = agenticScope;
        this.agentId = original.agentId;
        this.parent = original.parent;
        AgentListener parentListener = parent == null ? null : parent.listener();
        this.agentListener = parentListener != null && parentListener.inheritedBySubagents()
                ? composeWithInherited(service.agentListener, parentListener)
                : service.agentListener;
        this.allowStreamingOutput = hasStreamingOutput() && (parent == null || parent.allowStreamingOutput());
    }

    private boolean hasStreamingOutput() {
        return UntypedAgent.class.isAssignableFrom(type()) || TokenStream.class.isAssignableFrom(rawType(outputType()));
    }

    public AgenticScopeOwner withAgenticScope(DefaultAgenticScope agenticScope) {
        PlannerBasedInvocationHandler newHandler = new PlannerBasedInvocationHandler(this, agenticScope);
        if (service.agentInstanceFactory != null) {
            return (AgenticScopeOwner) service.agentInstanceFactory.apply(newHandler);
        }
        return (AgenticScopeOwner) Proxy.newProxyInstance(
                type().getClassLoader(),
                new Class<?>[] {type(), InternalAgent.class, AgenticScopeOwner.class},
                newHandler);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Exception {
        if (method.getDeclaringClass() == AgenticScopeOwner.class) {
            return switch (method.getName()) {
                case "withAgenticScope" -> withAgenticScope((DefaultAgenticScope) args[0]);
                case "registry" -> agenticScopeRegistry();
                default ->
                    throw new UnsupportedOperationException(
                            "Unknown method on AgenticScopeOwner class : " + method.getName());
            };
        }

        if (method.getDeclaringClass() == AgenticScopeAccess.class) {
            return switch (method.getName()) {
                case "getAgenticScope" -> agenticScopeRegistry().get(args[0]);
                case "evictAgenticScope" -> evictAgenticScope(args[0], false);
                case "deleteAgenticScope" -> evictAgenticScope(args[0], true);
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
                case "toString" -> toString();
                case "hashCode" -> System.identityHashCode(this);
                default ->
                    throw new UnsupportedOperationException("Unknown method on Object class : " + method.getName());
            };
        }

        if (method.getDeclaringClass() == ChatMemoryAccess.class) {
            Object memoryId = args[0];
            return accessChatMemory(getOrCreateAgenticScope(memoryId), method.getName(), memoryId);
        }

        return executeAgentMethod(method, args);
    }

    private AgenticScopeRegistry agenticScopeRegistry() {
        if (isRootCall() && agenticScopeRegistry.get() == null) {
            agenticScopeRegistry.compareAndSet(
                    null, new AgenticScopeRegistry(registryId(), agenticScopeStore, this));
        }
        return agenticScopeRegistry.get();
    }

    /**
     * @return what identifies the scopes of this agentic system in their store, together with their memory ids: the
     *         name of its type or, for an untyped system, which has the type of all the other ones, its name
     */
    private String registryId() {
        return type() == UntypedAgent.class ? name : type().getName();
    }

    /**
     * Refuses a call with a memory id of an untyped agentic system that was not given a name, when its scope would
     * be saved in a store: under its default name, which every other unnamed system of that kind has too, the two
     * systems would read and overwrite the scope of each other.
     */
    private void checkStoredScopesHaveANameOfTheirOwn() {
        if (type() == UntypedAgent.class && !nameGiven && agenticScopeRegistry().hasStore()) {
            throw new AgenticSystemConfigurationException("Cannot invoke the untyped agentic system '" + name
                    + "' with a memory id: its AgenticScope would be saved in the store under the name of the system"
                    + " and that memory id, and '" + name + "' is the default name of every untyped system of its"
                    + " kind. Give the system a name of its own with name(...) on its builder.");
        }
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
        forEachRethrowingFirstFailure(restorers, restorer -> restorer.restoreChatMemory(agenticScope));
    }

    @Override
    public Function<ErrorContext, ErrorRecoveryResult> errorHandler() {
        return errorHandler;
    }

    @Override
    public Set<String> memoryIdKeys() {
        Set<String> keys = new HashSet<>();
        if (UntypedAgent.class.isAssignableFrom(type())) {
            // written to the state with the rest of the input
            keys.add(UntypedAgent.MEMORY_ID_KEY);
        }
        for (Method method : type().getMethods()) {
            for (Parameter parameter : method.getParameters()) {
                if (parameter.isAnnotationPresent(MemoryId.class)) {
                    AgentInvoker.optionalParameterName(parameter).ifPresent(keys::add);
                }
            }
        }
        return keys;
    }

    /**
     * Gives each of the given items to the given action, also when the action fails for one of them: the first
     * failure is rethrown once they have all been visited, with the other ones added to it as suppressed exceptions.
     */
    private static <T> void forEachRethrowingFirstFailure(List<T> items, Consumer<T> action) {
        RuntimeException failure = null;
        for (T item : items) {
            try {
                action.accept(item);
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
            if (subagent.topology() == AgenticSystemTopology.AI_AGENT && agent instanceof AgenticScopeOwner scopeOwner) {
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
    private boolean evictAgenticScope(Object memoryId, boolean delete) {
        AgenticScopeRegistry registry = agenticScopeRegistry();
        DefaultAgenticScope scope = registry.getInMemory(memoryId);
        boolean evicted = registry.evict(memoryId, agentListener);

        // the planner-based agents have no chat memory of their own, and the one of a supervisor is reached through
        // the scope: only the AI agents are asked for theirs
        List<ChatMemoryAccess> aiAgents = new ArrayList<>();
        withDescendants(subagents).forEach(agent -> {
            if (agent.topology() == AgenticSystemTopology.AI_AGENT
                    && agent instanceof AgentExecutor executor
                    && executor.agent() instanceof ChatMemoryAccess chatMemoryAccess) {
                aiAgents.add(chatMemoryAccess);
            }
        });
        if (scope != null) {
            for (Object cachedAgent : scope.cachedAgents()) {
                if (cachedAgent instanceof ChatMemoryAccess chatMemoryAccess) {
                    aiAgents.add(chatMemoryAccess);
                }
            }
        }
        forEachRethrowingFirstFailure(aiAgents, aiAgent -> evictChatMemory(aiAgent, memoryId, delete));
        return evicted;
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

    private Object executeAgentMethod(Method method, Object[] args) {
        DefaultAgenticScope currentScope = currentAgenticScope(method, args);
        if (isRootCall()) {
            // before the call starts, so that one that is refused leaves the scope as it found it
            checkNoArgumentAnswersAPendingResponse(currentScope, method, args);
        }
        try {
            return executeAgentMethod(method, args, currentScope);
        } finally {
            if (isRootCall()) {
                // however the call ended, also in a way that the scope is not told about, like a failure before its
                // first agent or an error that is not an exception
                currentScope.rootCallOver();
            }
        }
    }

    /**
     * @param method the method that was called, or {@code null} for the root agent resumed from its scope, see
     *        {@link #resume}: it has no arguments, so nothing is written to the scope, and it returns the plain
     *        output of the agentic system
     */
    private Object executeAgentMethod(@Nullable Method method, Object[] args, DefaultAgenticScope currentScope) {
        boolean resumedFromScope = method == null;
        // a call finding the state of its planner in the scope resumes one that was interrupted or suspended
        boolean interruptedCall = hasCallInProgress(currentScope);
        List<PendingAsyncInvocation> lostAsyncInvocations = List.of();
        if (isRootCall()) {
            // before writing the inputs of this call to the scope, which the asynchronous agents of the previous
            // call could read: the ones still running, and the ones that were lost and are invoked again
            currentScope.rootCallStarted();
            if (!resumedFromScope) {
                // again, for the question that an asynchronous agent of the previous call left while this one
                // waited for it
                checkNoArgumentAnswersAPendingResponse(currentScope, method, args);
            }
            if (interruptedCall) {
                // the ones of the interrupted call are found before its inputs are written again, since one of them
                // can be under the output key of an agent that was lost, which would look completed
                lostAsyncInvocations = currentScope.lostAsyncInvocations();
            } else {
                invokeAgainAsyncAgentsOfThePreviousCall(currentScope);
            }
        }
        if (!resumedFromScope) {
            writeAgenticScope(currentScope, method, args);
        }
        // a new call of the root agent is in progress from here, before anything of it runs: one that suspends
        // before its first agent is then resumed like any other
        boolean startingRootCall = isRootCall() && !interruptedCall;
        if (startingRootCall) {
            Map<String, Object> started = new HashMap<>();
            started.put(PlannerLoop.CALL_STARTED_KEY, true);
            currentScope.writeState(EXECUTION_STATE_PREFIX + agentId(), started);
        }
        boolean suspendedBeforeCall = false;
        try {
            beforeCall.accept(currentScope);
        } catch (AgenticSystemSuspendedException e) {
            // it read a response that is still to be completed, as when the call is made again before the answer:
            // the call suspends as it does then, without asking its planner
            suspendedBeforeCall = true;
        } catch (RuntimeException e) {
            if (startingRootCall) {
                // the call never started, and nothing was saved of it
                forgetExecutionStates(currentScope);
            }
            throw e;
        }
        if (startingRootCall) {
            // with its inputs, before its first agent: until that agent completes this is all there is of the call
            // in the store, for whoever finds the scope there after a crash
            try {
                currentScope.save(Event.CALL_STARTED, null, null);
            } catch (RuntimeException e) {
                forgetExecutionStates(currentScope);
                throw e;
            }
        }

        Map<String, Object> namedArgs =
                !isRootCall() ? null : resumedFromScope ? inputsHeldBy(currentScope) : argToMap(method, args);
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
                PlannerLoop loop;
                do {
                    // again when a subagent suspended it and nothing is left for the caller to answer: this call
                    // goes on from the answer, as the next one would
                    loop = plannerLoop(currentScope, compensated);
                    result = loop.loop();
                } while (loop.answeredWhileSuspending());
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
            if (isRootCall() && returnsItsResultWithTheScope(method)) {
                return new ResultWithAgenticScope<>(currentScope, null, true, () ->
                        (ResultWithAgenticScope) executeAgentMethod(method, args));
            }
            throw new AgenticSystemSuspendedException(currentScope);
        }

        Object output = outputKey != null ? currentScope.readState(outputKey) : result;

        if (isRootCall()) {
            afterAgentInvocation(agentListener, currentScope, this, namedArgs, output);
            currentScope.rootCallEnded(agentListener, false);
        }

        return returnsItsResultWithTheScope(method) ? new ResultWithAgenticScope<>(currentScope, output) : output;
    }

    private static boolean returnsItsResultWithTheScope(@Nullable Method method) {
        return method != null && method.getReturnType().equals(ResultWithAgenticScope.class);
    }

    /**
     * A call of this agentic system is in progress on a scope from when the state of its planner is written there,
     * which is before its first agent is invoked, until the call ends or fails, which removes it.
     */
    @Override
    public boolean hasCallInProgress(DefaultAgenticScope agenticScope) {
        return agenticScope.hasState(EXECUTION_STATE_PREFIX + agentId());
    }

    /**
     * Makes the call of the root agent that is in progress on the given scope go on, with the inputs that the scope
     * holds in place of the arguments of a call. The type asked for is checked first, so that a wrong one fails
     * before anything runs.
     */
    @Override
    public <T> T resume(DefaultAgenticScope agenticScope, Class<T> resultType) {
        checkStoredScopesHaveANameOfTheirOwn();
        checkResultType(agenticScope, resultType);
        try {
            Object output = executeAgentMethod(null, null, agenticScope);
            return outputType() == void.class ? null : boxed(resultType).cast(output);
        } finally {
            agenticScope.rootCallOver();
        }
    }

    /**
     * Refuses a type that the result of this agentic system cannot be returned as: its agentic method returns
     * another one, which is not a subtype of it. An untyped agentic system, and a method declared to return an
     * {@code Object}, tell nothing about the result, which is then cast once the system ran.
     */
    private void checkResultType(DefaultAgenticScope agenticScope, Class<?> resultType) {
        Class<?> declaredType;
        try {
            declaredType = rawType(outputType());
        } catch (IllegalArgumentException e) {
            // known only when the system runs, like a type variable
            return;
        }
        if (declaredType != Object.class
                && declaredType != ResultWithAgenticScope.class
                && !boxed(resultType).isAssignableFrom(boxed(declaredType))) {
            throw new IllegalArgumentException("Cannot resume the AgenticScope '" + agenticScope.memoryId()
                    + "' for a result of type " + resultType.getName() + ": the agentic system '" + name
                    + "' returns " + declaredType.getName() + ". Ask for that type, or for a supertype of it.");
        }
    }

    /**
     * What the listeners of the root agent are given as its inputs when it is resumed from its scope: what the
     * scope holds under the names of the arguments of its agentic method, where a call writes them. An untyped
     * agentic system is called with a map that is merged into the state, so nothing tells its arguments from the
     * rest: its inputs are the state, as for an untyped agent invoked by a planner.
     */
    private Map<String, Object> inputsHeldBy(DefaultAgenticScope agenticScope) {
        Method agenticMethod = service.agenticMethod;
        if (agenticMethod == null || UntypedAgent.class.isAssignableFrom(type())) {
            return untypedAgentInvocationArguments(agenticScope).namedArgs();
        }
        Map<String, Object> inputs = new HashMap<>();
        for (Parameter parameter : agenticMethod.getParameters()) {
            if (!InvocationParameters.class.isAssignableFrom(parameter.getType())) {
                AgentInvoker.optionalParameterName(parameter)
                        .ifPresent(name -> inputs.put(name, agenticScope.state().get(name)));
            }
        }
        return inputs;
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
    private void checkNoArgumentAnswersAPendingResponse(DefaultAgenticScope agenticScope, Method method, Object[] args) {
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
            withDescendants(subagents).filter(agent -> !agent.leaf()).forEach(agent -> {
                agenticScope.writeState(EXECUTION_STATE_PREFIX + agent.agentId(), null);
                ActivationConditions.clearActivation(agent, agenticScope);
            });
        });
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
        AgentExecutor agent = withDescendants(subagents)
                .filter(candidate -> candidate instanceof AgentExecutor
                        && invocation.targetAgentId().equals(candidate.agentId()))
                .map(AgentExecutor.class::cast)
                .findFirst()
                .orElse(null);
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

    @Override
    public String toString() {
        return service.serviceType() + "<" + type().getSimpleName() + ">";
    }

    @Override
    public Class<?> type() {
        return service.agentServiceClass;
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
        return service.agentReturnType();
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
        private static final String UNDELIVERED_AGENTS_KEY = "__undeliveredAgents";

        private final Planner planner;
        private final DefaultAgenticScope agenticScope;
        private final String executionStateId = EXECUTION_STATE_PREFIX + agentId();
        private final ReentrantLock lock = new ReentrantLock();
        // the agents of the action in flight that completed: a planner resumed while that action was in flight must
        // not call them again
        private final Set<String> completedAgentIds = new HashSet<>();
        // the agents of the action in flight that did not notify the planner yet
        private int agentsInFlight;
        // the agents that completed and that the planner still has to be told of, in the order they completed: the
        // planner resumed from the position saved with them calls them again, and is told of them instead of
        // their being invoked
        private final List<String> undeliveredAgentIds = new ArrayList<>();
        // whether the planner is not told of the agents that complete anymore, see notifyPlanner
        private boolean plannerOnHold;
        // the execution state of the planner when it last chose an action
        private Map<String, Object> plannerState = Map.of();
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
            Map<String, Object> savedState = agenticScope.readState(executionStateId, Map.of());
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
                nextAction = planner.firstAction(
                        new PlanningContext(agenticScope, null, PlannerBasedInvocationHandler.this));
                plannerState = snapshot(planner.executionState());
                if (savedState.isEmpty()) {
                    // without waiting for an agent to complete: an agentic system nested in this one saves the
                    // scope at each of its own steps, and a planner resumed from the first of those copies would
                    // otherwise choose again, possibly another agent than the one whose state is saved there
                    writeExecutionState(new HashMap<>(plannerState));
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
                    if (!action.isSuspended()) {
                        warnAboutAgentsNeverTold(List.of());
                    }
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
                singleAgentAction = agents.size() == 1;
                nextAction = null;
                // the agents that completed and that the planner has still to be told of are not invoked again: it is
                // told of them now, in the order they completed. The ones that it does not call again are forgotten,
                // with a warning
                List<String> undeliveredIds = undeliveredAgentsAmong(agents);
                List<AgentExecutor> undelivered = agents.stream()
                        .filter(agent -> undeliveredIds.contains(agent.agentId()))
                        .sorted(Comparator.comparingInt(agent -> undeliveredIds.indexOf(agent.agentId())))
                        .toList();
                // nor are the ones that it was told of, when the action of several agents of a resumed planner was
                // in flight. The only agent of an action is invoked again, to compute a result that was not saved
                List<AgentExecutor> toInvoke = agents.stream()
                        .filter(agent -> !undeliveredIds.contains(agent.agentId())
                                && (agents.size() == 1 || !completedAgentIds.contains(agent.agentId())))
                        .toList();
                actionInFlight(undelivered.size() + toInvoke.size());
                undelivered.forEach(this::tellOfCompletion);
                if (plannerOnHold) {
                    // the scope is waiting for an answer again: the other agents are invoked when it is resumed
                    saveQuestionLeftLater();
                } else if (toInvoke.size() == 1) {
                    toInvoke.get(0).execute(agenticScope, this, compensated);
                } else if (!toInvoke.isEmpty()) {
                    parallelExecution(toInvoke);
                } else if (undelivered.isEmpty()) {
                    // the agents of the action had all completed, and the planner was told of them
                    nextAction = planner.done();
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
            Object position = agenticScope.state().get(executionStateId);
            forgetExecutionStates(agenticScope);

            try {
                return result();
            } catch (AgenticSystemSuspendedException e) {
                // the result is, or is computed from, a response that is still to be completed, like the question
                // left by an asynchronous agent that was still running: the planner is not done yet for a call
                // resuming the system, which finds its position again
                agenticScope.writeState(executionStateId, position);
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
                            new HashMap<>(agenticScope.readState(executionStateId, Map.<String, Object>of()));
                    List<Object> undelivered = position.get(UNDELIVERED_AGENTS_KEY) instanceof List<?> agentIds
                            ? new ArrayList<>(agentIds)
                            : new ArrayList<>();
                    if (!undelivered.contains(lastInvocation.agentId())) {
                        undelivered.add(lastInvocation.agentId());
                        position.remove(CALL_STARTED_KEY);
                        position.put(UNDELIVERED_AGENTS_KEY, undelivered);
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
            agenticScope.writeState(executionStateId, execState.isEmpty() ? null : execState);
        }

        /**
         * Forgets the undelivered agents that are not among the given ones. The others stay recorded, each until the
         * planner is told of it, so that a copy of the scope saved in the meantime does not lose them.
         */
        private List<String> undeliveredAgentsAmong(List<AgentExecutor> agents) {
            lock.lock();
            try {
                List<String> calledAgentIds =
                        agents.stream().map(AgentExecutor::agentId).toList();
                warnAboutAgentsNeverTold(calledAgentIds);
                undeliveredAgentIds.retainAll(calledAgentIds);
                return List.copyOf(undeliveredAgentIds);
            } finally {
                lock.unlock();
            }
        }

        /**
         * Logs a warning that names the undelivered agents that are not among the called ones and that the planner was
         * never told of: it let the suspension out when they completed, so it had to call them again now, and it
         * cannot know that they completed. The agent that a planner had completed with is not one of them: the planner
         * was told of it then, and can go another way now that the answer is there, as the conditional one does when
         * the answer selects another branch.
         */
        private void warnAboutAgentsNeverTold(List<String> calledAgentIds) {
            List<String> neverTold = undeliveredAgentIds.stream()
                    .filter(agentId -> !calledAgentIds.contains(agentId) && !completedAgentIds.contains(agentId))
                    .toList();
            if (!neverTold.isEmpty()) {
                LOG.warn(
                        "The planner {} of the agent '{}' was resumed on the AgenticScope '{}' and does not call"
                                + " again the agents with ids {}, which had completed before it could be told of"
                                + " them: their completion is forgotten, and they are invoked again if the"
                                + " planner calls them later. A planner that lets an"
                                + " AgenticSystemSuspendedException out of nextAction has to return the action"
                                + " that was in progress from firstAction when it is resumed.",
                        planner.getClass().getName(),
                        name,
                        agenticScope.memoryId(),
                        neverTold);
            }
        }

        /**
         * A copy of the given state that the planner does not change when it goes on, also when the collections in
         * it are the ones that the planner works with.
         */
        private static Map<String, Object> snapshot(Map<String, Object> plannerState) {
            Map<String, Object> copy = new HashMap<>();
            plannerState.forEach((key, value) -> copy.put(key, snapshotOf(value)));
            return copy;
        }

        private static Object snapshotOf(Object value) {
            if (value instanceof Map<?, ?> map) {
                Map<Object, Object> copy = new LinkedHashMap<>();
                map.forEach((key, element) -> copy.put(key, snapshotOf(element)));
                return copy;
            }
            if (value instanceof Set<?> set) {
                return new LinkedHashSet<>(set);
            }
            if (value instanceof List<?> list) {
                List<Object> copy = new ArrayList<>();
                list.forEach(element -> copy.add(snapshotOf(element)));
                return copy;
            }
            return value;
        }

        /**
         * Tells a resumed planner of an agent that it calls again and that had completed: one that the planner could
         * not be told of, since it needed an answer that was still awaited to choose what comes next, or the agent
         * that a planner had completed with while the scope was waiting for an answer, like a sequence ending with
         * the agent that asked something to a human, whose completion could not be saved without that answer. The
         * agent is not invoked again: the planner goes on from what it left in the scope, like the answer.
         */
        private void tellOfCompletion(AgentExecutor agent) {
            lock.lock();
            try {
                undeliveredAgentIds.remove(agent.agentId());
                lastInvocation = completedInvocation(agent);
                notifyPlanner(lastInvocation);
                // as when a planner chooses its first action: a nested agentic system can save the scope at once
                saveExecutionState();
            } finally {
                lock.unlock();
            }
        }

        /**
         * @return the last invocation of the given agent as the scope recorded it when the agent completed. The
         *         output of one that left a question is what its output key holds now, which is the answer
         */
        private AgentInvocation completedInvocation(AgentExecutor agent) {
            AgentInvocation recorded = null;
            for (AgentInvocation invocation : agenticScope.agentInvocations()) {
                if (agent.agentId().equals(invocation.agentId())) {
                    recorded = invocation;
                }
            }
            Object output = recorded == null ? DelayedResponse.PENDING : recorded.output();
            String outputKey = agent.outputKey();
            if (DelayedResponse.PENDING.equals(output) && outputKey != null && !outputKey.isBlank()) {
                output = agenticScope.state().get(outputKey);
            }
            return new AgentInvocation(
                    agent.type(),
                    agent.name(),
                    agent.agentId(),
                    recorded == null ? Map.of() : recorded.input(),
                    output);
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
            if (savedState.get(UNDELIVERED_AGENTS_KEY) instanceof List<?> undelivered) {
                undelivered.forEach(id -> undeliveredAgentIds.add(id.toString()));
            }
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
                    executionStateId, Map.of(RESULT_KEY, PersistedDecisionAnswers.toPersisted(result)));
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
            boolean plannerCompleted = action != null && action.isDone() && !action.isSuspended();
            if (actionCompleted && plannerCompleted && resultCanBeSaved(action)) {
                // the planner completed: a call resuming from this state returns its result without asking it again
                execState.put(DONE_KEY, true);
                if (output == null && action.result() != null) {
                    execState.put(RESULT_KEY, PersistedDecisionAnswers.toPersisted(action.result()));
                }
            } else {
                if (!plannerOnHold) {
                    plannerState = snapshot(planner.executionState());
                }
                execState.putAll(plannerState);
                // once its action completed and the planner chose another one, or suspended by itself, a resumed
                // planner returns a new action, whose agents all have to run, also the ones that the completed action
                // had called already
                boolean choseAnotherAction = actionCompleted && action != null && !plannerCompleted;
                if (!choseAnotherAction && !completedAgentIds.isEmpty()) {
                    execState.put(COMPLETED_AGENTS_KEY, new ArrayList<>(completedAgentIds));
                }
                List<String> undelivered = new ArrayList<>(undeliveredAgentIds);
                if (plannerCompleted && singleAgentAction && lastInvocation != null && leftAQuestion(lastInvocation)) {
                    // the planner completed with an agent that left a question: it returns that agent again when it
                    // is resumed, and goes on from the answer. Not for a planner that suspended by itself, which
                    // knows how to go on from the answer, nor for one that called several agents, which is not
                    // told twice of the ones that completed
                    undelivered.add(lastInvocation.agentId());
                }
                if (!undelivered.isEmpty()) {
                    execState.put(UNDELIVERED_AGENTS_KEY, undelivered);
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
                        && !DefaultAgenticScope.isSerializable(agenticScope.state().get(subagentOutputKey))) {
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
                lastInvocation = agentInvocation;
                boolean leftAQuestion = leftAQuestion(agentInvocation);
                notifyPlanner(agentInvocation);
                settled = true;
                agenticScope.withoutBeingSaved(() -> {
                    settleInvocation.run();
                    saveExecutionState();
                });
                saveStep(
                        savedFor(agentInvocation, leftAQuestion),
                        agentInvocation.agentName(),
                        agentInvocation.agentId());
            } finally {
                lock.unlock();
                if (!settled) {
                    // the planner failed: what the agent left in the scope has to be settled anyway
                    settleInvocation.run();
                }
            }
        }

        /**
         * Tells the planner that the agent of the given invocation completed, for it to choose what comes next. A
         * planner that cannot choose, since it needs a response that is still to be completed, like the answer of a
         * human that the exit condition of a loop reads, lets the {@link AgenticSystemSuspendedException} of that
         * read out: the agentic system suspends, and the agent is recorded as one that completed and that the
         * planner has still to be told of, with the ones that complete afterwards. The planner is saved in the
         * position it had when it called them, and when the system is resumed it calls them again, and is told of
         * each of them instead of the agent being invoked. A skipped agent is not recorded: it is invoked again, and
         * whether it is skipped is decided then.
         */
        private void notifyPlanner(AgentInvocation agentInvocation) {
            if (!plannerOnHold) {
                try {
                    Action chosenAction = planner.nextAction(
                            new PlanningContext(agenticScope, agentInvocation, PlannerBasedInvocationHandler.this));
                    agentsInFlight--;
                    completedAgentIds.add(agentInvocation.agentId());
                    if (!subagentSuspended) {
                        // otherwise the suspension stays, whatever the agents still running make the planner choose,
                        // and also when the human answered in the meantime
                        this.nextAction = composeActions(this.nextAction, chosenAction);
                    }
                    return;
                } catch (AgenticSystemSuspendedException e) {
                    // the planner as it is now may have taken part of that completion into account: it is not asked
                    // anymore, and the one that is resumed starts from the position saved before
                }
            }
            plannerOnHold = true;
            subagentSuspended = true;
            this.nextAction = planner.suspend();
            if (!agentInvocation.skipped()) {
                undeliveredAgentIds.add(agentInvocation.agentId());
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
        private Event savedFor(AgentInvocation agentInvocation, boolean leftAQuestion) {
            if (agentInvocation.skipped()) {
                return Event.AGENT_SKIPPED;
            }
            return leftAQuestion ? Event.SUSPENDED : Event.AGENT_COMPLETED;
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
                    && agenticScope.state().get(key) instanceof DelayedResponse<?> response
                    && response.suspendsTheSystem();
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

    private DefaultAgenticScope currentAgenticScope(Method method, Object[] args) {
        if (agenticScope != null) {
            return agenticScope;
        }

        Object memoryId = memoryId(method, args);
        if (memoryId != null) {
            checkStoredScopesHaveANameOfTheirOwn();
        }
        return memoryId != null ? getOrCreateAgenticScope(memoryId) : createEphemeralAgenticScope();
    }

    private DefaultAgenticScope createEphemeralAgenticScope() {
        DefaultAgenticScope agenticScope = agenticScopeRegistry().createEphemeralAgenticScope();
        afterAgenticScopeCreated(agentListener, agenticScope);
        return agenticScope;
    }

    private DefaultAgenticScope getOrCreateAgenticScope(Object memoryId) {
        AgenticScopeRegistry registry = agenticScopeRegistry();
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
