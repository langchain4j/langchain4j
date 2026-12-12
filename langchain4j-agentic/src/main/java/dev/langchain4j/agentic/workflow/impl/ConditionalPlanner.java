package dev.langchain4j.agentic.workflow.impl;

import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.planner.Action;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.workflow.ConditionalAgent;
import dev.langchain4j.agentic.workflow.ConditionalAgentInstance;

import java.util.List;
import java.util.Map;

public final class ConditionalPlanner implements Planner {

    private static final String SELECTED_AGENTS_KEY = "selected";

    private final List<ConditionalAgent> conditionalSubagents;

    // the ids of the agents selected by the conditions, saved once one of them completed: that agent may have
    // changed what the conditions read, so a planner resumed from there on does not evaluate them again. Until
    // then, and while the answer of a human is awaited, a resumed planner evaluates them again, since that answer
    // may change what they read
    private List<String> selectedAgentIds;
    private boolean selectedAgentCompleted;

    public ConditionalPlanner(List<ConditionalAgent> conditionalSubagents) {
        this.conditionalSubagents = conditionalSubagents;
    }

    public List<ConditionalAgent> conditionalSubagents() {
        return conditionalSubagents;
    }

    @Override
    public Action firstAction(PlanningContext planningContext) {
        List<AgentInstance> agentsToCall = selectedAgentIds != null
                ? conditionalSubagents.stream()
                        .flatMap(conditionalAgent -> conditionalAgent.agentInstances().stream())
                        .filter(agent -> selectedAgentIds.contains(agent.agentId()))
                        .toList()
                : conditionalSubagents.stream()
                        .filter(conditionalAgent ->
                                conditionalAgent.predicate().test(planningContext.agenticScope()))
                        .flatMap(conditionalAgent -> conditionalAgent.agentInstances().stream())
                        .toList();
        selectedAgentIds = agentsToCall.stream().map(AgentInstance::agentId).toList();
        return agentsToCall.isEmpty() ? done() : call(agentsToCall);
    }

    @Override
    public Map<String, Object> executionState() {
        return selectedAgentCompleted ? Map.of(SELECTED_AGENTS_KEY, selectedAgentIds) : Map.of();
    }

    @Override
    public void restoreExecutionState(Map<String, Object> state) {
        if (state.get(SELECTED_AGENTS_KEY) instanceof List<?> selected) {
            this.selectedAgentIds = selected.stream().map(Object::toString).toList();
            this.selectedAgentCompleted = true;
        }
    }

    @Override
    public Action nextAction(PlanningContext planningContext) {
        selectedAgentCompleted = !hasIncompleteSuspendedResponse(planningContext.agenticScope());
        return done();
    }

    private static boolean hasIncompleteSuspendedResponse(AgenticScope agenticScope) {
        return agenticScope.state().values().stream()
                .anyMatch(v -> v instanceof SuspendedResponse<?> sr && !sr.isDone());
    }

    @Override
    public AgenticSystemTopology topology() {
        return AgenticSystemTopology.ROUTER;
    }

    @Override
    public boolean terminated() {
        return true;
    }

    @Override
    public <T extends AgentInstance> T as(Class<T> agentInstanceClass, AgentInstance agentInstance) {
        if (agentInstanceClass != ConditionalAgentInstance.class) {
            throw new ClassCastException("Cannot cast to " + agentInstanceClass.getName() + ": incompatible type");
        }
        return (T) new DefaultConditionalAgentInstance(agentInstance, this);
    }

}
