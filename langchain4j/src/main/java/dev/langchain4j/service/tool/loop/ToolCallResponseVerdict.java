package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;

/**
 * The decision of a gatekeeper about a complete response that requests tools.
 *
 * @since 1.26.0
 */
@Experimental
public sealed interface ToolCallResponseVerdict permits ProceedVerdict, FailVerdict {

    /**
     * Allows the next check or tool call policy decision.
     *
     * @since 1.26.0
     */
    static ToolCallResponseVerdict proceed() {
        return ProceedVerdict.INSTANCE;
    }

    /**
     * Completes the runner's future exceptionally with this exact instance, even when it is a
     * {@link java.util.concurrent.CompletionException}. The runner can add suppressed exceptions to it,
     * such as failures of tools that were already running. Create a new exception for each call.
     *
     * @since 1.26.0
     */
    static ToolCallResponseVerdict fail(RuntimeException error) {
        return new FailVerdict(error);
    }
}

record ProceedVerdict() implements ToolCallResponseVerdict {
    static final ProceedVerdict INSTANCE = new ProceedVerdict();
}

record FailVerdict(RuntimeException error) implements ToolCallResponseVerdict {
    FailVerdict {
        ensureNotNull(error, "error");
    }
}
