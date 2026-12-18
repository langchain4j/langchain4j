package dev.langchain4j.service;

import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.chat.response.StreamingHandle;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The cancellation of one run of an {@link AiServiceTokenStream}, shared by the handlers of all its rounds. Each round
 * has its own {@link AiServiceStreamingResponseHandler} and its own model call, and a cancellation stops the run
 * wherever it comes from: {@link TokenStream#cancel()}, or the {@link StreamingHandle} that any of its rounds gave to
 * the application.
 */
final class TokenStreamCancellation {

    private static final Logger LOG = LoggerFactory.getLogger(TokenStreamCancellation.class);

    private final Object lock = new Object();
    // Written under the monitor of lock.
    private volatile boolean cancelled;
    private boolean ended;
    private @Nullable Runnable cancellationHandler;
    private final CompletableFuture<Void> signal = new CompletableFuture<>();
    private @Nullable StreamingHandle modelHandle;
    // The thread that runs start(), until start() returns.
    private @Nullable Thread startingThread;
    private @Nullable Throwable errorHandlerFailure;

    CompletableFuture<Void> signal() {
        return signal;
    }

    void cancel() {
        Runnable notify;
        StreamingHandle handle;
        synchronized (lock) {
            if (ended || cancelled) {
                return;
            }
            cancelled = true;
            notify = cancellationHandler;
            handle = modelHandle;
            ended = notify != null;
            cancellationHandler = null;
            modelHandle = null;
        }
        try {
            signal.cancel(true);
            if (handle != null) {
                cancelModelCall(handle);
            }
        } finally {
            if (notify != null) {
                notify.run();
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
            // nothing is cancelled once the run has ended: the round and the model call are not kept from the garbage
            // collector by a TokenStream that the application keeps
            cancellationHandler = null;
            modelHandle = null;
        }
        // Release runner continuations even when the caller retains a completed stream.
        signal.complete(null);
        return true;
    }

    /**
     * Marks the current thread as the one that runs {@link TokenStream#start()}, until {@link #startReturns(Throwable)}.
     */
    void startsOnCurrentThread() {
        synchronized (lock) {
            startingThread = Thread.currentThread();
        }
    }

    /**
     * Keeps what the application's error handler threw, when it threw on the thread that runs
     * {@link TokenStream#start()} before it returned: {@link #startReturns(Throwable)} throws it then.
     *
     * @return {@code false} when it threw later or on another thread: nothing can throw it to the application
     */
    boolean keepErrorHandlerFailure(Throwable failure) {
        synchronized (lock) {
            if (startingThread != Thread.currentThread()) {
                return false;
            }
            if (errorHandlerFailure == null) {
                errorHandlerFailure = failure;
            } else {
                errorHandlerFailure.addSuppressed(failure);
            }
            return true;
        }
    }

    /**
     * Called when {@link TokenStream#start()} returns or throws: throws what the application's error handler threw
     * meanwhile on its thread (see {@link #keepErrorHandlerFailure(Throwable)}), with what {@link TokenStream#start()}
     * throws added to it as a suppressed exception.
     *
     * @param thrownByStart what {@link TokenStream#start()} throws, or {@code null} when it returns normally
     */
    void startReturns(@Nullable Throwable thrownByStart) {
        Throwable failure;
        synchronized (lock) {
            startingThread = null;
            failure = errorHandlerFailure;
            errorHandlerFailure = null;
        }
        if (failure == null) {
            return;
        }
        if (thrownByStart != null && thrownByStart != failure) {
            failure.addSuppressed(thrownByStart);
        }
        if (failure instanceof RuntimeException runtimeException) {
            throw runtimeException;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new RuntimeException(failure);
    }

    boolean registerCancellationHandler(Runnable handler) {
        synchronized (lock) {
            if (cancelled) {
                return false;
            }
            cancellationHandler = handler;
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
            if (!cancelled && !ended) {
                modelHandle = handle;
                return true;
            }
        }
        cancelModelCall(handle);
        return false;
    }

    /**
     * Cancels the model call of {@code handle}. A model that cannot cancel its call goes on streaming, and nothing of
     * it is delivered any more: the run is cancelled all the same.
     */
    static void cancelModelCall(StreamingHandle handle) {
        try {
            if (!handle.isCancelled()) {
                handle.cancel();
            }
        } catch (UnsupportedFeatureException e) {
            LOG.debug("The model call goes on: its model cannot cancel it", e);
        } catch (RuntimeException failure) {
            LOG.warn("Failed to cancel the model call", failure);
        }
    }

    void stopModelCall() {
        StreamingHandle handle;
        synchronized (lock) {
            handle = modelHandle;
            modelHandle = null;
        }
        if (handle != null) {
            cancelModelCall(handle);
        }
    }
}
