package dev.langchain4j.agentic.planner;

import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import java.util.List;
import java.util.Map;

/**
 * Decides which subagents an agentic system invokes, and in which order, through the {@link Action}s it returns.
 * <p>
 * The {@link AgentInstance#activationCondition() activation conditions} of the subagents are enforced when they are
 * invoked, so a planner never needs to check them: an inactive agent is skipped, and the planner receives an
 * invocation whose {@link dev.langchain4j.agentic.scope.AgentInvocation#skipped() skipped()} method returns
 * {@code true}. A planner selecting its candidates from the state of the scope can also use
 * {@link PlanningContext#isActive(AgentInstance)} to avoid selecting inactive agents, but it must handle skipped
 * invocations anyway, because the condition is evaluated again when the agent is invoked and the state can change in
 * between.
 * <p>
 * A planner that calls a model itself to decide what to do reports each response it receives through
 * {@link PlanningContext#reportChatModelResponse} or {@link PlanningContext#reportDecisionModelResponse}, so that
 * the listeners of its agent are notified of it and its token usage is counted on the invocation of that agent.
 * These calls belong in {@link #firstAction(PlanningContext)} and {@link #nextAction(PlanningContext)}: a model
 * called in {@link #init(InitPlanningContext)} cannot be reported, because the {@link InitPlanningContext} has no
 * such methods.
 */
public interface Planner {

    default void init(InitPlanningContext initPlanningContext) { }

    /**
     * Returns the planner's current execution state as a map of serializable values.
     * This state is persisted to the {@link AgenticScope} after each
     * agent invocation, enabling the planner to resume from the correct position after a crash.
     * It is also read right after {@link #firstAction(PlanningContext)} of a new invocation, before any agent
     * completed, so that an agentic system among the agents of that first action, which saves the scope at each of
     * its own steps when its store keeps checkpoints, saves the choice of this planner with them.
     * The state of an invocation that fails with an exception is discarded instead, so that the next invocation on
     * that scope is a new one, starting from {@link #firstAction(PlanningContext)} with no state to restore.
     * <p>
     * The returned state must be such that, when passed to {@link #restoreExecutionState(Map)} and
     * {@link #firstAction(PlanningContext)} is called, the planner produces the correct resume action.
     * <p>
     * Planners that keep no state of their own, like the parallel one, can use the default empty implementation.
     * <p>
     * A planner that calls several agents at once and chooses what comes next before the last of them completed,
     * by returning other agents to call from {@link #nextAction(PlanningContext)} when it is told of one of the
     * first ones, has to keep that choice in this state. The agents it returns then are invoked only once the
     * agents called together have all completed, and until then that action is not saved anywhere else. When the
     * agentic system is suspended or interrupted in the meantime, the resumed planner is told only of the agents
     * that it was not told of yet, so the agents chosen before are invoked only if the planner returns them again
     * from the state it restored.
     * <p>
     * The maps, lists and sets in the returned state are copied when it is read, so they can be the ones that the
     * planner works with. Any other mutable value has to be copied by the planner.
     *
     * @return a map of state entries to persist, or an empty map if no state needs saving
     */
    default Map<String, Object> executionState() {
        return Map.of();
    }

    /**
     * Restores the planner's execution state from a previously saved map.
     * Called by the execution loop before {@link #firstAction(PlanningContext)} when recovering
     * from a persisted scope.
     * <p>
     * The state restored can be the one of a planner whose agents had all completed: its completion is recorded
     * with its result only when that result can be read back from a saved scope. A planner that computes its result
     * itself then has to return it from {@link #firstAction(PlanningContext)} with {@link #done(Object)}, since an
     * action calling agents that all completed is completed by the execution loop without a result.
     *
     * @param state the previously saved execution state
     */
    default void restoreExecutionState(Map<String, Object> state) { }

    /**
     * Returns the first action to execute when the planner starts (or resumes).
     * Defaults to delegating to {@link #nextAction(PlanningContext)}.
     *
     * @param planningContext the current planning context
     * @return the first action to execute
     */
    default Action firstAction(PlanningContext planningContext) {
        return nextAction(planningContext);
    }

    /**
     * Returns the topology of the agentic system managed by this planner.
     *
     * @return the topology (defaults to {@link AgenticSystemTopology#SEQUENCE})
     */
    default AgenticSystemTopology topology() {
        return AgenticSystemTopology.SEQUENCE;
    }

    /**
     * Determines the next action to execute based on the result of the previous agent invocation.
     * <p>
     * An agent can leave in the scope a response that suspends the agentic system until somebody completes it with
     * {@link AgenticScope#completePendingResponse(String, Object) completePendingResponse}, like the question of a
     * human-in-the-loop step that is not answered yet. Reading such a response from the scope, with one of its
     * {@code readState} methods, throws an {@link AgenticSystemSuspendedException} instead of waiting for the answer, also inside a condition given by the user of the planner, like the exit condition
     * of a loop or the goal of a goal oriented pattern.
     * A planner that evaluates such a condition, or that reads the state itself to decide, can let that exception
     * out of this method. The agentic system is suspended, with the planner in the state it had after
     * the last call of this method that returned, or of {@link #firstAction(PlanningContext)} when none did,
     * whatever it changed since. When the system is resumed, the new planner has to return the action calling the
     * agent that just completed again from {@link #firstAction(PlanningContext)}: the agents of that action that had
     * completed are not invoked again, and this method is called for each of them that the planner could not be told
     * of, so that it decides with the answer. The ones that the resumed planner does not call again are forgotten,
     * and a warning naming them is logged: the planner is never told that they completed, and they are invoked
     * again if it calls them later.
     * <p>
     * A planner whose {@link #firstAction(PlanningContext)} would not return that action again, like one that
     * chooses its agents from what the scope holds, catches the exception instead: it takes note of the agent that
     * completed, returns {@link #suspend()}, and decides in the {@link #firstAction(PlanningContext)} of the
     * planner that is resumed, from the state that it then returns from {@link #executionState()}. A planner that
     * reads nothing of the state to decide has nothing to do: the execution loop suspends the agentic system by
     * itself before it invokes another agent.
     *
     * @param planningContext the current planning context, including the previous agent's result
     * @return the next action to execute
     */
    Action nextAction(PlanningContext planningContext);

    /**
     * Returns {@code true} if the planner has reached a terminal state and will not
     * produce further actions.
     *
     * @return {@code true} if the planner is terminated
     */
    default boolean terminated() {
        return false;
    }

    /**
     * Returns a no-op action that yields control without invoking any agent.
     * <p>
     * It is meant for a planner that called several agents at once and is waiting for the others to complete: the
     * action that one of them returns later is the one executed. When no agent of this planner is running anymore,
     * nothing can provide another action, so a planner that returns no agent to invoke without being done fails the
     * invocation with an {@link IllegalStateException}.
     *
     * @return a no-op action
     */
    default Action noOp() {
        return Action.NoOpAction.INSTANCE;
    }

    /**
     * Returns an action that invokes the given agents. Multiple agents are dispatched in parallel.
     *
     * @param agents the agents to invoke
     * @return an agent call action
     */
    default Action call(AgentInstance... agents) {
        return new Action.AgentCallAction(agents);
    }

    /**
     * Returns an action that invokes the given agents. Multiple agents are dispatched in parallel.
     *
     * @param agents the agents to invoke
     * @return an agent call action
     */
    default Action call(List<AgentInstance> agents) {
        return call(agents.toArray(new AgentInstance[0]));
    }

    /**
     * Returns an action signaling that the planner has completed with no explicit result.
     *
     * @return a done action
     */
    default Action done() {
        return Action.DoneAction.INSTANCE;
    }

    /**
     * Returns an action signaling that the planner has completed with the given result.
     *
     * @param result the result value
     * @return a done action carrying the result
     */
    default Action done(Object result) {
        return new Action.DoneWithResultAction(result);
    }

    /**
     * Returns an action signaling that the agentic system should suspend.
     * The execution loop will checkpoint the scope state and release the calling thread.
     * <p>
     * This is what a planner returns from {@link #nextAction(PlanningContext)} when it has taken note of the agent
     * that completed and cannot decide yet, because the scope holds a response that is still to be completed, like
     * the answer of a human, and its decision depends on a condition that can read it. The agentic system is
     * resumed by the next call of its root agent: a new planner is given the state that this one returned from
     * {@link #executionState()}, which has to tell that it was waiting, and is asked for its
     * {@link #firstAction(PlanningContext)}, where it decides with the answer. A planner that is told again of the
     * agent that completed when it is resumed, see {@link #nextAction(PlanningContext)}, does not need it.
     *
     * @return a suspend action
     */
    default Action suspend() {
        return Action.SuspendAction.INSTANCE;
    }

    default <T extends AgentInstance> T as(Class<T> agentInstanceClass, AgentInstance agentInstance) {
        throw new ClassCastException("Cannot cast to " + agentInstanceClass.getName() + ": incompatible type");
    }
}
