package dev.langchain4j.agentic.observability;

import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.scope.AgenticScope;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Represents a monitored execution of an agentic system, tracking the top-level agent invocation
 * and any other nested invocations, along with all the invocation currently in progress and
 * any errors that occur during execution.
 * <p>
 * The execution stays ongoing while the agentic system is suspended, for instance waiting for a human: the
 * invocations in progress at that moment, the root agent and the workflows containing the suspended step, are
 * marked as {@link AgentInvocation#suspended() suspended} and continue when their agents are invoked again to
 * resume the system, so their duration spans the suspension.
 */
public class MonitoredExecution {

    private static final Logger LOG = LoggerFactory.getLogger(MonitoredExecution.class);

    private final AgentInvocation topLevelInvocations;

    /** The invocations in progress, by invocation id. */
    private final Map<String, AgentInvocation> ongoingInvocations = new ConcurrentHashMap<>();
    /**
     * Every invocation recorded by this execution, by invocation id, so that a parent already ended is found. Only
     * needed to pair and nest the events, so cleared once the execution is finalized.
     */
    private final Map<String, AgentInvocation> invocationsById = new ConcurrentHashMap<>();

    private final Set<String> submittedInvocationIds = ConcurrentHashMap.newKeySet();
    private final Map<Object, Integer> runningAsyncAgents = new ConcurrentHashMap<>();

    /** Serializes the resumes, so that only one of them continues a given suspended invocation. */
    private final Object resumeLock = new Object();

    private final AtomicReference<AgentInvocationError> agentInvocationError = new AtomicReference<>();
    private volatile boolean unrecoveredAsyncFailure;

    MonitoredExecution(AgentRequest firstAgentRequest) {
        this.topLevelInvocations = new AgentInvocation(firstAgentRequest);
        ongoingInvocations.put(firstAgentRequest.invocationId(), this.topLevelInvocations);
        invocationsById.put(firstAgentRequest.invocationId(), this.topLevelInvocations);
    }

    /**
     * Records the submission of an asynchronous agent, before its executor starts it: the invocation is nested under
     * its parent and keeps this execution ongoing until the agent completes, also when the
     * {@link #beforeAgentInvocation} of the agent, which carries the same invocation id, comes after its parent, or
     * the root call, completed.
     */
    void asyncAgentSubmitted(AgentRequest agentRequest) {
        beforeAgentInvocation(agentRequest);
        submittedInvocationIds.add(agentRequest.invocationId());
        runningAsyncAgents.merge(agentRequest.agentId(), 1, Integer::sum);
    }

    /**
     * Records the completion of an asynchronous agent recorded by {@link #asyncAgentSubmitted}, after its error
     * handler ran if it failed: {@code failed} tells whether a failure was not recovered, which records the execution
     * as failed, whether that agent failed before or after the root call ended.
     */
    void asyncAgentCompleted(String agentId, boolean failed) {
        runningAsyncAgents.computeIfPresent(agentId, (id, running) -> running == 1 ? null : running - 1);
        if (failed) {
            unrecoveredAsyncFailure = true;
        }
    }

    boolean hasRunningAsyncAgents() {
        return !runningAsyncAgents.isEmpty();
    }

    /**
     * Records the suspension of the agentic system: the invocations in progress stay ongoing, marked as suspended,
     * and continue when their agents are invoked again to resume the system. The asynchronous agents still running
     * are not waiting, so their invocations are left alone. Notified once per level of the agents containing the
     * suspended step, and marking an invocation already suspended is a no-op.
     */
    void agenticSystemSuspended() {
        ongoingInvocations.values().forEach(invocation -> {
            if (!runningAsyncAgents.containsKey(invocation.agent().agentId())) {
                invocation.markSuspended();
            }
        });
    }

    /**
     * Ends the invocations still suspended once the root agent ended: nothing will continue them, because the resumed
     * run did not invoke their agents again, like a branch of a router whose condition changed, or because they
     * suspended after the root call returned, like an asynchronous agent whose result nobody read.
     */
    void endSuspendedInvocationsIfRootEnded() {
        if (ongoingInvocations.containsValue(topLevelInvocations)) {
            return;
        }
        ongoingInvocations.values().removeIf(invocation -> {
            if (!invocation.suspended()) {
                return false;
            }
            invocation.markResumed();
            return true;
        });
    }

    void beforeAgentInvocation(AgentRequest agentRequest) {
        if (submittedInvocationIds.remove(agentRequest.invocationId())) {
            // the invocation was recorded at the submission of this asynchronous agent
            return;
        }
        if (resumeSuspendedInvocation(agentRequest)) {
            return;
        }
        AgentInvocation newInvocation = new AgentInvocation(agentRequest);
        addNestedInvocation(parentInvocationOf(agentRequest), newInvocation);
        invocationsById.put(agentRequest.invocationId(), newInvocation);
        ongoingInvocations.put(agentRequest.invocationId(), newInvocation);
    }

    /**
     * A resume after a suspension invokes the agent again with a new invocation id: its suspended invocation
     * continues, known from now on by the new id, so that the resumed subagents are nested under it. The match and
     * the re-keying are atomic, so that of two concurrent resumes of the same agent only one continues its suspended
     * invocation, the other one being a new invocation.
     *
     * @return {@code true} if the request continued a suspended invocation
     */
    private boolean resumeSuspendedInvocation(AgentRequest agentRequest) {
        synchronized (resumeLock) {
            Map.Entry<String, AgentInvocation> suspended = ongoingEntryOf(agentRequest.agentId(), true);
            if (suspended == null) {
                return false;
            }
            AgentInvocation suspendedInvocation = suspended.getValue();
            suspendedInvocation.markResumed();
            // the new id is put before the old one is removed, so that the invocation never looks ended to a thread
            // finalizing the execution meanwhile, like an asynchronous agent completing during the resume
            invocationsById.put(agentRequest.invocationId(), suspendedInvocation);
            ongoingInvocations.put(agentRequest.invocationId(), suspendedInvocation);
            ongoingInvocations.remove(suspended.getKey(), suspendedInvocation);
            return true;
        }
    }

    private AgentInvocation parentInvocationOf(AgentRequest agentRequest) {
        String parentInvocationId = agentRequest.parentInvocationId();
        if (parentInvocationId != null) {
            AgentInvocation parentInvocation = invocationsById.get(parentInvocationId);
            if (parentInvocation == null) {
                // the parent is not recorded by this execution, like the agent whose tool invoked this root agent:
                // nothing tells where it belongs, so it is nested under the top-level invocation
                LOG.debug(
                        "Unknown parent invocation {} of agent {} (invocation {}): nested under the top-level invocation",
                        parentInvocationId,
                        agentRequest.agentId(),
                        agentRequest.invocationId());
                return topLevelInvocations;
            }
            return parentInvocation;
        }
        // a request without parent id, like one created with the constructor without invocation context, is nested
        // under the ongoing invocation of its parent agent
        AgentInstance parentAgent = agentRequest.agent().parent();
        if (parentAgent == null) {
            LOG.debug(
                    "Agent {} (invocation {}) has neither a parent invocation nor a parent agent: nested under the"
                            + " top-level invocation",
                    agentRequest.agentId(),
                    agentRequest.invocationId());
            return topLevelInvocations;
        }
        LOG.debug(
                "Request of agent {} (invocation {}) without parent invocation id: nested under the ongoing invocation"
                        + " of its parent agent {}",
                agentRequest.agentId(),
                agentRequest.invocationId(),
                parentAgent.agentId());
        AgentInvocation parentInvocation = ongoingInvocationOf(parentAgent.agentId());
        if (parentInvocation == null) {
            throw new IllegalStateException("No parent invocation found for agent ID: " + agentRequest.agentId()
                    + ", parent invocation ID: null");
        }
        return parentInvocation;
    }

    void onAgentSkipped(AgentSkipped agentSkipped) {
        // a skipped agent is already finished, so it is never an ongoing invocation. A skip carries no invocation
        // ids, so its parent is the ongoing invocation of the parent agent
        String parentId = agentSkipped.agent().parent().agentId();
        AgentInvocation parentInvocation = ongoingInvocationOf(parentId);
        if (parentInvocation == null) {
            throw new IllegalStateException("No ongoing parent invocation found for agent ID: " + parentId);
        }
        addNestedInvocation(parentInvocation, AgentInvocation.skipped(agentSkipped));
    }

    private static void addNestedInvocation(AgentInvocation parentInvocation, AgentInvocation newInvocation) {
        if (parentInvocation.agent().topology() != AgenticSystemTopology.LOOP) {
            parentInvocation.addNestedInvocation(newInvocation);
            return;
        }
        // the count and the add happen under the lock of the list, so that concurrent invocations of the same agent
        // get distinct indexes. Skipped invocations are counted too, so that an agent skipped in an iteration keeps
        // the indexes right
        String agentId = newInvocation.agent().agentId();
        List<AgentInvocation> nestedInvocations = parentInvocation.nestedInvocations();
        synchronized (nestedInvocations) {
            int count = 0;
            for (AgentInvocation existing : nestedInvocations) {
                if (agentId.equals(existing.agent().agentId())) {
                    count++;
                }
            }
            newInvocation.setIterationIndex(count);
            parentInvocation.addNestedInvocation(newInvocation);
        }
    }

    void afterAgentInvocation(AgentResponse agentResponse) {
        AgentInvocation finishedInvocation = removeOngoing(
                agentResponse.invocationId(), agentResponse.parentInvocationId(), agentResponse.agentId());
        if (finishedInvocation == null) {
            throw new IllegalStateException("No ongoing invocation found for agent ID: " + agentResponse.agentId()
                    + ", invocation ID: " + agentResponse.invocationId());
        }
        finishedInvocation.finished(agentResponse);
    }

    /**
     * Removes the ongoing invocation with the given id. An event without a parent id whose id is unknown, like one
     * created with a constructor without invocation context, is paired with the ongoing invocation of its agent. An
     * event with a parent id whose id is unknown, like the failure of an activation condition, has no ongoing
     * invocation.
     */
    private AgentInvocation removeOngoing(String invocationId, String parentInvocationId, String agentId) {
        AgentInvocation invocation = ongoingInvocations.remove(invocationId);
        if (invocation != null || parentInvocationId != null) {
            return invocation;
        }
        LOG.debug(
                "Event of agent {} with unknown invocation id {} and no parent invocation id: paired with the ongoing"
                        + " invocation of the agent",
                agentId,
                invocationId);
        Map.Entry<String, AgentInvocation> entry = ongoingEntryOf(agentId, false);
        return entry != null && ongoingInvocations.remove(entry.getKey(), entry.getValue()) ? entry.getValue() : null;
    }

    /**
     * Returns the ongoing invocation of the agent, for the events that carry no invocation id: the latest started if
     * the agent has several ongoing invocations.
     */
    private AgentInvocation ongoingInvocationOf(String agentId) {
        Map.Entry<String, AgentInvocation> entry = ongoingEntryOf(agentId, false);
        return entry == null ? null : entry.getValue();
    }

    private Map.Entry<String, AgentInvocation> ongoingEntryOf(String agentId, boolean suspendedOnly) {
        Map.Entry<String, AgentInvocation> latest = null;
        for (Map.Entry<String, AgentInvocation> entry : ongoingInvocations.entrySet()) {
            AgentInvocation invocation = entry.getValue();
            if (agentId.equals(invocation.agent().agentId())
                    && (!suspendedOnly || invocation.suspended())
                    && (latest == null
                            || !invocation
                                    .startTime()
                                    .isBefore(latest.getValue().startTime()))) {
                latest = entry;
            }
        }
        return latest;
    }

    /**
     * Releases what is only needed to pair and nest the events, once this execution is finalized: no more event is
     * routed to it, and the retained tree of invocations and the reports do not need the ids. A suspended execution
     * is not finalized, so it keeps them until it actually ends.
     */
    void finalized() {
        invocationsById.clear();
    }

    /** The number of invocation ids this execution keeps to pair and nest the events. */
    int knownInvocationIds() {
        return invocationsById.size();
    }

    boolean hasUnrecoveredAsyncFailure() {
        return unrecoveredAsyncFailure;
    }

    void onAgentInvocationError(AgentInvocationError agentInvocationError) {
        // Preserve the first (root-cause) error: when an error propagates up a sequential
        // chain, onAgentInvocationError is called once per agent in the chain, but only the
        // first call carries the original failing agent.
        this.agentInvocationError.compareAndSet(null, agentInvocationError);
        AgentInvocation failedInvocation = removeOngoing(
                agentInvocationError.invocationId(),
                agentInvocationError.parentInvocationId(),
                agentInvocationError.agentId());
        if (failedInvocation != null) {
            failedInvocation.cancelSuspension();
        }
    }

    void afterToolExecution(AfterAgentToolExecution afterToolExecution) {
        // a tool execution carries no invocation id: it is recorded on the ongoing invocation of its agent
        AgentInvocation invocation =
                ongoingInvocationOf(afterToolExecution.agentInstance().agentId());
        if (invocation != null) {
            invocation.addToolExecution(afterToolExecution.toolExecution());
        }
    }

    void onPlannerModelResponse(PlannerModelResponse plannerModelResponse) {
        // a planner model response carries no invocation id: it is recorded on the ongoing invocation of its agent
        AgentInvocation invocation = ongoingInvocationOf(plannerModelResponse.agentId());
        if (invocation != null) {
            invocation.addPlannerModelResponse(plannerModelResponse);
        }
    }

    public Collection<AgentInvocation> ongoingInvocations() {
        return ongoingInvocations.values();
    }

    public boolean done() {
        return topLevelInvocations.done();
    }

    /**
     * Returns {@code true} while the agentic system is suspended, for instance waiting for a human, and this
     * execution waits to be resumed by a new invocation of its root agent.
     */
    public boolean suspended() {
        return topLevelInvocations.suspended();
    }

    public boolean hasError() {
        return agentInvocationError.get() != null;
    }

    public AgentInvocationError error() {
        return agentInvocationError.get();
    }

    public AgentInvocation topLevelInvocations() {
        return topLevelInvocations;
    }

    /**
     * Returns the memory ID that identifies the session this execution belongs to.
     */
    public Object memoryId() {
        return agenticScope().memoryId();
    }

    public AgenticScope agenticScope() {
        return topLevelInvocations.agenticScope();
    }

    @Override
    public String toString() {
        return topLevelInvocations.toString();
    }
}
