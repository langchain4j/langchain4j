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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A planner that computes the shortest sequence of agents leading from the current scope state to a goal.
 * <p>
 * The goal is the output key of the planner agent. A goal-oriented system without a goal has nothing to
 * plan towards, so configuring the planner agent without an output key is rejected with an
 * {@link AgenticSystemConfigurationException}.
 * <p>
 * The path is planned once for each invocation, when it starts. An invocation resumed after an interruption does not
 * plan again: it goes on with the path that the interrupted one had planned, from the agent that had not completed.
 */
public class GoalOrientedPlanner implements Planner {

    private static final Logger LOG = LoggerFactory.getLogger(GoalOrientedPlanner.class);

    private static final String COMPUTED_KEYS_PREFIX = "__goap_computed_";
    private static final String PATH_KEY = "path";
    private static final String CURSOR_KEY = "cursor";

    private String goal;

    private AgentInstance plannerAgent;
    private List<AgentInstance> subagents;
    // null until it is planned, or restored from the execution state of an interrupted invocation
    private List<AgentInstance> path;

    private int agentCursor = 0;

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
        if (path != null) {
            // resumed: the path of the interrupted invocation goes on from the agent that had not completed
            return nextAction(planningContext);
        }
        // an agent whose activation condition is false can't be part of the path
        List<AgentInstance> activeAgents =
                subagents.stream().filter(planningContext::isActive).toList();
        AgenticScope agenticScope = planningContext.agenticScope();
        path = new GoalOrientedSearchGraph(activeAgents).search(availableKeys(agenticScope), goal);
        if (path.isEmpty()) {
            throw new IllegalStateException("No path found for goal: " + goal);
        }
        recordComputedKeys(agenticScope);
        return call(path.get(agentCursor++));
    }

    /**
     * The keys to plan from: the ones in the scope, without the keys that the previous invocations computed, like
     * the goal itself. They belong to those invocations, so they are computed again, unless this invocation
     * provides them as arguments.
     */
    private Collection<String> availableKeys(AgenticScope agenticScope) {
        Set<String> keys = agenticScope.state().keySet();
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
     * The path that was planned, as the ids of its agents, and the position in it of the agent that was just
     * scheduled, which is the one to invoke again on recovery, as for a sequence.
     * <p>
     * The path is saved, and not computed again by the resumed invocation from what the scope holds, because the
     * scope cannot tell which of its values the interrupted invocation had computed: after a previous invocation
     * on the same scope it still holds the goal and the values that led to it, and a search starting from all of
     * them finds nothing left to do.
     */
    @Override
    public Map<String, Object> executionState() {
        return path == null
                ? Map.of()
                : Map.of(
                        PATH_KEY,
                        path.stream().map(AgentInstance::agentId).toList(),
                        CURSOR_KEY,
                        agentCursor - 1);
    }

    /**
     * Restores the path of the interrupted invocation and the position reached in it. A saved path naming an agent
     * that is not among the subagents anymore, because the system changed since it was saved, is ignored: the
     * invocation then plans its path as a new one does, and invokes again the agents that had completed.
     */
    @Override
    public void restoreExecutionState(Map<String, Object> state) {
        if (!(state.get(PATH_KEY) instanceof List<?> savedPath) || !(state.get(CURSOR_KEY) instanceof Number cursor)) {
            return;
        }
        Map<String, AgentInstance> agentsById =
                subagents.stream().collect(Collectors.toMap(AgentInstance::agentId, agent -> agent));
        List<String> savedAgentIds = savedPath.stream().map(String::valueOf).toList();
        List<String> unknownAgentIds = savedAgentIds.stream()
                .filter(agentId -> !agentsById.containsKey(agentId))
                .toList();
        if (!unknownAgentIds.isEmpty()) {
            LOG.warn(
                    "The path {} saved by the interrupted invocation of the goal-oriented agent '{}' names the agents"
                            + " {}, which are not among its subagents anymore: the path to the goal '{}' is planned"
                            + " again, as for a new invocation",
                    savedAgentIds,
                    plannerAgent.name(),
                    unknownAgentIds,
                    goal);
            return;
        }
        this.path = savedAgentIds.stream().map(agentsById::get).toList();
        this.agentCursor = cursor.intValue();
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.SEQUENCE;
    }
}
