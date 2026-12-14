package dev.langchain4j.service.tool.loop;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.CompensatedToolExecution;
import dev.langchain4j.service.tool.ToolExecution;

/**
 * Receives tool loop events for one invocation after any corresponding {@link ToolExecutionObserver} callbacks.
 * The adapter handles model events directly and receives approval requests through {@link ToolLoopResult.Suspended}.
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
     * Called after the runner stores a response that requests tools and before it decides or executes
     * the calls. The notification occurs even when the tools return immediately. In that case,
     * {@link ToolLoopResult.ReturnedImmediately#finalResponse()} carries the response and
     * {@link ToolLoopResult#intermediateResponses()} excludes it.
     * Resuming a suspended round does not report its response a second time.
     *
     * @since 1.26.0
     */
    default void onIntermediateResponse(ChatResponse response) {}

    /**
     * Called after a compensating action finishes, including when it fails.
     *
     * @since 1.26.0
     */
    default void onToolCompensated(CompensatedToolExecution execution) {}
}
