package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import java.util.function.BiConsumer;

/**
 * Receives complete tool calls announced through {@link ToolLoopModelRequest#announce}
 * while the model response is streaming.
 *
 * @since 1.26.0
 */
@Experimental
@FunctionalInterface
public interface ToolCallAnnouncer {

    /**
     * Reports one complete call. The runner decides whether the call can start eagerly.
     *
     * @param position the zero-based position among the calls of this response
     * @param call the announced tool call
     * @since 1.26.0
     */
    void announce(int position, ToolExecutionRequest call);

    /**
     * Adapts an existing callback for streamed tool calls.
     *
     * @param consumer the callback that receives the position and call
     * @return an announcer that delegates to the callback
     * @throws IllegalArgumentException if the callback is {@code null}
     * @since 1.26.0
     */
    static ToolCallAnnouncer from(BiConsumer<Integer, ToolExecutionRequest> consumer) {
        return ensureNotNull(consumer, "consumer")::accept;
    }
}
