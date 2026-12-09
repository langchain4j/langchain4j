package dev.langchain4j.service.tool;

import dev.langchain4j.Experimental;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.internal.AsyncNotSupported;
import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiFunction;
import org.jspecify.annotations.Nullable;

/**
 * A low-level executor/handler of a {@link ToolExecutionRequest}.
 */
@FunctionalInterface
public interface ToolExecutor {

    /**
     * Executes a tool request.
     *
     * @param request  The tool execution request. Contains tool name and arguments.
     * @param memoryId The ID of the chat memory. .
     * @return The result of the tool execution that will be sent to the LLM.
     */
    String execute(ToolExecutionRequest request, Object memoryId);

    /**
     * Executes a tool request. Override this method if you wish to:
     * <pre>
     * - access the {@link InvocationParameters} when passing extra data into the tool
     * - propagate the tool result object ({@link ToolExecutionResult#result()}) into the {@link ToolExecution}
     * </pre>
     *
     * @param request The tool execution request. Contains tool name and arguments.
     * @param context The AI Service invocation context, contains {@link ChatMemory} ID
     *                (see {@link MemoryId} for more details), and {@link InvocationParameters}.
     * @return The result of the tool execution that will be sent to the LLM.
     */
    default ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
        Object memoryId = context == null ? null : context.chatMemoryId();

        String result = execute(request, memoryId);

        return ToolExecutionResult.builder()
                .resultText(result)
                .build();
    }

    /**
     * Non-blocking counterpart of {@link #executeWithContext(ToolExecutionRequest, InvocationContext)},
     * invoked by the asynchronous AI Service tool loop (AI Service methods returning {@link CompletableFuture}
     * or {@link CompletionStage}), which composes the returned future instead of waiting on a thread.
     * <p>
     * The default implementation returns a failed future carrying {@link AsyncNotSupportedException}: asynchronous
     * AI Services are opt-in, and silently executing a tool synchronously there would block the thread delivering
     * model responses without any visible signal. This failure is not passed to the tool error handlers
     * (and thus never reaches the LLM) — it fails the AI Service invocation, making the gap visible.
     * <p>
     * Override this method to use this tool with an asynchronous AI Service. If the tool performs I/O that
     * can be initiated without holding a thread (e.g. it delegates to an asynchronous client), return that
     * future. If blocking execution is acceptable, it can run the tool synchronously:
     * <pre>{@code
     * try {
     *     return CompletableFuture.completedFuture(executeWithContext(request, context));
     * } catch (Throwable e) {
     *     return CompletableFuture.failedFuture(e);
     * }
     * }</pre>
     * <p>
     * An implementation must not throw and must not return {@code null}: every failure, including invalid arguments,
     * completes the returned future exceptionally. The AI Service applies the configured tool error handlers to a
     * failed future. For compatibility, it also handles an exception thrown from this method the same way.
     *
     * @param request The tool execution request. Contains tool name and arguments.
     * @param context The AI Service invocation context, contains {@link ChatMemory} ID
     *                (see {@link MemoryId} for more details), and {@link InvocationParameters}.
     * @return a {@link CompletableFuture} of the result of the tool execution that will be sent to the LLM
     * @since 1.20.0
     */
    @Experimental
    default CompletableFuture<ToolExecutionResult> executeAsync(
            ToolExecutionRequest request, InvocationContext context) {
        return AsyncNotSupported.failedFuture(getClass().getName()
                + " does not support asynchronous execution. To use this tool with an AI Service method"
                + " returning a CompletableFuture, override ToolExecutor.executeAsync()."
                + " If blocking execution is acceptable, it can return"
                + " CompletableFuture.completedFuture(executeWithContext(request, context)),"
                + " or CompletableFuture.failedFuture(e) when executeWithContext throws.");
    }

    /**
     * Returns the compensating action of the tool this executor runs: what undoes an execution of the tool that
     * succeeded. This is how a tool that is not a {@link Tool @Tool}-annotated method (a tool configured with its
     * specification and its executor, or supplied by a {@link ToolProvider}) gets a compensating action, which a
     * {@code @Tool}-annotated method gets from a {@link CompensateFor @CompensateFor} method. The action is used the
     * same way: it runs when the AI Service rolls back the tool calls of an invocation (see
     * {@link AiServices#compensateOnToolErrors(boolean)}).
     * <p>
     * The action gets the execution to undo, with the request the tool was executed with and the result it returned,
     * and the context of the AI Service invocation. It must return a {@link CompletableFuture}, never {@code null}:
     * the rollback waits until it completes before it runs the next compensating action. An action that throws, or
     * whose future completes exceptionally, is a compensating action that failed.
     * <p>
     * The AI Service calls this method after an execution of the tool that succeeded, possibly more than once, so it
     * should only return the action.
     *
     * @return the compensating action of the tool, or {@code null} (the default) when the tool has none
     * @since 1.25.0
     */
    @Experimental
    default @Nullable BiFunction<ToolExecution, InvocationContext, CompletableFuture<Void>> compensatingAction() {
        return null;
    }
}
