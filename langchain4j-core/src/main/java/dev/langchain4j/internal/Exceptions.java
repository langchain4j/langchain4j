package dev.langchain4j.internal;

import dev.langchain4j.Internal;
import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.ModelNotFoundException;
import dev.langchain4j.exception.UnsupportedFeatureException;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * Utility methods for creating common exceptions.
 */
@Internal
public class Exceptions {

    private Exceptions() {}

    /**
     * Constructs an {@link IllegalArgumentException} with the given formatted result.
     *
     * <p>Equivalent to {@code new IllegalArgumentException(String.format(format, args))}.
     *
     * @param format the format string
     * @param args the format arguments
     * @return the constructed exception.
     */
    public static IllegalArgumentException illegalArgument(String format, Object... args) {
        return new IllegalArgumentException(format.formatted(args));
    }

    /**
     * Constructs an {@link RuntimeException} with the given formatted result.
     *
     * <p>Equivalent to {@code new RuntimeException(String.format(format, args))}.
     *
     * @param format the format string
     * @param args the format arguments
     * @return the constructed exception.
     */
    public static RuntimeException runtime(String format, Object... args) {
        return new RuntimeException(format.formatted(args));
    }

    /**
     * Unwraps the underlying cause of a {@link CompletionException} or {@link ExecutionException}, returning any
     * other throwable unchanged.
     * <p>
     * {@link java.util.concurrent.CompletableFuture} composition wraps failures in a {@link CompletionException},
     * while the blocking accessor {@link java.util.concurrent.Future#get()} wraps them in an {@link ExecutionException}.
     * Neither wrapper is a domain exception - they are artifacts of the asynchronous machinery. This peels those
     * wrappers (including nested layers, e.g. a {@link CompletionException} around an {@link ExecutionException} that
     * leaked in from a blocking {@code Future.get()} bridged into the pipeline) so callers can inspect or map the real
     * exception.
     *
     * @param throwable the throwable to unwrap.
     * @return the innermost cause once no {@link CompletionException}/{@link ExecutionException} wrapper with a
     *         non-null cause remains, otherwise {@code throwable} unchanged.
     */
    public static Throwable unwrapCompletionException(Throwable throwable) {
        Throwable current = throwable;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null
                && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    /**
     * Whether {@code failure} is an error in the configuration of a model, which would happen again for every request:
     * an invalid API key ({@link AuthenticationException}), an unknown model ({@link ModelNotFoundException}), an
     * input or a feature that the model does not support ({@link UnsupportedFeatureException}) or an invalid argument,
     * such as a missing model name ({@link IllegalArgumentException}). A {@link CompletionException} or
     * {@link ExecutionException} around the failure is ignored.
     * <p>
     * Components that fall back when a model fails (routers, filters, judges) use it to rethrow such errors whatever
     * their fallback strategy, instead of hiding them behind a warning on every request.
     */
    public static boolean isConfigurationError(Throwable failure) {
        Throwable cause = unwrapCompletionException(failure);
        return cause instanceof AuthenticationException
                || cause instanceof ModelNotFoundException
                || cause instanceof UnsupportedFeatureException
                || cause instanceof IllegalArgumentException;
    }

    /**
     * Sets the interrupt flag of the current thread again if {@code throwable} is an {@link InterruptedException}, so
     * that catching it as a {@link Throwable} (for example one thrown without being declared) does not lose the
     * interrupt.
     */
    public static void restoreInterruptIfInterrupted(Throwable throwable) {
        if (throwable instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
    }

    public static Throwable unwrapRuntimeException(Exception e) {
        if (e.getClass() == RuntimeException.class && e.getCause() != null) {
            // when a checked exception is wrapped into a bare RuntimeException, so that callers see
            // the original. A typed exception such as JsonReadException is left alone: its type is
            // the information, and unwrapping it would hand the caller back the JSON library's own
            // exception, which is exactly what a swappable codec must not expose.
            return e.getCause();
        } else {
            return e;
        }
    }

    public static <T> T unchecked(Callable<T> callable) {
        try {
            return callable.call();
        } catch (Exception e) {
            if (e instanceof RuntimeException re) {
                throw re;
            } else {
                throw new RuntimeException(e);
            }
        }
    }
}
