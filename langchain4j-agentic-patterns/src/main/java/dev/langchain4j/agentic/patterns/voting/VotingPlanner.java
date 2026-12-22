package dev.langchain4j.agentic.patterns.voting;

import static dev.langchain4j.agentic.internal.AgentUtil.awaitAsyncOutputs;
import static dev.langchain4j.agentic.internal.AgentUtil.hasSuspendedResponses;

import dev.langchain4j.agentic.internal.DelayedResponse;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgentInvocation;
import dev.langchain4j.agentic.scope.PersistedDecisionAnswers;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class VotingPlanner implements Planner {

    private static final String COMPLETED_VOTERS_KEY = "completedVoters";
    private static final String PENDING_VOTES_KEY = "pendingVotes";
    private static final String VOTES_KEY = "votes";

    private final VotingStrategy strategy;

    private List<AgentInstance> subagents;
    private int completedCount;
    private final List<Object> votes = new ArrayList<>();
    private final Map<String, String> pendingVotes = new HashMap<>();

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
            // resumed once all the voters had voted, with a result that could not be saved with its completion
            return doneWithTheVotes(planningContext);
        }
        return call(subagents);
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        AgentInvocation invocation = planningContext.previousAgentInvocation();
        // a skipped voter didn't vote
        if (!invocation.skipped()) {
            String key = subagents.stream()
                    .filter(agent -> agent.agentId().equals(invocation.agentId()))
                    .filter(agent ->
                            agent.outputKey() != null && !agent.outputKey().isBlank())
                    .filter(agent -> agent.async()
                            || planningContext.agenticScope().state().get(agent.outputKey())
                                    instanceof SuspendedResponse<?>)
                    .map(AgentInstance::outputKey)
                    .findFirst()
                    .orElse(null);
            if (key != null) {
                // Keep the position of the vote across a restart, even when the provider is still running.
                pendingVotes.put(Integer.toString(votes.size()), key);
                votes.add(DelayedResponse.PENDING);
            } else {
                votes.add(invocation.output());
            }
        }
        completedCount++;

        if (completedCount < subagents.size()) {
            return noOp();
        }

        return doneWithTheVotes(planningContext);
    }

    private Action doneWithTheVotes(PlanningContext planningContext) {
        if (!pendingVotes.isEmpty()) {
            var scope = planningContext.agenticScope();
            awaitAsyncOutputs(scope, pendingVotes.values());
            if (hasSuspendedResponses(scope)) {
                return suspend();
            }
            pendingVotes.forEach((index, key) -> votes.set(Integer.parseInt(index), scope.readState(key)));
            pendingVotes.clear();
        }
        return votes.isEmpty() ? done() : done(strategy.aggregate(votes));
    }

    /**
     * The votes collected so far, and how many voters completed: when the voting is resumed, only the voters that
     * had not completed are invoked, so without them the votes would never be all in. The votes that are answers of
     * decision agents are saved in their persistable form, as the ones written to the scope are.
     */
    @Override
    public Map<String, Object> executionState() {
        return completedCount == 0
                ? Map.of()
                : Map.of(
                        COMPLETED_VOTERS_KEY,
                        completedCount,
                        PENDING_VOTES_KEY,
                        Map.copyOf(pendingVotes),
                        VOTES_KEY,
                        votes.stream()
                                .map(PersistedDecisionAnswers::toPersisted)
                                .toList());
    }

    @Override
    public void restoreExecutionState(Map<String, Object> state) {
        if (state.get(COMPLETED_VOTERS_KEY) instanceof Number completedVoters) {
            this.completedCount = completedVoters.intValue();
        }
        if (state.get(PENDING_VOTES_KEY) instanceof Map<?, ?> pending) {
            pending.forEach((index, key) -> pendingVotes.put(index.toString(), key.toString()));
        }
        if (state.get(VOTES_KEY) instanceof List<?> savedVotes) {
            savedVotes.forEach(vote -> this.votes.add(PersistedDecisionAnswers.fromPersisted(vote)));
        }
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.PARALLEL;
    }
}
