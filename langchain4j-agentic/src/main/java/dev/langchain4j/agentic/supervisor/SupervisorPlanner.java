package dev.langchain4j.agentic.supervisor;

import static dev.langchain4j.agentic.internal.AgentUtil.hasSuspendedResponses;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static java.util.stream.Collectors.toMap;

import dev.langchain4j.agentic.agent.AgentUnavailableException;
import dev.langchain4j.agentic.internal.ChatMemoryRestorer;
import dev.langchain4j.agentic.internal.Context;
import dev.langchain4j.agentic.internal.CurrentPlanningContext;
import dev.langchain4j.agentic.internal.DelayedResponse;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.ChatMemoryAccessProvider;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.RecordedChatMemory;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.invocation.LangChain4jManaged;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.ParameterNameResolver;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class SupervisorPlanner implements Planner, ChatMemoryAccessProvider {

    private static final Logger LOG = LoggerFactory.getLogger(SupervisorPlanner.class);
    public static final String SUPERVISOR_CONTEXT_KEY = "supervisorContext";
    public static final String SUPERVISOR_CONTEXT_PREFIX = "Use the following supervisor context to better understand "
            + "constraints, policies or preferences when creating the plan ";

    /** Sent to the model in place of the description of a subagent that has none, so that it knows it is missing. */
    static final String MISSING_DESCRIPTION =
            "no description provided, infer the purpose of this agent from its id and arguments";

    private final ChatModel chatModel;
    private final Context.ContextSummarizer contextSummarizer;

    private final ChatMemoryProvider chatMemoryProvider;

    private static final String LOOP_COUNT_KEY = "loopCount";
    private static final String NEXT_AGENT_KEY = "nextAgent";
    private static final String LAST_RESPONSE_KEY = "lastResponse";
    private static final String AWAITED_AGENT_KEY = "awaitedAgent";
    private static final String CONVERSATION_KEY = "conversation";

    private final int maxAgentsInvocations;
    private int loopCount = 0;
    private String lastResponse = "";

    // The agent that the model chose for the next step, until it completes: saved with the last response, so that a
    // supervisor resumed before it completed invokes it without asking the model again
    private String nextAgentId;

    // The agent that the supervisor invoked last, when the scope is waiting for an answer that it left, like a
    // human-in-the-loop step: the response of that agent is the answer, which a resumed supervisor reads from its
    // output key
    private String awaitedAgentId;

    // The conversation of the planner agent as it was saved, in JSON, until it is handed over to the planner agent
    // at the first action: what a resumed supervisor remembers of the steps already done when its chat memory did
    // not survive, like the default one after a restart. It is saved for the default chat memory only
    private String savedConversation;

    private AgenticScope agenticScope;

    private ResponseAgent responseAgent;

    private final SupervisorContextStrategy contextStrategy;
    private final SupervisorResponseStrategy responseStrategy;

    private final Function<AgenticScope, String> requestGenerator;

    private final String outputKey;

    private final Function<AgenticScope, Object> output;

    private Map<String, AgentInstance> agents;
    private List<AgentInstance> subagents;

    // Shared by the planners of all the invocations of the same supervisor, so that the warning about the subagents
    // without a description is logged once
    private final AtomicBoolean subagentsDescriptionsChecked;

    // The subagents left out of this invocation because their description cannot be read: the planner is created
    // for each invocation of the supervisor, so the next one tries them again
    private final Set<String> unavailableSubagents = new HashSet<>();
    private String supervisorName;

    // The agent id of the supervisor of this planner, asked for when it is needed: a planner is created before its
    // supervisor is given its id among the agents of the agentic system
    private final Supplier<String> supervisorAgentId;

    private String request;

    /**
     * Creates a supervisor planner reusing a pre-built {@link Context.ContextSummarizer}, so that
     * planners created for separate invocations can share the same summarizer AI service.
     *
     * @param subagentsDescriptionsChecked whether the subagents have already been checked for a missing description,
     *        shared by the planners of all the invocations of the same supervisor
     * @param supervisorAgentId the agent id of the supervisor, which tells its planner agent and its conversation
     *        from the ones of another supervisor of the same agentic system
     * @throws IllegalConfigurationException if {@code contextStrategy} requires summarization (any
     *         strategy other than {@link SupervisorContextStrategy#CHAT_MEMORY}) and
     *         {@code contextSummarizer} is {@code null}
     */
    SupervisorPlanner(
            ChatModel chatModel,
            ChatMemoryProvider chatMemoryProvider,
            int maxAgentsInvocations,
            SupervisorContextStrategy contextStrategy,
            SupervisorResponseStrategy responseStrategy,
            Function<AgenticScope, String> requestGenerator,
            String outputKey,
            Function<AgenticScope, Object> output,
            Context.ContextSummarizer contextSummarizer,
            AtomicBoolean subagentsDescriptionsChecked,
            Supplier<String> supervisorAgentId) {
        if (contextStrategy != SupervisorContextStrategy.CHAT_MEMORY && contextSummarizer == null) {
            throw new IllegalConfigurationException(
                    "A ContextSummarizer is required for the " + contextStrategy + " context strategy.");
        }
        this.chatModel = chatModel;
        this.contextSummarizer = contextSummarizer;
        this.chatMemoryProvider = chatMemoryProvider;
        this.maxAgentsInvocations = maxAgentsInvocations;
        this.contextStrategy = contextStrategy;
        this.responseStrategy = responseStrategy;
        this.requestGenerator = requestGenerator;
        this.outputKey = outputKey;
        this.output = output;
        this.subagentsDescriptionsChecked = subagentsDescriptionsChecked;
        this.supervisorAgentId = supervisorAgentId;
    }

    @Override
    public void init(final InitPlanningContext initPlanningContext) {
        this.supervisorName = initPlanningContext.plannerAgent().name();
        this.agenticScope = initPlanningContext.agenticScope();
        warnAboutSubagentsWithoutDescription(initPlanningContext);
        this.agents =
                initPlanningContext.subagents().stream().collect(toMap(AgentInstance::agentId, Function.identity()));
        this.subagents = initPlanningContext.subagents();

        this.request = requestGenerator != null
                ? requestGenerator.apply(initPlanningContext.agenticScope())
                : initPlanningContext.agenticScope().readState("request", "");
        if (responseStrategy == SupervisorResponseStrategy.SCORED) {
            this.responseAgent = AiServices.builder(ResponseAgent.class)
                    .chatModel(chatModel)
                    .registerListener(CurrentPlanningContext.modelResponseListener())
                    .build();
        }
    }

    /**
     * The supervisor sends the description of each subagent to its model to decide which one to invoke, so a
     * subagent without a description cannot be chosen meaningfully: the model receives {@link #MISSING_DESCRIPTION}
     * in its place and a warning naming those subagents is logged once per supervisor, at its first invocation, for
     * the subagents whose description can be read at that time. Reading the description of a remote agent, like an
     * A2A one without an explicit description, may fetch it from the remote server at this point.
     */
    private void warnAboutSubagentsWithoutDescription(InitPlanningContext initPlanningContext) {
        if (subagentsDescriptionsChecked.get()) {
            return;
        }
        List<String> subagentsWithoutDescription = initPlanningContext.subagents().stream()
                .filter(this::isAvailable)
                .filter(agent -> isNullOrBlank(agent.description()))
                .map(AgentInstance::name)
                .toList();
        if (subagentsDescriptionsChecked.compareAndSet(false, true) && !subagentsWithoutDescription.isEmpty()) {
            LOG.warn(
                    "The subagents {} of the supervisor '{}' have no description. The supervisor relies on the"
                            + " descriptions of its subagents to decide which one to invoke, so provide one for each"
                            + " of them: until then its model is told that no description was provided.",
                    subagentsWithoutDescription,
                    supervisorName);
        }
    }

    /**
     * A subagent that is unavailable, like an A2A or MCP agent whose description cannot be read because its server
     * is down, is left out of the agents offered to the model for the rest of this invocation, with a warning, so
     * that a remote agent that is down only affects the invocations that actually reach it. The planner is created
     * for each invocation of the supervisor, so the next one tries that subagent again. Only an
     * {@link AgentUnavailableException} means that: any other failure of the description, like a configuration
     * error of an MCP agent whose tool does not exist on its server, propagates and fails the invocation, instead of
     * being hidden behind a warning at every invocation.
     */
    private boolean isAvailable(AgentInstance agent) {
        if (unavailableSubagents.contains(agent.agentId())) {
            return false;
        }
        try {
            agent.description();
            return true;
        } catch (AgentUnavailableException e) {
            unavailableSubagents.add(agent.agentId());
            LOG.warn(
                    "The subagent '{}' of the supervisor '{}' is left out of this invocation, because it is"
                            + " unavailable and its description cannot be read",
                    agent.agentId(),
                    supervisorName,
                    e);
            return false;
        }
    }

    /**
     * A supervisor resumed after its model chose an agent, and before that agent completed, invokes it without
     * asking the model again, which could choose another one.
     */
    @Override
    public Action firstAction(PlanningContext planningContext) {
        if (savedConversation != null) {
            restoreConversation(planningContext.agenticScope());
        }
        if (nextAgentId != null && !hasSuspendedResponses(planningContext.agenticScope())) {
            AgentInstance nextAgent = agents.get(nextAgentId);
            if (nextAgent != null) {
                return call(nextAgent);
            }
        }
        if (awaitedAgentId != null) {
            // resumed once the answer that the last agent was waiting for is there: it is the response of that
            // agent, which the model receives as the last response to choose what comes next
            AgentInstance awaitedAgent = agents.get(awaitedAgentId);
            awaitedAgentId = null;
            if (awaitedAgent != null && !isNullOrBlank(awaitedAgent.outputKey())) {
                Object answer = planningContext.agenticScope().readState(awaitedAgent.outputKey());
                lastResponse = answer == null ? "" : answer.toString();
            }
        }
        return nextAction(planningContext);
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        // the agent chosen for this step has been invoked: a supervisor resumed from here on must not invoke it again
        nextAgentId = null;

        // HITL / SuspendedResponse writes an incomplete deferred value into scope, then notifies the
        // planner via onSubagentInvoked. Sequential planners must still advance their cursor here;
        // the supervisor must not call the LLM with lastResponse="<pending:…>" — that burns a turn,
        // pollutes chat memory, and commonly re-selects the same ask-user agent after resume.
        dev.langchain4j.agentic.scope.AgentInvocation previousInvocation = planningContext.previousAgentInvocation();
        if (hasSuspendedResponses(planningContext.agenticScope())) {
            // the response of the agent that was just invoked is read from its output key when the supervisor is
            // resumed, since it is the answer that the scope is waiting for
            awaitedAgentId =
                    previousInvocation == null || previousInvocation.skipped() ? null : previousInvocation.agentId();
            return suspend();
        }

        if (previousInvocation != null && !previousInvocation.skipped()) {
            Object response;
            AgentInstance previousAgent = agents.get(previousInvocation.agentId());
            if (previousAgent != null
                    && !isNullOrBlank(previousAgent.outputKey())
                    && planningContext.agenticScope().state().get(previousAgent.outputKey())
                            instanceof DelayedResponse<?>) {
                // the response is not there yet, like the one of an agent running asynchronously: the model cannot
                // choose what comes next without it, so it is waited for
                try {
                    response = planningContext.agenticScope().readState(previousAgent.outputKey());
                } catch (AgenticSystemSuspendedException e) {
                    // that agent left a question in the meantime: its answer is read when the supervisor is resumed
                    awaitedAgentId = previousInvocation.agentId();
                    return suspend();
                }
            } else {
                response = previousInvocation.output();
            }
            lastResponse = response == null ? "" : response.toString();
        }

        if (loopCount++ >= maxAgentsInvocations) {
            return doneAction(planningContext, lastResponse, null);
        }
        // a skipped agent produced no response, so the model is told why instead
        String plannerResponse = previousInvocation != null && previousInvocation.skipped()
                ? "agent '" + previousInvocation.agentName() + "' was skipped: " + previousInvocation.skipReason()
                : lastResponse;
        return nextSubagent(planningContext, plannerResponse, lastResponse);
    }

    private static String toCard(AgentInstance agent) {
        List<String> agentArguments = agent.arguments().stream()
                .filter(a -> !a.name().equals("@MemoryId"))
                .map(SupervisorPlanner::argumentDescription)
                .toList();
        String description = agent.description();
        if (isNullOrBlank(description)) {
            description = MISSING_DESCRIPTION;
        }
        return "{'" + agent.agentId() + "', '" + description + "', " + agentArguments + "}";
    }

    private static String argumentDescription(AgentArgument arg) {
        String description = arg.description();
        if (description != null && !description.isBlank()) {
            return argumentDescription(arg.type(), arg.name()) + " - " + description;
        }
        return argumentDescription(arg.type(), arg.name());
    }

    /**
     * Describes one agent argument the way the supervisor's planning prompt expects it, for example
     * {@code fields: List<String>} or {@code task: {title: String, priority: int}}.
     *
     * <p>The declared {@link Type} is used instead of its erased {@link Class}, because the planner
     * has to know the shape of an argument to invoke the agent with usable values. An erased
     * {@code List} tells it nothing, and it ends up sending a comma separated string where a list
     * was expected.
     */
    static String argumentDescription(Type type, String name) {
        if (name == null) {
            return "";
        }

        return name + ": " + typeDescription(type);
    }

    private static String typeDescription(Type type) {
        if (type instanceof GenericArrayType genericArrayType) {
            return typeDescription(genericArrayType.getGenericComponentType()) + "[]";
        }

        if (type instanceof ParameterizedType parameterizedType) {
            Class<?> rawType = (Class<?>) parameterizedType.getRawType();
            if (Collection.class.isAssignableFrom(rawType) || Map.class.isAssignableFrom(rawType)) {
                return typeName(parameterizedType);
            }
            return objectDescription(rawType);
        }

        if (!(type instanceof Class<?> clazz)) {
            return type.getTypeName();
        }

        if (clazz.isArray()) {
            return typeDescription(clazz.getComponentType()) + "[]";
        }

        if (isSimpleType(clazz)
                || clazz == Object.class
                || Collection.class.isAssignableFrom(clazz)
                || Map.class.isAssignableFrom(clazz)) {
            return clazz.getSimpleName();
        }

        return objectDescription(clazz);
    }

    private static boolean isSimpleType(Class<?> type) {
        return type.isPrimitive()
                || type.isEnum()
                || type == String.class
                || type == Boolean.class
                || Number.class.isAssignableFrom(type);
    }

    private static String objectDescription(Class<?> type) {
        String fieldsDescription = type.isRecord()
                ? Stream.of(type.getDeclaredConstructors()[0].getParameters())
                        .map(p -> argumentDescription(p.getParameterizedType(), ParameterNameResolver.name(p)))
                        .collect(Collectors.joining(", "))
                : fieldsIncludingInherited(type).stream()
                        .map(f -> argumentDescription(f.getGenericType(), f.getName()))
                        .collect(Collectors.joining(", "));

        return "{" + fieldsDescription + "}";
    }

    private static String typeName(Type type) {
        if (type instanceof Class<?> clazz) {
            return clazz.isArray() ? typeName(clazz.getComponentType()) + "[]" : clazz.getSimpleName();
        }
        if (type instanceof GenericArrayType genericArrayType) {
            return typeName(genericArrayType.getGenericComponentType()) + "[]";
        }
        if (type instanceof ParameterizedType parameterizedType) {
            return typeName(parameterizedType.getRawType()) + "<"
                    + Stream.of(parameterizedType.getActualTypeArguments())
                            .map(SupervisorPlanner::typeName)
                            .collect(Collectors.joining(", "))
                    + ">";
        }
        return type.getTypeName();
    }

    private static List<Field> fieldsIncludingInherited(Class<?> type) {
        List<Field> fields = new ArrayList<>();
        collectFields(type, fields);
        return List.copyOf(fields);
    }

    /**
     * Collects the declared fields of {@code type} followed by those of its
     * superclasses (up to, excluding, {@code Object}), so the supervisor's
     * request context describes the whole state of an output POJO that extends
     * a base class. A field redeclared in a subclass shadows the inherited one.
     */
    private static void collectFields(Class<?> type, List<Field> fields) {
        if (type == null || type == Object.class) {
            return;
        }
        collectFields(type.getSuperclass(), fields);
        for (Field field : type.getDeclaredFields()) {
            fields.removeIf(inherited -> inherited.getName().equals(field.getName()));
            fields.add(field);
        }
    }

    private Action nextSubagent(PlanningContext planningContext, String plannerResponse, String lastResponse) {
        AgenticScope agenticScope = planningContext.agenticScope();
        // only the agents that would run now are offered to the model
        String agentsList = subagents.stream()
                .filter(planningContext::isActive)
                .filter(this::isAvailable)
                .map(SupervisorPlanner::toCard)
                .collect(Collectors.joining(", "));
        String supervisorContext = agenticScope.hasState(SUPERVISOR_CONTEXT_KEY)
                ? SUPERVISOR_CONTEXT_PREFIX + "'" + agenticScope.readState(SUPERVISOR_CONTEXT_KEY, "") + "'."
                : "";

        AgentInvocation agentInvocation = withPlanningContext(
                planningContext,
                () -> planner(agenticScope)
                        .plan(agenticScope.memoryId(), agentsList, request, plannerResponse, supervisorContext));
        recordChatMemory(agenticScope);
        LOG.info("Agent Invocation: {}", agentInvocation);

        if (agentInvocation.getAgentName() == null) {
            throw new IllegalStateException("No agent name in the planning reply");
        }

        if (agentInvocation.getAgentName().equalsIgnoreCase("done")) {
            return doneAction(planningContext, lastResponse, agentInvocation);
        }

        AgentInstance agent = findAgentByName(agentInvocation.getAgentName());

        Map<String, Object> arguments = Objects.requireNonNullElse(agentInvocation.getArguments(), Map.of());
        arguments.entrySet().stream()
                .filter(entry -> writeArgumentToScope(agenticScope, agent, entry.getKey(), entry.getValue()))
                .forEach(entry -> agenticScope.writeState(entry.getKey(), entry.getValue()));
        nextAgentId = agent.agentId();
        return call(agent);
    }

    /**
     * Runs a model call of the supervisor with its scope and its {@link CurrentPlanningContext} bound to the thread.
     * The AI service making the call reports each response of its model to that planning context, through the
     * listener registered on it, and so does the summarizer of its context.
     */
    private static <T> T withPlanningContext(PlanningContext planningContext, Supplier<T> supplier) {
        // the managed parameters of the caller are put back afterwards, since the supervisor can be invoked from
        // inside another AI service call, for instance by one of its tools
        Map<Class<? extends LangChain4jManaged>, LangChain4jManaged> callerParameters = LangChain4jManaged.current();
        LangChain4jManaged.setCurrent(Map.of(
                AgenticScope.class,
                planningContext.agenticScope(),
                CurrentPlanningContext.class,
                new CurrentPlanningContext(planningContext)));
        try {
            return supplier.get();
        } finally {
            LangChain4jManaged.restore(callerParameters);
        }
    }

    private AgentInstance findAgentByName(String agentName) {
        AgentInstance agent = agents.get(agentName);
        if (agent == null) {
            List<AgentInstance> candidateAgents = agents.values().stream()
                    .filter(a -> a.name().equals(agentName))
                    .toList();
            if (candidateAgents.size() == 1) {
                agent = candidateAgents.get(0);
            }
        }
        if (agent == null) {
            throw new IllegalStateException("No agent found with name: " + agentName);
        }
        return agent;
    }

    private boolean writeArgumentToScope(AgenticScope agenticScope, AgentInstance agent, String key, Object value) {
        if (agenticScope.hasState(key)) {
            if (value == null) {
                return false;
            }
            Class<?> argType = agent.arguments().stream()
                    .filter(arg -> arg.name().equals(key))
                    .findFirst()
                    .map(AgentArgument::rawType)
                    .orElse(null);
            if (argType != null) {
                Object existingValue = agenticScope.readState(key);
                // avoid overwriting a structured state with an unstructured argument generated from supervisor's LLM
                // response
                return !argType.isAssignableFrom(existingValue.getClass())
                        || argType.isAssignableFrom(value.getClass());
            }
        }
        return true;
    }

    private Action doneAction(PlanningContext planningContext, String lastResponse, AgentInvocation done) {
        AgenticScope agenticScope = planningContext.agenticScope();
        Object result = result(planningContext, request, lastResponse, done);
        if (outputKey != null) {
            if (agenticScope instanceof DefaultAgenticScope scope) {
                // computed by the agents of this supervisor, and not a new value written by somebody else
                scope.settleState(outputKey, result);
            } else {
                agenticScope.writeState(outputKey, result);
            }
        }
        return done(output != null ? output.apply(agenticScope) : result);
    }

    private PlannerAgent planner(AgenticScope agenticScope) {
        return scopedPlannerAgent(agenticScope).agent();
    }

    private ScopedPlannerAgent scopedPlannerAgent(AgenticScope agenticScope) {
        return ((DefaultAgenticScope) agenticScope).getOrCreateAgent(agentId(), this::buildPlannerAgent);
    }

    private Object result(PlanningContext planningContext, String request, String lastResponse, AgentInvocation done) {
        if (done == null || done.getArguments() == null || done.getArguments().get("response") == null) {
            return lastResponse;
        }
        String doneResponse = done.getArguments().get("response").toString();

        return switch (responseStrategy) {
            case LAST -> lastResponse;
            case SUMMARY -> doneResponse;
            case SCORED -> {
                ResponseScore score = withPlanningContext(
                        planningContext, () -> responseAgent.scoreResponses(request, lastResponse, doneResponse));
                LOG.info("Response scores: {}", score);
                yield score.getScore2() > score.getScore1() ? doneResponse : lastResponse;
            }
        };
    }

    private ScopedPlannerAgent buildPlannerAgent(AgenticScope agenticScope) {
        AtomicReference<String> conversationToRestore = new AtomicReference<>();
        var builder = AiServices.builder(PlannerAgent.class)
                .chatModel(chatModel)
                .registerListener(CurrentPlanningContext.modelResponseListener());
        ChatMemoryProvider provider = configureMemoryAndContext(agenticScope, builder, conversationToRestore);
        return new ScopedPlannerAgent(agentId(), builder.build(), conversationToRestore, provider);
    }

    /**
     * @return the provider of the chat memory of the planner agent, as configured or the default one of the context
     *         strategy
     */
    private ChatMemoryProvider configureMemoryAndContext(
            AgenticScope agenticScope,
            AiServices<PlannerAgent> builder,
            AtomicReference<String> conversationToRestore) {
        ChatMemoryProvider provider = chatMemoryProvider != null
                ? chatMemoryProvider
                : switch (contextStrategy) {
                    case CHAT_MEMORY, CHAT_MEMORY_AND_SUMMARIZATION ->
                        memoryId -> MessageWindowChatMemory.withMaxMessages(20);
                    case SUMMARIZATION -> memoryId -> MessageWindowChatMemory.withMaxMessages(2);
                };
        builder.chatMemoryProvider(restoringConversation(provider, conversationToRestore));
        if (contextStrategy != SupervisorContextStrategy.CHAT_MEMORY) {
            builder.chatRequestTransformer(Context.Summarizer.withSummarizer(agenticScope, contextSummarizer));
        }
        return provider;
    }

    /**
     * Records in the scope the chat memory of the planner agent after it was asked, if the scope has a history, so
     * that a rollback or a fork of the scope gives the planner agent the conversation it had at that checkpoint,
     * whatever its chat memory is: the conversation saved with the execution state is only the one of the default
     * chat memory, and is read only by a supervisor that is resumed.
     */
    private void recordChatMemory(AgenticScope agenticScope) {
        if (agenticScope instanceof DefaultAgenticScope scope && scope.recordsChatMemories()) {
            try {
                ChatMemory chatMemory = scopedPlannerAgent(agenticScope).getChatMemory(agenticScope.memoryId());
                if (chatMemory != null) {
                    scope.recordChatMemory(agentId(), supervisorName, agenticScope.memoryId(), chatMemory.messages());
                }
            } catch (RuntimeException e) {
                // as for the other agents: the planner agent was asked, and its answer is what the supervisor goes on
                // with
                LOG.error(
                        "Failed to record the chat memory of the supervisor '{}' in its AgenticScope",
                        supervisorName,
                        e);
            }
        }
    }

    /**
     * A chat memory created empty for a resumed supervisor starts from the conversation saved with its execution
     * state, if any: with the default strategy, what the supervisor already did is only in that conversation, since
     * the default chat memory is lost with the JVM. The conversation is saved for the default chat memory only, see
     * {@link #executionState()}. A chat memory that kept its messages is left as it is. The saved conversation is
     * used once, so a chat memory evicted later starts empty.
     */
    private static ChatMemoryProvider restoringConversation(
            ChatMemoryProvider chatMemoryProvider, AtomicReference<String> conversationToRestore) {
        return memoryId -> {
            ChatMemory chatMemory = chatMemoryProvider.get(memoryId);
            String conversation = conversationToRestore.getAndSet(null);
            if (conversation != null && chatMemory.messages().isEmpty()) {
                chatMemory.add(ChatMessageDeserializer.messagesFromJson(conversation));
            }
            return chatMemory;
        };
    }

    /**
     * Hands the saved conversation over to the planner agent of the scope, which may have been created before this
     * supervisor was resumed, for instance to read its chat memory.
     */
    private void restoreConversation(AgenticScope agenticScope) {
        ScopedPlannerAgent plannerAgent = scopedPlannerAgent(agenticScope);
        ChatMemory chatMemory = plannerAgent.getChatMemory(agenticScope.memoryId());
        if (chatMemory == null) {
            plannerAgent.conversationToRestore().set(savedConversation);
        } else if (chatMemory.messages().isEmpty()) {
            chatMemory.add(ChatMessageDeserializer.messagesFromJson(savedConversation));
        }
        savedConversation = null;
    }

    /**
     * The conversation of the planner agent in JSON, or the one this supervisor was resumed with while its planner
     * agent has not been asked yet.
     */
    private String conversation() {
        if (agenticScope == null) {
            return savedConversation;
        }
        ScopedPlannerAgent plannerAgent = scopedPlannerAgent(agenticScope);
        ChatMemory chatMemory = plannerAgent.getChatMemory(agenticScope.memoryId());
        if (chatMemory != null) {
            List<ChatMessage> messages = chatMemory.messages();
            if (!messages.isEmpty()) {
                return ChatMessageSerializer.messagesToJson(messages);
            }
        }
        String conversationToRestore = plannerAgent.conversationToRestore().get();
        return conversationToRestore != null ? conversationToRestore : savedConversation;
    }

    /**
     * @return what the planner agent is kept under in the scope, and its chat memory recorded: the supervisors of an
     *         agentic system can write to the same output key, or to none, so only their agent id tells them apart
     */
    private String agentId() {
        return supervisorAgentId.get() + "@Supervisor";
    }

    @Override
    public Map<String, Object> executionState() {
        Map<String, Object> state = new HashMap<>();
        state.put(LOOP_COUNT_KEY, loopCount);
        if (nextAgentId != null) {
            state.put(NEXT_AGENT_KEY, nextAgentId);
            state.put(LAST_RESPONSE_KEY, lastResponse);
        }
        if (awaitedAgentId != null) {
            state.put(AWAITED_AGENT_KEY, awaitedAgentId);
        }
        // a chat memory provider set on the builder is what has to keep its messages: the conversation is saved, and
        // so copied into the scope at every step, only for the default chat memory, which is lost with the JVM
        if (chatMemoryProvider == null && !chatMemoriesAreRefused()) {
            String conversation = conversation();
            if (conversation != null) {
                state.put(CONVERSATION_KEY, conversation);
            }
        }
        return state;
    }

    @Override
    public void restoreExecutionState(Map<String, Object> state) {
        Object savedLoopCount = state.get(LOOP_COUNT_KEY);
        if (savedLoopCount instanceof Number n) {
            this.loopCount = n.intValue();
        }
        if (state.get(NEXT_AGENT_KEY) instanceof String savedNextAgent) {
            this.nextAgentId = savedNextAgent;
        }
        if (state.get(LAST_RESPONSE_KEY) instanceof String savedLastResponse) {
            this.lastResponse = savedLastResponse;
        }
        if (state.get(AWAITED_AGENT_KEY) instanceof String savedAwaitedAgent) {
            this.awaitedAgentId = savedAwaitedAgent;
        }
        if (state.get(CONVERSATION_KEY) instanceof String conversation && !chatMemoriesAreRefused()) {
            this.savedConversation = conversation;
        }
    }

    /**
     * @return whether the store of the scope keeps checkpoints and does not want the chat memories in them: the
     *         conversation of the planner agent, saved with its position, is one of them
     */
    private boolean chatMemoriesAreRefused() {
        return agenticScope instanceof DefaultAgenticScope scope && scope.hasHistory() && !scope.recordsChatMemories();
    }

    @Override
    public ChatMemoryAccess chatMemoryAccess(AgenticScope agenticScope) {
        return scopedPlannerAgent(agenticScope);
    }

    /**
     * The planner agent created for a scope, with the conversation that its chat memory starts from when it is
     * created, if the supervisor was resumed, or if the scope was rolled back or forked before the planner agent was
     * asked in this JVM.
     *
     * @param agentId what the chat memory of the planner agent is recorded under in the scope
     * @param chatMemoryProvider the provider of the chat memory of the planner agent
     */
    private record ScopedPlannerAgent(
            String agentId,
            PlannerAgent agent,
            AtomicReference<String> conversationToRestore,
            ChatMemoryProvider chatMemoryProvider)
            implements ChatMemoryAccess, ChatMemoryRestorer {

        /**
         * A chat memory that the planner agent did not create yet is reached through its provider, so that what a
         * store holds for it is replaced, and it also starts from the recorded messages when it is created, which is
         * what gives them to a chat memory kept in the JVM only.
         */
        @Override
        public void restoreChatMemory(DefaultAgenticScope agenticScope) {
            RecordedChatMemory recorded = agenticScope.recordedChatMemory(agentId);
            if (recorded == null && !agenticScope.hasAllItsChatMemories()) {
                LOG.warn(
                        "The chat memory of the planner agent '{}' for the AgenticScope '{}' is left as it is: the scope"
                                + " was created when its store did not record the chat memories, so nothing tells"
                                + " which messages it had at that checkpoint.",
                        agentId,
                        agenticScope.memoryId());
                return;
            }
            List<ChatMessage> messages = recorded == null ? List.of() : recorded.messages();
            Object chatMemoryId = agenticScope.memoryId();
            ChatMemory created = agent.getChatMemory(chatMemoryId);
            ChatMemory chatMemory = created != null ? created : chatMemoryProvider.get(chatMemoryId);
            if (messages.isEmpty()) {
                chatMemory.clear();
            } else {
                chatMemory.set(messages);
            }
            if (created != null && messages.isEmpty()) {
                agent.evictChatMemory(chatMemoryId);
            }
            conversationToRestore.set(
                    created == null && !messages.isEmpty() ? ChatMessageSerializer.messagesToJson(messages) : null);
        }

        @Override
        public ChatMemory getChatMemory(Object memoryId) {
            return agent.getChatMemory(memoryId);
        }

        @Override
        public boolean evictChatMemory(Object memoryId) {
            return agent.evictChatMemory(memoryId);
        }
    }
}
