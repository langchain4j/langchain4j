package dev.langchain4j.service.tool.loop;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import java.util.concurrent.CompletableFuture;

/**
 * Runs AI Service tool loops. A framework can inject the shared runner or substitute its own implementation.
 *
 * @since 1.26.0
 */
@Experimental
public interface ToolLoopRunner {

    /**
     * Returns the stateless runner shared by all services.
     *
     * @since 1.26.0
     */
    static ToolLoopRunner instance() {
        return DefaultToolLoopRunner.INSTANCE;
    }

    /**
     * Runs one invocation until completion, immediate return, suspension or failure.
     * With {@link ToolLoopRequest.Builder#firstRequest(ChatRequest) firstRequest}, the first model call
     * starts on the calling thread. With {@link ToolLoopRequest.Builder#firstResponse(ChatResponse) firstResponse},
     * the round of the supplied response runs first.
     * With a {@link ToolLoopRequest.Builder#resume(ToolApprovalResponse) resume}, the resumed round runs first.
     * Either way, with {@link ToolLoopExecutionProfile#async()}
     * the first model call starts on the thread that completes that round's last step.
     * With a blocking invoker and the synchronous profile the returned future is already complete.
     * Blocking callers should unwrap failures on join.
     * <p>
     * Canceling the returned future alone does not stop the run. To stop it, cancel
     * {@link ToolLoopRequest#cancellation()}. The returned future is then canceled
     * and {@link CompletableFuture#join()} throws {@link java.util.concurrent.CancellationException}.
     * The runner cancels pending asynchronous decisions, including a pending approver future.
     * It stops starting calls and lets running tools finish. Cleanup tries to fill in missing results
     * for stored calls before rolling back successful compensable tools when enabled.
     * Recorded results, including denials and rejections, are preserved. A call stopped before
     * execution without a result receives a cancellation message. If output validation is interrupted,
     * memory and compensation notifications report that the tool ran but its result was not validated.
     * Only the compensating action receives the original output. A tool that threw its own
     * {@link java.util.concurrent.CancellationException} keeps its error result.
     * Cancellation ends a stored suspension only if the future never delivered it.
     * Canceling a resume while it waits for an asynchronous memory read releases the claim
     * immediately and leaves the suspension available for another attempt.
     * Once the runner starts removing the mark, it holds the claim until the write finishes.
     * If the write fails, the runner checks memory under the claim. It leaves a marked suspension
     * available and answers an unmarked suspension without executing the tools.
     * If cancellation wins after removal but before execution, the runner fills in missing results
     * as it does for an undelivered suspension.
     * Cleanup may continue after the returned future completes. Failures during cancellation cleanup
     * are logged at ERROR for a {@link VirtualMachineError} and WARN otherwise. The run stays canceled.
     * When cleanup cannot identify the canceled turn, it logs a warning and leaves memory unchanged.
     * A failed memory write does not prevent rollback, and a failed compensation notification does
     * not prevent later notifications.
     * <p>
     * Cleanup uses the configured tool executor or the default executor. If the tool executor runs
     * cleanup inline or rejects it, the runner hands the task to the default executor.
     * If the default executor also rejects the task, cleanup cannot finish. Use an executor
     * that signals rejection. The runner cannot detect or log a silently discarded task, so
     * missing results may remain unwritten and compensating actions may never run. This can
     * happen with {@link java.util.concurrent.ThreadPoolExecutor.DiscardPolicy},
     * {@link java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy}, or
     * {@link java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy} after shutdown.
     * <p>
     * If the model, a gatekeeper, a response listener or the initial reply write fails after an eager
     * start, the runner waits for started tools and reports their executions before propagating the failure.
     * If the write committed, the runner tries to answer the stored calls. A store that saves
     * a new approval marker and then throws can leave a pending approval that the caller never
     * received. Secondary failures are suppressed on the original failure. Successful tools remain in place.
     * A late failure in {@link ToolRoundGatekeeper#decideOnAnnouncedCall} leaves the outcome unchanged.
     *
     * @return the ending, or a future failed with the original cause
     *
     * @since 1.26.0
     */
    CompletableFuture<ToolLoopResult> run(ToolLoopRequest request);
}
