package dev.langchain4j.agentic.agent;

import static dev.langchain4j.agentic.internal.AgentUtil.MEMORY_ID_ARG_NAME;
import static dev.langchain4j.agentic.observability.ComposedAgentListener.composeWithInherited;
import static dev.langchain4j.agentic.observability.ComposedAgentListener.listenerOfType;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.afterAgentInvocation;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.afterAgentToolExecution;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.agentError;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.beforeAgentInvocation;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.beforeAgentToolExecution;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.onAgentAiServiceEvent;
import static dev.langchain4j.agentic.scope.DefaultAgenticScope.ephemeralAgenticScope;
import static dev.langchain4j.service.TypeUtils.typeHasRawClass;

import dev.langchain4j.Internal;
import dev.langchain4j.agentic.internal.AgentModelResponse;
import dev.langchain4j.agentic.internal.AgentUtil;
import dev.langchain4j.agentic.internal.AgenticScopeOwner;
import dev.langchain4j.agentic.internal.ChatMemoryRestorer;
import dev.langchain4j.agentic.internal.CrossAgentCompensation;
import dev.langchain4j.agentic.internal.CurrentAgentInvocation;
import dev.langchain4j.agentic.internal.InternalAgent;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.observability.ComposedAgentListener;
import dev.langchain4j.agentic.observability.MonitoredAgent;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentCondition;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.RecordedChatMemory;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.invocation.LangChain4jManaged;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.AiServiceCompletedEvent;
import dev.langchain4j.observability.api.event.AiServiceEvent;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
import dev.langchain4j.observability.api.listener.AiServiceListener;
import dev.langchain4j.observability.api.listener.AiServiceResponseReceivedListener;
import dev.langchain4j.service.AiServiceContext;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.ParameterNameResolver;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import dev.langchain4j.service.memory.ChatMemoryService;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AgentInvocationHandler implements InvocationHandler, InternalAgent, ChatMemoryRestorer {

    private static final Logger LOGGER = LoggerFactory.getLogger(AgentInvocationHandler.class);

    private final AiServiceContext context;
    private final AgentBuilder<?, ?> builder;
    private final Object agent;
    private final boolean agenticScopeDependent;
    private final boolean ownCompensateOnError;
    private final Function<AgenticScope, ChatModel> chatModelProvider;
    private final Function<AgenticScope, StreamingChatModel> streamingChatModelProvider;
    private String agentId;
    private InternalAgent parent;
    private AgentListener agentListener;
    private boolean crossAgentCompensationEnabled;
    // whether the warning about a chat memory shared by all the scopes was logged for this agent
    private final AtomicBoolean sharedChatMemoryReported = new AtomicBoolean();
    // the invocations that one of their tools suspended, until the tool service reports them as failed by a tool
    private final Set<UUID> invocationsSuspendedByATool = ConcurrentHashMap.newKeySet();

    public AgentInvocationHandler(
            AiServiceContext context, Object agent, AgentBuilder<?, ?> builder, boolean agenticScopeDependent) {
        this.context = context;
        this.agent = agent;
        this.builder = builder;
        this.agentId = builder.name;
        this.agenticScopeDependent = agenticScopeDependent;
        this.ownCompensateOnError = builder.compensateOnError;
        this.agentListener = builder.agentListener;
        this.chatModelProvider = builder.chatModelProvider;
        this.streamingChatModelProvider = builder.streamingChatModelProvider;
        context.eventListenerRegistrar = new ForwardingRegistrar(context.eventListenerRegistrar);
        suspendWhenAToolReadsAPendingResponse();
    }

    /**
     * A tool that reads from the scope a response that is still to be completed, like the answer that a human has
     * still to give, suspends the agentic system: that is no failure of the tool for its error handler, which can
     * tell it to the model and let the agent go on. So the suspension is thrown before the handler of the AI service
     * is asked, whether it was configured or it is the default one, which is why it is wrapped here, once the AI
     * service is built and has warned about the handlers that were not configured.
     * <p>
     * The tool service takes the wrapper for a handler that was configured, and so gives it to every method of the
     * agent. When none was, the default handler is not the same for all of them: the methods returning a future or
     * a publisher have one of their own, so the wrapper asks the handler that the method being invoked would have
     * had. A return type that is one of those through an adapter is not recognized, and gets the handler of the
     * blocking methods.
     */
    private void suspendWhenAToolReadsAPendingResponse() {
        ToolExecutionErrorHandler errorHandler = context.toolService.executionErrorHandler();
        ToolExecutionErrorHandler asyncErrorHandler = context.toolService.asyncExecutionErrorHandler();
        context.toolService.executionErrorHandler((error, errorContext) -> {
            try {
                AgentUtil.rethrowSuspension(error);
            } catch (AgenticSystemSuspendedException suspension) {
                if (crossAgentCompensationEnabled) {
                    invocationsSuspendedByATool.add(errorContext.invocationContext().invocationId());
                }
                throw suspension;
            }
            Type returnType = errorContext.invocationContext().methodReturnType();
            return (returnsAFutureOrAPublisher(returnType) ? asyncErrorHandler : errorHandler)
                    .handle(error, errorContext);
        });
    }

    private static boolean returnsAFutureOrAPublisher(Type returnType) {
        return typeHasRawClass(returnType, CompletableFuture.class)
                || typeHasRawClass(returnType, CompletionStage.class)
                || typeHasRawClass(returnType, Flow.Publisher.class);
    }

    /**
     * @return the AI service implementing this agent, built by {@link AiServices} from the
     *         agent type: an integration that builds its own AI service implementation reaches it here, for instance
     *         to manage the chat memories it created
     */
    @Internal
    public Object aiService() {
        return agent;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Exception {
        if (method.getDeclaringClass() == AiServiceListener.class
                || method.getDeclaringClass() == AiServiceResponseReceivedListener.class) {
            return switch (method.getName()) {
                case "getEventClass" -> AiServiceResponseReceivedEvent.class;
                case "onEvent" -> {
                    AiServiceResponseReceivedEvent event = (AiServiceResponseReceivedEvent) args[0];
                    Map<?, ?> managedParameters = event.invocationContext().managedParameters();
                    if (managedParameters != null
                            && managedParameters.get(AgentModelResponse.class)
                                    instanceof AgentModelResponse modelResponse
                            && modelResponse.isOwnedBy(this)) {
                        modelResponse.onChatResponse(event);
                    }
                    yield null;
                }
                default ->
                    throw new UnsupportedOperationException(
                            "Unknown method on AiServiceResponseReceivedListener class : " + method.getName());
            };
        }

        if (method.getDeclaringClass() == AgenticScopeOwner.class) {
            return switch (method.getName()) {
                case "withAgenticScope" -> {
                    if (!agenticScopeDependent) {
                        yield proxy;
                    }
                    Object agentProxy = ((DefaultAgenticScope) args[0]).getOrCreateAgent(agentId, builder::build);
                    ((InternalAgent) agentProxy).setParent(parent);
                    if (crossAgentCompensationEnabled) {
                        // the parent is only the last workflow that got this agent, while another one compensates
                        ((InternalAgent) agentProxy).enableCrossAgentCompensation();
                    }
                    ((InternalAgent) agentProxy).setAgentId(agentId);
                    yield agentProxy;
                }
                case "registry" ->
                    throw new UnsupportedOperationException(
                            "AgenticScopeOwner's registry method can be used only on the root agent of an agentic system.");
                default ->
                    throw new UnsupportedOperationException(
                            "Unknown method on AgenticScopeOwner class : " + method.getName());
            };
        }

        if (method.getDeclaringClass() == ChatMemoryAccess.class) {
            return switch (method.getName()) {
                case "getChatMemory" ->
                    context.hasChatMemory()
                                    && (ChatMemoryService.DEFAULT.equals(args[0]) || builder.hasNonDefaultChatMemory())
                            ? context.chatMemoryService.getChatMemory(args[0])
                            : null;
                case "evictChatMemory" ->
                    context.hasChatMemory() && context.chatMemoryService.evictChatMemory(args[0]) != null;
                default ->
                    throw new UnsupportedOperationException(
                            "Unknown method on ChatMemoryAccess class : " + method.getName());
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
                case "toString" -> "Agent<" + builder.agentServiceClass.getSimpleName() + ">";
                case "hashCode" -> System.identityHashCode(agent);
                default ->
                    throw new UnsupportedOperationException("Unknown method on Object class : " + method.getName());
            };
        }

        AgenticScope agenticScope = LangChain4jManaged.current(AgenticScope.class);
        if (agenticScope != null) {
            AgentModelResponse modelResponse = LangChain4jManaged.current(AgentModelResponse.class);
            if (modelResponse != null) {
                modelResponse.claim(this);
            }
            if (chatModelProvider != null) {
                context.chatModel = chatModelProvider.apply(agenticScope);
            } else if (streamingChatModelProvider != null) {
                context.streamingChatModel = streamingChatModelProvider.apply(agenticScope);
            }
            return method.invoke(agent, args);
        }
        return invokeStandaloneAgent(method, args);
    }

    private Object invokeStandaloneAgent(Method method, Object[] args) {
        LOGGER.warn(
                "Improper invocation of a standalone agent outside of an agentic system, consider using AiServices instead.");

        AgenticScope standaloneAgenticScope = ephemeralAgenticScope();
        AgentModelResponse modelResponse = new AgentModelResponse();
        modelResponse.claim(this);
        Map<Class<? extends LangChain4jManaged>, LangChain4jManaged> callerParameters = LangChain4jManaged.current();
        LangChain4jManaged.setCurrent(
                Map.of(AgenticScope.class, standaloneAgenticScope, AgentModelResponse.class, modelResponse));

        Map<String, Object> namedArgs = argToMap(method, args);
        beforeAgentInvocation(agentListener, standaloneAgenticScope, this, namedArgs);

        Object result = null;
        try {
            result = method.invoke(agent, args);
        } catch (Exception e) {
            AgentInvocationException invocationException =
                    new AgentInvocationException("Failed to invoke agent method: " + method, e);
            agentError(agentListener, standaloneAgenticScope, this, namedArgs, invocationException);
            throw invocationException;
        } finally {
            LangChain4jManaged.restore(callerParameters);
            if (result != null) {
                afterAgentInvocation(
                        agentListener,
                        standaloneAgenticScope,
                        this,
                        namedArgs,
                        result,
                        modelResponse.chatRequest(),
                        modelResponse.chatResponse());
            }
        }
        return result;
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
        return "Agent<" + builder.agentServiceClass.getSimpleName() + ">";
    }

    @Override
    public boolean compensateOnError() {
        return ownCompensateOnError || (parent != null && parent.compensateOnError());
    }

    @Override
    public void setParent(InternalAgent parent) {
        if (builder.hasChatMemory() && parent != null && !parent.allowChatMemory()) {
            throw new AgenticSystemConfigurationException(
                    "Agents with chat memory can't be a subagent of " + parent.type());
        }
        this.parent = parent;
        if (parent != null) {
            registerInheritedParentListener(parent.listener());
        }
        if (compensateOnError()) {
            enableCrossAgentCompensation();
        }
    }

    @Override
    public synchronized void enableCrossAgentCompensation() {
        if (crossAgentCompensationEnabled) {
            return;
        }
        crossAgentCompensationEnabled = true;
        context.toolService.onCompensableToolExecution((toolExecution, compensatingAction) -> {
            var managed = toolExecution.invocationContext().managedParameters();
            if (compensates(managed)) {
                var scopeManaged = managed.get(AgenticScope.class);
                if (scopeManaged instanceof DefaultAgenticScope das) {
                    das.registerCompensableExecution(toolExecution, compensatingAction);
                }
            }
        });

        context.toolService.onToolExecutionError(invocationContext -> {
            if (invocationsSuspendedByATool.remove(invocationContext.invocationId())) {
                // the invocation is interrupted, and done again when the system is resumed: what the tools of the
                // agents that completed before it did stays
                return;
            }
            var managed = invocationContext.managedParameters();
            if (compensates(managed)) {
                var scopeManaged = managed.get(AgenticScope.class);
                if (scopeManaged instanceof DefaultAgenticScope das) {
                    das.compensateAll();
                }
            }
        });
    }

    /**
     * Whether the tools executed during the invocation having the given managed parameters take part in the cross-agent
     * compensation: this agent is configured to compensate on error, or the workflow that invoked it is. Having the
     * compensation enabled is not enough, since this agent can also be a subagent of workflows that do not compensate.
     */
    private boolean compensates(Map<Class<? extends LangChain4jManaged>, LangChain4jManaged> managed) {
        return managed != null && (ownCompensateOnError || managed.containsKey(CrossAgentCompensation.class));
    }

    @Override
    public void registerInheritedParentListener(AgentListener parentListener) {
        if (parentListener != null
                && parentListener.inheritedBySubagents()
                && isNewListener(agentListener, parentListener)) {
            agentListener = composeWithInherited(agentListener, parentListener);
            context.toolService.beforeToolExecution(beforeToolExecution -> beforeAgentToolExecution(
                    agentListener,
                    CurrentAgentInvocation.resolve(this, beforeToolExecution.invocationContext()),
                    beforeToolExecution));
            context.toolService.afterToolExecution(toolExecution -> afterAgentToolExecution(
                    agentListener,
                    CurrentAgentInvocation.resolve(this, toolExecution.invocationContext()),
                    toolExecution));
        }
    }

    /**
     * Records in the scope of the completed invocation the messages that the chat memory of this agent holds, if
     * that scope has a history. The event is fired once the last message of the invocation is in the chat memory,
     * for a streaming agent too. Only a chat memory of its own is recorded: one used under the id shared by all the
     * invocations without a memory id is the same for every scope, so it does not follow one of them. That id is a
     * word that can also be the memory id of a scope, so it does not tell by itself.
     */
    private void recordChatMemory(AiServiceCompletedEvent event) {
        if (!context.hasChatMemory()) {
            return;
        }
        Map<?, ?> managedParameters = event.invocationContext().managedParameters();
        Object chatMemoryId = event.invocationContext().chatMemoryId();
        if (managedParameters == null
                // an agent called by a tool of an agent of the scope sees that scope, but is not one of its agents
                || !(managedParameters.get(AgentModelResponse.class) instanceof AgentModelResponse modelResponse)
                || !modelResponse.isOwnedBy(this)
                || !(managedParameters.get(AgenticScope.class) instanceof DefaultAgenticScope agenticScope)
                || !agenticScope.recordsChatMemories()
                || isSharedByAllScopes(chatMemoryId, agenticScope)) {
            return;
        }
        ChatMemory chatMemory = context.chatMemoryService.getChatMemory(chatMemoryId);
        if (chatMemory != null) {
            agenticScope.recordChatMemory(agentId, name(), chatMemoryId, chatMemory.messages());
        }
    }

    /**
     * Makes the chat memory of this agent for the given scope the one recorded in it: its messages become the
     * recorded ones, and a chat memory that the scope has no record of is cleared and forgotten. The chat memory is
     * the one under the memory id of the scope, as that scope has it now and not as it was saved with the record,
     * unless the invocation used another id, which is then the recorded one. It is reached through the chat memory
     * service of the AI service, which also creates it, when the agent was never invoked for that id in this JVM.
     */
    @Override
    public void restoreChatMemory(DefaultAgenticScope agenticScope) {
        RecordedChatMemory recorded = agenticScope.recordedChatMemory(agentId);
        // a chat memory shared by all the memory ids, as the agent may have been configured since it was recorded,
        // is never given the conversation of one of them
        Object chatMemoryId = recorded == null ? null : recorded.chatMemoryIdIn(agenticScope);
        if (recorded != null
                && context.chatMemoryService.hasChatMemoryProvider()
                && !isSharedByAllScopes(chatMemoryId, agenticScope)) {
            ChatMemory chatMemory = context.chatMemoryService.getOrCreateChatMemory(chatMemoryId);
            if (recorded.messages().isEmpty()) {
                chatMemory.clear();
            } else {
                chatMemory.set(recorded.messages());
            }
            return;
        }
        if (keepsAChatMemoryForEachScope()) {
            if (agenticScope.hasAllItsChatMemories()) {
                // created when this JVM does not have it, so that what a store kept of it is deleted too
                context.chatMemoryService
                        .getOrCreateChatMemory(agenticScope.memoryId())
                        .clear();
                context.chatMemoryService.evictChatMemory(agenticScope.memoryId());
            } else {
                LOGGER.warn(
                        "The chat memory of the agent '{}' for the AgenticScope '{}' is left as it is: the scope was"
                                + " created when its store did not record the chat memories, so nothing tells which"
                                + " messages the agent had at that checkpoint.",
                        name(),
                        agenticScope.memoryId());
            }
        } else if (context.chatMemoryService.getChatMemory(ChatMemoryService.DEFAULT) != null
                && sharedChatMemoryReported.compareAndSet(false, true)) {
            LOGGER.warn(
                    "The chat memory of the agent '{}' is not bound to an AgenticScope: its method has no @MemoryId"
                            + " parameter, or it was given a single chat memory, so all the scopes share it. It does"
                            + " not follow the rollback or the fork of a scope, and keeps the messages of the steps"
                            + " that are discarded.",
                    name());
        }
    }

    /**
     * @return whether the chat memory under this id is the one of the invocations without a memory id, which all the
     *         scopes share: that id is a word that can also be the memory id of a scope, so it does not tell by
     *         itself. It is the chat memory of the given scope only when this agent keeps one for each scope and that
     *         word is the memory id of the scope. An untyped agent is given the memory id with its input, which an
     *         integration computing the chat memory ids by itself does not read: there it uses the shared one.
     */
    private boolean isSharedByAllScopes(Object chatMemoryId, AgenticScope agenticScope) {
        return ChatMemoryService.DEFAULT.equals(chatMemoryId)
                && !(keepsAChatMemoryForEachScope() && chatMemoryId.equals(agenticScope.memoryId()));
    }

    /**
     * @return whether the chat memory of this agent is another one for each scope, under the memory id of the scope:
     *         its method has a {@code @MemoryId} parameter, which is given that id, or it is an untyped agent, which
     *         is given that id with its input, and a provider creates it
     */
    private boolean keepsAChatMemoryForEachScope() {
        // asked of the AI service and not of the builder, which an integration providing the chat memories leaves out
        return context.chatMemoryService.hasChatMemoryProvider()
                && (context.memoryIdResolver != null
                        || arguments().stream().anyMatch(argument -> MEMORY_ID_ARG_NAME.equals(argument.name())));
    }

    @Override
    public List<ChatMemoryRestorer> chatMemoryRestorers(DefaultAgenticScope agenticScope) {
        return context.hasChatMemory() ? List.of(this) : List.of();
    }

    private class ForwardingRegistrar implements AiServiceListenerRegistrar {

        private final AiServiceListenerRegistrar delegate;

        private ForwardingRegistrar(AiServiceListenerRegistrar delegate) {
            this.delegate = delegate;
        }

        @Override
        public <T extends AiServiceEvent> void register(AiServiceListener<T> listener) {
            delegate.register(listener);
        }

        @Override
        public <T extends AiServiceEvent> void unregister(AiServiceListener<T> listener) {
            delegate.unregister(listener);
        }

        @Override
        public <T extends AiServiceEvent> void fireEvent(T event) {
            try {
                delegate.fireEvent(event);
            } finally {
                if (event instanceof AiServiceCompletedEvent completed) {
                    try {
                        recordChatMemory(completed);
                    } catch (RuntimeException e) {
                        // as when the scope cannot be saved afterwards: the invocation itself succeeded
                        LOGGER.error("Failed to record the chat memory of the agent '{}' in its AgenticScope", name(), e);
                    }
                }
                onAgentAiServiceEvent(agentListener, AgentInvocationHandler.this, event);
            }
        }

        @Override
        public void shouldThrowExceptionOnEventError(boolean shouldThrowExceptionOnEventError) {
            delegate.shouldThrowExceptionOnEventError(shouldThrowExceptionOnEventError);
        }
    }

    private static boolean isNewListener(AgentListener currentListener, AgentListener newListener) {
        if (newListener == currentListener) {
            return false;
        }
        if (currentListener instanceof ComposedAgentListener composed) {
            return !composed.contains(newListener);
        }
        return true;
    }

    @Override
    public void appendId(String idSuffix) {
        this.agentId = this.agentId + idSuffix;
    }

    @Override
    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }

    @Override
    public AgentListener listener() {
        return agentListener;
    }

    @Override
    public Class<?> type() {
        return builder.agentServiceClass;
    }

    @Override
    public Class<? extends Planner> plannerType() {
        return null;
    }

    @Override
    public String name() {
        return builder.name;
    }

    @Override
    public String agentId() {
        return agentId;
    }

    @Override
    public String description() {
        return builder.description;
    }

    @Override
    public Type outputType() {
        return builder.agentReturnType;
    }

    @Override
    public String outputKey() {
        return builder.outputKey;
    }

    @Override
    public boolean async() {
        return builder.async;
    }

    @Override
    public boolean optional() {
        return builder.optional;
    }

    @Override
    public AgentCondition activationCondition() {
        return builder.activationCondition;
    }

    @Override
    public List<AgentArgument> arguments() {
        return builder.arguments;
    }

    @Override
    public AgentInstance parent() {
        return parent;
    }

    @Override
    public List<AgentInstance> subagents() {
        return List.of();
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.AI_AGENT;
    }
}
