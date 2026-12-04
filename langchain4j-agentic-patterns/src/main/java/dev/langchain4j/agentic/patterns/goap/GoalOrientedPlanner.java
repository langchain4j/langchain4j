package dev.langchain4j.agentic.patterns.goap;

import static dev.langchain4j.internal.Utils.isNullOrBlank;

import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.scope.AgenticScope;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * A planner that computes the shortest sequence of agents leading from the current scope state to a goal.
 * <p>
 * The goal is the output key of the planner agent. A goal-oriented system without a goal has nothing to
 * plan towards, so configuring the planner agent without an output key is rejected with an
 * {@link AgenticSystemConfigurationException}.
 */
public class GoalOrientedPlanner implements Planner {

    private static final String COMPUTED_KEYS_PREFIX = "__goap_computed_";
    private static final String PLANNED_KEY = "planned";

    private String goal;

    private AgentInstance plannerAgent;
    private List<AgentInstance> subagents;
    private List<AgentInstance> path;

    private int agentCursor = 0;
    private boolean planned = false;
    private boolean resumed = false;

    @Override
    public void init(InitPlanningContext initPlanningContext) {
        this.goal = initPlanningContext.plannerAgent().outputKey();
        if (isNullOrBlank(this.goal)) {
            throw new AgenticSystemConfigurationException("A GoalOrientedPlanner needs a goal to plan towards, but"
                    + " the agent '" + initPlanningContext.plannerAgent().name()
                    + "' declares no output key. Set an output key on the planner agent to the state that the plan"
                    + " should produce.");
        }
        this.plannerAgent = initPlanningContext.plannerAgent();
        this.subagents = initPlanningContext.subagents();
    }

    @Override
    public Action firstAction(PlanningContext planningContext) {
        // an agent whose activation condition is false can't be part of the path
        List<AgentInstance> activeAgents =
                subagents.stream().filter(planningContext::isActive).toList();
        AgenticScope agenticScope = planningContext.agenticScope();
        path = new GoalOrientedSearchGraph(activeAgents).search(availableKeys(agenticScope), goal);
        if (path.isEmpty()) {
            throw new IllegalStateException("No path found for goal: " + goal);
        }
        recordComputedKeys(agenticScope);
        planned = true;
        return call(path.get(agentCursor++));
    }

    /**
     * The keys to plan from. A resumed invocation plans from all the keys in the scope, so that the agents that
     * completed before the interruption are not invoked again. A new invocation leaves out the keys that the
     * previous ones computed, like the goal itself: they belong to those invocations, so they are computed again,
     * unless this invocation provides them as arguments.
     */
    private Collection<String> availableKeys(AgenticScope agenticScope) {
        Set<String> keys = agenticScope.state().keySet();
        if (resumed) {
            return keys;
        }
        Collection<?> computedKeys = agenticScope.readState(computedKeysKey(), List.of());
        if (computedKeys.isEmpty()) {
            return keys;
        }
        Set<String> arguments =
                plannerAgent.arguments().stream().map(AgentArgument::name).collect(Collectors.toSet());
        return keys.stream()
                .filter(key -> !computedKeys.contains(key) || arguments.contains(key))
                .toList();
    }

    /**
     * Records, in the scope, the keys that the agents of the path are going to compute, for the next invocations.
     */
    private void recordComputedKeys(AgenticScope agenticScope) {
        Set<Object> computedKeys = new LinkedHashSet<>(agenticScope.readState(computedKeysKey(), List.of()));
        path.forEach(agent -> computedKeys.add(agent.outputKey()));
        agenticScope.writeState(computedKeysKey(), new ArrayList<>(computedKeys));
    }

    private String computedKeysKey() {
        return COMPUTED_KEYS_PREFIX + plannerAgent.agentId();
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        return agentCursor >= path.size() ? done() : call(path.get(agentCursor++));
    }

    /**
     * GoalOrientedPlanner does not persist its path, because {@link #firstAction(PlanningContext)} recomputes it
     * from the current scope state via graph search. It only records that a path was planned, so that an invocation
     * finding that record knows it is resuming an interrupted one, and not starting a new one on a scope that still
     * holds the outputs of the previous invocations.
     */
    @Override
    public Map<String, Object> executionState() {
        return planned ? Map.of(PLANNED_KEY, true) : Map.of();
    }

    /**
     * On recovery, completed agents' outputs are already in scope, so the search produces a shorter path containing
     * only the remaining agents. The cursor resets to 0 naturally: restoring it would be harmful, since a stale
     * cursor could point beyond the bounds of the recomputed path.
     */
    @Override
    public void restoreExecutionState(Map<String, Object> state) {
        this.resumed = true;
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.SEQUENCE;
    }
}
