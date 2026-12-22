package dev.langchain4j.agentic.patterns.voting;

import static dev.langchain4j.agentic.internal.AgentUtil.hasSuspendedResponses;

import dev.langchain4j.agentic.internal.DelayedResponse;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.planner.Planner;

import dev.langchain4j.agentic.scope.AgentInvocation;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.PersistedDecisionAnswers;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public class VotingPlanner implements Planner {

    private static final String COMPLETED_VOTERS_KEY = "completedVoters";
    private static final String VOTES_KEY = "votes";
    private static final String AWAITED_VOTES_KEY = "awaitedVotes";

    private final VotingStrategy strategy;

    private List<AgentInstance> subagents;
    private int completedCount;
    private final List<Object> votes = new ArrayList<>();
    // the output keys of the voters that completed with a vote that is not there yet, like the one of a human who
    // has still to answer, or of a voter running asynchronously: it is read when the votes are counted
    private final List<String> awaitedVotes = new ArrayList<>();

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
        if (completedCount >= subagents.size()) {
            // resumed once all the voters had voted, with a result that could not be saved with its completion, or
            // while a vote was still awaited
            return countVotes(planningContext.agenticScope());
        }
        return call(subagents);
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        AgentInvocation invocation = planningContext.previousAgentInvocation();
        // a skipped voter didn't vote
        if (!invocation.skipped()) {
            String awaitedVote = awaitedVoteKey(planningContext.agenticScope(), invocation);
            if (awaitedVote != null) {
                awaitedVotes.add(awaitedVote);
            } else {
                votes.add(invocation.output());
            }
        }
        completedCount++;

        if (completedCount < subagents.size()) {
            return noOp();
        }

        return countVotes(planningContext.agenticScope());
    }

    /**
     * @return the output key of the voter of the given invocation, when it holds a response that is still to be
     *         completed, in which case the output of the invocation is not the vote yet
     */
    private String awaitedVoteKey(AgenticScope agenticScope, AgentInvocation invocation) {
        return subagents.stream()
                .filter(voter -> voter.agentId().equals(invocation.agentId()))
                .map(AgentInstance::outputKey)
                .filter(key -> key != null
                        && agenticScope.state().get(key) instanceof DelayedResponse<?> response
                        && !response.isDone())
                .findFirst()
                .orElse(null);
    }

    /**
     * Counts the votes, once all the voters completed. While a vote is the answer that a human has still to give
     * the voting suspends, and counts them when it is resumed. A vote completed with no value is no vote.
     */
    private Action countVotes(AgenticScope agenticScope) {
        if (!awaitedVotes.isEmpty()) {
            if (hasSuspendedResponses(agenticScope)) {
                return suspend();
            }
            List<Object> arrivedVotes;
            try {
                arrivedVotes = awaitedVotes.stream().map(agenticScope::readState).toList();
            } catch (AgenticSystemSuspendedException e) {
                // a voter running asynchronously left a question while its vote was read
                return suspend();
            }
            arrivedVotes.stream().filter(Objects::nonNull).forEach(votes::add);
            awaitedVotes.clear();
        }
        return votes.isEmpty() ? done() : done(strategy.aggregate(votes));
    }

    /**
     * The votes collected so far, and how many voters completed: when the voting is resumed, only the voters that
     * had not completed are invoked, so without them the votes would never be all in. The votes that are answers of
     * decision agents are saved in their persistable form, as the ones written to the scope are. The votes that are
     * still awaited are saved as the output keys of their voters, where they are read once they are there.
     */
    @Override
    public Map<String, Object> executionState() {
        if (completedCount == 0) {
            return Map.of();
        }
        Map<String, Object> state = new HashMap<>();
        state.put(COMPLETED_VOTERS_KEY, completedCount);
        state.put(
                VOTES_KEY, votes.stream().map(PersistedDecisionAnswers::toPersisted).toList());
        if (!awaitedVotes.isEmpty()) {
            state.put(AWAITED_VOTES_KEY, List.copyOf(awaitedVotes));
        }
        return state;
    }

    @Override
    public void restoreExecutionState(Map<String, Object> state) {
        if (state.get(COMPLETED_VOTERS_KEY) instanceof Number completedVoters) {
            this.completedCount = completedVoters.intValue();
        }
        if (state.get(VOTES_KEY) instanceof List<?> savedVotes) {
            savedVotes.forEach(vote -> this.votes.add(PersistedDecisionAnswers.fromPersisted(vote)));
        }
        if (state.get(AWAITED_VOTES_KEY) instanceof List<?> savedAwaitedVotes) {
            savedAwaitedVotes.forEach(key -> this.awaitedVotes.add(key.toString()));
        }
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.PARALLEL;
    }
}
