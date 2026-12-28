package dev.langchain4j.agentic.internal;

import dev.langchain4j.internal.DefaultExecutorProvider;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

public class AsyncResponse<T> implements DelayedResponse<T> {

    /**
     * The asynchronous agents that the current thread is running, innermost first. More than one only when the
     * executor runs its tasks on the submitting thread and an asynchronous agent calls another agentic system, whose
     * asynchronous agents then run within it: they are agents of different scopes, since an agentic system is never
     * asynchronous itself.
     */
    private static final ThreadLocal<RunningAgent> RUNNING_AGENT = new ThreadLocal<>();

    private record RunningAgent(Object scope, String agentName, RunningAgent outer) {}

    private final CompletableFuture<T> futureResponse;
    private final AtomicBoolean failureReported = new AtomicBoolean();

    public AsyncResponse(Supplier<T> responseSupplier) {
        this.futureResponse =
                CompletableFuture.supplyAsync(responseSupplier, DefaultExecutorProvider.getDefaultExecutor());
    }

    /**
     * The response of an asynchronous agent of the given scope: the thread of the executor is known to be running
     * that agent from the moment it starts until it has told the completion of this response, see
     * {@link #onComplete(Consumer)} and {@link #agentRunningOnCurrentThread(Object)}.
     */
    public AsyncResponse(Object scope, String agentName, Supplier<T> responseSupplier) {
        Executor executor = DefaultExecutorProvider.getDefaultExecutor();
        // the task of the future provides the response and then tells its completion: who is told of it there, as a
        // listener, cannot wait for the agent either, since the scope stops tracking the agent only afterwards
        this.futureResponse = CompletableFuture.supplyAsync(responseSupplier, task -> executor.execute(() -> {
            RunningAgent outer = RUNNING_AGENT.get();
            RUNNING_AGENT.set(new RunningAgent(scope, agentName, outer));
            try {
                task.run();
            } finally {
                if (outer == null) {
                    RUNNING_AGENT.remove();
                } else {
                    RUNNING_AGENT.set(outer);
                }
            }
        }));
    }

    /**
     * @return the name of the asynchronous agent of the given scope that the current thread is running, or whose
     *         completion it is telling, {@code null} when there is none. Until that is over, waiting here for the
     *         agents of that scope would last forever
     */
    public static String agentRunningOnCurrentThread(Object scope) {
        for (RunningAgent agent = RUNNING_AGENT.get(); agent != null; agent = agent.outer()) {
            if (agent.scope() == scope) {
                return agent.agentName();
            }
        }
        return null;
    }

    /**
     * Passes this response to {@code onComplete} when it completes, successfully or not, on the thread completing
     * it, or immediately on the calling thread when it already completed.
     */
    public void onComplete(Consumer<AsyncResponse<T>> onComplete) {
        futureResponse.whenComplete((value, error) -> onComplete.accept(this));
    }

    @Override
    public boolean isDone() {
        return futureResponse.isDone();
    }

    public boolean isFailed() {
        return futureResponse.isCompletedExceptionally();
    }

    /**
     * Returns {@code true} only the first time it is called on a response that failed, so that a failure is reported
     * once, also when the response stays in a scope where several root calls end.
     */
    public boolean reportFailureOnce() {
        return isFailed() && failureReported.compareAndSet(false, true);
    }

    @Override
    public T blockingGet() {
        return DelayedResponse.join(futureResponse);
    }

    @Override
    public String toString() {
        return String.valueOf(isFailed() ? FAILED : result());
    }
}
