package dev.langchain4j.service.tool.loop;

import dev.langchain4j.Experimental;

/**
 * A synchronous, non-blocking check before tool call policy decisions. The round limit and
 * the policy's eager-start restriction run first, then configured gatekeepers in order.
 * A single wait defers a call, and the gatekeepers after it are not asked about that announcement.
 * When a policy decides the round, every announcement waits for the response, so a configured
 * gatekeeper is not asked about announcements at all, only about the complete response.
 * Text answers and a previously checked round being resumed skip these checks.
 * <p>
 * Gatekeepers must be thread-safe. Concurrent runs sharing a {@link ToolLoopConfig} can call
 * the same gatekeeper. Even within a round, announcements can overlap each other and the
 * complete response check.
 * <p>
 * The first failure ends the run unless the announcement decision arrives late, as described
 * in {@link #decideOnAnnouncedCall}. A gatekeeper failure leaves successful tools in place.
 * The runner waits for eagerly started tools and reports their executions before failing.
 * It triggers neither local compensation nor {@link ToolExecutionObserver#onToolExecutionError}.
 * <p>
 * Returning {@code null} from either method counts as a failure with an {@link IllegalStateException}
 * that names the gatekeeper class and the decision point.
 * <p>
 * The runner completes its future exceptionally with the exact exception supplied to
 * {@link ToolCallResponseVerdict#fail} and can add suppressed exceptions to it. Create a new
 * exception for each failure.
 *
 * @since 1.26.0
 */
@Experimental
public interface ToolRoundGatekeeper {

    /**
     * Decides whether a streamed call may start before the complete response arrives.
     * The runner skips this check when the profile cannot start calls eagerly.
     * A cancellation or complete response can arrive while this method runs. In that case
     * the runner ignores a late start verdict and lets cancellation or the response decide the call.
     * If this method throws or returns {@code null} after the complete response arrived, the model call
     * failed, or another announcement already failed the run, the runner logs the failure at WARN
     * without changing the outcome. It skips the warning if the run was canceled.
     * A {@link VirtualMachineError} always propagates to the announcing thread.
     * The default disables eager starts. Override this method to allow them.
     *
     * @since 1.26.0
     */
    default AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall call) {
        return AnnouncedToolCallVerdict.waitForResponse();
    }

    /**
     * Checks a complete response that requests tools. The default allows the round to proceed.
     *
     * @since 1.26.0
     */
    default ToolCallResponseVerdict decideOnResponse(ToolCallResponse response) {
        return ToolCallResponseVerdict.proceed();
    }
}
