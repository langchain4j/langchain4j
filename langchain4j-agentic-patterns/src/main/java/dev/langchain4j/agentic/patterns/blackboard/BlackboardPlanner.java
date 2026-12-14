package dev.langchain4j.agentic.patterns.blackboard;

import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static java.util.stream.Collectors.toMap;

import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgentInvocation;
import dev.langchain4j.agentic.scope.AgenticScope;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A blackboard planner that activates agents based on data availability in the shared scope.
 * <p>
 * Agents are knowledge sources that post partial results to the {@link AgenticScope} (the blackboard).
 * After each agent completes, the planner inspects the blackboard and activates whichever single agent
 * can contribute next. When multiple agents are ready, a {@link ConflictResolutionStrategy} determines
 * which one fires; if no strategy is provided, declaration order is used.
 * <p>
 * The planner needs a goal to know when the work is over. The goal is either the
 * {@link Predicate goal predicate} passed to the constructor, or, when none is given, the output key of
 * the planner agent: the goal is then considered reached once that key is present in the scope. A
 * blackboard without an output key has no goal and no reason to run, so configuring neither is rejected
 * with an {@link AgenticSystemConfigurationException}.
 * <p>
 * The planner terminates successfully when:
 * <ul>
 *   <li>The goal predicate is satisfied (by default, when the planner's outputKey is present in scope)</li>
 *   <li>No agent can fire (quiescence)</li>
 * </ul>
 * If the maximum number of invocations is reached before the goal is satisfied, the planner throws an
 * {@link IllegalStateException}.
 * <p>
 * When the planner is invoked again on a scope it already ran on, for instance for the next request of a
 * conversation, the values that its agents computed for the previous invocations are removed from the scope first,
 * unless the new invocation passes them as arguments: the goal would otherwise be reached before anything runs. An
 * invocation resuming an interrupted one removes nothing.
 */
public class BlackboardPlanner implements Planner {

    private static final Logger LOG = LoggerFactory.getLogger(BlackboardPlanner.class);

    private static final int DEFAULT_MAX_INVOCATIONS = 50;

    private Predicate<AgenticScope> goalPredicate;
    private final ConflictResolutionStrategy conflictResolutionStrategy;
    private final int maxInvocations;

    private static final String INVOCATION_COUNTER_KEY = "invocationCounter";
    private static final String AGENTS_TO_RUN_KEY = "agentsToRun";
    private static final String COMPUTED_KEYS_PREFIX = "__blackboard_computed_";

    private AgentInstance plannerAgent;
    // whether this invocation resumes an interrupted one, instead of being a new one
    private boolean resumed;

    private Map<String, AgentActivator> agentActivators;
    private int invocationCounter = 0;
    // the agent selected for the current step, until it completes
    private String selectedAgentId;

    public BlackboardPlanner() {
        this(null, DEFAULT_MAX_INVOCATIONS, ConflictResolutionStrategy.DECLARATION_ORDER);
    }

    public BlackboardPlanner(Predicate<AgenticScope> goalPredicate) {
        this(goalPredicate, DEFAULT_MAX_INVOCATIONS, ConflictResolutionStrategy.DECLARATION_ORDER);
    }

    public BlackboardPlanner(ConflictResolutionStrategy conflictResolutionStrategy) {
        this(null, DEFAULT_MAX_INVOCATIONS, conflictResolutionStrategy);
    }

    public BlackboardPlanner(Predicate<AgenticScope> goalPredicate, int maxInvocations) {
        this(goalPredicate, maxInvocations, ConflictResolutionStrategy.DECLARATION_ORDER);
    }

    public BlackboardPlanner(
            Predicate<AgenticScope> goalPredicate, ConflictResolutionStrategy conflictResolutionStrategy) {
        this(goalPredicate, DEFAULT_MAX_INVOCATIONS, conflictResolutionStrategy);
    }

    public BlackboardPlanner(
            Predicate<AgenticScope> goalPredicate,
            int maxInvocations,
            ConflictResolutionStrategy conflictResolutionStrategy) {
        this.goalPredicate = goalPredicate;
        this.maxInvocations = maxInvocations;
        this.conflictResolutionStrategy = conflictResolutionStrategy;
    }

    @Override
    public void init(InitPlanningContext initPlanningContext) {
        this.plannerAgent = initPlanningContext.plannerAgent();
        if (goalPredicate == null) {
            String outputKey = initPlanningContext.plannerAgent().outputKey();
            if (isNullOrBlank(outputKey)) {
                throw new AgenticSystemConfigurationException("A BlackboardPlanner needs a goal to know when to"
                        + " stop, but the agent '"
                        + initPlanningContext.plannerAgent().name()
                        + "' declares no output key. Either set an output key on the planner agent, so that the"
                        + " goal is considered reached once that key is present in the scope, or pass an explicit"
                        + " goal predicate to a BlackboardPlanner constructor that accepts one.");
            }
            this.goalPredicate = scope -> scope.hasState(outputKey);
        }
        this.agentActivators = initPlanningContext.subagents().stream()
                .collect(toMap(AgentInstance::agentId, AgentActivator::new, (a, b) -> a, LinkedHashMap::new));
    }

    @Override
    public Action firstAction(PlanningContext planningContext) {
        AgenticScope scope = planningContext.agenticScope();
        if (!resumed) {
            forgetValuesOfPreviousInvocations(scope);
        }
        if (goalPredicate.test(scope)) {
            return done();
        }
        return selectAndCall(planningContext);
    }

    /**
     * Removes from the scope the values that the agents of this planner computed in its previous invocations on the
     * same scope, except the ones that this invocation passes as arguments. They belong to those invocations, and
     * with them in the scope this one would find its work already done, since its goal is tested on what the scope holds.
     */
    private void forgetValuesOfPreviousInvocations(AgenticScope scope) {
        Collection<?> computedKeys = scope.readState(computedKeysKey(), List.of());
        if (computedKeys.isEmpty()) {
            return;
        }
        Set<String> arguments =
                plannerAgent.arguments().stream().map(AgentArgument::name).collect(Collectors.toSet());
        computedKeys.stream()
                .map(String::valueOf)
                .filter(key -> !arguments.contains(key))
                .forEach(key -> scope.writeState(key, null));
    }

    /**
     * Records, in the scope, a key that an agent of this planner computed, for its next invocations.
     */
    private void recordComputedKey(AgenticScope scope, String outputKey) {
        if (outputKey == null || outputKey.isBlank()) {
            return;
        }
        Set<Object> computedKeys = new LinkedHashSet<>(scope.readState(computedKeysKey(), List.of()));
        if (computedKeys.add(outputKey)) {
            scope.writeState(computedKeysKey(), new ArrayList<>(computedKeys));
        }
    }

    private String computedKeysKey() {
        return COMPUTED_KEYS_PREFIX + plannerAgent.agentId();
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        AgenticScope scope = planningContext.agenticScope();
        selectedAgentId = null;

        AgentInvocation lastInvocation = planningContext.previousAgentInvocation();
        AgentActivator lastExecutedAgent = agentActivators.get(lastInvocation.agentId());
        // a skipped agent didn't change the state, so it doesn't activate other agents
        if (lastExecutedAgent != null && !lastInvocation.skipped()) {
            agentActivators.values().forEach(a -> a.onStateChanged(lastExecutedAgent.agent.outputKey()));
            recordComputedKey(scope, lastExecutedAgent.agent.outputKey());
        }

        if (goalPredicate.test(scope)) {
            LOG.info("Goal predicate satisfied after {} invocations", invocationCounter);
            return done();
        }

        if (invocationCounter >= maxInvocations) {
            throw new IllegalStateException("Maximum invocations (" + maxInvocations
                    + ") reached without satisfying goal. " + "Increase maxInvocations or check goal predicate.");
        }

        return selectAndCall(planningContext);
    }

    private Action selectAndCall(PlanningContext planningContext) {
        AgenticScope scope = planningContext.agenticScope();
        List<AgentActivator> ready = agentActivators.values().stream()
                .filter(a -> a.canActivate(planningContext))
                .toList();

        if (ready.isEmpty()) {
            LOG.info("No agents can fire — blackboard quiescent after {} invocations", invocationCounter);
            return done();
        }

        AgentActivator selected = selectActivator(ready, scope);
        if (selected == null) {
            LOG.info("No agents can fire — blackboard quiescent after {} invocations", invocationCounter);
            return done();
        }
        selected.markFired();
        selectedAgentId = selected.agent.agentId();
        invocationCounter++;

        LOG.info("Activating agent '{}' (invocation #{})", selected.agent.name(), invocationCounter);
        return call(selected.agent);
    }

    private AgentActivator selectActivator(List<AgentActivator> ready, AgenticScope scope) {
        List<AgentInstance> candidates = ready.stream().map(a -> a.agent).toList();
        AgentInstance selected = conflictResolutionStrategy.resolve(scope, candidates);
        return selected == null
                ? null
                : ready.stream()
                        .filter(a -> a.agent == selected)
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException("Agent not found in ready list"));
    }

    /**
     * The agents that have to run, which are the ones whose inputs changed since they fired and the one selected for
     * the current step, which did not complete, and the invocations made by the agents that completed: the selected
     * one is counted again when it is selected again.
     */
    @Override
    public Map<String, Object> executionState() {
        if (agentActivators == null) {
            return Map.of(INVOCATION_COUNTER_KEY, invocationCounter);
        }
        List<String> agentsToRun = agentActivators.entrySet().stream()
                .filter(entry -> entry.getValue().shouldExecute || entry.getKey().equals(selectedAgentId))
                .map(Map.Entry::getKey)
                .toList();
        return Map.of(
                INVOCATION_COUNTER_KEY,
                selectedAgentId == null ? invocationCounter : invocationCounter - 1,
                AGENTS_TO_RUN_KEY,
                agentsToRun);
    }

    @Override
    public void restoreExecutionState(Map<String, Object> state) {
        this.resumed = true;
        Object savedCounter = state.get(INVOCATION_COUNTER_KEY);
        if (savedCounter instanceof Number n) {
            this.invocationCounter = n.intValue();
        }
        if (state.get(AGENTS_TO_RUN_KEY) instanceof List<?> agentsToRun) {
            agentActivators.forEach(
                    (agentId, activator) -> activator.shouldExecute = agentsToRun.contains(agentId));
        }
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.STAR;
    }

    private static class AgentActivator {
        private final AgentInstance agent;
        private final List<String> argumentNames;

        private boolean shouldExecute = true;

        AgentActivator(AgentInstance agent) {
            this.agent = agent;
            this.argumentNames =
                    agent.arguments().stream().map(AgentArgument::name).toList();
        }

        private boolean canActivate(PlanningContext planningContext) {
            return shouldExecute
                    && argumentNames.stream().allMatch(planningContext.agenticScope()::hasState)
                    && planningContext.isActive(agent);
        }

        private void markFired() {
            shouldExecute = false;
        }

        private void onStateChanged(String state) {
            if (argumentNames.contains(state)) {
                shouldExecute = true;
            }
        }
    }
}
