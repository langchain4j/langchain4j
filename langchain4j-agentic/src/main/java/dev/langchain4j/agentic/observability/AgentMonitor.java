package dev.langchain4j.agentic.observability;

import dev.langchain4j.Internal;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Monitors agent executions and provides observability for the LangChain4j Agentic system.
 * Generates a self-contained HTML report visualizing the static topology of an agentic system
 * and the dynamic execution traces.
 *
 * <p>The report includes:
 * <ul>
 *   <li>A visual tree chart of the agent hierarchy showing topology types, names, and properties</li>
 *   <li>A waterfall timeline of execution traces grouped by memory/session ID</li>
 * </ul>
 *
 * <p>An execution suspended by a human-in-the-loop step stays among the ongoing ones, with the invocations of the
 * root agent and of the workflows containing that step in progress and marked as suspended: when the agentic
 * system is resumed by invoking the root agent again, those agents continue their recorded invocations instead of
 * starting new ones. A suspended execution is dropped when its scope is evicted, since nothing can resume it
 * anymore. A monitor created after the suspension, for instance after a restart, has no record of the suspended
 * execution and records the resumed invocation as a new execution.
 */
public class AgentMonitor implements AgentListener {

    private static final int DEFAULT_MAX_RETAINED_SESSIONS = 100;

    private volatile int maxRetainedSessions = DEFAULT_MAX_RETAINED_SESSIONS;
    private AgentInstance rootAgent;

    private final Map<Object, List<MonitoredExecution>> successfulExecutions;
    private final Map<Object, List<MonitoredExecution>> failedExecutions;
    private final Map<Object, MonitoredExecution> ongoingExecutions = new ConcurrentHashMap<>();

    public AgentMonitor() {
        this.successfulExecutions = createBoundedMap();
        this.failedExecutions = createBoundedMap();
    }

    /**
     * Sets the maximum number of sessions (distinct memory IDs, per outcome: successful or failed)
     * retained by this monitor. When the limit is exceeded, the oldest sessions are evicted
     * automatically. If the new limit is lower than the current number of retained sessions,
     * excess entries are evicted immediately.
     *
     * <p>Defaults to 100.
     *
     * @param maxRetainedSessions the maximum number of retained sessions per outcome, must be &ge; 0
     * @throws IllegalArgumentException if {@code maxRetainedSessions} is negative
     */
    public void setMaxRetainedSessions(int maxRetainedSessions) {
        if (maxRetainedSessions < 0) {
            throw new IllegalArgumentException("maxRetainedSessions must be >= 0");
        }
        this.maxRetainedSessions = maxRetainedSessions;
        trimToSize(successfulExecutions, maxRetainedSessions);
        trimToSize(failedExecutions, maxRetainedSessions);
    }

    /**
     * Removes all retained successful and failed executions.
     * Ongoing executions are not affected.
     */
    public void clear() {
        synchronized (successfulExecutions) {
            successfulExecutions.clear();
        }
        synchronized (failedExecutions) {
            failedExecutions.clear();
        }
    }

    private static void trimToSize(Map<Object, ?> map, int maxSize) {
        synchronized (map) {
            var it = map.entrySet().iterator();
            while (map.size() > maxSize && it.hasNext()) {
                it.next();
                it.remove();
            }
        }
    }

    private Map<Object, List<MonitoredExecution>> createBoundedMap() {
        return new LinkedHashMap<>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Object, List<MonitoredExecution>> eldest) {
                return size() > maxRetainedSessions;
            }
        };
    }

    @Internal
    public void setRootAgent(AgentInstance rootAgent) {
        this.rootAgent = rootAgent;
    }

    AgentInstance rootAgent() {
        return rootAgent;
    }

    @Override
    public void beforeAgentInvocation(AgentRequest agentRequest) {
        Object memoryId = agentRequest.agenticScope().memoryId();
        MonitoredExecution candidate = new MonitoredExecution(agentRequest);
        MonitoredExecution existing = ongoingExecutions.putIfAbsent(memoryId, candidate);
        if (existing != null) {
            existing.beforeAgentInvocation(agentRequest);
        }
    }

    /**
     * Notified by the agentic system when an asynchronous agent is submitted to its executor, on the submitting
     * thread, before the {@link #beforeAgentInvocation} of the agent is notified on the thread of the executor: the
     * invocation is nested under its parent, still ongoing at that point, also when the executor starts the agent
     * after the parent completed. An agent submitted while no execution is in progress is an execution of its own.
     */
    @Internal
    public void asyncAgentSubmitted(AgentRequest agentRequest) {
        Object memoryId = agentRequest.agenticScope().memoryId();
        MonitoredExecution execution = ongoingExecutions.get(memoryId);
        if (execution == null) {
            // null unless another thread started one in the meantime
            execution = ongoingExecutions.putIfAbsent(memoryId, MonitoredExecution.ofAsyncAgent(agentRequest));
        }
        if (execution != null) {
            execution.asyncAgentSubmitted(agentRequest);
        }
    }

    @Override
    public void afterAgentInvocation(AgentResponse agentResponse) {
        Object memoryId = agentResponse.agenticScope().memoryId();
        MonitoredExecution execution = ongoingExecutions.get(memoryId);
        if (execution != null) {
            execution.afterAgentInvocation(agentResponse);
            finalizeExecution(memoryId, execution);
        }
    }

    @Override
    public void onAgentInvocationError(AgentInvocationError agentInvocationError) {
        Object memoryId = agentInvocationError.agenticScope().memoryId();
        MonitoredExecution execution = ongoingExecutions.get(memoryId);
        if (execution != null) {
            execution.onAgentInvocationError(agentInvocationError);
            finalizeExecution(memoryId, execution);
        }
    }

    /**
     * Notified by the agentic system when an asynchronous agent submitted with {@link #asyncAgentSubmitted}
     * completes, after its error handler ran if it failed: the execution stays ongoing until then, since the failure
     * of the agent is reported to {@link #onAgentInvocationError} before the handler decides whether to recover it.
     * {@code failed} tells whether a failure was not recovered, which records the execution as failed, whether the
     * root call already ended or not.
     */
    @Internal
    public void asyncAgentCompleted(AgenticScope agenticScope, String agentId, boolean failed) {
        Object memoryId = agenticScope.memoryId();
        MonitoredExecution execution = ongoingExecutions.get(memoryId);
        if (execution != null) {
            execution.asyncAgentCompleted(agentId, failed);
            if (execution.suspendedByItsAsyncAgent()) {
                // nothing can resume it, so the next root call on that memory id is a new execution
                ongoingExecutions.remove(memoryId, execution);
                return;
            }
            finalizeExecution(memoryId, execution);
        }
    }

    @Override
    public void onAgenticSystemSuspended(AgenticScope agenticScope) {
        Object memoryId = agenticScope.memoryId();
        MonitoredExecution execution = ongoingExecutions.get(memoryId);
        if (execution != null) {
            execution.agenticSystemSuspended();
            finalizeExecution(memoryId, execution);
        }
    }

    /**
     * Drops the execution of the evicted scope if it is suspended: nothing can resume it anymore, so the next root
     * call on that memory id, on a new scope, is a new execution. An execution still running is left alone, its root
     * call ends it.
     */
    @Override
    public void beforeAgenticScopeDestroyed(AgenticScope agenticScope) {
        dropSuspendedExecution(agenticScope);
    }

    /**
     * Drops the execution of the rolled back scope if it is suspended: the scope is not at the point where that
     * execution was suspended anymore, so the next root call on that memory id is a new execution.
     */
    @Override
    public void afterAgenticScopeRolledBack(AgenticScope agenticScope, AgenticScopeCheckpoint checkpoint) {
        dropSuspendedExecution(agenticScope);
    }

    private void dropSuspendedExecution(AgenticScope agenticScope) {
        Object memoryId = agenticScope.memoryId();
        MonitoredExecution execution = ongoingExecutions.get(memoryId);
        if (execution != null && execution.suspended()) {
            ongoingExecutions.remove(memoryId, execution);
        }
    }

    @Override
    public void onAgentSkipped(AgentSkipped agentSkipped) {
        MonitoredExecution execution =
                ongoingExecutions.get(agentSkipped.agenticScope().memoryId());
        if (execution != null) {
            execution.onAgentSkipped(agentSkipped);
        }
    }

    private void finalizeExecution(Object memoryId, MonitoredExecution execution) {
        execution.endSuspendedInvocationsIfRootEnded();
        if (!execution.ongoingInvocations().isEmpty()
                || execution.hasRunningAsyncAgents()
                || (!execution.done() && !execution.hasError())) {
            return;
        }
        if (!ongoingExecutions.remove(memoryId, execution)) {
            return;
        }
        // the root call does not wait for an asynchronous agent whose result nobody reads, so such an agent can fail
        // for good after the root call completed: the execution is then recorded as failed anyway
        if (execution.done() && !execution.hasUnrecoveredAsyncFailure()) {
            synchronized (successfulExecutions) {
                successfulExecutions
                        .computeIfAbsent(memoryId, k -> new ArrayList<>())
                        .add(execution);
            }
        } else {
            synchronized (failedExecutions) {
                failedExecutions
                        .computeIfAbsent(memoryId, k -> new ArrayList<>())
                        .add(execution);
            }
        }
    }

    @Override
    public void afterAgentToolExecution(AfterAgentToolExecution afterAgentToolExecution) {
        Object memoryId = afterAgentToolExecution.agenticScope().memoryId();
        MonitoredExecution execution = ongoingExecutions.get(memoryId);
        if (execution != null) {
            execution.afterToolExecution(afterAgentToolExecution);
        }
    }

    @Override
    public void onPlannerModelResponse(PlannerModelResponse plannerModelResponse) {
        Object memoryId = plannerModelResponse.agenticScope().memoryId();
        MonitoredExecution execution = ongoingExecutions.get(memoryId);
        if (execution != null) {
            execution.onPlannerModelResponse(plannerModelResponse);
        }
    }

    @Override
    public boolean inheritedBySubagents() {
        return true;
    }

    public Map<Object, MonitoredExecution> ongoingExecutions() {
        return ongoingExecutions;
    }

    public MonitoredExecution ongoingExecutionFor(AgenticScope agenticScope) {
        return ongoingExecutionFor(agenticScope.memoryId());
    }

    public MonitoredExecution ongoingExecutionFor(Object memoryId) {
        return ongoingExecutions.get(memoryId);
    }

    public List<MonitoredExecution> successfulExecutions() {
        synchronized (successfulExecutions) {
            return successfulExecutions.values().stream().flatMap(List::stream).toList();
        }
    }

    public List<MonitoredExecution> successfulExecutionsFor(AgenticScope agenticScope) {
        return successfulExecutionsFor(agenticScope.memoryId());
    }

    public List<MonitoredExecution> successfulExecutionsFor(Object memoryId) {
        synchronized (successfulExecutions) {
            return List.copyOf(successfulExecutions.getOrDefault(memoryId, List.of()));
        }
    }

    public List<MonitoredExecution> failedExecutions() {
        synchronized (failedExecutions) {
            return failedExecutions.values().stream().flatMap(List::stream).toList();
        }
    }

    public List<MonitoredExecution> failedExecutionsFor(AgenticScope agenticScope) {
        return failedExecutionsFor(agenticScope.memoryId());
    }

    public List<MonitoredExecution> failedExecutionsFor(Object memoryId) {
        synchronized (failedExecutions) {
            return List.copyOf(failedExecutions.getOrDefault(memoryId, List.of()));
        }
    }

    /**
     * Returns the set of all memory IDs that have been tracked by this monitor,
     * including successful, failed, and ongoing executions.
     */
    public Set<Object> allMemoryIds() {
        Set<Object> ids = new LinkedHashSet<>();
        synchronized (successfulExecutions) {
            ids.addAll(successfulExecutions.keySet());
        }
        synchronized (failedExecutions) {
            ids.addAll(failedExecutions.keySet());
        }
        ids.addAll(ongoingExecutions.keySet());
        return Collections.unmodifiableSet(ids);
    }

    /**
     * Returns all executions (successful, failed, and ongoing) for a given memory ID.
     */
    public List<MonitoredExecution> allExecutionsFor(AgenticScope agenticScope) {
        return allExecutionsFor(agenticScope.memoryId());
    }

    /**
     * Returns all executions (successful, failed, and ongoing) for a given memory ID.
     */
    public List<MonitoredExecution> allExecutionsFor(Object memoryId) {
        List<MonitoredExecution> all = new ArrayList<>(successfulExecutionsFor(memoryId));
        all.addAll(failedExecutionsFor(memoryId));
        MonitoredExecution ongoing = ongoingExecutionFor(memoryId);
        if (ongoing != null) {
            all.add(ongoing);
        }
        return all;
    }
}
