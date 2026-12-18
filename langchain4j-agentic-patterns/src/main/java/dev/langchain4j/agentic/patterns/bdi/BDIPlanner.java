package dev.langchain4j.agentic.patterns.bdi;

import static dev.langchain4j.agentic.internal.AgentUtil.hasSuspendedResponses;

import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.util.stream.Collectors.toMap;

/**
 * A Belief-Desire-Intention planner that maintains prioritized goals ({@link Desire Desires}) and
 * reactively switches between them as the {@link AgenticScope} evolves. On each step the planner
 * checks whether a strictly higher-priority desire has become achievable and, if so, preempts the
 * current intention and re-deliberates. Among desires with equal priority, the one declared first
 * in the list is selected (stable ordering).
 * <p>
 * When the planner is invoked again on a scope it already ran on, for instance for the next request of a
 * conversation, the values that its agents computed for the previous invocations are removed from the scope first,
 * unless something else wrote them again since, like the input of the new invocation or an agent that ran before this
 * planner: its desires would otherwise be satisfied before anything runs. An invocation resuming an interrupted one
 * removes nothing.
 */
public class BDIPlanner implements Planner {

    private static final Logger LOG = LoggerFactory.getLogger(BDIPlanner.class);

    private static final int DEFAULT_MAX_INVOCATIONS = 50;
    private static final String INVOCATION_COUNTER_KEY = "invocationCounter";
    private static final String DESIRE_PROGRESS_KEY = "desireProgress";

    private final List<Desire> desires;
    private final int maxInvocations;

    private Map<Class<?>, AgentInstance> agentsByType;
    private final Map<String, Integer> desireProgress = new HashMap<>();
    private Desire currentDesire;
    private List<AgentInstance> currentIntention;
    private int intentionCursor;
    private int invocationCounter;
    // whether the agent dispatched for the current step did not complete yet
    private boolean agentDispatched;
    // the agent dispatched for the current step
    private AgentInstance dispatchedAgent;
    private AgentInstance plannerAgent;

    public BDIPlanner(List<Desire> desires) {
        this(desires, DEFAULT_MAX_INVOCATIONS);
    }

    public BDIPlanner(List<Desire> desires, int maxInvocations) {
        if (desires == null || desires.isEmpty()) {
            throw new IllegalArgumentException("BDIPlanner requires at least one desire");
        }
        if (maxInvocations <= 0) {
            throw new IllegalArgumentException("maxInvocations must be positive, got " + maxInvocations);
        }
        this.desires = desires;
        this.maxInvocations = maxInvocations;
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.SEQUENCE;
    }

    @Override
    public void init(InitPlanningContext initPlanningContext) {
        this.plannerAgent = initPlanningContext.plannerAgent();
        this.agentsByType = initPlanningContext.subagents().stream()
                .collect(toMap(AgentInstance::type, a -> a, (a, b) -> {
                    throw new IllegalArgumentException(
                            "BDI desires reference agents by type, so each agent type must be unique. " +
                            "Duplicate agent type: " + a.type().getName());
                }));
        for (Desire desire : desires) {
            for (Class<?> agentType : desire.agentTypes()) {
                if (!agentsByType.containsKey(agentType)) {
                    throw new IllegalArgumentException(
                            "Desire '" + desire.name() + "' references unknown agent type: " + agentType.getName());
                }
            }
        }
    }

    @Override
    public Action firstAction(PlanningContext planningContext) {
        return deliberate(planningContext.agenticScope());
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        AgenticScope scope = planningContext.agenticScope();
        agentDispatched = false;
        if (dispatchedAgent != null
                && !planningContext.previousAgentInvocation().skipped()
                && scope instanceof DefaultAgenticScope agenticScope) {
            agenticScope.recordComputedKeys(plannerAgent.agentId(), dispatchedAgent);
        }

        if (currentDesire != null && hasSuspendedResponses(scope)) {
            // the desires can depend on the answer, so they are tested when the system is resumed
            desireProgress.put(currentDesire.name(), intentionCursor + 1);
            return suspend();
        }

        if (currentDesire != null && !currentDesire.satisfied().test(scope)) {
            boolean preempted = desires.stream()
                    .filter(d -> d.priority() > currentDesire.priority())
                    .filter(d -> d.achievable().test(scope))
                    .anyMatch(d -> !d.satisfied().test(scope));

            if (preempted) {
                desireProgress.put(currentDesire.name(), intentionCursor + 1);
                LOG.info("Preempting desire '{}' for a higher-priority desire", currentDesire.name());
                return deliberate(scope);
            }

            if (currentDesire.achievable().test(scope)) {
                intentionCursor++;
                if (intentionCursor < currentIntention.size()) {
                    return dispatch(currentIntention.get(intentionCursor));
                }
                throw new IllegalStateException(
                        "Desire '" + currentDesire.name() + "' is still unsatisfied after its entire intention " +
                        "completed (" + currentIntention.size() + " agents). Check that the intention's agents " +
                        "write the state keys required by the desire's satisfied predicate.");
            }
        }

        return deliberate(scope);
    }

    private Action dispatch(AgentInstance agent) {
        if (invocationCounter >= maxInvocations) {
            throw new IllegalStateException(
                    "Maximum invocations (" + maxInvocations + ") reached with unsatisfied desires. " +
                    "Increase maxInvocations or check desire predicates.");
        }
        invocationCounter++;
        agentDispatched = true;
        dispatchedAgent = agent;
        return call(agent);
    }

    private Action deliberate(AgenticScope scope) {
        List<Desire> unsatisfied = new ArrayList<>();
        for (Desire desire : desires) {
            if (desire.achievable().test(scope)) {
                if (desire.satisfied().test(scope)) {
                    // its intention starts again from its first agent if the desire is no longer satisfied later
                    desireProgress.remove(desire.name());
                } else {
                    unsatisfied.add(desire);
                }
            }
        }
        return unsatisfied.stream()
                .max(Comparator.comparingInt(Desire::priority))
                .map(desire -> {
                    currentDesire = desire;
                    currentIntention = desire.agentTypes().stream()
                            .map(agentsByType::get)
                            .toList();
                    intentionCursor = desireProgress.getOrDefault(desire.name(), 0);
                    if (intentionCursor >= currentIntention.size()) {
                        throw new IllegalStateException(
                                "Desire '" + desire.name() + "' is still unsatisfied after its entire intention " +
                                "completed (" + currentIntention.size() + " agents). Check that the intention's agents " +
                                "write the state keys required by the desire's satisfied predicate.");
                    }
                    LOG.info("Committing to desire '{}' (priority {}) at step {}/{}",
                            desire.name(), desire.priority(), intentionCursor + 1, currentIntention.size());
                    return dispatch(currentIntention.get(intentionCursor));
                })
                .orElseGet(() -> {
                    LOG.info("All desires satisfied or none achievable after {} invocations", invocationCounter);
                    return done();
                });
    }

    /**
     * The progress of each desire in its intention, with the current one at the agent that was dispatched and did
     * not complete, and the invocations made by the agents that completed: the dispatched one is counted again when
     * it is dispatched again.
     */
    @Override
    public Map<String, Object> executionState() {
        Map<String, Object> state = new HashMap<>();
        state.put(INVOCATION_COUNTER_KEY, agentDispatched ? invocationCounter - 1 : invocationCounter);
        Map<String, Integer> progress = new HashMap<>(desireProgress);
        if (currentDesire != null && agentDispatched) {
            progress.put(currentDesire.name(), intentionCursor);
        }
        if (!progress.isEmpty()) {
            state.put(DESIRE_PROGRESS_KEY, progress);
        }
        return state;
    }

    /**
     * On crash recovery the framework calls {@link #firstAction(PlanningContext)}, which deliberates again: the
     * satisfied desires are skipped, and the selected one goes on from the agent of its intention that had not
     * completed, so that the agents that completed before it are not invoked again.
     */
    @Override
    public void restoreExecutionState(Map<String, Object> state) {
        Object savedCounter = state.get(INVOCATION_COUNTER_KEY);
        if (savedCounter instanceof Number n) {
            this.invocationCounter = n.intValue();
        }
        if (state.get(DESIRE_PROGRESS_KEY) instanceof Map<?, ?> progress) {
            progress.forEach((desire, cursor) -> {
                if (cursor instanceof Number n) {
                    desireProgress.put(String.valueOf(desire), n.intValue());
                }
            });
        }
    }
}
