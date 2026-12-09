package dev.langchain4j.service.tool;

import dev.langchain4j.Experimental;
import dev.langchain4j.invocation.InvocationContext;
import java.util.concurrent.CompletableFuture;

/**
 * The compensating action of a tool: it undoes an execution of the tool that succeeded.
 * A {@link ToolExecutor} supplies the one of its tool with {@link ToolExecutor#compensatingAction()}.
 *
 * @since 1.25.0
 */
@Experimental
@FunctionalInterface
public interface ToolCompensatingAction {

    /**
     * Undoes an execution of the tool.
     * <p>
     * The rollback waits until the returned future completes before it runs the next compensating action.
     * Implementations must report every failure by returning a failed future ({@code CompletableFuture.failedFuture(e)}),
     * never {@code null}. A thrown exception is treated the same way: the compensating action fails,
     * but the other compensating actions still run.
     *
     * @param toolExecution     the execution to undo, with the request the tool was executed with and the result it
     *                          returned
     * @param invocationContext the context of the AI Service invocation that executed the tool
     * @return a {@link CompletableFuture} that completes once the execution is undone, never {@code null}
     */
    CompletableFuture<Void> compensate(ToolExecution toolExecution, InvocationContext invocationContext);
}
