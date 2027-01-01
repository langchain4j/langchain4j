package dev.langchain4j.agentic.scope;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT;
import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
import static dev.langchain4j.agentic.internal.AgentUtil.keyDefaultValue;
import static dev.langchain4j.agentic.internal.AgentUtil.keyName;
import static dev.langchain4j.agentic.internal.AgentUtil.withDescendants;
import static dev.langchain4j.agentic.observability.ListenerNotifierUtil.onAgenticSystemSuspended;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.langchain4j.Internal;
import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.agent.ErrorContext;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.declarative.TypedKey;
import dev.langchain4j.agentic.internal.AsyncResponse;
import dev.langchain4j.agentic.internal.DeferredResponse;
import dev.langchain4j.agentic.internal.DelayedResponse;
import dev.langchain4j.agentic.internal.UserMessageTransformer;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.internal.Utils;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.decision.DecisionResult;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import dev.langchain4j.service.tool.ToolExecution;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Internal
@JsonInclude(NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public class DefaultAgenticScope implements AgenticScope {

    private static final Logger LOG = LoggerFactory.getLogger(DefaultAgenticScope.class);

    @JsonInclude(NON_NULL)
    public record AgentMessage(
            @JsonProperty("agentName") String agentName,
            @JsonProperty("agentId") String agentId,
            @JsonProperty("message") ChatMessage message) {}

    private final Object memoryId;
    private final Map<String, Object> state = new ConcurrentHashMap<>();
    // Iterators are snapshots, so a reader can walk either list while another thread registers an
    // invocation or appends messages, without ConcurrentModificationException.
    private final List<AgentInvocation> agentInvocations = new CopyOnWriteArrayList<>();
    private final List<AgentMessage> context = new CopyOnWriteArrayList<>();

    /**
     * The keys of the state whose values were computed by the agents of a planner, by the id of that planner agent:
     * see {@link #recordComputedKey(String, String)}. Absent from the saved scope when there is none.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final Map<String, List<String>> computedKeys = new ConcurrentHashMap<>();

    /**
     * The last value that came from the agents of this scope under each key, see {@link #settleState(String, Object)}.
     * When the state holds another object there, somebody else wrote it since, also through {@link #state()}.
     */
    private final transient Map<String, Object> computedValues = new ConcurrentHashMap<>();

    /**
     * The invocations of the asynchronous agents that did not complete yet, by {@link PendingAsyncInvocation#key()}.
     * They are saved with the scope, which their responses are not, so that a root call on a scope that lost those
     * responses invokes the agents again: see {@link #lostAsyncInvocations()}. Absent from the saved scope when
     * there is none.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final Map<String, PendingAsyncInvocation> pendingAsyncInvocations = new ConcurrentHashMap<>();

    /**
     * The id of the last checkpoint of this scope, in a store that keeps checkpoints: the ids of a scope are a
     * sequence, saved with it so that it goes on after the scope is loaded from the store. It stays 0, and so absent
     * from the saved scope, when the scope has no history. It changes under the write lock, and is read without it by
     * the agents executing a tool that can be compensated.
     */
    @JsonInclude(NON_DEFAULT)
    private volatile long lastCheckpointId;

    /**
     * The chat memory of each agent as it was when its last invocation completed, by agent id: see
     * {@link #recordChatMemory}. They are recorded only for a scope that has a history, so they are absent from the
     * saved scope otherwise.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final Map<String, RecordedChatMemory> chatMemories = new ConcurrentHashMap<>();

    /**
     * What the agents whose invocation is in progress, and whose step is not saved yet, recorded of their chat memory
     * in the meantime, if anything, by agent id: see {@link #stepStarted(String)}.
     */
    private final transient Map<String, Optional<RecordedChatMemory>> chatMemoriesOfStepsInProgress =
            new ConcurrentHashMap<>();

    /**
     * Whether the chat memories were recorded ever since this scope was created, so that an agent without a record is
     * one that had no conversation: see {@link #hasAllItsChatMemories()}. Absent from the saved scope when false.
     */
    @JsonInclude(NON_DEFAULT)
    private boolean chatMemoriesRecorded;

    /**
     * How many of the responses that this scope was waiting for, like the answer of a human-in-the-loop step, were
     * completed: see {@link #answeredResponses()}.
     */
    private final transient AtomicInteger answeredResponses = new AtomicInteger();

    private final transient Map<String, Object> agents = new ConcurrentHashMap<>();
    private final transient Map<String, Object> executionContexts = new ConcurrentHashMap<>();
    private final transient List<CompensableExecution> compensableExecutions =
            Collections.synchronizedList(new ArrayList<>());

    /**
     * The id of the last checkpoint saved before the first tool that was compensated during the current root call was
     * executed, 0 when there was no checkpoint yet, {@code null} when no tool was compensated: see
     * {@link AgenticScopeCheckpoint#compensatedSince()}.
     */
    private transient volatile Long compensatedSince;

    /**
     * What the last root call ended with, when it compensated its tools and its checkpoint could not be saved: the
     * only thing telling that the checkpoints of that call cannot be gone back to, see {@link #saveEndNotSavedYet()}.
     * {@code null} otherwise.
     */
    private transient volatile Event endNotSaved;

    /**
     * Whether a persistent scope is saved again when an asynchronous agent, which the root call does not wait for,
     * completes: from the end of a root call until the next one has waited for the agents still running, since no
     * call saves the scope in the meantime, see {@link #asyncEnded(PendingAsyncInvocation, AsyncResponse)}.
     */
    private transient volatile boolean betweenRootCalls;

    /**
     * The asynchronous agents of this scope still running: the next root call on this scope waits for them, see
     * {@link #rootCallStarted()}.
     */
    private final transient Map<CompletableFuture<Void>, RunningAsyncAgent> runningAsyncAgents =
            new ConcurrentHashMap<>();

    private record RunningAsyncAgent(PendingAsyncInvocation invocation, AsyncResponse<?> response) {

        private String agentName() {
            return invocation.agentName();
        }
    }

    private transient volatile boolean evicted;

    /**
     * The version of the copy of this scope in the store that this instance was loaded from or last saved as, 0 when
     * it was never saved or its store does not check versions: see {@link AgenticScopeStore#checksVersion()}. Left out
     * of the saved copy while 0, so that the copies saved by a store not checking versions are read by older releases.
     */
    @JsonInclude(NON_DEFAULT)
    private volatile long version;

    /**
     * The calls of the root agent running on this scope, which cannot be rolled back while there is one. A counter,
     * since nothing prevents a call from being made while another one is running: the one that ends first must not
     * make the scope look idle.
     */
    private final transient AtomicInteger rootCallsRunning = new AtomicInteger();

    /**
     * The registry this scope is registered in, through which it saves itself: set when the scope is created or
     * loaded from the store, see {@link #attach(AgenticScopeRegistry)}.
     */
    private transient volatile AgenticScopeRegistry registry;

    public enum Kind {
        EPHEMERAL,
        REGISTERED,
        PERSISTENT
    }

    private final Kind kind;

    /**
     * Replaces every value of the state with the one returned by the given converter, for a JSON codec adapting them
     * before writing the scope or after reading it.
     */
    void replaceStateValues(UnaryOperator<Object> converter) {
        state.replaceAll((key, value) -> converter.apply(value));
    }

    /**
     * Replaces every registered invocation with the one returned by the given converter, for a JSON codec adapting
     * the values of the invocations before writing the scope or after reading it.
     */
    void replaceAgentInvocations(UnaryOperator<AgentInvocation> converter) {
        agentInvocations.replaceAll(converter);
    }

    /**
     * Replaces every argument of the pending asynchronous invocations with the one returned by the given converter,
     * for a JSON codec adapting them before writing the scope or after reading it.
     */
    void replacePendingAsyncArguments(UnaryOperator<Object> converter) {
        pendingAsyncInvocations.replaceAll((key, invocation) -> invocation.withArguments(converter));
    }

    /**
     * The state that is safe to persist. Public so that a JSON codec supplied through the SPI can
     * reach it from another package.
     */
    public DefaultAgenticScope serializableCopy() {
        DefaultAgenticScope copy = new DefaultAgenticScope(memoryId, kind);
        state.forEach((key, value) -> {
            // the response of an asynchronous agent is left out while it is still running or when it failed, since
            // the scope can be saved without waiting for it: its result takes its place when it completes
            if (isSerializable(value) && !(value instanceof AsyncResponse)) {
                copy.state.put(key, value);
            }
        });
        copy.agentInvocations.addAll(
                agentInvocations.stream().map(AgentInvocation::persistable).toList());
        copy.context.addAll(context);
        if (registry == null) {
            // a loaded scope that no agentic system took yet, like one copied from a store to another
            takeComputedValuesFromState();
        }
        computedKeys.forEach((plannerAgentId, keys) -> {
            // without the values written by somebody else, which the loaded scope could not tell from the others
            List<String> computed = new ArrayList<>(keys);
            computed.removeIf(this::isWrittenBySomebodyElse);
            if (!computed.isEmpty()) {
                copy.computedKeys.put(plannerAgentId, computed);
            }
        });
        copy.version = version;
        pendingAsyncInvocations.forEach(
                (key, invocation) -> copy.pendingAsyncInvocations.put(key, invocation.persistable()));
        copy.lastCheckpointId = lastCheckpointId;
        copy.chatMemories.putAll(chatMemories);
        copy.chatMemoriesRecorded = chatMemoriesRecorded;
        return copy;
    }

    /**
     * @return whether the given value of the state can be saved with the scope: not a proxy, a stream or a future,
     *         nor the raw response of a decision model, written by decision agents returning a {@code DecisionResult},
     *         or a record answering several questions with Choice, Scale or YesNoAnswer fields, which cannot be
     *         converted
     */
    public static boolean isSerializable(Object value) {
        return value == null
                || !(Proxy.isProxyClass(value.getClass())
                        || value instanceof TokenStream
                        || value instanceof Flow.Publisher<?>
                        || value instanceof Future<?>
                        || value instanceof DecisionResult<?>
                        || PersistedDecisionAnswers.isCompositeAnswer(value));
    }

    /**
     * This lock is used to ensure that the AgenticScope doesn't get concurrently modified when it is going to be persisted.
     * The internal data structures of the AgenticScope are all thread-safe, so they don't need to be guarded by a read lock
     * when accessed. In essence multiple changes are allowed at the same time, but it is not allowed to persist a
     * AgenticScope that is not in a frozen state. That's why the read lock is acquired for the first and a write lock
     * when the second happens.
     */
    private final transient ReentrantReadWriteLock lock;

    DefaultAgenticScope(Kind kind) {
        this(Utils.randomUUID(), kind);
    }

    @JsonCreator
    DefaultAgenticScope(@JsonProperty("memoryId") Object memoryId, @JsonProperty("kind") Kind kind) {
        this.memoryId = memoryId;
        this.kind = kind;
        this.lock = (kind == Kind.PERSISTENT) ? new ReentrantReadWriteLock() : null;
    }

    public static DefaultAgenticScope ephemeralAgenticScope() {
        return new DefaultAgenticScope(DefaultAgenticScope.Kind.EPHEMERAL);
    }

    @Override
    public Object memoryId() {
        return memoryId;
    }

    /**
     * @return the version of the copy of this scope in the store that this instance was loaded from or last saved
     *         as, 0 when it was never saved or its store does not check versions
     */
    public long version() {
        return version;
    }

    void version(long version) {
        this.version = version;
    }

    @Override
    public void writeState(String key, Object value) {
        withReadLock(() -> {
            forgetWhoComputed(key, plannerAgentId -> false);
            putState(key, value);
        });
    }

    /**
     * Writes a value that comes from the ones that the state already holds, and not from somebody else, like the
     * result of an agentic system whose agents computed it. Unlike {@link #writeState(String, Object)}, it leaves the
     * value the one of the planner that computed it, see {@link #recordComputedKey(String, String)}.
     */
    public void settleState(String key, Object value) {
        withReadLock(() -> {
            putState(key, value);
            if (value == null) {
                computedValues.remove(key);
            } else {
                computedValues.put(key, value);
            }
        });
    }

    /**
     * Puts in the place of a value read from the state the one obtained from it: the result of a response, or the
     * value converted to the type that an agent reads. It does nothing when the state does not hold the value that
     * was read anymore, since an agent running in parallel wrote another one in the meantime, which is newer.
     *
     * @param read the value that was read, {@code null} if there was none
     */
    public void settleReadValue(String key, Object read, Object value) {
        withReadLock(() -> {
            if (read == null) {
                if (value != null) {
                    state.putIfAbsent(key, value);
                }
            } else if (value == null) {
                state.remove(key, read);
            } else if (state.replace(key, read, value) && computedValues.get(key) == read) {
                computedValues.put(key, value);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private void putState(String key, Object value) {
        Object old;
        if (value == null) {
            old = state.remove(key);
        } else {
            old = state.put(key, value);
        }
        if (old instanceof DeferredResponse<?> pending
                && !pending.isDone()
                && ((DeferredResponse<Object>) pending).complete(value)) {
            answeredResponses.incrementAndGet();
        }
    }

    /**
     * @return how many of the responses that this instance of the scope was waiting for were completed so far: a
     *         call that is about to return suspended compares it with what it was when it started, to tell whether
     *         the answer arrived in the meantime
     */
    public int answeredResponses() {
        return answeredResponses.get();
    }

    /**
     * Records that the value under the given key was computed by an agent of the given planner agent, for the planners
     * that decide what is left to do from what the scope holds. On the next invocation of such a planner on this
     * scope that value would make its work look already done, so it removes it first, with
     * {@link #forgetComputedKeys(String)}.
     * <p>
     * The record is about the value, and not only about its key. It is dropped when anything else writes to that key,
     * like the input of a call, a {@code beforeCall} function, another agent or the caller editing the scope, since
     * the value is then a new one for the planner to start from. A write made through {@link #state()} is noticed only
     * when it puts another object there. It is saved with the scope.
     *
     * @param plannerAgentId the id of the planner agent, which is {@code null} for the root agent of a system that was
     *        given no name
     */
    public void recordComputedKey(String plannerAgentId, String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        withReadLock(() -> computedKeys.compute(String.valueOf(plannerAgentId), (id, recorded) -> {
            Set<String> keys = new LinkedHashSet<>(recorded == null ? List.of() : recorded);
            keys.add(key);
            return new ArrayList<>(keys);
        }));
    }

    /**
     * Does {@link #recordComputedKey(String, String)} for the output key of the given agent of the planner and, when
     * that agent is an agentic system, for the ones of the agents it is made of: what they wrote is what it computed,
     * also when it has no output key of its own.
     */
    public void recordComputedKeys(String plannerAgentId, AgentInstance agent) {
        withDescendants(List.of(agent)).forEach(computed -> recordComputedKey(plannerAgentId, computed.outputKey()));
    }

    /**
     * Removes from the state the values that the agents of the given planner agent computed in its previous
     * invocations, except the ones that something else has written since: see
     * {@link #recordComputedKey(String, String)}.
     */
    public void forgetComputedKeys(String plannerAgentId) {
        withReadLock(() -> {
            List<String> keys = computedKeys.remove(String.valueOf(plannerAgentId));
            if (keys != null) {
                keys.stream().filter(key -> !isWrittenBySomebodyElse(key)).forEach(key -> putState(key, null));
            }
        });
    }

    private boolean isWrittenBySomebodyElse(String key) {
        Object value = state.get(key);
        return value != null && value != computedValues.get(key);
    }

    /**
     * Drops the records saying which planner computed the value under the given key, because another value is being
     * written there.
     *
     * @param kept tells, from the id of a planner agent, whether its record is left as it is
     */
    public void forgetWhoComputed(String key, Predicate<String> kept) {
        for (String plannerAgentId : computedKeys.keySet()) {
            if (!kept.test(plannerAgentId)) {
                computedKeys.computeIfPresent(plannerAgentId, (id, recorded) -> {
                    List<String> left = new ArrayList<>(recorded);
                    left.remove(key);
                    return left.isEmpty() ? null : left;
                });
            }
        }
    }

    @Override
    public <T> void writeState(Class<? extends TypedKey<T>> key, T value) {
        writeState(keyName(key), value);
    }

    @Override
    public void writeStateIfAbsent(String key, Object value) {
        if (value != null) {
            withReadLock(() -> {
                if (!hasState(key)) {
                    forgetWhoComputed(key, plannerAgentId -> false);
                }
                state.compute(key, (k, v) -> hasState(k) ? v : value);
            });
        }
    }

    @Override
    public <T> void writeStateIfAbsent(Class<? extends TypedKey<T>> key, T value) {
        writeStateIfAbsent(keyName(key), value);
    }

    @Override
    public void writeStates(Map<String, Object> newState) {
        withReadLock(() -> {
            newState.keySet().forEach(key -> forgetWhoComputed(key, plannerAgentId -> false));
            state.putAll(newState);
        });
    }

    @Override
    public boolean hasState(String key) {
        Object value = state.get(key);
        if (value == null) {
            return false;
        }
        return value instanceof String s ? !s.isBlank() : true;
    }

    @Override
    public boolean hasState(Class<? extends TypedKey<?>> key) {
        return hasState(keyName(key));
    }

    @Override
    public Object readState(String key) {
        return readStateBlocking(key, state.get(key));
    }

    @Override
    public <T> T readState(String key, T defaultValue) {
        return (T) readStateBlocking(key, state.getOrDefault(key, defaultValue));
    }

    @Override
    public <T> T readState(Class<? extends TypedKey<T>> key) {
        return readState(keyName(key), keyDefaultValue(key));
    }

    /**
     * Waits for a value that is not available yet, unless it is one that suspends the agentic system, like the
     * answer that a human has still to give: nobody can tell when that one will be completed, so reading it suspends
     * the agentic system instead of blocking the calling thread. The result of an asynchronous agent can be such a
     * response in turn, which is why the value that was waited for is looked at again.
     *
     * @throws AgenticSystemSuspendedException if the value is a response that suspends the agentic system and is
     *         still to be completed
     */
    private Object readStateBlocking(String key, Object state) {
        while (state instanceof DelayedResponse delayedResponse) {
            if (delayedResponse.suspendsTheSystem()) {
                throw new AgenticSystemSuspendedException(this, true);
            }
            state = delayedResponse.blockingGet();
            settleReadValue(key, delayedResponse, state);
        }
        return state;
    }

    @Override
    public Map<String, Object> state() {
        return state;
    }

    public <T> T getOrCreateAgent(String agentId, Function<DefaultAgenticScope, T> agentFactory) {
        return (T) agents.computeIfAbsent(agentId, id -> agentFactory.apply(this));
    }

    /**
     * The agents created for this scope only, by {@link #getOrCreateAgent}: the AI agents whose configuration
     * depends on the scope, and the planner agent of a supervisor. They are not part of the agent tree of the
     * agentic system, so they have to be reached through the scope, for instance to evict their chat memories.
     */
    public Collection<Object> cachedAgents() {
        return Collections.unmodifiableCollection(agents.values());
    }

    public void registerAgentInvocation(AgentInvocation agentInvocation) {
        withReadLock(() -> agentInvocations.add(agentInvocation));
    }

    /**
     * Adds to the context of this scope the messages exchanged by an AI agent in the invocation that just
     * completed: the last user message and the last answer of its chat memory when it has one, otherwise the user
     * message of its last model call, when known, and its output. Other kinds of agents have no messages to add.
     */
    public void registerContext(AgentInstance agent, Object agentObject, UserMessage userMessage, Object output) {
        if (!(agentObject instanceof ChatMemoryAccess agentWithMemory)) {
            return;
        }
        withReadLock(() -> {
            ChatMemory chatMemory = agentWithMemory.getChatMemory(memoryId);
            if (chatMemory != null) {
                registerContextFromChatMemory(agent.name(), agent.agentId(), chatMemory);
            } else if (output != null) {
                Object outputText = isSerializable(output) ? output : "<unknown>";
                addToContext(agent.name(), agent.agentId(), userMessage, AiMessage.aiMessage(outputText.toString()));
            }
        });
    }

    private void addToContext(String agentName, String agentId, UserMessage userMessage, AiMessage aiMessage) {
        AgentMessage agentAiMessage = new AgentMessage(agentName, agentId, persistable(aiMessage));
        // added together, so that the messages of concurrent invocations do not interleave in the context
        context.addAll(
                userMessage == null
                        ? List.of(agentAiMessage)
                        : List.of(new AgentMessage(agentName, agentId, persistable(userMessage)), agentAiMessage));
    }

    /**
     * The given message as this scope can keep it: one that is saved has to be read back.
     */
    private ChatMessage persistable(ChatMessage message) {
        return kind == Kind.PERSISTENT ? PersistableMessages.persistable(message) : message;
    }

    /**
     * Starts a root call, once the asynchronous agents of the previous call on this scope still running completed:
     * one root call at a time runs on a scope, since those agents would otherwise share with the new call the chat
     * memory of their agents, the context and the compensations of the scope and the execution recorded by an
     * {@code AgentMonitor}. The tool executions of the agents completed after the end of the previous call are then
     * dropped, as those of a completed root call are: a failure of this call does not compensate them. The failed
     * responses of those agents are dropped too, as the saved copy of a persistent scope never contains them: their
     * failure was reported, and an agent of this call must not fail for it, like a skipped agent returning the
     * current value of its output key would.
     */
    public void rootCallStarted() {
        rootCallsRunning.incrementAndGet();
        awaitRunningAsyncAgents("call the root agent on");
        saveEndNotSavedYet();
        forgetCompensations();
        dropFailedAsyncResponses();
        dropOvertakenAsyncInvocations();
        betweenRootCalls = false;
    }

    /**
     * Forgets the asynchronous invocations that were lost and whose output key holds a value, which is what somebody
     * else wrote since they were submitted: the result of an agent completing then is dropped, so they are not
     * invoked again, and their records must not stay, or the agents would be invoked again by whatever call follows
     * the removal of that value. The key of an agent that is running holds its own response instead.
     */
    private void dropOvertakenAsyncInvocations() {
        withReadLock(() -> pendingAsyncInvocations
                .values()
                .removeIf(invocation -> invocation.hasOutputKey()
                        && state.containsKey(invocation.outputKey())
                        && !isRunning(invocation)));
    }

    /**
     * @return whether an asynchronous agent running on this instance of the scope holds the given invocation, which
     *         is lost otherwise
     */
    private boolean isRunning(PendingAsyncInvocation invocation) {
        return runningAsyncAgents.values().stream().anyMatch(running -> running.invocation() == invocation);
    }

    /**
     * @param operation what has to wait for those agents, to say what one of them cannot do
     * @throws IllegalStateException if an asynchronous agent of this scope is asking for it, since it would wait for
     *         itself forever
     */
    private void awaitRunningAsyncAgents(String operation) {
        String asyncAgentName = AsyncResponse.agentRunningOnCurrentThread(this);
        if (asyncAgentName != null) {
            throw new IllegalStateException("Cannot " + operation + " the AgenticScope '" + memoryId
                    + "' from its asynchronous agent '" + asyncAgentName
                    + "', which is still running: it has to wait for that agent to complete");
        }
        if (!runningAsyncAgents.isEmpty()) {
            Map<CompletableFuture<Void>, RunningAsyncAgent> running = Map.copyOf(runningAsyncAgents);
            List<String> agentNames =
                    running.values().stream().map(RunningAsyncAgent::agentName).toList();
            LOG.debug(
                    "AgenticScope '{}' waits for the asynchronous agents {} of the previous call, still running",
                    memoryId,
                    agentNames);
            running.keySet().forEach(CompletableFuture::join);
        }
    }

    private void dropFailedAsyncResponses() {
        withReadLock(() ->
                state.values().removeIf(value -> value instanceof AsyncResponse<?> response && response.isFailed()));
    }

    /**
     * The asynchronous invocations that this scope has a record of and no response for: the ones that were still
     * running when the scope was saved, in a scope that was loaded from the store since then, or whose content was
     * replaced by the one of a saved copy. An instance that submitted an agent itself still holds its response or
     * its result, or dropped its failure, so nothing is lost for it, but the agents that were interrupted by
     * reading a response still to be completed, whose records {@link #asyncEnded} keeps for this. They are in the
     * order they were submitted, which is the one to invoke them again in, since one of them can read what another
     * one writes.
     */
    public List<PendingAsyncInvocation> lostAsyncInvocations() {
        return pendingAsyncInvocations.values().stream()
                .filter(invocation -> !isRunning(invocation))
                .filter(invocation -> !invocation.hasOutputKey() || !state.containsKey(invocation.outputKey()))
                .sorted(Comparator.comparingLong(PendingAsyncInvocation::order))
                .toList();
    }

    /**
     * @return the position of the next asynchronous invocation among the pending ones of this scope, see
     *         {@link PendingAsyncInvocation#order()}
     */
    public long nextAsyncInvocationOrder() {
        return pendingAsyncInvocations.values().stream()
                        .mapToLong(PendingAsyncInvocation::order)
                        .max()
                        .orElse(0)
                + 1;
    }

    /**
     * Forgets a pending asynchronous invocation that cannot be invoked again.
     */
    public void dropAsyncInvocation(PendingAsyncInvocation invocation) {
        withReadLock(() -> pendingAsyncInvocations.remove(invocation.key(), invocation));
    }

    /**
     * Waits for the asynchronous agents of a previous root call that the starting one invoked again because their
     * responses were lost, as {@link #rootCallStarted()} waits for the ones still running when
     * nothing was lost. One that fails is logged and its response dropped, as the failed response of an agent of a
     * previous call is, and the starting call goes on. The tool executions of those agents are dropped too, so that a
     * failure of the starting call does not compensate them.
     */
    public void awaitAsyncAgentsInvokedAgain() {
        // an agent without an output key leaves no response in the state to find its failure in
        List<RunningAsyncAgent> withoutOutputKey = runningAsyncAgents.values().stream()
                .filter(agent -> !agent.invocation().hasOutputKey())
                .toList();
        awaitRunningAsyncAgents("call the root agent on");
        withoutOutputKey.forEach(
                agent -> reportFailureOfAgentInvokedAgain(agent.response(), "'" + agent.agentName() + "'"));
        Map.copyOf(state).forEach((key, value) -> {
            if (value instanceof AsyncResponse<?> response) {
                reportFailureOfAgentInvokedAgain(response, "producing '" + key + "'");
            }
        });
        forgetCompensations();
        dropFailedAsyncResponses();
    }

    private void reportFailureOfAgentInvokedAgain(AsyncResponse<?> response, String agent) {
        if (response.reportFailureOnce()) {
            try {
                response.blockingGet();
            } catch (RuntimeException e) {
                LOG.warn(
                        "Asynchronous agent {}, invoked again for the previous call on AgenticScope '{}', failed",
                        agent,
                        memoryId,
                        e);
            }
        }
    }

    /**
     * Runs the given action while this scope cannot be saved, so that what the action changes is in the same saved
     * copies: all of it, or none. The action cannot save the scope either, so the caller saves it afterwards: an
     * asynchronous agent that the action tracks, and that completed already, has its result settled without the
     * save that would follow it, see {@link #asyncEnded(PendingAsyncInvocation, AsyncResponse)}.
     */
    public void withoutBeingSaved(Runnable action) {
        withReadLock(action);
    }

    /**
     * @return whether the current thread is running an action of {@link #withoutBeingSaved(Runnable)}. It holds the
     *         read lock of this scope then, and asking for the write lock that a save takes would make it wait for
     *         itself forever
     */
    private boolean cannotBeSavedByThisThread() {
        return lock.getReadHoldCount() > 0;
    }

    /**
     * Tells this scope that the call of the root agent started with {@link #rootCallStarted()}
     * is over, however it ended. A call that ends or suspends tells it with {@link #rootCallEnded} or
     * {@link #rootCallSuspended}; this is for the one that leaves in a way that neither of them sees, like a failure
     * before its first agent is invoked, or an error that is not an exception: no call is running on the scope
     * anymore, so it can be rolled back.
     */
    public void rootCallOver() {
        rootCallsRunning.decrementAndGet();
    }

    /**
     * Suspends the root call, which returns to its caller to be resumed by a later call on this scope, and notifies
     * the listener of the suspension. As after a completed call, the failure of an asynchronous agent completing
     * afterwards is reported, and a persistent scope is saved again with its result. The suspension of an asynchronous
     * agent is reported only when the scope then has a pending response that was not pending yet when the root call
     * notified its suspension: an agent leaves its pending response just before it completes, so the root call may
     * have suspended on it, and notified it, while the agent was still running. The pending responses are taken
     * before notifying, so that one left while the listener runs is notified again rather than never.
     */
    public void rootCallSuspended(AgentListener agentListener) {
        Set<String> notifiedResponseIds = pendingResponseIds();
        onAgenticSystemSuspended(agentListener, this);
        Map.copyOf(state).forEach((key, value) -> {
            if (value instanceof AsyncResponse<?> unread) {
                unread.onComplete(completed -> {
                    boolean leftNewPendingResponse = !notifiedResponseIds.containsAll(pendingResponseIds());
                    reportUnreadFailure(key, completed, leftNewPendingResponse ? agentListener : null, false);
                });
            }
        });
        betweenRootCalls = kind == Kind.PERSISTENT;
        if (kind == Kind.EPHEMERAL) {
            // nothing can resume the call of an agentic system without a memory id: the next one works on a scope
            // of its own, and this one would stay in the registry and in the store forever. The caller was given
            // it, with what it is waiting for
            registry.evict(memoryId, agentListener);
        }
    }

    /**
     * Ends the root call, which {@code failed} tells whether it ended with an exception. The responses of the
     * asynchronous agents that no agent of the root call read are left in place, and the root call does not wait
     * for them: their failure is logged on completion when the call succeeded, since no agent would observe it
     * otherwise, while a failed root call already surfaced the failure of the response it read, and a suspension of
     * the agentic system by one of them, which the call returned without noticing, is notified to the listener.
     */
    public void rootCallEnded(AgentListener agentListener, boolean failed) {
        // ensure that all pending streaming and deferred responses are completed before ending the root call, which
        // keeps running until then, so that the scope is not rolled back while the call waits for them
        List<String> stillRunning = new ArrayList<>();
        Map.copyOf(state).forEach((key, value) -> {
            if (value instanceof AsyncResponse<?> unread) {
                if (!unread.isDone()) {
                    stillRunning.add(key);
                }
                unread.onComplete(completed -> reportUnreadFailure(key, completed, agentListener, failed));
            } else if (value instanceof DelayedResponse<?> pending && !pending.suspendsTheSystem()) {
                settleState(key, pending.blockingGet());
            }
        });
        if (!stillRunning.isEmpty()) {
            LOG.debug(
                    "Root call on AgenticScope '{}' ended without waiting for the asynchronous agents producing {}, still running",
                    memoryId,
                    stillRunning);
        }

        if (kind == Kind.EPHEMERAL) {
            // Ephemeral agenticScope are for single-use and can be evicted immediately
            registry.evict(memoryId, agentListener);
        } else if (kind == Kind.PERSISTENT) {
            // saved now without the results still pending, and again when each of them arrives: the flag is set
            // before saving, so that a result arriving during the save is saved again by its agent
            betweenRootCalls = true;
            if (failed && compensatedSince != null) {
                // what the agents of this call did was undone: the ones it left running go on, and are not invoked
                // again by the next call if this instance is lost before they complete
                withReadLock(pendingAsyncInvocations::clear);
            }
            Event end = failed ? Event.CALL_FAILED : Event.CALL_ENDED;
            try {
                flush(end, null, null, null, null);
            } catch (RuntimeException e) {
                // only now, so that nobody takes an end that is being saved for one to save again
                endNotSaved = compensatedSince != null ? end : null;
                throw e;
            }
        }

        forgetCompensations();
    }

    /**
     * Saves the end of the last root call, when it compensated its tools and its store did not take the checkpoint
     * telling so: without it, the checkpoints of that call would be listed and gone back to, while what the tools of
     * their agents did was undone. Called before the history of this scope is read or used and before the next root
     * call, so it fails them for as long as the store does not take the checkpoint. An instance that is lost before
     * then, as in a crash, leaves no trace of the compensation.
     */
    private void saveEndNotSavedYet() {
        if (endNotSaved == null) {
            return;
        }
        lock.writeLock().lock();
        try {
            Event end = endNotSaved;
            if (end != null) {
                flush(end, null, null, null, null);
                endNotSaved = null;
                forgetCompensations();
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Reports once the failure of the response of an asynchronous agent that no agent of the root call read: a
     * suspension of the agentic system is notified to the listener, as the root call returned without noticing it
     * and its caller cannot get it anymore, while any other failure is logged, unless the root call failed, since
     * the failure it surfaced may be the one of the response it read.
     */
    private void reportUnreadFailure(
            String outputKey, AsyncResponse<?> response, AgentListener agentListener, boolean rootCallFailed) {
        if (!response.reportFailureOnce()) {
            return;
        }
        try {
            response.blockingGet();
        } catch (AgenticSystemSuspendedException e) {
            onAgenticSystemSuspended(agentListener, this);
        } catch (RuntimeException e) {
            if (!rootCallFailed) {
                LOG.warn(
                        "Asynchronous agent producing '{}' failed and the agentic system did not read its result",
                        outputKey,
                        e);
            }
        }
    }

    /**
     * Tracks the invocation of an asynchronous agent whose response was just written to this scope: its result takes
     * the place of the response when it completes, see {@link #asyncEnded(PendingAsyncInvocation, AsyncResponse)},
     * until then the next root call on this scope waits for it, and the invocation is recorded, so that it is saved
     * with the scope. Called after the write, so that the result of an agent completing before it is settled anyway.
     */
    public void asyncPending(PendingAsyncInvocation invocation, AsyncResponse<?> response) {
        // running before it is recorded, so that its record is never the one of an invocation that was lost
        CompletableFuture<Void> ended = new CompletableFuture<>();
        runningAsyncAgents.put(ended, new RunningAsyncAgent(invocation, response));
        withReadLock(() -> pendingAsyncInvocations.put(invocation.key(), invocation));
        response.onComplete(completed -> {
            try {
                asyncEnded(invocation, completed);
            } finally {
                runningAsyncAgents.remove(ended);
                ended.complete(null);
            }
        });
    }

    /**
     * Puts the result of an asynchronous agent that completed already in the place of its response. A planner notified
     * of the submission of the agent then finds what a synchronous one would have left, and no key when the result is
     * {@code null}. The response of an agent still running, or that failed, is left in place.
     */
    public void settleIfCompleted(String outputKey, AsyncResponse<?> response) {
        if (response.isDone() && !response.isFailed()) {
            settleReadValue(outputKey, response, response.blockingGet());
        }
    }

    /**
     * Completes an asynchronous agent, on the thread of its executor. Its result replaces the response under its
     * output key, if the key still holds that response, as reading it would have done, while a failure is left in
     * place, so that reading it still fails, until the next root call on this scope drops it. Its invocation is no
     * longer pending, in the same saved copies that hold its result. A persistent scope whose root call already
     * ended is then saved again, with the result.
     * <p>
     * An agent that was interrupted by reading a response that is still to be completed, like the answer that a
     * human has still to give to another agent, did not do its work: its invocation stays pending, so that the next
     * root call on this scope invokes it again, as it does for one whose response was lost, see
     * {@link #lostAsyncInvocations()}. An agent that suspends the agentic system itself, with a response of its own,
     * is not: it is invoked again by whoever invokes it.
     * <p>
     * An agent that completed before it was tracked is completed here by the thread that tracks it, see
     * {@link #asyncPending(PendingAsyncInvocation, AsyncResponse)}. When that thread does it while the scope cannot
     * be saved, as the loop of an agentic system does, the scope is not saved here: that thread saves it afterwards.
     */
    void asyncEnded(PendingAsyncInvocation invocation, AsyncResponse<?> response) {
        boolean interrupted = interruptedByARead(response);
        withReadLock(() -> {
            if (invocation.hasOutputKey()) {
                settleIfCompleted(invocation.outputKey(), response);
            }
            if (!interrupted) {
                // unless the agent was submitted again in the meantime, under the same key
                pendingAsyncInvocations.computeIfPresent(
                        invocation.key(), (key, pending) -> pending == invocation ? null : pending);
            }
            stepEnded(invocation.agentId());
        });
        if (!interrupted && betweenRootCalls && !cannotBeSavedByThisThread()) {
            try {
                flush(Event.ASYNC_COMPLETED, null, invocation.agentName(), invocation.agentId(), null);
            } catch (RuntimeException e) {
                LOG.error(
                        "Failed to save AgenticScope '{}' after the completion of its asynchronous agent", memoryId, e);
            }
        }
    }

    /**
     * @return whether the given asynchronous agent failed because it read from this scope a response that is still
     *         to be completed
     */
    private static boolean interruptedByARead(AsyncResponse<?> response) {
        if (!response.isFailed()) {
            return false;
        }
        try {
            response.blockingGet();
            return false;
        } catch (AgenticSystemSuspendedException e) {
            return e.thrownByRead();
        } catch (RuntimeException | Error e) {
            return false;
        }
    }

    /**
     * Called by the registry when it evicts this scope, before deleting it from the store, or when the store refused
     * to save it because another instance saved it first, so that an asynchronous agent completing afterwards, or
     * the end of the root call, does not save it again.
     */
    void markEvicted() {
        if (kind != Kind.PERSISTENT) {
            // never saved, but one that is still referenced must not be resumed
            evicted = kind == Kind.REGISTERED;
            return;
        }
        lock.writeLock().lock();
        try {
            evicted = true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Saves this scope through the given registry, unless it was evicted, as what happened to it: the event and the
     * agent that the event is about describe the checkpoint, when the store keeps checkpoints.
     *
     * @return the checkpoint that was saved, or {@code null} when the scope has no history or was evicted
     */
    private AgenticScopeCheckpoint flush(
            Event event, String name, String agentName, String agentId, AgenticScopeCheckpoint.Source source) {
        lock.writeLock().lock();
        try {
            return evicted ? null : registry.save(this, event, name, agentName, agentId, source);
        } finally {
            lock.writeLock().unlock();
        }
    }

    boolean isPersistent() {
        return kind == Kind.PERSISTENT;
    }

    /**
     * @return whether this scope was created for a memory id, so that the next call with that id works on it again,
     *         and not for a single stateless call, whose memory id is a random one
     */
    public boolean hasMemoryId() {
        return kind != Kind.EPHEMERAL;
    }

    /**
     * The id of the next checkpoint of this scope. Called while the scope is being saved, under its write lock.
     */
    long nextCheckpointId() {
        return ++lastCheckpointId;
    }

    @Override
    public List<AgenticScopeCheckpoint> checkpoints() {
        AgenticScopeRegistry registry = this.registry;
        saveEndNotSavedYet();
        // the store holds the history of the memory id, which is the one of another scope once this one was evicted
        return registry == null || evicted ? List.of() : registry.checkpoints(this);
    }

    @Override
    public List<AgenticScopeCheckpoint> history() {
        AgenticScopeRegistry registry = this.registry;
        saveEndNotSavedYet();
        return registry == null || evicted ? List.of() : registry.history(this);
    }

    @Override
    public AgenticScopeCheckpoint checkpoint(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("The name of a checkpoint cannot be null or blank");
        }
        requireHistory("save a checkpoint of");
        AgenticScopeCheckpoint checkpoint = flush(Event.NAMED, name, null, null, null);
        if (checkpoint == null) {
            throw new IllegalStateException(
                    "Cannot save a checkpoint of the AgenticScope '" + memoryId + "': it was evicted");
        }
        return checkpoint;
    }

    @Override
    public void rollback(long checkpointId) {
        requireHistory("roll back");
        if (rootCallsRunning.get() > 0) {
            throw new IllegalStateException("Cannot roll back the AgenticScope '" + memoryId
                    + "' while a call of the root agent is running on it");
        }
        registry.rollback(this, checkpointId);
    }

    @Override
    public AgenticScope fork(long checkpointId, Object newMemoryId) {
        requireHistory("fork");
        return registry.fork(this, checkpointId, newMemoryId);
    }

    @Override
    public <T> T resume(Class<T> resultType) {
        ensureNotNull(resultType, "resultType");
        if (evicted) {
            throw new IllegalStateException("Cannot resume the AgenticScope '" + memoryId + "': it was evicted");
        }
        if (!hasMemoryId()) {
            throw new IllegalStateException("Cannot resume the AgenticScope '" + memoryId + "': it has no memory id."
                    + " The scope of a call made without one lasts as long as that call, and its agentic system"
                    + " does not keep it.");
        }
        AgenticScopeRegistry registry = this.registry;
        if (registry == null || !registry.hasOwner()) {
            throw new IllegalStateException("Cannot resume the AgenticScope '" + memoryId + "': it belongs to no"
                    + " agentic system. Resume the scope that an agentic system returns from"
                    + " getAgenticScope(memoryId), or a fork of it.");
        }
        // counted as running from here, in one step: of the resumes that start at the same time only the first one
        // gets past this, and the others find the scope taken, as do the ones that come while its call runs
        if (!rootCallsRunning.compareAndSet(0, 1)) {
            throw new IllegalStateException("Cannot resume the AgenticScope '" + memoryId
                    + "' while a call of the root agent is running on it");
        }
        try {
            if (!registry.hasCallInProgress(this)) {
                throw new IllegalStateException("Cannot resume the AgenticScope '" + memoryId + "': no call of its"
                        + " root agent is in progress on it, so there is nothing to go on from. Its last call ended,"
                        + " or the scope was rolled back to where none had started. Call the root agent to start a"
                        + " new call.");
            }
            return registry.resume(this, resultType);
        } finally {
            rootCallsRunning.decrementAndGet();
        }
    }

    @Override
    public boolean hasCallInProgress() {
        AgenticScopeRegistry registry = this.registry;
        return !evicted && registry != null && registry.hasCallInProgress(this);
    }

    /**
     * @throws IllegalStateException if this scope has no history, saying what it takes to have one
     */
    private void requireHistory(String operation) {
        if (evicted) {
            throw new IllegalStateException("Cannot " + operation + " the AgenticScope '" + memoryId + "': it was evicted");
        }
        if (!hasHistory()) {
            throw new IllegalStateException("Cannot " + operation + " the AgenticScope '" + memoryId
                    + "': it has no history. A scope has checkpoints when it has a memory id and the store of its"
                    + " agentic system keeps them, which is an AgenticScopeCheckpointStore, like the"
                    + " InMemoryAgenticScopeStore.");
        }
        saveEndNotSavedYet();
    }

    /**
     * Replaces the content of this scope with the one of the given copy of it, loaded from one of its checkpoints,
     * and saves the scope as rolled back, while it cannot be saved by anything else. The checkpoint counter goes on.
     * The asynchronous agents of this instance were waited for, so the ones that were running at the checkpoint are
     * invoked again by the next root call, as on a scope loaded from the store.
     * <p>
     * When the save fails, also because the store refuses it to an instance that no longer has the latest copy, the
     * scope gets back the content it had, so nothing changed. The chat memories of the agents are not touched here:
     * they are written once the scope is saved.
     *
     * @return the checkpoint recording the rollback
     */
    AgenticScopeCheckpoint rolledBackTo(DefaultAgenticScope content, long checkpointId) {
        awaitRunningAsyncAgents("roll back");
        lock.writeLock().lock();
        try {
            if (evicted) {
                throw new IllegalStateException("Cannot roll back the AgenticScope '" + memoryId + "': it was evicted");
            }
            if (rootCallsRunning.get() > 0) {
                throw new IllegalStateException("Cannot roll back the AgenticScope '" + memoryId
                        + "' while a call of the root agent is running on it");
            }
            DefaultAgenticScope previous = new DefaultAgenticScope(memoryId, kind);
            previous.takeContentOf(this);
            takeContentOf(content);
            AgenticScopeCheckpoint checkpoint;
            boolean saved = false;
            try {
                checkpoint = registry.save(
                        this,
                        Event.ROLLED_BACK,
                        null,
                        null,
                        null,
                        AgenticScopeCheckpoint.Source.from(memoryId, checkpointId));
                saved = true;
            } finally {
                if (!saved) {
                    takeContentOf(previous);
                }
            }
            return checkpoint;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Makes what this scope holds and saves, which is its state with the keys that its planners computed, its agent
     * invocations, its context, the pending invocations of its asynchronous agents and the recorded chat memories, the
     * content of the given scope.
     */
    private void takeContentOf(DefaultAgenticScope other) {
        state.clear();
        state.putAll(other.state);
        agentInvocations.clear();
        agentInvocations.addAll(other.agentInvocations);
        context.clear();
        context.addAll(other.context);
        computedKeys.clear();
        computedKeys.putAll(other.computedKeys);
        computedValues.clear();
        computedValues.putAll(other.computedValues);
        pendingAsyncInvocations.clear();
        pendingAsyncInvocations.putAll(other.pendingAsyncInvocations);
        chatMemories.clear();
        chatMemories.putAll(other.chatMemories);
        chatMemoriesRecorded = other.chatMemoriesRecorded;
    }

    /**
     * A new scope with the content of the given one, loaded from a checkpoint, under another memory id: the memory
     * id that the state holds becomes the new one, also in the arguments recorded for the asynchronous agents that
     * were running, and the recorded chat memories are the ones that the agents keep under it. One recorded under an
     * id of its own is left out: its agent would not look for it under the new memory id, where it could replace the
     * one of another agent. It has no checkpoint yet, so its history starts from one.
     *
     * @param memoryIdKeys the keys under which a call of the root agent writes the memory id it is given
     */
    static DefaultAgenticScope forkOf(DefaultAgenticScope content, Object newMemoryId, Set<String> memoryIdKeys) {
        DefaultAgenticScope fork = new DefaultAgenticScope(newMemoryId, Kind.PERSISTENT);
        fork.takeContentOf(content);
        memoryIdKeys.forEach(key -> fork.state.computeIfPresent(key, (name, memoryId) -> newMemoryId));
        fork.pendingAsyncInvocations.replaceAll(
                (key, invocation) -> invocation.withMemoryId(memoryIdKeys, newMemoryId));
        fork.chatMemories.values().removeIf(recorded -> recorded.chatMemoryId() != null);
        return fork;
    }

    /**
     * Saves this scope, just created as a fork of the given checkpoint, as the first checkpoint of its history.
     */
    void savedAsForkOf(AgenticScopeCheckpoint.Source source) {
        flush(Event.FORKED, null, null, null, source);
    }

    /**
     * Forgets the chat memories recorded in this scope, a fork that is being taken back: an agent asked to restore
     * its chat memory for it then clears the one it was given.
     */
    void forgetRecordedChatMemories() {
        chatMemories.clear();
        chatMemoriesRecorded = true;
    }

    /**
     * @return whether this scope has a history: it is persistent, and its store keeps the copies of it as checkpoints
     */
    public boolean hasHistory() {
        AgenticScopeRegistry registry = this.registry;
        return kind == Kind.PERSISTENT && registry != null && registry.keepsCheckpoints();
    }

    /**
     * @return whether the chat memories of the agents are recorded in this scope, which they are when it has a
     *         history, unless its store does not want them
     */
    public boolean recordsChatMemories() {
        return hasHistory() && registry.recordsChatMemories();
    }

    /**
     * @return whether this scope has a record of the chat memory of every agent that had one, so that an agent
     *         without a record had none. A scope that was created when its store did not record them says nothing
     *         about the agents it has no record of
     */
    public boolean hasAllItsChatMemories() {
        return chatMemoriesRecorded;
    }

    /**
     * Records the messages that the chat memory of an agent holds now that an invocation of that agent completed,
     * so that they are saved with the next checkpoints of this scope, if it has a history. An agent completing after
     * the root call ended, like one streaming its answer, has the scope saved again, unless it is an asynchronous
     * agent, whose completion saves it anyway.
     *
     * @param chatMemoryId the id that the invocation used for its chat memory
     */
    public void recordChatMemory(String agentId, String agentName, Object chatMemoryId, List<ChatMessage> messages) {
        if (!recordsChatMemories()) {
            return;
        }
        List<ChatMessage> persistableMessages = new ArrayList<>(PersistableMessages.persistable(messages));
        withReadLock(() -> {
            synchronized (chatMemories) {
                long last = Stream.concat(
                                chatMemories.values().stream(),
                                chatMemoriesOfStepsInProgress.values().stream().flatMap(Optional::stream))
                        .mapToLong(RecordedChatMemory::order)
                        .max()
                        .orElse(0);
                RecordedChatMemory recorded = new RecordedChatMemory(
                        memoryId.equals(chatMemoryId) ? null : chatMemoryId, persistableMessages, last + 1);
                if (chatMemoriesOfStepsInProgress.replace(agentId, Optional.of(recorded)) == null) {
                    chatMemories.put(agentId, recorded);
                }
            }
        });
        boolean savedByItsCompletion = runningAsyncAgents.values().stream()
                .anyMatch(agent -> agentId.equals(agent.invocation().agentId()));
        if (betweenRootCalls && !savedByItsCompletion) {
            try {
                flush(Event.ASYNC_COMPLETED, null, agentName, agentId, null);
            } catch (RuntimeException e) {
                LOG.error("Failed to save AgenticScope '{}' after the completion of its agent '{}'", memoryId, agentName, e);
            }
        }
    }

    /**
     * Tells this scope that the agent with the given id is being invoked, and that its completion is saved as a step
     * of its own. Until {@link #stepEnded(String)} what the agent records of its chat memory is kept aside: a copy of
     * the scope saved in the meantime, for the step of an agent running beside it, is from before this agent
     * completed, so a call going on from that copy invokes the agent again, and its chat memory has to be the one
     * from before the invocation that is discarded.
     * <p>
     * Not for an agentic system, like a supervisor: what it records at each of its own steps, which is the
     * conversation of its planner, belongs to the copies saved for those steps.
     */
    public void stepStarted(String agentId) {
        if (recordsChatMemories()) {
            chatMemoriesOfStepsInProgress.put(agentId, Optional.empty());
        }
    }

    /**
     * Ends what {@link #stepStarted(String)} started, if anything: the chat memory that the agent recorded is the one
     * of this scope from now on. Called while the scope cannot be saved, together with what makes the agent a
     * completed one, so that the saved copies have both or none, and also when the agent failed.
     */
    public void stepEnded(String agentId) {
        if (chatMemoriesOfStepsInProgress.isEmpty()) {
            return;
        }
        withReadLock(() -> {
            synchronized (chatMemories) {
                Optional<RecordedChatMemory> recorded = chatMemoriesOfStepsInProgress.remove(agentId);
                if (recorded != null) {
                    recorded.ifPresent(chatMemory -> chatMemories.put(agentId, chatMemory));
                }
            }
        });
    }

    /**
     * @return the chat memory recorded for the agent with the given id, or {@code null} when there is none
     */
    public RecordedChatMemory recordedChatMemory(String agentId) {
        return chatMemories.get(agentId);
    }

    private void registerContextFromChatMemory(String agentName, String agentId, ChatMemory chatMemory) {
        List<ChatMessage> agentMessages = chatMemory.messages();
        if (Utils.isNullOrEmpty(agentMessages)) {
            return;
        }

        ChatMessage lastMessage = agentMessages.get(agentMessages.size() - 1);
        if (!(lastMessage instanceof AiMessage aiMessage)) {
            return;
        }

        for (int i = agentMessages.size() - 1; i >= 0; i--) {
            if (agentMessages.get(i) instanceof UserMessage userMessage) {
                // Only add to the agenticScope's context the last UserMessage and the last AiMessage response, all
                // other messages are local to the invoked agent internals
                addToContext(agentName, agentId, userMessage, aiMessage);
                return;
            }
        }
    }

    public List<AgentMessage> context() {
        return context;
    }

    @Override
    public String contextAsConversation(Object... agents) {
        Predicate<String> agentFilter = agents != null && agents.length > 0
                ? Arrays.stream(agents)
                        .filter(AgentInstance.class::isInstance)
                        .map(AgentInstance.class::cast)
                        .map(AgentInstance::name)
                        .toList()::contains
                : agent -> true;
        return contextAsConversation(agentFilter);
    }

    @Override
    public String contextAsConversation(String... agentNames) {
        Predicate<String> agentFilter =
                agentNames != null && agentNames.length > 0 ? List.of(agentNames)::contains : agent -> true;
        return contextAsConversation(agentFilter);
    }

    private String contextAsConversation(Predicate<String> agentFilter) {
        StringBuilder sb = new StringBuilder();
        for (AgentMessage agentMessage : context) {
            if (!agentFilter.test(agentMessage.agentName())) {
                continue;
            }
            ChatMessage message = agentMessage.message();
            if (message instanceof UserMessage userMessage) {
                sb.append("User: \"").append(text(userMessage)).append("\"\n");
            } else if (message instanceof AiMessage aiMessage) {
                sb.append(agentMessage.agentName())
                        .append(" agent: \"")
                        .append(aiMessage.text())
                        .append("\"\n");
            }
        }

        String contextAsConversation = sb.toString();
        LOG.trace("AgenticScope context as conversation: '{}'", contextAsConversation);
        return contextAsConversation;
    }

    /**
     * The same text of the given user message that a {@link UserMessageTransformer} transforms, or, for a message
     * without any text, like a message made only of an image, the types of its contents, like {@code [image]}, so
     * that the conversation still tells that the user sent something.
     */
    private static String text(UserMessage userMessage) {
        String text = UserMessageTransformer.text(userMessage);
        if (!text.isEmpty() || userMessage.contents().isEmpty()) {
            return text;
        }
        return userMessage.contents().stream()
                .map(content -> "[" + content.type().name().toLowerCase(Locale.ROOT) + "]")
                .collect(Collectors.joining(" "));
    }

    @Override
    public List<AgentInvocation> agentInvocations() {
        return Collections.unmodifiableList(agentInvocations);
    }

    @Override
    public List<AgentInvocation> agentInvocations(String agentName) {
        return agentInvocations.stream()
                .filter(inv -> inv.agentName().equals(agentName))
                .toList();
    }

    @Override
    public List<AgentInvocation> agentInvocations(Class<?> agentType) {
        return agentInvocations.stream()
                .filter(inv -> inv.agentType().equals(agentType))
                .toList();
    }

    @Override
    public String toString() {
        StringBuilder sb =
                new StringBuilder("AgenticScope{memoryId='").append(memoryId).append("', state={");
        boolean first = true;
        for (Map.Entry<String, Object> e : state.entrySet()) {
            if (!first) sb.append(", ");
            first = false;
            sb.append(e.getKey()).append('=');
            // Guard against circular references (e.g. ResultWithAgenticScope holding this scope)
            if (e.getValue() instanceof ResultWithAgenticScope<?>) {
                sb.append("<ResultWithAgenticScope>");
            } else {
                sb.append(e.getValue());
            }
        }
        sb.append("}}");
        return sb.toString();
    }

    private void withReadLock(Runnable action) {
        if (kind == Kind.PERSISTENT) {
            lock.readLock().lock();
            try {
                action.run();
            } finally {
                lock.readLock().unlock();
            }
        } else {
            action.run();
        }
    }

    /**
     * Asks the error handler of the root agent of the agentic system working on this scope what to do about the
     * failure of an agent, which is rethrown when there is none.
     */
    public ErrorRecoveryResult handleError(String agentName, AgentInvocationException exception) {
        AgenticScopeRegistry registry = this.registry;
        return registry == null
                ? ErrorRecoveryResult.throwException()
                : registry.handleError(new ErrorContext(agentName, this, exception));
    }

    /**
     * @param lastCheckpointId the id of the last checkpoint of the scope when the tool was executed, which does not
     *        hold the result of the agent that called the tool, or 0 when the scope had none
     */
    private record CompensableExecution(
            ToolExecution toolExecution, Consumer<ToolExecution> compensatingAction, long lastCheckpointId) {

        public void compensate() {
            try {
                compensatingAction.accept(toolExecution());
            } catch (Exception e) {
                LOG.warn(
                        "Cross-agent compensating action failed for tool '{}': {}",
                        toolExecution().request().name(),
                        e.getMessage(),
                        e);
            }
        }
    }

    public void registerCompensableExecution(ToolExecution toolExecution, Consumer<ToolExecution> compensatingAction) {
        compensableExecutions.add(new CompensableExecution(toolExecution, compensatingAction, lastCheckpointId));
    }

    public void compensateAll() {
        List<CompensableExecution> snapshot;
        synchronized (compensableExecutions) {
            snapshot = new ArrayList<>(compensableExecutions);
            compensableExecutions.clear();
            if (compensatedSince == null && !snapshot.isEmpty()) {
                // the tools compensated later during the same root call are executed later
                compensatedSince = snapshot.get(0).lastCheckpointId();
            }
        }

        for (int i = snapshot.size() - 1; i >= 0; i--) {
            snapshot.get(i).compensate();
        }
    }

    Long compensatedSince() {
        return compensatedSince;
    }

    /**
     * @return what {@link #compensatedSince()} is while the root call that compensated is running on this scope,
     *         {@code null} otherwise: the checkpoints of that call saved after that one cannot be gone back to, which
     *         only this instance tells until the call ends and its checkpoint is saved
     */
    Long compensatedSinceByRunningCall() {
        return rootCallsRunning.get() > 0 ? compensatedSince : null;
    }

    private void forgetCompensations() {
        compensableExecutions.clear();
        compensatedSince = null;
    }

    /**
     * Makes the values that a loaded scope holds under the keys recorded as computed the computed ones, as nothing
     * else can have written them since it was saved.
     */
    private void takeComputedValuesFromState() {
        computedKeys.values().forEach(keys -> keys.forEach(key -> computedValues.computeIfAbsent(key, state::get)));
    }

    /**
     * Binds this scope to the registry it is registered in, which is the one of the root agent of its agentic
     * system. What an earlier instance recorded of the chat memories is dropped when they are not recorded anymore. The
     * values of a loaded scope whose keys were recorded as computed are the computed ones.
     */
    void attach(AgenticScopeRegistry registry) {
        this.registry = registry;
        takeComputedValuesFromState();
        if (!recordsChatMemories()) {
            chatMemories.clear();
            chatMemoriesRecorded = false;
        }
    }

    /**
     * Binds this scope, which was just created, to its registry.
     */
    void attachNew(AgenticScopeRegistry registry) {
        this.registry = registry;
        this.chatMemoriesRecorded = recordsChatMemories();
    }

    /**
     * Saves the current state of this scope to the store of its agentic system. This is a no-op for a scope that
     * is not persistent. For a persistent one, it acquires the write lock and flushes the current state to the
     * store. It is called by the root agent when a call starts, and after each step by the execution loop of every
     * agentic system working on this scope: the root one, and the ones nested in it.
     *
     * @param event what the scope is saved for, which describes the checkpoint when the store keeps checkpoints
     * @param agentName the name of the agent that the event is about
     * @param agentId the id of that agent
     */
    public void save(Event event, String agentName, String agentId) {
        if (kind == Kind.PERSISTENT && registry != null) {
            flush(event, null, agentName, agentId, null);
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public boolean completePendingResponse(String responseId, Object value) {
        // the keys holding a response with that id which is still to be completed
        Map<String, DeferredResponse<?>> pending = new TreeMap<>();
        state.forEach((key, held) -> {
            if (held instanceof DeferredResponse<?> deferred
                    && deferred.responseId().equals(responseId)
                    && !deferred.isDone()) {
                pending.put(key, deferred);
            }
        });
        if (pending.isEmpty()) {
            return false;
        }
        DeferredResponse<Object> response =
                (DeferredResponse<Object>) pending.values().iterator().next();
        if (pending.values().stream().anyMatch(other -> other != response)) {
            // the value would go to whichever of them is found first, and the next one to another
            throw new IllegalStateException("Cannot complete the pending response '" + responseId
                    + "' of the AgenticScope '" + memoryId + "': " + pending.size() + " responses with that id are"
                    + " still to be completed, under the keys " + pending.keySet() + ", and the id does not tell"
                    + " which of them the value is for. Give each response its own id, or write each value under"
                    + " its key with writeState(key, value).");
        }
        if (!response.complete(value)) {
            return false;
        }
        answeredResponses.incrementAndGet();
        pending.keySet().forEach(key -> settleState(key, value));
        if (kind == Kind.PERSISTENT && !cannotBeSavedByThisThread()) {
            // an answer is saved when it is given, as the result of an asynchronous agent completing between two
            // calls is: the call that resumes the system can be made much later, by an application that was
            // restarted in the meantime, or return at once without saving anything, when another answer is still
            // awaited
            save(Event.RESPONSE_COMPLETED, null, null);
        }
        return true;
    }

    @Override
    public Set<String> pendingResponseIds() {
        return state.values().stream()
                .filter(DeferredResponse.class::isInstance)
                .map(DeferredResponse.class::cast)
                .filter(p -> !p.isDone())
                .map(DeferredResponse::responseId)
                .collect(Collectors.toSet());
    }

    @Override
    public void writeExecutionContext(final String key, final Object context) {
        if (key == null) throw new IllegalArgumentException("key cannot be null");
        if (context == null) throw new IllegalArgumentException("context cannot be null");
        this.executionContexts.put(key, context);
    }

    @Override
    public Object executionContext(final String key) {
        return this.executionContexts.get(key);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T executionContextAs(final String key, final Class<T> type) {
        return (T) this.executionContexts.get(key);
    }
}
