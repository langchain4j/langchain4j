package dev.langchain4j.service.tool.loop;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.CompensatedToolExecution;
import dev.langchain4j.service.tool.ToolExecution;

/**
 * Receives tool loop events for one invocation after any corresponding {@link ToolExecutionObserver} callbacks.
 * The adapter handles model events directly and receives approval requests through {@link ToolLoopResult.Suspended}.
 * A callback failure fails the invocation unless it is already failing or canceled.
 * An existing failure remains primary. Cancellation remains the outcome even if a rollback
 * notification fails.
 * <p>
 * Tools can run concurrently on executor threads, so {@link #onBeforeToolExecution} and {@link #onToolExecuted}
 * can be called from several threads at once. Make the observer thread-safe.
 *
 * @since 1.26.0
 */
@Experimental
public interface ToolLoopObserver {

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
     * Called after the response passes the gatekeepers, any policy and approver decisions finish,
     * and the runner stores the AI message, before it starts any remaining calls.
     * A call announced while the response streams may start and report its execution events
     * before this notification. If the round suspends, the stored message already carries its
     * approval marker and this callback receives the original response. A failed decision stores
     * no message and skips this callback.
     * <p>
     * If this callback throws, the runner fails the round, compensates earlier successful tools
     * when enabled and stores results for unanswered calls. This also ends a pending suspension
     * so the conversation can continue without resuming it.
     * <p>
     * The notification occurs even when the tools return immediately. In that case,
     * {@link ToolLoopResult.ReturnedImmediately#finalResponse()} carries the response and
     * {@link ToolLoopResult#intermediateResponses()} excludes it.
     * Resuming a suspended round does not report its response a second time.
     * The runner does not call it once the invocation was canceled.
     *
     * @since 1.26.0
     */
    default void onIntermediateResponse(ChatResponse response) {}

    /**
     * Called after a compensating action finishes, including when it fails.
     * If cancellation interrupted output validation, the reported result explains the interruption
     * without exposing the tool output.
     * During cancellation, the runner logs a {@link VirtualMachineError} at ERROR and other
     * callback failures at WARN. It continues reporting rollback attempts and the run stays
     * canceled. Cleanup can finish after the run future completes.
     * <p>
     * For other rollbacks, the runner rethrows a {@link VirtualMachineError}. For other callback
     * failures it continues reporting the remaining attempts and adds the failures as suppressed exceptions to
     * the original error if the invocation is already failing. Otherwise it stores the round's
     * results and fails with the first callback failure, suppressing any others.
     *
     * @since 1.26.0
     */
    default void onToolCompensated(CompensatedToolExecution execution) {}
}
