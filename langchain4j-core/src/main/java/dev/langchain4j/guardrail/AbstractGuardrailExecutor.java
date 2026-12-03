package dev.langchain4j.guardrail;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Internal;
import dev.langchain4j.guardrail.GuardrailResult.Failure;
import dev.langchain4j.guardrail.config.GuardrailsConfig;
import dev.langchain4j.internal.CancellationChain;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.observability.api.event.GuardrailExecutedEvent;
import dev.langchain4j.observability.api.event.GuardrailExecutedEvent.GuardrailExecutedEventBuilder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.UnaryOperator;

/**
 * Abstract base class for {@link GuardrailExecutor}s.
 * @param <C>
 *            The type of {@link GuardrailsConfig} to use for configuration
 * @param <P>
 *            The type of {@link GuardrailRequest} to validate
 * @param <R>
 *            The type of {@link GuardrailResult} to return
 * @param <G>
 *            The type of {@link Guardrail}s being executed
 * @param <E> The type of {@link GuardrailExecutedEvent} to be fired
 * @param <F>
 *            The type of {@link Failure} to return
 */
@Internal
public abstract sealed class AbstractGuardrailExecutor<
                C extends GuardrailsConfig,
                P extends GuardrailRequest<P>,
                R extends GuardrailResult<R>,
                G extends Guardrail<P, R>,
                E extends GuardrailExecutedEvent<P, R, G>,
                F extends Failure>
        implements GuardrailExecutor<C, P, R, G, E>
        permits InputGuardrailExecutor, OutputGuardrailExecutor, AbstractToolGuardrailExecutor {

    private final C config;
    private final List<G> guardrails;

    protected AbstractGuardrailExecutor(C config, List<G> guardrails) {
        ensureNotNull(config, "config");
        this.config = config;
        this.guardrails = Optional.ofNullable(guardrails).orElseGet(List::of);
    }

    /**
     * Creates a failure result from some {@link Failure}s.
     * @param failures The failures
     * @return A {@link GuardrailResult} containing the failures
     */
    protected abstract R createFailure(List<F> failures);

    /**
     * Creates a success result.
     * @return A {@link GuardrailResult} representing success
     */
    protected abstract R createSuccess();

    /**
     * Creates a {@link GuardrailException} using the provided message and optional cause.
     *
     * @param message The detailed message for the exception.
     * @param cause   The underlying cause of the exception, or null if no cause is available.
     * @return A new instance of {@link GuardrailException} constructed with the provided message and cause.
     */
    protected abstract GuardrailException createGuardrailException(String message, Throwable cause);

    /**
     * Creates an empty instance of {@link GuardrailExecutedEventBuilder} used for constructing observability event objects.
     *
     * @return An initialized instance of {@link GuardrailExecutedEventBuilder} with the appropriate type parameters.
     */
    protected abstract GuardrailExecutedEventBuilder<P, R, G, E> createEmptyObservabilityEventBuilderInstance();

    @Override
    public C config() {
        return this.config;
    }

    @Override
    public List<G> guardrails() {
        return this.guardrails;
    }

    /**
     * Validates a guardrail against a set of request.
     * <p>
     *     If any kind of {@link Exception} is thrown during validation, it will be wrapped in a {@link GuardrailException}.
     * </p>
     * @param request The {@link GuardrailRequest} to validate
     * @param guardrail The {@link Guardrail} to evaluate against
     * @throws GuardrailException If any kind of {@link Exception} is thrown during validation
     * @return The {@link GuardrailResult} of the validation
     */
    protected R validate(P request, G guardrail) {
        ensureNotNull(request, "request");
        ensureNotNull(guardrail, "guardrail");

        try {
            return CurrentInvocation.callWith(invocationContextOf(request), () -> guardrail.validate(request))
                    .validatedBy(guardrail.getClass());
        } catch (Exception e) {
            throw createGuardrailException(e.getMessage(), e);
        }
    }

    static InvocationContext invocationContextOf(GuardrailRequest<?> request) {
        return request.requestParams() == null ? null : request.requestParams().invocationContext();
    }

    /**
     * Handles a fatal result.
     * @param accumulatedResult The accumulated result
     * @param result The fatal result
     * @return The fatal result, possibly wrapped/modified in some way
     */
    protected R handleFatalResult(R accumulatedResult, R result) {
        return result;
    }

    protected void fireObservabilityEvent(
            InvocationContext invocationContext, P request, R result, G guardrail, Duration duration) {
        request.requestParams()
                .aiservicelistenerregistrar()
                .fireEvent(createEmptyObservabilityEventBuilderInstance()
                        .invocationContext(invocationContext)
                        .request(request)
                        .result(result)
                        .guardrailClass((Class<G>) guardrail.getClass())
                        .guardrailName(guardrail.name())
                        .duration(duration)
                        .build());
    }

    protected R executeGuardrails(P request) {
        ensureNotNull(request, "request");

        var accumulatedRequest = request;
        var accumulatedResult = createSuccess();

        for (var guardrail : this.guardrails) {
            if (guardrail != null) {
                var before = System.nanoTime();
                var result = validate(accumulatedRequest, guardrail);
                var after = System.nanoTime();
                Duration duration = Duration.ofNanos(after - before);
                fireObservabilityEvent(
                        request.requestParams().invocationContext(), accumulatedRequest, result, guardrail, duration);

                if (result.isFatal()) {
                    // Fatal result, so stop right here and don't do any more processing
                    return handleFatalResult(accumulatedResult, result);
                }

                if (result.hasRewrittenResult()) {
                    accumulatedRequest = rewriteRequest(accumulatedRequest, result);
                }

                accumulatedResult = composeResult(accumulatedResult, result);

                if (!result.isSuccess() && stopAfterNonFatalFailure()) {
                    return accumulatedResult;
                }
            }
        }

        return accumulatedResult;
    }

    /**
     * Whether a non-fatal failure should stop the remaining guardrails of the chain.
     * The default is to keep running and aggregate the failures. A fatal result always
     * stops the chain, independently of this method.
     */
    protected boolean stopAfterNonFatalFailure() {
        return false;
    }

    /**
     * Non-blocking counterpart of {@link #validate(GuardrailRequest, Guardrail)}: runs a single guardrail's
     * {@link Guardrail#validateAsync(GuardrailRequest)} and wraps any failure in a {@link GuardrailException},
     * mirroring the synchronous error handling.
     */
    protected CompletableFuture<R> validateAsync(P request, G guardrail, CancellationChain chain) {
        return failOnThrow(() -> {
            ensureNotNull(request, "request");
            ensureNotNull(guardrail, "guardrail");

            CompletableFuture<R> inFlight = failOnThrow(
                    guardrail,
                    "validateAsync(GuardrailRequest)",
                    () -> CurrentInvocation.callWith(
                            invocationContextOf(request), () -> guardrail.validateAsync(request)));
            chain.track(inFlight);
            return inFlight.handle((result, error) -> {
                if (error != null) {
                    Throwable cause = unwrapCompletionException(error);
                    if (cause instanceof CancellationException cancellation) {
                        throw cancellation;
                    }
                    throw createGuardrailException(cause.getMessage(), cause);
                }
                return result.validatedBy(guardrail.getClass());
            });
        });
    }

    /**
     * Non-blocking counterpart of {@link #executeGuardrails(GuardrailRequest)}: runs the configured guardrails
     * sequentially (each guardrail sees the result of any rewrite by the previous one), firing the observability
     * event and short-circuiting on a fatal result, without blocking the calling thread.
     */
    protected CompletableFuture<R> executeGuardrailsAsync(P request, CancellationChain chain) {
        return failOnThrow(() -> {
            ensureNotNull(request, "request");
            return executeGuardrailsAsync(request, request, createSuccess(), 0, chain);
        });
    }

    /**
     * Runs the guardrails like {@link #executeGuardrailsAsync(GuardrailRequest, CancellationChain)} in a single pass,
     * then applies {@code finisher} to the result, and returns a future that cancels the in-flight guardrail when it
     * is canceled. If {@code finisher} throws, the future completes exceptionally with that exception.
     * <p>
     *     This is the shared body of the {@code executeAsync} of executors that have no retry loop.
     * </p>
     *
     * @param request The request to validate
     * @param finisher Applied to the result of the chain, e.g. to throw on a failure the executor does not tolerate
     * @return A future completing with the result returned by {@code finisher}
     */
    CompletableFuture<R> executeGuardrailsAsyncAndFinish(P request, UnaryOperator<R> finisher) {
        var result = new CompletableFuture<R>();
        failOnThrow(() -> executeGuardrailsAsync(request, new CancellationChain(result)))
                .thenApply(finisher)
                .whenComplete((guardrailResult, error) -> Optional.ofNullable(error)
                        .ifPresentOrElse(
                                err -> result.completeExceptionally(unwrapCompletionException(err)),
                                () -> result.complete(guardrailResult)));
        return result;
    }

    private CompletableFuture<R> executeGuardrailsAsync(
            P originalRequest, P accumulatedRequest, R accumulatedResult, int index, CancellationChain chain) {

        if (index >= this.guardrails.size()) {
            return CompletableFuture.completedFuture(accumulatedResult);
        }

        var guardrail = this.guardrails.get(index);
        if (guardrail == null) {
            return executeGuardrailsAsync(originalRequest, accumulatedRequest, accumulatedResult, index + 1, chain);
        }

        var before = System.nanoTime();
        var currentRequest = accumulatedRequest;
        return validateAsync(currentRequest, guardrail, chain).thenCompose(result -> {
            var after = System.nanoTime();
            fireObservabilityEvent(
                    originalRequest.requestParams().invocationContext(),
                    currentRequest,
                    result,
                    guardrail,
                    Duration.ofNanos(after - before));

            if (result.isFatal()) {
                return CompletableFuture.completedFuture(handleFatalResult(accumulatedResult, result));
            }

            var nextRequest = result.hasRewrittenResult() ? rewriteRequest(currentRequest, result) : currentRequest;
            var nextResult = composeResult(accumulatedResult, result);
            if (!result.isSuccess() && stopAfterNonFatalFailure()) {
                return CompletableFuture.completedFuture(nextResult);
            }
            return executeGuardrailsAsync(originalRequest, nextRequest, nextResult, index + 1, chain);
        });
    }

    /**
     * Produces the request the next guardrail of the chain validates, once a guardrail returned a rewrite.
     * <p>
     *     The default implementation replaces the text of the request with {@link GuardrailResult#successfulText()}.
     *     Executors whose results can carry more than text override it.
     * </p>
     *
     * @param request The request the guardrail validated
     * @param result The successful result of the guardrail, which {@linkplain GuardrailResult#hasRewrittenResult() carries a rewrite}
     * @return The request for the next guardrail
     */
    P rewriteRequest(P request, R result) {
        return request.withText(result.successfulText());
    }

    /**
     * Composes an accumulated result with the result of the guardrail that just ran.
     * <p>
     *     When both results are successful, a rewrite carried by the newer result wins, otherwise any rewrite
     *     carried by the older result is preserved. Failures take precedence over successes and are merged when
     *     both results failed.
     * </p>
     */
    protected R composeResult(R oldResult, R newResult) {
        if (oldResult.isSuccess() && newResult.isSuccess()) {
            // Both succeeded, so a rewrite from the newer result wins, otherwise keep any earlier rewrite
            return (!newResult.hasRewrittenResult() && oldResult.hasRewrittenResult()) ? oldResult : newResult;
        }

        if (oldResult.isSuccess()) {
            return newResult;
        }

        if (newResult.isSuccess()) {
            return oldResult;
        }

        var failures = new ArrayList<F>(oldResult.failures());
        failures.addAll(newResult.failures());

        return createFailure(failures);
    }

    /**
     * A generic abstract builder class for creating instances of {@link GuardrailExecutor}.
     *
     * @param <C>
     *            The type of {@link GuardrailsConfig} to use for configuration
     * @param <P>
     *            The type of {@link GuardrailRequest} to validate
     * @param <R>
     *            The type of {@link GuardrailResult} to return
     * @param <G>
     *            The type of {@link Guardrail}s being executed
     * @param <E> The type of {@link GuardrailExecutedEvent} to be fired
     *
     * This class is sealed to restrict subclassing to only specific permitted classes, such as
     * {@link InputGuardrailExecutor.InputGuardrailExecutorBuilder} and
     * {@link OutputGuardrailExecutor.OutputGuardrailExecutorBuilder}.
     *
     * It provides methods to configure and manage the guardrails and their associated configurations,
     * eventually culminating in the construction of a specific {@link GuardrailExecutor}.
     */
    public abstract static sealed class GuardrailExecutorBuilder<
                    C extends GuardrailsConfig,
                    R extends GuardrailResult<R>,
                    P extends GuardrailRequest<P>,
                    G extends Guardrail<P, R>,
                    E extends GuardrailExecutedEvent<P, R, G>,
                    B extends GuardrailExecutorBuilder<C, R, P, G, E, B>>
            permits InputGuardrailExecutor.InputGuardrailExecutorBuilder,
                    OutputGuardrailExecutor.OutputGuardrailExecutorBuilder,
                    ToolInputGuardrailExecutor.ToolInputGuardrailExecutorBuilder,
                    ToolOutputGuardrailExecutor.ToolOutputGuardrailExecutorBuilder {

        private final C defaultConfig;
        private C config;
        private List<G> guardrails = new ArrayList<>();

        protected GuardrailExecutorBuilder(C defaultConfig) {
            this.defaultConfig = ensureNotNull(defaultConfig, "defaultConfig");
        }

        /**
         * Constructs and returns an instance of {@link GuardrailExecutor}.
         *
         * This method finalizes the building process, using the configuration and guardrails
         * provided, to create a fully-formed {@link GuardrailExecutor} instance. The returned
         * instance enables execution of guardrails on given parameters.
         *
         * @return A fully initialized instance of {@link GuardrailExecutor}, ready to validate
         *         interactions based on the configured guardrails and parameters.
         */
        public abstract GuardrailExecutor<C, P, R, G, E> build();

        /**
         * Retrieves the current configuration instance used by this builder.
         *
         * @return The configuration set in the builder.
         */
        protected C config() {
            return (this.config != null) ? this.config : this.defaultConfig;
        }

        /**
         * Retrieves the list of guardrails configured in the builder.
         * Guardrails are validation rules applied to interactions with the model, ensuring that inputs or outputs
         * meet required conditions for safety and correctness.
         *
         * @return A list containing the configured guardrails.
         */
        protected List<G> guardrails() {
            return this.guardrails;
        }

        /**
         * Sets the configuration for the guardrail executor builder.
         *
         * @param config The configuration instance to be set, which implements {@link GuardrailsConfig}.
         *               This can be null if no specific configuration is required.
         * @return The updated instance of the builder, allowing for method chaining.
         */
        public B config(C config) {
            this.config = config;
            return (B) this;
        }

        /**
         * Updates the list of guardrails for the builder. The provided guardrails will replace
         * the current list of guardrails in the builder. If the provided list is null, all
         * existing guardrails will be cleared.
         *
         * @param guardrails A list of guardrails to be set for the builder. It can be null,
         *                   in which case the current list of guardrails will be cleared.
         * @return The updated instance of the builder, allowing for method chaining.
         */
        public B guardrails(List<G> guardrails) {
            this.guardrails.clear();

            if (guardrails != null) {
                this.guardrails.addAll(guardrails);
            }

            return (B) this;
        }

        /**
         * Updates the builder with the specified guardrails. This method accepts
         * a variadic array of guardrails, which will be used to replace the current
         * set of guardrails in the builder. If the input is null, the existing
         * guardrails will remain unchanged.
         *
         * @param guardrails An optional array of guardrails to be set for the builder.
         *                   Null values are accepted and will not clear existing guardrails.
         * @return The updated instance of the builder, allowing for method chaining.
         */
        public B guardrails(G... guardrails) {
            Optional.ofNullable(guardrails).map(List::of).ifPresent(this::guardrails);

            return (B) this;
        }
    }
}
