package dev.langchain4j.agentic.patterns.voting;

import static dev.langchain4j.internal.Utils.isNullOrBlank;

import dev.langchain4j.agentic.internal.DelayedResponse;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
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
        subagents.stream().filter(VotingPlanner::canVoteLater).forEach(this::checkOutputKey);
    }

    /**
     * Whether the vote of the given voter can arrive after the planner is told that it was invoked: it runs
     * asynchronously, or it asks a human.
     */
    private static boolean canVoteLater(AgentInstance voter) {
        return voter.async() || voter.topology() == AgenticSystemTopology.HUMAN_IN_THE_LOOP;
    }

    /**
     * A vote that arrives later is read from the output key of its voter, which then has to hold nothing else.
     */
    private void checkOutputKey(AgentInstance voter) {
        String outputKey = voter.outputKey();
        if (isNullOrBlank(outputKey)) {
            throw new AgenticSystemConfigurationException("The voter '" + voter.name() + "' of a VotingPlanner is"
                    + " asynchronous or asks a human, so its vote can arrive later, and it has no output key where"
                    + " the planner can read that vote when it arrives: declare an output key on that voter");
        }
        subagents.stream()
                .filter(other -> other != voter && outputKey.equals(other.outputKey()))
                .findFirst()
                .ifPresent(other -> {
                    throw new AgenticSystemConfigurationException("The voter '" + voter.name() + "' of a"
                            + " VotingPlanner is asynchronous or asks a human, so its vote can arrive later, and it"
                            + " has the output key '" + outputKey + "', where the planner reads that vote when it"
                            + " arrives, in common with the voter '" + other.name() + "': one of the two votes would"
                            + " be lost and the other one counted twice, so give each of them its own output key");
                });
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
        // a skipped voter didn't vote, and neither did one that returned no value
        if (!invocation.skipped()) {
            String awaitedVote = awaitedVoteKey(planningContext.agenticScope(), invocation);
            if (awaitedVote != null) {
                awaitedVotes.add(awaitedVote);
            } else {
                Object vote = invocation.output();
                if (DelayedResponse.PENDING.equals(vote) || vote instanceof DelayedResponse<?>) {
                    throw new IllegalStateException("The vote of the voter '" + invocation.agentName() + "' is not"
                            + " available yet, but the voter has no output key where VotingPlanner can read it when"
                            + " it arrives: declare an output key on every voter whose vote can be delayed");
                }
                if (vote != null) {
                    votes.add(vote);
                }
            }
        }
        completedCount++;

        if (completedCount < subagents.size()) {
            return noOp();
        }

        return countVotes(planningContext.agenticScope());
    }

    /**
     * @return the output key of the voter of the given invocation, when it holds a response, in which case the
     *         output of the invocation is not the vote: the response is still to be completed, or it is the one of a
     *         voter running asynchronously that completed in the meantime, whose result can be a question that a
     *         human has still to answer
     */
    private String awaitedVoteKey(AgenticScope agenticScope, AgentInvocation invocation) {
        return subagents.stream()
                .filter(voter -> voter.agentId().equals(invocation.agentId()))
                .map(AgentInstance::outputKey)
                .filter(key -> !isNullOrBlank(key) && agenticScope.state().get(key) instanceof DelayedResponse<?>)
                .findFirst()
                .orElse(null);
    }

    /**
     * Counts the votes, once all the voters completed. While a vote is the answer that a human has still to give
     * the voting suspends, and counts them when it is resumed. The vote of a voter that is still running
     * asynchronously is waited for, as the result of an asynchronous agent is wherever it is read. A vote completed
     * with no value is no vote.
     */
    private Action countVotes(AgenticScope agenticScope) {
        if (!awaitedVotes.isEmpty()) {
            if (awaitedVotes.stream()
                    .anyMatch(key ->
                            agenticScope.state().get(key) instanceof SuspendedResponse<?> vote && !vote.isDone())) {
                // at once, without waiting for the voters still running
                return suspend();
            }
            List<Object> arrivedVotes;
            try {
                arrivedVotes = awaitedVotes.stream().map(agenticScope::readState).toList();
            } catch (AgenticSystemSuspendedException e) {
                // the result of a voter running asynchronously is a question still to be answered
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
