package dev.langchain4j.agentic.internal;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

public interface DelayedResponse<T> {

    String PENDING = "<pending>";

    String FAILED = "<failed>";

    boolean isDone();

    T blockingGet();

    default Object result() {
        return isDone() ? blockingGet() : PENDING;
    }

    /**
     * @return whether this response is one that suspends the agentic system until somebody completes it, like the
     *         answer that a human has still to give, instead of being waited for
     */
    default boolean suspendsTheSystem() {
        return false;
    }

    /**
     * Blocks on {@code future} and, on failure, rethrows the original cause instead of the
     * {@link CompletionException} that {@link CompletableFuture#join()} wraps it in, so an
     * asynchronous agent failure surfaces the same exception type as the synchronous path (an
     * {@link dev.langchain4j.agentic.agent.AgentInvocationException}) instead of leaking the
     * {@code CompletableFuture} plumbing. A checked-exception cause cannot be rethrown from here
     * and is left wrapped.
     */
    static <R> R join(CompletableFuture<R> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw e;
        }
    }
}
