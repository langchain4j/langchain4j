package dev.langchain4j.service.tool.loop;

import dev.langchain4j.Experimental;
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
     * The first model call starts on the calling thread. With a blocking invoker and the synchronous
     * profile the returned future is already complete. Blocking callers should unwrap failures on join.
     * Cancel through {@link ToolLoopRequest#cancellation()}.
     *
     * @return the ending, or a future failed with the original cause
     *
     * @since 1.26.0
     */
    CompletableFuture<ToolLoopResult> run(ToolLoopRequest request);
}
