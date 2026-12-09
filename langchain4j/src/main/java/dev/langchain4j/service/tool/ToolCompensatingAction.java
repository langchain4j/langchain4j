package dev.langchain4j.service.tool;

import static dev.langchain4j.internal.Exceptions.restoreInterruptIfInterrupted;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.service.AiServices;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * The compensating action of a tool: it undoes an execution of the tool that succeeded.
 * <p>
 * Set it on the tool with {@link AiServiceTool.Builder#compensatingAction(ToolCompensatingAction)}. When the AI Service
 * is built with {@link AiServices#compensateOnToolErrors(boolean) compensateOnToolErrors(true)},
 * it runs when a tool fails or the invocation is cancelled. A {@link Tool @Tool} method
 * declares its compensating action with {@link CompensateFor @CompensateFor} instead.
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
     * Implementations must report every failure by returning a failed future
     * ({@code CompletableFuture.failedFuture(e)}), never {@code null}. A thrown exception is treated the same way: the compensating action fails,
     * but the other compensating actions still run.
     *
     * @param toolExecution the execution to undo, with the request the tool was executed with, the result it
     *                      returned and the InvocationContext of the AI Service invocation that executed the tool
     *                      (via {@link ToolExecution#invocationContext()})
     * @return a {@link CompletableFuture} that completes once the execution is undone, never {@code null}
     */
    CompletableFuture<Void> compensate(ToolExecution toolExecution);

    /**
     * Creates a compensating action from code that undoes an execution of the tool and returns when it is done,
     * for example:
     * <pre>{@code
     * ToolCompensatingAction action =
     *         ToolCompensatingAction.from(toolExecution -> reverseTransaction(toolExecution.result()));
     * }</pre>
     * The action runs on the thread that runs the rollback, and blocks it until it returns, like a {@code void}
     * {@link CompensateFor @CompensateFor} method. In the non-blocking AI Service modes (methods that return a
     * {@code CompletableFuture} or a {@code Flow.Publisher}), this is the thread that delivers the response of the
     * model. An action that does blocking I/O in those modes should return a {@link CompletableFuture} from
     * {@link #compensate(ToolExecution)} instead, for example by calling an asynchronous client.
     * <p>
     * If the action throws, the compensation fails with that exception: the returned future fails, the result of the
     * tool says that the rollback failed, and the other compensating actions still run.
     *
     * @param action the code that undoes an execution of the tool
     * @return a compensating action that runs {@code action} and completes when it returns
     * @since 1.25.0
     */
    static ToolCompensatingAction from(Consumer<ToolExecution> action) {
        ensureNotNull(action, "action");
        return toolExecution -> {
            try {
                action.accept(toolExecution);
                return CompletableFuture.completedFuture(null);
            } catch (Throwable e) {
                restoreInterruptIfInterrupted(e);
                return CompletableFuture.failedFuture(e);
            }
        };
    }
}
