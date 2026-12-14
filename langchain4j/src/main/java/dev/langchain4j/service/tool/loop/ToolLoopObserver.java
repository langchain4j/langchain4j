package dev.langchain4j.service.tool.loop;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.CompensatedToolExecution;
import dev.langchain4j.service.tool.ToolExecution;

/**
 * Receives tool loop events for one invocation after any corresponding {@link ToolExecutionObserver} callbacks.
 * The adapter handles model events directly and receives approval requests through {@link ToolLoopResult.Suspended}.
 * A callback failure fails the invocation. If the invocation is already failing, its original
 * failure remains primary.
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
     * and the runner stores the AI message, before executing the calls. If the round suspends,
     * the stored message already carries its approval marker and this callback receives the original
     * response. A failed decision stores no message and skips this callback.
     * <p>
     * If this callback throws, the runner fails the round, compensates earlier successful tools
     * when enabled and stores results for unanswered calls. This also ends a pending suspension
     * so the conversation can continue without resuming it.
     * <p>
     * The notification occurs even when the tools return immediately. In that case,
     * {@link ToolLoopResult.ReturnedImmediately#finalResponse()} carries the response and
     * {@link ToolLoopResult#intermediateResponses()} excludes it.
     * Resuming a suspended round does not report its response a second time.
     *
     * @since 1.26.0
     */
    default void onIntermediateResponse(ChatResponse response) {}

    /**
     * Called after a compensating action finishes, including when it fails.
     * If this callback throws, the runner continues reporting the other rollback attempts.
     * When the invocation is already failing, the runner adds these callback failures as
     * suppressed exceptions to the original error. Otherwise it stores the round's results
     * and fails with the first callback failure, suppressing any others.
     *
     * @since 1.26.0
     */
    default void onToolCompensated(CompensatedToolExecution execution) {}
}
