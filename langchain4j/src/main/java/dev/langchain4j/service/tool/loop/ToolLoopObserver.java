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
     * Called when a response requests tools and the conversation continues.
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
