package dev.langchain4j.service.tool.loop;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.concurrent.CompletableFuture;

/**
 * Makes one model call on behalf of the runner.
 *
 * @since 1.26.0
 */
@Experimental
@FunctionalInterface
public interface ToolLoopModelInvoker {

    /**
     * Submits the prepared request and returns the complete response. Blocking invokers return
     * an already completed future. Streaming invokers can announce calls on the thread delivering
     * model callbacks, only until this future completes. Completing it may run the next steps
     * inline on the completing thread. If the future is already complete when {@code invoke}
     * returns, the runner continues on the thread that called {@code invoke}.
     * <p>
     * The runner never cancels this future. Stop the model call when the invocation is
     * canceled ({@link ToolLoopRequest#cancellation()}) or when the future returned by
     * {@link ToolLoopRunner#run} completes first, for example after a gatekeeper fails on
     * an announced call. The runner then ignores this future's outcome.
     *
     * @since 1.26.0
     */
    CompletableFuture<ChatResponse> invoke(ToolLoopModelRequest request);
}
