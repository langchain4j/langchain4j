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
     * round in progress settle (see {@link AiServiceStreamingResponseHandler#cancelRound()}), which ends the run.
     * Before the first round there is nothing to settle: the run is only marked, and {@link TokenStream#start()} ends
     * it instead of starting it. Does nothing when the run has ended: it completed, it failed (also when
     * {@link TokenStream#start()} threw), or it was cancelled already.
     */
    void cancel() {
        AiServiceStreamingResponseHandler round;
        StreamingHandle handle;
        synchronized (lock) {
            if (ended || cancelled) {
                return;
            }
            cancelled = true;
            round = roundInProgress;
            handle = modelHandle;
            ended = (round != null);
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
     * Ends the run: with its completion, with its failure, or with a cancellation that came before its first round.
     * Who ends the run fires the event that ends the invocation.
     *
     * @return {@code false} when the run has ended already, also with a cancellation that its round in progress
     *         settled: it ends only once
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
            modelHandle = null; // also when a model streamed something more after its complete response
            return true;
        }
    }

    /**
     * Forgets the handle of the model call of the round in progress, once the model gave its complete response:
     * nothing streams any more, so a cancellation that comes while the tools of the round run has no model call to
     * cancel.
     */
    void modelCallEnded() {
        synchronized (lock) {
            modelHandle = null;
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
