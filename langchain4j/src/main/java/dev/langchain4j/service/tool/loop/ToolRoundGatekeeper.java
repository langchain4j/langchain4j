package dev.langchain4j.service.tool.loop;

import dev.langchain4j.Experimental;

/**
 * A synchronous, non-blocking check before tool call policy decisions. The round limit and
 * the policy's eager-start restriction run first, then configured gatekeepers in order.
 * A single wait defers a call. The first failure ends the run. Text answers and a previously
 * checked round being resumed skip these checks.
 * <p>
 * A gatekeeper failure, including the round limit, leaves successful tools from earlier rounds
 * in place. It triggers neither compensation nor {@link ToolExecutionObserver#onToolExecutionError}.
 * <p>
 * Returning {@code null} from either method fails the run with an {@link IllegalStateException}
 * that names the gatekeeper class and the decision point.
 *
 * @since 1.26.0
 */
@Experimental
public interface ToolRoundGatekeeper {

    /**
     * Decides whether a streamed call may start before the complete response arrives.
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
