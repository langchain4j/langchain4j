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
     * Called when a round reports a tool execution error or fails.
     * A workflow can use this notification to roll back earlier executions.
     *
     * @since 1.26.0
     */
    default void onToolExecutionError(InvocationContext context) {}

    /**
     * Reports a successful execution with an action that a workflow can retain for a later rollback.
     * The execution carries the result as the tool returned it, before output guardrails.
     * Pass that execution to {@link ToolCompensatingAction#compensate} when rolling back
     * and wait for the returned future to complete before undoing the next execution.
     * {@link ToolLoopObserver#onToolCompensated} reports the outcome of a rollback by the runner.
     *
     * @since 1.26.0
     */
    default void onCompensableToolExecution(ToolExecution execution, ToolCompensatingAction action) {}
}
