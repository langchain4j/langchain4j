package dev.langchain4j.agentic.patterns.debate;

import static dev.langchain4j.agentic.internal.AgentUtil.intState;

import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgentInvocation;
import dev.langchain4j.agentic.scope.AgenticScope;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A debate planner that orchestrates iterative adversarial rounds among debater agents.
 * <p>
 * Debaters generate independent positions in parallel, then enter critique rounds where they see
 * each other's reasoning (via a {@code "debateContext"} scope key) and can revise their positions.
 * Rounds continue until the {@link ConvergenceStrategy} reports convergence or {@code maxRounds}
 * is reached, at which point the judge agent (the last registered subagent) renders a final verdict.
 * <p>
 * A debate suspended while its judge is running, for example because the judge waits for a human, resumes at the
 * judge when it is invoked again, so that the verdict is not lost. One interrupted in the middle of a round resumes
 * that round: the debaters that already spoke in it are not invoked again, and the others see the same context.
 */
public class DebatePlanner implements Planner {

    private static final Logger LOG = LoggerFactory.getLogger(DebatePlanner.class);

    public static final String DEBATE_CONTEXT_KEY = "debateContext";

    private static final int DEFAULT_MAX_ROUNDS = 3;

    private final int maxRounds;
    private final ConvergenceStrategy convergenceStrategy;

    private List<AgentInstance> debaters;
    private AgentInstance judge;

    private int currentRound = 1;
    private int completedInRound = 0;
    private final Map<String, Object> lastDebatersMessages = new HashMap<>();
    private boolean judgePhase = false;
    private boolean resumed = false;

    public DebatePlanner() {
        this(DEFAULT_MAX_ROUNDS, ConvergenceStrategy.unanimous());
    }

    public DebatePlanner(int maxRounds) {
        this(maxRounds, ConvergenceStrategy.unanimous());
    }

    public DebatePlanner(ConvergenceStrategy convergenceStrategy) {
        this(DEFAULT_MAX_ROUNDS, convergenceStrategy);
    }

    public DebatePlanner(int maxRounds, ConvergenceStrategy convergenceStrategy) {
        this.maxRounds = maxRounds;
        this.convergenceStrategy = convergenceStrategy;
    }

    @Override
    public void init(InitPlanningContext initPlanningContext) {
        List<AgentInstance> subagents = initPlanningContext.subagents();
        if (subagents.size() < 3) {
            throw new IllegalArgumentException(
                    "DebatePlanner requires at least 3 subagents (2 debaters + 1 judge), got " + subagents.size());
        }
        this.debaters = new ArrayList<>(subagents.subList(0, subagents.size() - 1));
        this.judge = subagents.get(subagents.size() - 1);
    }

    @Override
    public Action firstAction(PlanningContext planningContext) {
        if (judgePhase) {
            // a debate suspended while its judge was running, for instance because the judge waits for a human,
            // resumes at the judge: starting a new debate would skip the debaters that already ran and end it
            // before the judge has rendered its verdict
            LOG.info("Resuming the debate at the judge of round {}", currentRound);
            return call(judge);
        }
        if (resumed) {
            // the context of the round in progress is the one saved in the scope, and the debaters that already
            // completed in this round are removed from the action by the execution loop
            LOG.info("Resuming debate round {} with {} of {} debaters done", currentRound, completedInRound, debaters.size());
            return call(debaters);
        }
        planningContext.agenticScope().writeState(DEBATE_CONTEXT_KEY, "");
        LOG.info("Starting debate round 1 with {} debaters", debaters.size());
        return call(debaters);
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        AgentInvocation invocation = planningContext.previousAgentInvocation();
        if (judgePhase) {
            // the output of a skipped judge is the current value of its output key
            return done(invocation.output());
        }

        // a skipped debater keeps its position of the previous round, if any
        if (!invocation.skipped()) {
            lastDebatersMessages.put(invocation.agentName(), invocation.output());
        }
        completedInRound++;

        if (completedInRound < debaters.size()) {
            return noOp();
        }

        AgenticScope scope = planningContext.agenticScope();

        if (convergenceStrategy.hasConverged(lastDebatersMessages.values())) {
            LOG.info("Convergence reached after {} rounds", currentRound);
            judgePhase = true;
        }
        if (currentRound >= maxRounds) {
            LOG.info("Max rounds ({}) reached without convergence, invoking judge", maxRounds);
            judgePhase = true;
        }

        if (judgePhase) {
            writeDebateContext(scope);
            return call(judge);
        }

        currentRound++;
        completedInRound = 0;
        writeDebateContext(scope);
        LOG.info("Starting debate round {}", currentRound);
        return call(debaters);
    }

    private void writeDebateContext(AgenticScope scope) {
        String debatersContext = lastDebatersMessages.entrySet().stream()
                .map(e -> e.getKey() + ": \"" + e.getValue() + "\"")
                .collect(Collectors.joining("\n"));
        scope.writeState(DEBATE_CONTEXT_KEY, debatersContext);
    }

    @Override
    public Map<String, Object> executionState() {
        return Map.of(
                "currentRound", currentRound,
                "completedInRound", completedInRound,
                "judgePhase", judgePhase,
                "lastDebatersMessages", new HashMap<>(lastDebatersMessages));
    }

    @Override
    public void restoreExecutionState(Map<String, Object> state) {
        Object savedRound = state.get("currentRound");
        if (savedRound instanceof Number n) {
            this.currentRound = n.intValue();
            this.resumed = true;
        }
        this.completedInRound = intState(state, "completedInRound", completedInRound);
        Object savedJudgePhase = state.get("judgePhase");
        if (savedJudgePhase instanceof Boolean savedJudge) {
            this.judgePhase = savedJudge;
        }
        Object savedMessages = state.get("lastDebatersMessages");
        if (savedMessages instanceof Map<?, ?> messages) {
            messages.forEach((name, message) -> lastDebatersMessages.put(String.valueOf(name), message));
        }
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.STAR;
    }
}
