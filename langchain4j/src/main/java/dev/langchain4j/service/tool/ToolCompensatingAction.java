package dev.langchain4j.service.tool;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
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
 * Set it on the tool with {@link AiServiceTool.Builder#compensatingAction(ToolCompensatingAction)}.
 * It runs in two cases only:
 * <ul>
 *     <li>the AI Service is built with {@link AiServices#compensateOnToolErrors(boolean)
 *     compensateOnToolErrors(true)}: the action undoes an execution of the tool when another tool of the same
 *     invocation fails, or when the invocation is cancelled;</li>
 *     <li>in langchain4j-agentic, the agent is configured with {@code compensateOnError}: the action undoes an
 *     execution of the tool by that agent when a tool fails later in the agentic system, or when the agentic system
 *     fails.</li>
 * </ul>
 * <p>
 * A {@link Tool @Tool} method declares its compensating action with a {@link CompensateFor @CompensateFor} method
 * instead. When a tool has both, the {@link CompensateFor @CompensateFor} method is used.
 * <p>
 * The compensating actions of a rollback run one after another, in the reverse order of the executions.
 * No particular thread is guaranteed, and actions of different invocations can run at the same time,
 * so an action must be thread-safe. The rollback has no timeout: an action that can hang must apply its own.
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
     * Report a failure by returning a failed future ({@code CompletableFuture.failedFuture(e)}).
     * A thrown exception or a {@code null} return value is also treated as a failure.
     * After a failure, the other compensating actions still run.
     * When the rollback runs because a tool failed, the result of the tool in the chat memory says that the rollback
     * failed. When the invocation was cancelled, or in cross-agent compensation, the failure is logged.
     *
     * @param toolExecution the execution to undo: the request the tool was executed with, the result it returned
     *                      and the {@link ToolExecution#invocationContext() InvocationContext} of the AI Service
     *                      invocation that executed the tool
     * @return a future that completes once the execution is undone
     */
    CompletableFuture<Void> compensate(ToolExecution toolExecution);

    /**
     * Creates a compensating action from code that undoes an execution of the tool and returns when it is done,
     * for example:
     * <pre>{@code
     * ToolCompensatingAction action =
     *         ToolCompensatingAction.from(toolExecution -> reverseTransaction(toolExecution.result()));
     * }</pre>
     * The code runs on the thread that runs the rollback, and blocks it until it returns, like a {@code void}
     * {@link CompensateFor @CompensateFor} method. In the non-blocking AI Service modes (methods that return a
     * {@code CompletableFuture} or a {@code Flow.Publisher}), this can be the thread that delivers the response of
     * the model. For blocking I/O in those modes, implement {@link #compensate(ToolExecution)} instead and return
     * a future, for example from an asynchronous client.
     * <p>
     * The compensating action is done when the code returns. Do not start asynchronous work in it: the rollback
     * does not wait for that work, and does not see its failures.
     * If the code throws, the returned future fails with that exception.
     *
     * @param action the code that undoes an execution of the tool
     * @return a compensating action that runs {@code action} and completes when it returns
     * @throws IllegalArgumentException if {@code action} is {@code null}
     * @since 1.25.0
     */
    static ToolCompensatingAction from(Consumer<ToolExecution> action) {
        ensureNotNull(action, "action");
        return toolExecution -> failOnThrow(() -> {
            action.accept(toolExecution);
            return CompletableFuture.completedFuture(null);
        });
    }
}
