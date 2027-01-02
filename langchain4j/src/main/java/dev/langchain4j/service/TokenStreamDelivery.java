package dev.langchain4j.service;

import dev.langchain4j.invocation.CapturedContextSupport;
import dev.langchain4j.invocation.InvocationContext;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// Model errors and unbuffered partial callbacks stay on the provider thread. Intermediate
// and final responses, buffered text and approval requests use the configured processor
// or the thread delivering the response. Tool callbacks run with the tool. A fatal handler
// error escapes the delivery scope. Outside a scope a future can capture it, so log it there.
final class TokenStreamDelivery {
    private static final Logger log = LoggerFactory.getLogger(TokenStreamDelivery.class);

    private final ThreadLocal<Scope> active = new ThreadLocal<>();
    private final @Nullable Executor processor;
    private final @Nullable Executor cleanupExecutor;
    private volatile boolean fatalProcessorFailure;
    private volatile @Nullable ModelCall modelCall;
    private volatile boolean processorFailed;

    private sealed interface ModelCall {}

    private record InFlight(Runnable stop) implements ModelCall {}

    private record Answered(Runnable deliverBufferedResponses) implements ModelCall {}

    TokenStreamDelivery(@Nullable Executor processor, InvocationContext invocation) {
        this.cleanupExecutor = processor;
        this.processor = CapturedContextSupport.restoringIn(processor, invocation);
    }

    boolean hasResponseProcessor() {
        return processor != null;
    }

    Optional<Executor> cleanupExecutor() {
        return Optional.ofNullable(cleanupExecutor);
    }

    boolean hasFatalProcessorFailure() {
        return fatalProcessorFailure;
    }

    Optional<Executor> responseExecutor() {
        return Optional.ofNullable(processor).map(executor -> task -> {
            try {
                executor.execute(() -> runInScope(task, true));
            } catch (VirtualMachineError fatal) {
                fatalProcessorFailure = true;
                if (active.get() == null) {
                    // This submission is inside a future continuation, outside the delivery queue.
                    AiServiceTokenStream.logCapturedFatalError(fatal);
                }
                throw fatal;
            } catch (RuntimeException | Error failure) {
                // Retrying the failed executor could lose the only notification of this failure.
                processorFailed = true;
                throw failure;
            }
        });
    }

    void startModelCall(Runnable stop) {
        modelCall = new InFlight(stop);
    }

    void receiveResponse(Runnable deliverBufferedResponses, Runnable complete) {
        // Publish the delivery decision before completion can run any continuations.
        modelCall = new Answered(deliverBufferedResponses);
        receive(complete);
    }

    boolean hasModelCall() {
        return modelCall != null;
    }

    void stopPendingModelCall() {
        if (modelCall instanceof InFlight pending) {
            pending.stop().run();
        }
    }

    void deliverBufferedResponses() {
        if (modelCall instanceof Answered response) {
            response.deliverBufferedResponses().run();
        }
    }

    void receive(Runnable action) {
        if ((processor == null) && (active.get() != null)) {
            // Inline models can answer every round before chat() returns. Drain those
            // follow-up requests in the existing scope without growing the call stack.
            action.run();
        } else {
            runInScope(action, false);
        }
    }

    private void runInScope(Runnable action, boolean isProcessing) {
        var previous = active.get();
        var scope = new Scope(isProcessing, new ArrayDeque<>());
        active.set(scope);
        try {
            action.run();
            while (!scope.pending().isEmpty()) {
                scope.pending().remove().run();
            }
        } finally {
            if (previous == null) {
                active.remove();
            } else {
                active.set(previous);
            }
        }
    }

    void afterRegistration(Runnable action) {
        var scope = active.get();
        if (scope == null) {
            action.run();
        } else {
            scope.pending().add(action);
        }
    }

    void deliverOutcome(@Nullable Throwable failure, Runnable action) {
        // Preparation and model failures stay on their caller. A rejected submission
        // cannot be retried on the processor that just refused it.
        if (processorFailed) {
            action.run();
        } else if ((failure != null) && !(modelCall instanceof Answered)) {
            afterRegistration(action);
        } else if ((processor != null) && !isProcessingResponse()) {
            submitFinalOutcome(processor, action);
        } else {
            afterRegistration(action);
        }
    }

    private static void submitFinalOutcome(Executor processor, Runnable action) {
        // A processor can start or queue the task and still throw. Claim delivery before any callbacks run.
        var claimed = new AtomicBoolean();
        try {
            processor.execute(() -> {
                if (claimed.compareAndSet(false, true)) {
                    action.run();
                }
            });
        } catch (Throwable failure) {
            if (claimed.compareAndSet(false, true) || (failure instanceof VirtualMachineError)) {
                throw failure;
            }
            log.warn("The response processor threw after starting final delivery", failure);
        }
    }

    private boolean isProcessingResponse() {
        var scope = active.get();
        return (scope != null) && scope.isProcessing();
    }

    private record Scope(boolean isProcessing, ArrayDeque<Runnable> pending) {}
}
