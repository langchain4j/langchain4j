package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import java.util.function.Function;

/**
 * Handles a call to a tool whose name the runner does not recognize.
 *
 * @since 1.26.0
 */
@Experimental
@FunctionalInterface
public interface UnknownToolHandler {

    /**
     * Supplies a result for the unknown tool call or throws an exception to fail the invocation.
     *
     * @param request the call to the unknown tool
     * @return the tool result to send back to the model
     * @since 1.26.0
     */
    ToolExecutionResultMessage handle(ToolExecutionRequest request);

    /**
     * Adapts an existing AI Service strategy for hallucinated tool names.
     *
     * @param handler the function that handles unknown tool calls
     * @return a handler that delegates to the function
     * @throws IllegalArgumentException if the function is {@code null}
     * @since 1.26.0
     */
    static UnknownToolHandler from(Function<ToolExecutionRequest, ToolExecutionResultMessage> handler) {
        return ensureNotNull(handler, "handler")::apply;
    }
}
