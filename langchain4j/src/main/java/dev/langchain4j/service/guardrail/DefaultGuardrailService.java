package dev.langchain4j.service.guardrail;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;

import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailExecutor;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailExecutor;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Responsible for managing and applying input and output guardrails
 * to methods of a specified AI service class. Guardrails are defined through annotations
 * at either the class or method level and are used to enforce constraints or rules for
 * processing requests and responses.
 *
 * This class initializes guardrails for all methods of the specified AI service class,
 * allowing input and output validation, transformation, or restriction through the
 * specified guardrail implementations. The guardrails can be customized through configurations
 * specific to each guardrail type.
 * <p>
 *     Obtain instances via {@link GuardrailService#builder(Class)}
 * </p>
 */
final class DefaultGuardrailService extends AbstractGuardrailService {
    DefaultGuardrailService(
            Class<?> aiServiceClass,
            Map<Object, InputGuardrailExecutor> inputGuardrails,
            Map<Object, OutputGuardrailExecutor> outputGuardrails,
            Function<Method, Optional<?>> methodKeyResolver) {
        super(aiServiceClass, inputGuardrails, outputGuardrails, methodKeyResolver);
    }

    @Override
    public <MethodKey, T> CompletableFuture<T> executeGuardrailsWithAsyncReprompts(
            MethodKey method, OutputGuardrailRequest request) {
        var validation = failOnThrow(() -> outputGuardrailExecutor(method)
                .map(executor -> executor.executeWithAsyncReprompts(request))
                .orElseGet(() -> CompletableFuture.completedFuture(OutputGuardrailResult.success())));
        // thenApply would wrap an ordinary failure, making it indistinguishable from a
        // CompletionException that a custom executor explicitly threw.
        var response = new CompletableFuture<T>();
        validation.whenComplete((result, failure) -> {
            if (failure != null) {
                response.completeExceptionally(failure);
            } else {
                try {
                    response.complete(result.response(request));
                } catch (Throwable conversionFailure) {
                    response.completeExceptionally(conversionFailure);
                }
            }
        });
        propagateCancellation(response, validation);
        return response;
    }

    // These methods below really only exist for testing purposes
    // Thats why they are package-scoped
    Optional<dev.langchain4j.guardrail.config.InputGuardrailsConfig> getInputConfig(String methodName) {
        return findMethod(methodName).flatMap(super::getInputConfig);
    }

    Optional<dev.langchain4j.guardrail.config.OutputGuardrailsConfig> getOutputConfig(String methodName) {
        return findMethod(methodName).flatMap(super::getOutputConfig);
    }

    List<InputGuardrail> getInputGuardrails(String methodName) {
        return findMethod(methodName).map(super::getInputGuardrails).orElseGet(List::of);
    }

    List<OutputGuardrail> getOutputGuardrails(String methodName) {
        return findMethod(methodName).map(super::getOutputGuardrails).orElseGet(List::of);
    }

    private Optional<Method> findMethod(String methodName) {
        return Stream.of(aiServiceClass().getMethods())
                .filter(method -> methodName.equals(method.getName()))
                .findFirst();
    }
}
