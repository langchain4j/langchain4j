package dev.langchain4j.agentic.observability;

import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.planner.PlanningContext;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.observability.api.listener.AiServiceListener;
import java.util.List;

/**
 * Listener interface for monitoring agent invocations.
 * <p>
 * Each invocation of an agent started by {@link #beforeAgentInvocation(AgentRequest)} is ended by exactly one of
 * {@link #afterAgentInvocation(AgentResponse)}, {@link #onAgentInvocationError(AgentInvocationError)} or
 * {@link #onAgentInvocationSuspended(AgentInvocationSuspended)}, and all of them, together with the
 * {@link AgentAiServiceEvent}s and {@link PlannerModelResponse}s of that invocation, carry the same invocation id.
 * The invocation of an agent returning a {@code TokenStream} ends when it returns the stream: when the workflow
 * invoking it then reads the stream and this fails, the failure is also reported to
 * {@link #onAgentInvocationError(AgentInvocationError)}, with the same id.
 */
public interface AgentListener {

    default void beforeAgentInvocation(AgentRequest agentRequest) {}

    default void afterAgentInvocation(AgentResponse agentResponse) {}

    default void onAgentInvocationError(AgentInvocationError agentInvocationError) {}

    /**
     * Called when an invocation of an agent ends because it suspended the agentic system, waiting for a pending
     * response like the one of a human in the loop: the agent threw the suspension itself, or it is a workflow
     * containing the suspended step. The root agent of the agentic system ends its invocation this way right before
     * {@link #onAgenticSystemSuspended(AgenticScope)} is called for the same suspension.
     */
    default void onAgentInvocationSuspended(AgentInvocationSuspended agentInvocationSuspended) {}

    /**
     * Called when an agent is skipped instead of being invoked, because its activation condition is false or because
     * it is optional and one of its arguments is missing. A skipped agent is not followed by any other callback.
     */
    default void onAgentSkipped(AgentSkipped agentSkipped) {}

    default void afterAgenticScopeCreated(AgenticScope agenticScope) {}

    default void beforeAgenticScopeDestroyed(AgenticScope agenticScope) {}

    /**
     * Invoked after an {@link AgenticScope} was rolled back to one of its checkpoints with
     * {@link AgenticScope#rollback(long)}: its content is the one of that checkpoint, and the next call of the root
     * agent with its memory id goes on from there. It is invoked once the rolled back scope is saved, and before the
     * chat memories of the agents are written back, so also when one of them then cannot be written and the rollback
     * throws. A scope created by {@link AgenticScope#fork(long, Object)} is notified with
     * {@link #afterAgenticScopeCreated(AgenticScope)} instead.
     *
     * @param agenticScope the scope that was rolled back
     * @param checkpoint the {@link AgenticScopeCheckpoint.Event#ROLLED_BACK} checkpoint recording the rollback, whose
     *        {@link AgenticScopeCheckpoint#source() source} is the checkpoint rolled back to
     */
    default void afterAgenticScopeRolledBack(AgenticScope agenticScope, AgenticScopeCheckpoint checkpoint) {}

    default void onAgenticSystemSuspended(AgenticScope agenticScope) {}

    default void beforeAgentToolExecution(BeforeAgentToolExecution beforeAgentToolExecution) {}

    default void afterAgentToolExecution(AfterAgentToolExecution afterAgentToolExecution) {}

    /**
     * Called for each event fired by the AI Service of an LLM-based agent while it is invoked, from the
     * {@code AiServiceStartedEvent} to the completion, error or cancellation of the AI Service invocation, including
     * the requests sent to the model, the responses received from it and the tool executions.
     * It is not called for the {@code AiServiceInvocationSummaryEvent}, which only aggregates these same events.
     */
    default void onAgentAiServiceEvent(AgentAiServiceEvent agentAiServiceEvent) {}

    /**
     * Called each time the planner of an agent, like a supervisor, a decision router or a custom {@link Planner},
     * receives the response of a model that it called itself to decide what to do, as reported by the planner through
     * the {@link PlanningContext#reportChatModelResponse reportChatModelResponse} or
     * {@link PlanningContext#reportDecisionModelResponse reportDecisionModelResponse} method of its
     * {@code PlanningContext}. The notification carries that response, which is a chat response or a decision
     * response with its answers and their probabilities, together with its token usage and its model name. The model
     * calls of the subagents are not notified here, but by their own invocations.
     * It is called on the thread running the planner, before the planner acts on the response, so also when the
     * invocation of the agent later fails.
     */
    default void onPlannerModelResponse(PlannerModelResponse plannerModelResponse) {}

    /**
     * Indicates whether this listener should be used only to the agent where it is registered (default)
     * or also inherited by its subagents.
     *
     * @return true if the listener should be inherited by sub-agents, false otherwise
     */
    default boolean inheritedBySubagents() {
        return false;
    }

    /**
     * Creates an {@link AgentListener} that notifies the given {@link AiServiceListener}s of the
     * {@linkplain #onAgentAiServiceEvent(AgentAiServiceEvent) AI Service events} of the agent it is registered on,
     * so that listeners written for AI Services can be reused for agents. As an AI Service does, it notifies each
     * listener only of the events of its {@link AiServiceListener#getEventClass() event class}, and a listener that
     * throws is logged without preventing the others from being notified.
     *
     * @param inheritedBySubagents whether the listener is also inherited by the subagents of the agent it is
     *                             registered on, see {@link #inheritedBySubagents()}
     * @param aiServiceListeners the listeners to notify, none of them listening to the
     *                           {@code AiServiceInvocationSummaryEvent}, which is not notified to agent listeners
     * @return the agent listener
     * @throws IllegalArgumentException if one of the listeners listens to the {@code AiServiceInvocationSummaryEvent}
     */
    static AgentListener forAiServiceListeners(
            boolean inheritedBySubagents, AiServiceListener<?>... aiServiceListeners) {
        return new AiServiceListenersAgentListener(inheritedBySubagents, List.of(aiServiceListeners));
    }
}
