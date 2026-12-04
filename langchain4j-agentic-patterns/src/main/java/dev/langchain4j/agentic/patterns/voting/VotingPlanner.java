package dev.langchain4j.agentic.patterns.voting;

import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.planner.Planner;

import dev.langchain4j.agentic.scope.AgentInvocation;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class VotingPlanner implements Planner {

    private static final String COMPLETED_VOTERS_KEY = "completedVoters";
    private static final String VOTES_KEY = "votes";

    private final VotingStrategy strategy;

    private List<AgentInstance> subagents;
    private int completedCount;
    private final List<Object> votes = new ArrayList<>();

    public VotingPlanner() {
        this(VotingStrategy.majority());
    }

    public VotingPlanner(VotingStrategy strategy) {
        this.strategy = strategy;
    }

    @Override
    public void init(InitPlanningContext initPlanningContext) {
        this.subagents = initPlanningContext.subagents();
    }

    @Override
    public Action firstAction(PlanningContext planningContext) {
        if (subagents.isEmpty()) {
            return done();
        }
        return call(subagents);
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        AgentInvocation invocation = planningContext.previousAgentInvocation();
        // a skipped voter didn't vote
        if (!invocation.skipped()) {
            votes.add(invocation.output());
        }
        completedCount++;

        if (completedCount < subagents.size()) {
            return noOp();
        }

        return votes.isEmpty() ? done() : done(strategy.aggregate(votes));
    }

    /**
     * The votes collected so far, and how many voters completed: when the voting is resumed, only the voters that
     * had not completed are invoked, so without them the votes would never be all in.
     */
    @Override
    public Map<String, Object> executionState() {
        return completedCount == 0
                ? Map.of()
                : Map.of(COMPLETED_VOTERS_KEY, completedCount, VOTES_KEY, new ArrayList<>(votes));
    }

    @Override
    public void restoreExecutionState(Map<String, Object> state) {
        if (state.get(COMPLETED_VOTERS_KEY) instanceof Number completedVoters) {
            this.completedCount = completedVoters.intValue();
        }
        if (state.get(VOTES_KEY) instanceof List<?> savedVotes) {
            this.votes.addAll(savedVotes);
        }
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.PARALLEL;
    }
}
