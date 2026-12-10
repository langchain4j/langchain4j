package dev.langchain4j.service;

import dev.langchain4j.model.chat.response.StreamingHandle;
import org.jspecify.annotations.Nullable;

/**
 * The cancellation of one run of an {@link AiServiceTokenStream}, shared by the handlers of all its rounds. Each round
 * has its own {@link AiServiceStreamingResponseHandler} and its own model call, and a cancellation stops the run
 * wherever it comes from: {@link TokenStream#cancel()}, or the {@link StreamingHandle} that any of its rounds gave to
 * the application.
 */
final class TokenStreamCancellation {

    private final Object lock = new Object();
    // Written under the monitor of lock.
    private volatile boolean cancelled;
    private boolean ended;
    private @Nullable AiServiceStreamingResponseHandler roundInProgress;
    private @Nullable StreamingHandle modelHandle;

    /**
     * Cancels the run, once: cancels the model call in progress, when the model gave a handle for it, then lets the
     * round in progress settle (see {@link AiServiceStreamingResponseHandler#cancelRound()}). Does nothing when the
     * run has ended: it completed, it failed, or it was cancelled already.
     */
    void cancel() {
        AiServiceStreamingResponseHandler round;
        StreamingHandle handle;
        synchronized (lock) {
            if (ended) {
                return;
            }
            ended = true;
            cancelled = true;
            round = roundInProgress;
            handle = modelHandle;
        }
        try {
            if (handle != null) {
                handle.cancel();
            }
        } finally {
            if (round != null) {
                round.cancelRound();
            }
        }
    }

    boolean isCancelled() {
        return cancelled;
    }

    /**
     * Ends the run with its completion or its failure.
     *
     * @return {@code false} when the run has ended already, also when it was cancelled: it ends only once
     */
    boolean end() {
        synchronized (lock) {
            if (ended) {
                return false;
            }
            ended = true;
            return true;
        }
    }

    /**
     * Makes {@code round} the round in progress, which is the one a cancellation settles, before its model is called.
     *
     * @return {@code false} when the run was cancelled: the round does not start
     */
    boolean startRound(AiServiceStreamingResponseHandler round) {
        synchronized (lock) {
            if (cancelled) {
                return false;
            }
            roundInProgress = round;
            modelHandle = null; // the model call of the round before has ended
            return true;
        }
    }

    /**
     * Keeps the handle of the model call in progress, which a cancellation cancels. When the run was cancelled before
     * the model gave its handle, the model call is cancelled now.
     *
     * @return {@code false} when the run was cancelled: nothing of the model call is delivered any more
     */
    boolean keepModelHandle(StreamingHandle handle) {
        synchronized (lock) {
            if (!cancelled) {
                modelHandle = handle;
                return true;
            }
        }
        if (!handle.isCancelled()) {
            handle.cancel();
        }
        return false;
    }
}
