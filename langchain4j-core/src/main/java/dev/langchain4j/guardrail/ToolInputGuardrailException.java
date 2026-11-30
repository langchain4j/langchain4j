package dev.langchain4j.guardrail;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Exception thrown when a fatal {@link ToolInputGuardrail} failure aborts the AI service invocation.
 * It is thrown before a tool is executed, so the tool was not executed.
 * <p>
 *     This class is not intended to be thrown within guardrail implementations. It is for the framework only. It is ok to catch it.
 * </p>
 *
 * @since 1.25.0
 */
@Experimental
public final class ToolInputGuardrailException extends GuardrailException {

    private final @Nullable ToolExecutionRequest toolExecutionRequest;

    /**
     * Creates the exception with a message.
     *
     * @param message the message
     */
    public ToolInputGuardrailException(String message) {
        this(message, null, null);
    }

    /**
     * Creates the exception with a message and a cause.
     *
     * @param message the message
     * @param cause the cause, or {@code null} when there is none
     */
    public ToolInputGuardrailException(String message, @Nullable Throwable cause) {
        this(message, cause, null);
    }

    private ToolInputGuardrailException(
            String message, @Nullable Throwable cause, @Nullable ToolExecutionRequest toolExecutionRequest) {
        super(message, cause);
        this.toolExecutionRequest = toolExecutionRequest;
    }

    /**
     * Gets the tool call that the failure stopped: its id, the name of the tool and its arguments, as the failing
     * guardrail validated them: after the rewrites of the guardrails that ran before it (the arguments the LLM sent if
     * none of them rewrote them). The tool was not executed, but the framework reports the rejected call with these
     * arguments, as it does for a non-fatal failure (see {@link ToolInputGuardrailResult#rewrittenArguments()}).
     * <p>
     *     With several tool calls in one response of the LLM, or a guardrail that applies to every tool, it tells which
     *     call failed. The message names the tool, but not the arguments, which can hold user data.
     * </p>
     *
     * @return the tool call, or empty if the exception was not thrown by a {@link ToolInputGuardrailExecutor}
     */
    public Optional<ToolExecutionRequest> toolExecutionRequest() {
        return Optional.ofNullable(toolExecutionRequest);
    }

    /**
     * A copy of this exception with another message and the tool call it stopped, with the same cause, stack trace
     * and suppressed exceptions, for the executor to throw instead of this one.
     */
    ToolInputGuardrailException withToolExecutionRequest(String message, ToolExecutionRequest toolExecutionRequest) {
        var copy = new ToolInputGuardrailException(message, getCause(), toolExecutionRequest);
        copy.setStackTrace(getStackTrace());

        for (Throwable suppressed : getSuppressed()) {
            copy.addSuppressed(suppressed);
        }
        return copy;
    }
}
