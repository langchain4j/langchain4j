package dev.langchain4j.agentic.workflow.impl;

import static dev.langchain4j.agentic.internal.AgentUtil.hasSuspendedResponses;
import static dev.langchain4j.agentic.internal.AgentUtil.intState;

import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.workflow.LoopAgentInstance;

public class LoopPlanner implements Planner {

    private final int maxIterations;
    private int iterationsCounter = 1;

    private final boolean testExitAtLoopEnd;

    private final BiPredicate<AgenticScope, Integer> exitCondition;
    private final String exitConditionDescription;

    private List<AgentInstance> agents;
    private int agentCursor = 0;

    public LoopPlanner(int maxIterations, boolean testExitAtLoopEnd, BiPredicate<AgenticScope, Integer> exitCondition, String exitConditionDescription) {
        this.maxIterations = maxIterations;
        this.testExitAtLoopEnd = testExitAtLoopEnd;
        this.exitCondition = exitCondition;
        this.exitConditionDescription = exitConditionDescription;
    }

    @Override
    public void init(InitPlanningContext initPlanningContext) {
        this.agents = initPlanningContext.subagents();
    }

    @Override
    public Action firstAction(PlanningContext planningContext) {
        return call(agents.get(agentCursor));
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        if (hasSuspendedResponses(planningContext.agenticScope())) {
            // the exit condition can read the answer that the scope is waiting for: the loop is told of the agent
            // that just completed again, and tests the condition, when the system is resumed. So it is when the
            // condition reads a response that is still to be completed and was not in the scope yet
            throw new AgenticSystemSuspendedException(planningContext.agenticScope());
        }
        agentCursor = (agentCursor+1) % agents.size();
        if (agentCursor == 0) {
            if (iterationsCounter >= maxIterations || exitCondition.test(planningContext.agenticScope(), iterationsCounter)) {
                return done();
            }
            iterationsCounter++;
        } else if (!testExitAtLoopEnd && exitCondition.test(planningContext.agenticScope(), iterationsCounter)) {
            return done();
        }
        return call(agents.get(agentCursor));
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.LOOP;
    }

    @Override
    public <T extends AgentInstance> T as(Class<T> agentInstanceClass, AgentInstance agentInstance) {
        return agentInstanceClass == LoopAgentInstance.class
                ? (T) new DefaultLoopAgentInstance(agentInstance, this)
                : Planner.super.as(agentInstanceClass, agentInstance);
    }

    public int maxIterations() {
        return maxIterations;
    }

    public boolean testExitAtLoopEnd() {
        return testExitAtLoopEnd;
    }

    public String exitCondition() {
        return exitConditionDescription;
    }

    @Override
    public Map<String, Object> executionState() {
        // Save the current cursor and iteration counter.
        // LoopPlanner's firstAction() does NOT advance state (it just calls agents.get(agentCursor)),
        // so the saved values can be restored directly.
        return Map.of("cursor", agentCursor, "iteration", iterationsCounter);
    }

    @Override
    public void restoreExecutionState(Map<String, Object> state) {
        this.agentCursor = intState(state, "cursor", agentCursor);
        this.iterationsCounter = intState(state, "iteration", iterationsCounter);
    }
}
