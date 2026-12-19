package dev.langchain4j.service.guardrail;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;

import dev.langchain4j.Experimental;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailRequest;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.internal.AsyncNotSupported;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.guardrail.spi.GuardrailServiceBuilderFactory;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.CompletableFuture;

/**
 * Defines a service for executing guardrails associated with methods in an AI service.
 * Guardrails are constraints or validations applied either to input or output of a method.
 */
public interface GuardrailService {
    /**
     * Retrieves the class representing the AI service to which the guardrails apply.
     *
     * @return The {@code Class} object representing the AI service.
     */
    Class<?> aiServiceClass();

    /**
     * Executes the input guardrails associated with a given {@link Method}
     *
     * @param method The method whose input guardrails are to be executed.
     * @param request The parameters to validate against the input guardrails. Must not be null.
     * @return The result of executing the input guardrails, encapsulated in an {@code InputGuardrailResult}.
     * If no guardrails are associated with the method, a successful result is returned by default.
     * @param <MethodKey>> The type of the method key, representing a unique identifier for methods.
     */
    <MethodKey> InputGuardrailResult executeInputGuardrails(MethodKey method, InputGuardrailRequest request);

    /**
     * Non-blocking counterpart of {@link #executeInputGuardrails(Object, InputGuardrailRequest)}.
     * <p>
     * The default implementation returns a failed future carrying {@link AsyncNotSupportedException}; the internal implementation
     * ({@code AbstractGuardrailService}) overrides it, and only implementors that opt into the non-blocking
     * AI Service modes need to provide it.
     * <p>
     * An implementation must not throw and must not return {@code null}: every failure, including an invalid argument,
     * completes the returned future exceptionally.
     *
     * @param method The method whose input guardrails are to be executed.
     * @param request The parameters to validate against the input guardrails. Must not be null.
     * @return A {@link CompletableFuture} that completes with the {@link InputGuardrailResult}.
     * @param <MethodKey> The type of the method key, representing a unique identifier for methods.
     * @since 1.20.0
     */
    @Experimental
    default <MethodKey> CompletableFuture<InputGuardrailResult> executeInputGuardrailsAsync(
            MethodKey method, InputGuardrailRequest request) {
        return AsyncNotSupported.failedFuture(getClass(), "executeInputGuardrailsAsync");
    }

    /**
     * Executes the input guardrails associated with the given method and parameters,
     * and retrieves a modified or validated {@link UserMessage} based on the result.
     *
     * @param <MethodKey> The type of the method key, representing a unique identifier for methods.
     * @param method The method whose input guardrails are to be executed. Nullable.
     * @param request The parameters to validate against the input guardrails. Must not be null.
     * @return A {@link UserMessage} derived from the provided parameters and the result
     *         of the input guardrails execution. If guardrails are applied successfully,
     *         a potentially rewritten user message is returned. If no guardrails are
     *         associated with the method, the original user message is returned.
     */
    default <MethodKey> UserMessage executeGuardrails(MethodKey method, InputGuardrailRequest request) {
        return executeInputGuardrails(method, request).userMessage(request);
    }

    /**
     * Non-blocking counterpart of {@link #executeGuardrails(Object, InputGuardrailRequest)}: runs the input
     * guardrails without blocking the calling thread and yields the (possibly rewritten) {@link UserMessage}.
     * <p>
     * An implementation must not throw and must not return {@code null}: every failure, including an invalid argument,
     * completes the returned future exceptionally.
     *
     * @since 1.20.0
     */
    @Experimental
    default <MethodKey> CompletableFuture<UserMessage> executeGuardrailsAsync(
            MethodKey method, InputGuardrailRequest request) {
        CompletableFuture<InputGuardrailResult> guardrailFuture = failOnThrow(
                this,
                "executeInputGuardrailsAsync(Object, InputGuardrailRequest)",
                () -> executeInputGuardrailsAsync(method, request));
        CompletableFuture<UserMessage> result = guardrailFuture.thenApply(r -> r.userMessage(request));
        propagateCancellation(result, guardrailFuture);
        return result;
    }

    /**
     * Executes the output guardrails associated with a given {@code Method}.
     *
     * @param method The method whose output guardrails are to be executed.
     * @param request The parameters to validate against the output guardrails. Must not be null.
     * @return The result of executing the output guardrails, encapsulated in an {@code OutputGuardrailResult}.
     * If no guardrails are associated with the method, a successful result is returned by default.
     * @param <MethodKey>> The type of the method key, representing a unique identifier for methods.
     */
    <MethodKey> OutputGuardrailResult executeOutputGuardrails(MethodKey method, OutputGuardrailRequest request);

    /**
     * Non-blocking counterpart of {@link #executeOutputGuardrails(Object, OutputGuardrailRequest)}.
     * <p>
     * The default implementation returns a failed future carrying {@link AsyncNotSupportedException}; the internal implementation
     * ({@code AbstractGuardrailService}) overrides it, and only implementors that opt into the non-blocking
     * AI Service modes need to provide it.
     * <p>
     * An implementation must not throw and must not return {@code null}: every failure, including an invalid argument,
     * completes the returned future exceptionally.
     *
     * @param method The method whose output guardrails are to be executed.
     * @param request The parameters to validate against the output guardrails. Must not be null.
     * @return A {@link CompletableFuture} that completes with the {@link OutputGuardrailResult}.
     * @param <MethodKey> The type of the method key, representing a unique identifier for methods.
     * @since 1.20.0
     */
    @Experimental
    default <MethodKey> CompletableFuture<OutputGuardrailResult> executeOutputGuardrailsAsync(
            MethodKey method, OutputGuardrailRequest request) {
        return AsyncNotSupported.failedFuture(getClass(), "executeOutputGuardrailsAsync");
    }

    /**
     * Whether or not a method has any input guardrails associated with it
     * @param method The method
     * @return {@code true} If {@code method} has input guardrails. {@code false} otherwise
     * @param <MethodKey>> The type of the method key, representing a unique identifier for methods.
     */
    <MethodKey> boolean hasInputGuardrails(MethodKey method);

    /**
     * Whether or not a method has any output guardrails associated with it
     * @param method The method
     * @return {@code true} If {@code method} has output guardrails. {@code false} otherwise
     * @param <MethodKey>> The type of the method key, representing a unique identifier for methods.
     */
    <MethodKey> boolean hasOutputGuardrails(MethodKey method);

    /**
     * Executes the guardrails associated with a given method and parameters, returning the appropriate response.
     *
     * @param <MethodKey> The type of the method key, representing a unique identifier for methods.
     * @param <T> The type of response to produce
     * @param method The method whose output guardrails are to be executed. Nullable.
     * @param request The parameters to validate against the output guardrails. Must not be null.
     * @return A {@link ChatResponse} that encapsulates the output of executing the guardrails based on the provided parameters.
     */
    default <MethodKey, T> T executeGuardrails(MethodKey method, OutputGuardrailRequest request) {
        return executeOutputGuardrails(method, request).response(request);
    }

    /**
     * Validates output synchronously and allows a retry or reprompt to finish asynchronously.
     * The built-in service uses this path for {@link dev.langchain4j.service.TokenStream} with
     * concurrent tools. Guardrails and memory can still use their synchronous methods.
     * <p>
     * The default implementation calls {@link #executeGuardrails(Object, OutputGuardrailRequest)}
     * on the calling thread so existing services keep their validation and retry behavior.
     * Implementations can override this method to release the calling thread during a reprompt.
     * A TokenStream expects a {@link ChatResponse} and cancels the pending future when the stream
     * is canceled. Implementations must return a non-null future and report failures through it.
     *
     * @param method the method key, or {@code null} when no method is associated with the request
     * @param request the output to validate
     * @param <MethodKey> the type of the method key
     * @param <T> the response type
     * @return a future containing the validated response
     * @since 1.26.0
     */
    @Experimental
    default <MethodKey, T> CompletableFuture<T> executeGuardrailsWithAsyncReprompts(
            MethodKey method, OutputGuardrailRequest request) {
        return failOnThrow(() -> CompletableFuture.completedFuture(executeGuardrails(method, request)));
    }

    /**
     * Non-blocking counterpart of {@link #executeGuardrails(Object, OutputGuardrailRequest)} for the asynchronous
     * ({@code CompletableFuture}) and reactive ({@code Flow.Publisher}) AI Service modes. The output guardrails —
     * including any reprompt round-trips to the model — run without blocking the calling thread; a guardrail that
     * performs blocking I/O keeps the calling thread free only if it overrides
     * {@link dev.langchain4j.guardrail.Guardrail#validateAsync(dev.langchain4j.guardrail.GuardrailRequest)}.
     * <p>
     * An implementation must not throw and must not return {@code null}: every failure, including an invalid argument,
     * completes the returned future exceptionally.
     *
     * @since 1.20.0
     */
    @Experimental
    default <MethodKey, T> CompletableFuture<T> executeGuardrailsAsync(
            MethodKey method, OutputGuardrailRequest request) {
        CompletableFuture<OutputGuardrailResult> guardrailFuture = failOnThrow(
                this,
                "executeOutputGuardrailsAsync(Object, OutputGuardrailRequest)",
                () -> executeOutputGuardrailsAsync(method, request));
        CompletableFuture<T> result = guardrailFuture.thenApply(r -> r.response(request));
        propagateCancellation(result, guardrailFuture);
        return result;
    }

    /**
     * Creates a new instance of {@link Builder} for the specified AI service class.
     * <p>
     *     Attempts to retrieve an instance through a {@link dev.langchain4j.service.guardrail.spi.GuardrailServiceBuilderFactory}, if available.
     *     If no factory is present, it uses its own default instance.
     * </p>
     *
     * @param aiServiceClass The {@code Class} object representing the AI service for which the builder is being created.
     * @return A {@link Builder} instance initialized with the specified AI service class.
     */
    static Builder builder(Class<?> aiServiceClass) {
        return ServiceLoader.load(GuardrailServiceBuilderFactory.class)
                .findFirst()
                .map(builderFactory -> builderFactory.getBuilder(aiServiceClass))
                .orElseGet(() -> new GuardrailServiceBuilder(aiServiceClass));
    }

    /**
     * Builder class for building {@link GuardrailService} instances
     */
    interface Builder {
        /**
         * Configures the input guardrails for the builder.
         *
         * @param config The configuration for input guardrails. Must not be null.
         * @return The current instance of {@link Builder} for method chaining.
         * @throws IllegalArgumentException if {@code config} is null.
         */
        Builder inputGuardrailsConfig(dev.langchain4j.guardrail.config.InputGuardrailsConfig config);

        /**
         * Configures the output guardrails for the Builder.
         *
         * @param config The configuration for output guardrails. Must not be null.
         * @return The current instance of {@link Builder} for method chaining.
         * @throws IllegalArgumentException if {@code config} is null.
         */
        Builder outputGuardrailsConfig(dev.langchain4j.guardrail.config.OutputGuardrailsConfig config);

        /**
         * Configures the classes of input guardrails for the Builder. Existing input guardrail classes will be cleared.
         *
         * @param guardrailClasses A list of classes implementing the {@link InputGuardrail} interface to be used
         *                         as input guardrails. May be {@code null}.
         * @param <I> The type of {@link InputGuardrail}
         * @return The current instance of {@link Builder} for method chaining.
         */
        <I extends InputGuardrail> Builder inputGuardrailClasses(List<Class<? extends I>> guardrailClasses);

        /**
         * Configures the classes of input guardrails for the Builder.
         * Existing input guardrail classes will be cleared.
         *
         * @param guardrailClasses An array of classes implementing the {@link InputGuardrail} interface to be used
         *                         as input guardrails. May be {@code null}.
         * @param <I> The type of {@link InputGuardrail}
         * @return The current instance of {@link Builder} for method chaining.
         */
        default <I extends InputGuardrail> Builder inputGuardrailClasses(Class<? extends I>... guardrailClasses) {
            return Optional.ofNullable(guardrailClasses)
                    .map(g -> inputGuardrailClasses(List.of(g)))
                    .orElse(this);
        }

        /**
         * Configures the classes of output guardrails for the Builder.
         * Existing output guardrail classes will be cleared.
         *
         * @param guardrailClasses A list of classes implementing the {@link OutputGuardrail} interface to be used
         *                         as output guardrails. May be {@code null}.
         * @param <O> The type of {@link OutputGuardrail}
         * @return The current instance of {@link Builder} for method chaining.
         */
        <O extends OutputGuardrail> Builder outputGuardrailClasses(List<Class<? extends O>> guardrailClasses);

        /**
         * Configures the classes of output guardrails for the Builder.
         * Existing output guardrail classes will be cleared.
         *
         * @param guardrailClasses An array of classes implementing the {@link OutputGuardrail} interface to be used
         *                         as output guardrails. May be {@code null}.
         * @param <O> The type of {@link OutputGuardrail}
         * @return The current instance of {@link Builder} for method chaining.
         */
        default <O extends OutputGuardrail> Builder outputGuardrailClasses(Class<? extends O>... guardrailClasses) {
            return Optional.ofNullable(guardrailClasses)
                    .map(g -> outputGuardrailClasses(List.of(g)))
                    .orElse(this);
        }

        /**
         * Sets the input guardrails for the Builder. Existing input guardrails
         * will be cleared, and the provided input guardrails will be added.
         *
         * @param guardrails A list of input guardrails implementing the {@link InputGuardrail} interface.
         *                   Can be {@code null}, in which case no guardrails will be added.
         * @return The current instance of {@link Builder} for method chaining.
         */
        <I extends InputGuardrail> Builder inputGuardrails(List<I> guardrails);

        /**
         * Configures the input guardrails for the Builder.
         *
         * @param guardrails An array of input guardrails implementing the {@link InputGuardrail} interface.
         *                   May be {@code null}, in which case no guardrails will be added.
         * @return The current instance of {@link Builder} for method chaining.
         */
        default <I extends InputGuardrail> Builder inputGuardrails(I... guardrails) {
            return Optional.ofNullable(guardrails)
                    .map(ig -> inputGuardrails(List.of(ig)))
                    .orElse(this);
        }

        /**
         * Sets the output guardrails for the Builder. Existing output guardrails
         * will be cleared, and the provided output guardrails will be added.
         *
         * @param guardrails A list of output guardrails implementing the {@link OutputGuardrail}
         *                   interface. Can be {@code null}, in which case no guardrails will be added.
         * @return The current instance of {@link Builder} for method chaining.
         */
        <O extends OutputGuardrail> Builder outputGuardrails(List<O> guardrails);

        /**
         * Configures the output guardrails for the Builder.
         *
         * @param guardrails An array of output guardrails implementing the {@link OutputGuardrail} interface.
         *                   May be {@code null}, in which case no guardrails will be added.
         * @return The current instance of {@link Builder} for method chaining.
         */
        default <O extends OutputGuardrail> Builder outputGuardrails(O... guardrails) {
            return Optional.ofNullable(guardrails)
                    .map(og -> outputGuardrails(List.of(og)))
                    .orElse(this);
        }

        /**
         * Builds and returns an instance of {@link GuardrailService}.
         * This method configures input and output guardrails for each method of the service.
         * Guardrails set in the builder take precedence. If none are set, it uses the
         * method-level annotations, and if those are absent, the class-level annotations.
         * <p>
         * The guardrails and their configuration are resolved independently of each other, and separately for input
         * and output guardrails. Only the first source found is used: guardrails set in the builder, on the method and
         * on the class are not combined. Guardrails set in the builder count only when there is at least one:
         * {@code null} or an empty list does not disable the guardrails declared in annotations. Guardrail instances
         * and guardrail classes set in the builder are both used: the instances first, then the classes.
         *
         * @return an instance of {@link GuardrailService} configured with appropriate
         * input and output guardrails.
         */
        GuardrailService build();
    }
}
