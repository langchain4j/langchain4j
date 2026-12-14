package dev.langchain4j.service.tool.loop;

import dev.langchain4j.Experimental;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;

/**
 * Selects the contracts used for policy and approver decisions, chat memory and tools.
 * The profile is independent of how the invoker delivers model responses. Dependencies
 * must implement the selected methods, including the asynchronous methods when selected.
 *
 * @since 1.26.0
 */
@Experimental
public sealed interface ToolLoopExecutionProfile permits ToolLoopOperations {

    /**
     * Uses {@code decide}, {@code add} and {@code execute} for blocking invocations.
     * Eager starts require a configured tool executor.
     *
     * @since 1.26.0
     */
    static ToolLoopExecutionProfile sync() {
        return Sync.INSTANCE;
    }

    /**
     * Uses {@code decideAsync}, {@code addAsync} and {@code executeAsync} for futures and publishers.
     * Eager starts use the configured tool executor or the default executor.
     *
     * @since 1.26.0
     */
    static ToolLoopExecutionProfile async() {
        return Async.INSTANCE;
    }

    /**
     * Uses {@code decideAsync} for policies and approvers with synchronous {@code add} and
     * {@code execute} for token streams. Eager starts require a configured tool executor.
     *
     * @since 1.26.0
     */
    static ToolLoopExecutionProfile asyncDecisionsOnly() {
        return AsyncDecisionsOnly.INSTANCE;
    }
}

sealed interface ToolLoopOperations extends ToolLoopExecutionProfile permits Sync, Async, AsyncDecisionsOnly {

    default ToolArgumentsErrorHandler defaultArgumentsErrorHandler() {
        return ToolArgumentsErrorHandler.failInvocation();
    }

    default ToolExecutionErrorHandler defaultExecutionErrorHandler() {
        return ToolExecutionErrorHandler.sendExceptionMessageToLlm();
    }
}

enum Sync implements ToolLoopOperations {
    INSTANCE
}

enum AsyncDecisionsOnly implements ToolLoopOperations {
    INSTANCE
}

enum Async implements ToolLoopOperations {
    INSTANCE;

    @Override
    public ToolArgumentsErrorHandler defaultArgumentsErrorHandler() {
        return ToolArgumentsErrorHandler.sendExceptionMessageToLlm();
    }

    @Override
    public ToolExecutionErrorHandler defaultExecutionErrorHandler() {
        return ToolExecutionErrorHandler.failInvocationUnlessVisibleToLlm();
    }
}
