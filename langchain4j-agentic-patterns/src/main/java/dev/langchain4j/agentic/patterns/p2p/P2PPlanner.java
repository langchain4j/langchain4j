package dev.langchain4j.agentic.patterns.p2p;

import static dev.langchain4j.agentic.internal.AgentUtil.hasSuspendedResponses;
import static dev.langchain4j.agentic.patterns.p2p.P2PAgent.P2P_REQUEST_KEY;
import static java.util.stream.Collectors.toMap;

import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.InitPlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgentInvocation;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.observability.api.listener.AiServiceResponseReceivedListener;
import dev.langchain4j.service.AiServices;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class P2PPlanner implements Planner {

    private static final Logger LOG = LoggerFactory.getLogger(P2PPlanner.class);

    private final ChatModel chatModel;
    private final int maxAgentsInvocations;
    private final BiPredicate<AgenticScope, Integer> exitCondition;

    private static final String INVOCATION_COUNTER_KEY = "invocationCounter";
    private static final String AGENTS_TO_RUN_KEY = "agentsToRun";

    private int invocationCounter = 0;
    private boolean resumed = false;

    private Map<String, AgentActivator> agentActivators;

    public P2PPlanner() {
        this(10);
    }

    public P2PPlanner(int maxAgentsInvocations) {
        this(maxAgentsInvocations, (scope, invocationsCounter) -> false);
    }

    public P2PPlanner(Predicate<AgenticScope> exitCondition) {
        this(10, exitCondition);
    }

    public P2PPlanner(int maxAgentsInvocations, Predicate<AgenticScope> exitCondition) {
        this(null, maxAgentsInvocations, exitCondition);
    }

    public P2PPlanner(int maxAgentsInvocations, BiPredicate<AgenticScope, Integer> exitCondition) {
        this(null, maxAgentsInvocations, exitCondition);
    }

    public P2PPlanner(ChatModel chatModel, int maxAgentsInvocations, Predicate<AgenticScope> exitCondition) {
        this(chatModel, maxAgentsInvocations, (scope, invocationsCounter) -> exitCondition.test(scope));
    }

    public P2PPlanner(ChatModel chatModel, int maxAgentsInvocations, BiPredicate<AgenticScope, Integer> exitCondition) {
        this.chatModel = chatModel;
        this.exitCondition = exitCondition;
        this.maxAgentsInvocations = maxAgentsInvocations;
    }

    @Override
    public void init(InitPlanningContext initPlanningContext) {
        this.agentActivators =
                initPlanningContext.subagents().stream().collect(toMap(AgentInstance::agentId, AgentActivator::new));
    }

    @Override
    public Action firstAction(PlanningContext planningContext) {
        if (resumed) {
            // the variables were extracted from the request before the interruption, and the agents that have to
            // run are the ones restored from the saved state
            return terminated(planningContext.agenticScope()) ? done() : nextCallAction(planningContext);
        }
        if (planningContext.agenticScope().hasState(P2P_REQUEST_KEY)) {
            String request = planningContext.agenticScope().readState(P2P_REQUEST_KEY, "");
            Collection<String> variableNames = this.agentActivators.values().stream()
                    .flatMap(agentActivator -> agentActivator.argumentNames().stream())
                    .distinct()
                    .toList();

            Map<String, String> vars =
                    createVariablesExtractorAgent(chatModel, planningContext).extractVariables(request, variableNames);
            LOG.info("Variables extracted from user's prompt: {}", vars);
            vars.forEach(planningContext.agenticScope()::writeState);
        }

        return nextCallAction(planningContext);
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        AgentInvocation lastInvocation = planningContext.previousAgentInvocation();
        AgentActivator lastExecutedAgent = agentActivators.get(lastInvocation.agentId());
        if (lastExecutedAgent != null) {
            lastExecutedAgent.finishExecution();
            // a skipped agent didn't change the state, so it doesn't activate other agents
            if (!lastInvocation.skipped()) {
                agentActivators.values().forEach(a -> a.onStateChanged(lastExecutedAgent.agent.outputKey()));
            }
        }

        // A parallel peer writes its output before notifying this planner. Wait for all the notifications
        // before testing a condition that might read a question another peer is about to publish.
        if (agentActivators.values().stream().anyMatch(AgentActivator::isExecuting)) {
            return noOp();
        }
        AgenticScope scope = planningContext.agenticScope();
        if (hasSuspendedResponses(scope)) {
            return suspend();
        }
        // Async peers notify on submission. Reading their output in the exit condition can still
        // discover a question, even though none was pending when the condition started.
        try {
            boolean finished = scope instanceof DefaultAgenticScope current
                    ? current.withSuspensionOnRead(() -> terminated(scope))
                    : terminated(scope);
            return finished ? done() : nextCallAction(planningContext);
        } catch (AgenticSystemSuspendedException e) {
            if (e.scope() != scope) {
                throw e;
            }
            return suspend();
        }
    }

    private Action nextCallAction(PlanningContext planningContext) {
        AgentInstance[] agentsToCall = agentActivators.values().stream()
                .filter(agentActivator -> agentActivator.canActivate(planningContext))
                .peek(AgentActivator::startExecution)
                .map(AgentActivator::agent)
                .toArray(AgentInstance[]::new);

        if (agentsToCall.length == 0 && agentActivators.values().stream().noneMatch(AgentActivator::isExecuting)) {
            LOG.info(
                    "No agent can be activated: agentic scope reached a stable state after {} invocations",
                    invocationCounter);
            return done();
        }

        invocationCounter += agentsToCall.length;
        return call(agentsToCall);
    }

    private boolean terminated(AgenticScope agenticScope) {
        return invocationCounter >= maxAgentsInvocations || exitCondition.test(agenticScope, invocationCounter);
    }

    private static class AgentActivator {
        private final AgentInstance agent;
        private final List<String> argumentNames;

        private volatile boolean executing = false;
        private volatile boolean shouldExecute = true;

        AgentActivator(AgentInstance agent) {
            this.agent = agent;
            this.argumentNames =
                    agent.arguments().stream().map(AgentArgument::name).toList();
        }

        private AgentInstance agent() {
            return agent;
        }

        private boolean canActivate(PlanningContext planningContext) {
            return !executing
                    && shouldExecute
                    && argumentNames.stream().allMatch(planningContext.agenticScope()::hasState)
                    && planningContext.isActive(agent);
        }

        private void startExecution() {
            LOG.info("Starting agent: {}", agent.agentId());
            shouldExecute = false;
            executing = true;
        }

        private void finishExecution() {
            LOG.info("Stopping agent: {}", agent.agentId());
            executing = false;
        }

        private boolean isExecuting() {
            return executing;
        }

        private void onStateChanged(String state) {
            boolean inputChanged = argumentNames.contains(state);
            // if the input changed, mark the agent to be executed again
            shouldExecute = shouldExecute || inputChanged;
        }

        private List<String> argumentNames() {
            return argumentNames;
        }

        /** An agent that was running when the state was saved did not complete, so it has to run again. */
        private boolean hasToRun() {
            return shouldExecute || executing;
        }

        private void restore(boolean hasToRun) {
            shouldExecute = hasToRun;
            executing = false;
        }
    }

    private static VariablesExtractorAgent createVariablesExtractorAgent(
            ChatModel chatModel, PlanningContext planningContext) {
        if (chatModel == null) {
            throw new IllegalArgumentException(
                    "ChatModel must be provided for P2PAgent to extract variables from user's prompt.");
        }
        // each response of the model is reported as soon as it is received, so also when it cannot be parsed
        AiServiceResponseReceivedListener responseListener =
                event -> planningContext.reportChatModelResponse(event.response());
        return AiServices.builder(VariablesExtractorAgent.class)
                .chatModel(chatModel)
                .registerListener(responseListener)
                .build();
    }

    /**
     * The agents that have to run, which are the ones whose inputs changed since their last run and the ones that
     * were running, and the invocations made by the agents that completed: the running ones are counted again when
     * they are invoked again.
     */
    @Override
    public Map<String, Object> executionState() {
        if (agentActivators == null) {
            return Map.of(INVOCATION_COUNTER_KEY, invocationCounter);
        }
        List<String> agentsToRun = agentActivators.entrySet().stream()
                .filter(entry -> entry.getValue().hasToRun())
                .map(Map.Entry::getKey)
                .toList();
        long running = agentActivators.values().stream()
                .filter(AgentActivator::isExecuting)
                .count();
        return Map.of(INVOCATION_COUNTER_KEY, (int) (invocationCounter - running), AGENTS_TO_RUN_KEY, agentsToRun);
    }

    @Override
    public void restoreExecutionState(Map<String, Object> state) {
        Object savedCounter = state.get(INVOCATION_COUNTER_KEY);
        if (savedCounter instanceof Number n) {
            this.invocationCounter = n.intValue();
        }
        if (state.get(AGENTS_TO_RUN_KEY) instanceof List<?> agentsToRun) {
            agentActivators.forEach((agentId, activator) -> activator.restore(agentsToRun.contains(agentId)));
            this.resumed = true;
        }
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.STAR;
    }
}
