package dev.langchain4j.agentic.workflow.impl;

import static dev.langchain4j.agentic.internal.AgentUtil.hasSuspendedResponses;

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
    // whether the agent under the cursor completed and the loop waits for an answer, for instance from a human
    private boolean pending;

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
        if (pending) {
            // resumed now that the answer is there
            pending = false;
            return nextAction(planningContext);
        }
        return call(agents.get(agentCursor));
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        if (hasSuspendedResponses(planningContext.agenticScope())) {
            // the exit condition can read the answer, so it is tested when the system is resumed
            pending = true;
            return suspend();
        }
        int completedAgentCursor = agentCursor;
        agentCursor = (agentCursor+1) % agents.size();
        try {
            if (agentCursor == 0) {
                if (iterationsCounter >= maxIterations || exitCondition.test(planningContext.agenticScope(), iterationsCounter)) {
                    return done();
                }
                iterationsCounter++;
            } else if (!testExitAtLoopEnd && exitCondition.test(planningContext.agenticScope(), iterationsCounter)) {
                return done();
            }
        } catch (AgenticSystemSuspendedException e) {
            // the exit condition read a response that is still to be completed, which was not in the scope when it
            // was checked above, like the question that an asynchronous agent leaves when it completes: the loop
            // waits for the answer as it does there
            agentCursor = completedAgentCursor;
            pending = true;
            return suspend();
        }
        return call(agents.get(agentCursor));
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.LOOP;
    }

    @Override
    public <T extends AgentInstance> T as(Class<T> agentInstanceClass, AgentInstance agentInstance) {
        if (agentInstanceClass != LoopAgentInstance.class) {
            throw new ClassCastException("Cannot cast to " + agentInstanceClass.getName() + ": incompatible type");
        }
        return (T) new DefaultLoopAgentInstance(agentInstance, this);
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
        // Save the current cursor and iteration counter, which firstAction() restarts from: it calls the agent
        // under the cursor again, or, when the loop was waiting for an answer, goes on with nextAction().
        return pending
                ? Map.of("cursor", agentCursor, "iteration", iterationsCounter, "pending", true)
                : Map.of("cursor", agentCursor, "iteration", iterationsCounter);
    }

    @Override
    public void restoreExecutionState(Map<String, Object> state) {
        Object savedCursor = state.get("cursor");
        if (savedCursor instanceof Number n) {
            this.agentCursor = n.intValue();
        }
        Object savedIteration = state.get("iteration");
        if (savedIteration instanceof Number n) {
            this.iterationsCounter = n.intValue();
        }
        this.pending = Boolean.TRUE.equals(state.get("pending"));
    }
}
