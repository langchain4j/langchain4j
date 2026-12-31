package dev.langchain4j.agentic.patterns.internal;

import dev.langchain4j.Internal;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.PlanningContext;
import java.util.List;
import java.util.Map;

/**
 * Tells a planner that invokes an agent whenever the values it reads change, like the peer-to-peer and the blackboard
 * ones, whether that agent has to run: it does when all its arguments are in the scope and one of them changed since
 * it last started.
 */
@Internal
public final class AgentActivator {

    private final AgentInstance agent;
    private final List<String> argumentNames;

    private volatile boolean executing = false;
    private volatile boolean shouldExecute = true;

    public AgentActivator(AgentInstance agent) {
        this.agent = agent;
        this.argumentNames = agent.arguments().stream().map(AgentArgument::name).toList();
    }

    public AgentInstance agent() {
        return agent;
    }

    public List<String> argumentNames() {
        return argumentNames;
    }

    public boolean canActivate(PlanningContext planningContext) {
        return !executing
                && shouldExecute
                && argumentNames.stream().allMatch(planningContext.agenticScope()::hasState)
                && planningContext.isActive(agent);
    }

    public void startExecution() {
        shouldExecute = false;
        executing = true;
    }

    public void finishExecution() {
        executing = false;
    }

    public boolean isExecuting() {
        return executing;
    }

    /**
     * Marks the agent to be executed again when the value that changed, under the given key, is one of its inputs.
     */
    public void onStateChanged(String key) {
        if (argumentNames.contains(key)) {
            shouldExecute = true;
        }
    }

    /**
     * Restores what {@link #agentsToRun(Map)} saved: whether the agent has to run.
     */
    public void restore(boolean hasToRun) {
        shouldExecute = hasToRun;
        executing = false;
    }

    /**
     * @return the keys of the given activators whose agents have to run, for a planner to save in its execution
     *         state: the ones whose inputs changed since they last started and the ones that are executing, which
     *         did not complete, so they have to run again
     */
    public static List<String> agentsToRun(Map<String, AgentActivator> activators) {
        return activators.entrySet().stream()
                .filter(entry -> entry.getValue().shouldExecute || entry.getValue().executing)
                .map(Map.Entry::getKey)
                .toList();
    }

    /**
     * @return how many of the agents of the given activators are executing
     */
    public static int executing(Map<String, AgentActivator> activators) {
        return (int) activators.values().stream().filter(AgentActivator::isExecuting).count();
    }
}
