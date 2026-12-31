package dev.langchain4j.agentic.internal;

import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.internal.DefaultExecutorProvider;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

public class AsyncResponse<T> implements DelayedResponse<T> {

    /**
     * The asynchronous agents that the current thread is running, innermost first. More than one only when the
     * executor runs its tasks on the submitting thread and an asynchronous agent calls another agentic system, whose
     * asynchronous agents then run within it: they are agents of different scopes, since an agentic system is never
     * asynchronous itself.
     */
    private static final ThreadLocal<RunningAgent> RUNNING_AGENT = new ThreadLocal<>();

    private record RunningAgent(AgenticScope scope, String agentName, @Nullable RunningAgent outer) {}

    private final CompletableFuture<T> futureResponse;
    private final AtomicBoolean failureReported = new AtomicBoolean();

    public AsyncResponse(Supplier<T> responseSupplier) {
        this.futureResponse =
                CompletableFuture.supplyAsync(responseSupplier, DefaultExecutorProvider.getDefaultExecutor());
    }

    /**
     * The response of an asynchronous agent of the given scope: the thread of the executor is known to be running
     * that agent from the moment it starts until it has told the completion of this response, see
     * {@link #onComplete(Consumer)} and {@link #agentRunningOnCurrentThread(AgenticScope)}.
     */
    AsyncResponse(AgenticScope scope, @Nullable String agentName, Supplier<T> responseSupplier) {
        Executor executor = DefaultExecutorProvider.getDefaultExecutor();
        // the callbacks of onComplete run inside task.run() too, while the scope still tracks the agent as running, so
        // one of them that waited for the agents of the scope would wait for itself
        // runAsync() instead of execute(): on Java 17 it replaces a common pool too small to run asynchronous tasks
        this.futureResponse = CompletableFuture.supplyAsync(responseSupplier, task -> CompletableFuture.runAsync(() -> {
            RunningAgent outer = RUNNING_AGENT.get();
            // never null, which means that no agent is running: the name of an agent can be set to null
            RUNNING_AGENT.set(new RunningAgent(scope, String.valueOf(agentName), outer));
            try {
                task.run();
            } finally {
                if (outer == null) {
                    RUNNING_AGENT.remove();
                } else {
                    RUNNING_AGENT.set(outer);
                }
            }
        }, executor));
    }

    /**
     * @return the name of the asynchronous agent of the given scope that the current thread is running, or whose
     *         completion it is telling, {@code null} when there is none. Until that is over, waiting here for the
     *         agents of that scope would last forever. What the agent runs on other threads is not recognized
     */
    public static @Nullable String agentRunningOnCurrentThread(AgenticScope scope) {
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
