package dev.langchain4j.service.tool.loop;

import dev.langchain4j.Experimental;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import dev.langchain4j.service.tool.ToolExecution;

/**
 * Observes tool execution across all invocations of an AI Service.
 * Register once with {@link ToolLoopConfig.Builder#toolExecutionObserver}.
 * The service receives each notification before the corresponding {@link ToolLoopObserver}
 * callback for the invocation. Calls may arrive concurrently.
 *
 * @since 1.26.0
 */
@Experimental
public interface ToolExecutionObserver {

    /**
     * Called just before a tool runs.
     *
     * @since 1.26.0
     */
    default void onBeforeToolExecution(BeforeToolExecution execution) {}

    /**
     * Called after a tool runs.
     *
     * @since 1.26.0
     */
    default void onToolExecuted(ToolExecution execution) {}

    /**
     * Called after registration of the round's compensable executions when a tool reports
     * an error or the round fails during a policy decision, approval, guardrail check,
     * {@link ToolLoopObserver#onIntermediateResponse} or tool execution.
     * A workflow can use this notification to roll back earlier executions.
     * If the model, gatekeeper, response listener or initial reply write fails, the runner skips this callback
     * and local compensation even if an eager tool also failed. Execution events still report each tool's
     * outcome, and successful compensable tools still register their actions.
     * A nonfatal exception from this callback does not interrupt rollback or result storage.
     * The runner suppresses it on an existing failure or reports it after settlement.
     *
     * @since 1.26.0
     */
    default void onToolExecutionError(InvocationContext context) {}

    /**
     * Reports a successful execution with an action that a workflow can retain for a later rollback.
     * A tool that succeeded is reported even if an output guardrail rewrote or rejected its result.
     * The execution carries the result as the tool returned it, before output guardrails.
     * If registration fails, the runner attempts the remaining registrations and stores the results.
     * Registration failure alone ends the invocation without rollback or a tool error notification.
     * Pass that execution to {@link ToolCompensatingAction#compensate} when rolling back
     * and wait for the returned future to complete before undoing the next execution.
     * {@link ToolLoopObserver#onToolCompensated} reports the outcome of a rollback by the runner.
     *
     * @since 1.26.0
     */
    default void onCompensableToolExecution(ToolExecution execution, ToolCompensatingAction action) {}
}
