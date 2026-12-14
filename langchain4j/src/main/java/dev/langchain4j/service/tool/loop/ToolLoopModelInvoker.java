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
     * inline on the completing thread.
     *
     * @since 1.26.0
     */
    CompletableFuture<ChatResponse> invoke(ToolLoopModelRequest request);
}
