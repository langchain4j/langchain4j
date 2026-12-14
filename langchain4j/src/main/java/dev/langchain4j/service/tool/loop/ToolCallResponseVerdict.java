package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;

/**
 * The decision of a gatekeeper about a complete response that requests tools.
 *
 * @since 1.26.0
 */
@Experimental
public sealed interface ToolCallResponseVerdict permits Proceed, Failure {

    /**
     * Allows the next check or tool call policy decision.
     *
     * @since 1.26.0
     */
    static ToolCallResponseVerdict proceed() {
        return Proceed.INSTANCE;
    }

    /**
     * Fails the run with the supplied exception as its original cause.
     *
     * @since 1.26.0
     */
    static ToolCallResponseVerdict fail(RuntimeException error) {
        return new Failure(error);
    }
}

record Proceed() implements ToolCallResponseVerdict {
    static final Proceed INSTANCE = new Proceed();
}

record Failure(RuntimeException error) implements ToolCallResponseVerdict {
    Failure {
        ensureNotNull(error, "error");
    }
}
