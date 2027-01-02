package dev.langchain4j.service.guardrail;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Internal;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailExecutor;
import dev.langchain4j.guardrail.InputGuardrailRequest;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailExecutor;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.spi.classloading.ClassMetadataProviderFactory;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Responsible for managing and applying input and output guardrails to methods
 * of a specified AI service class. Guardrails are defined through annotations at either the
 * class or method level and are used to enforce constraints, validation, or transformation
 * logic on inputs and outputs of AI service methods.
 *
 * This class handles the initialization, configuration, and execution of input and output
 * guardrail logic for the methods of the associated AI service class, ensuring both input
 * and output constraints are applied automatically when methods are invoked.
 * <p>
 *     The executors are registered under method keys, and every lookup finds the executor by the key it is given.
 *     The guardrail service that {@link GuardrailService#builder(Class)} builds by default registers them under the
 *     keys of the {@link ClassMetadataProviderFactory} that scanned the AI service class, and also accepts the
 *     {@link Method} of the AI service method being invoked: it translates a {@link Method} that is not registered as
 *     is into the factory's key with {@link ClassMetadataProviderFactory#resolveMethodKey(Class, Method)}, in every lookup,
 *     blocking and non-blocking alike. A subclass created through the protected constructor does not translate.
 * </p>
 * <p>
 *     When a lookup is given a {@link Method} that has no key, and none of the registered keys is a {@link Method},
 *     the guardrails of that method cannot be found, so a warning is logged, once per method.
 * </p>
 */
@Internal
public abstract class AbstractGuardrailService implements GuardrailService {
    private static final Logger log = LoggerFactory.getLogger(AbstractGuardrailService.class);

    private final Class<?> aiServiceClass;
    private final KeyedGuardrailExecutors<InputGuardrailRequest, InputGuardrailResult, InputGuardrailExecutor>
            inputGuardrails;
    private final KeyedGuardrailExecutors<OutputGuardrailRequest, OutputGuardrailResult, OutputGuardrailExecutor>
            outputGuardrails;
    private final Map<Method, Optional<?>> keysByMethod = new ConcurrentHashMap<>();
    private final boolean hasOnlyKeysThatAreNotMethods;

    /**
     * Creates a service that looks up the executors by the keys it is given, as is: a {@link Method} that is not
     * registered as is has no guardrails. A subclass whose keys are not {@link Method}s has to translate a
     * {@link Method} into its key itself, in every lookup method it overrides, the non-blocking ones included.
     * Otherwise a warning is logged, once per method, when a lookup is given a {@link Method}.
     *
     * @param aiServiceClass   the AI service class
     * @param inputGuardrails  the input guardrail executor of each method key. {@code null} means none.
     * @param outputGuardrails the output guardrail executor of each method key. {@code null} means none.
     */
    protected AbstractGuardrailService(
            Class<?> aiServiceClass,
            Map<Object, InputGuardrailExecutor> inputGuardrails,
            Map<Object, OutputGuardrailExecutor> outputGuardrails) {
        this(aiServiceClass, inputGuardrails, outputGuardrails, method -> Optional.empty());
    }

    /**
     * Creates a service that translates a {@link Method} that is not registered as is into the key it is registered
     * under.
     *
     * @param methodKeyResolver finds the key a {@link Method} is registered under. It is never called with
     *                          {@code null}, and its answer is cached, for the input and output guardrails alike.
     *                          When it finds no key and none of the registered keys is a {@link Method}, a warning
     *                          is logged, once per method.
     */
    AbstractGuardrailService(
            Class<?> aiServiceClass,
            Map<Object, InputGuardrailExecutor> inputGuardrails,
            Map<Object, OutputGuardrailExecutor> outputGuardrails,
            Function<Method, Optional<?>> methodKeyResolver) {
        this.aiServiceClass = ensureNotNull(aiServiceClass, "aiServiceClass");
        ensureNotNull(methodKeyResolver, "methodKeyResolver");
        this.hasOnlyKeysThatAreNotMethods = hasOnlyKeysThatAreNotMethods(inputGuardrails, outputGuardrails);
        Function<Method, Optional<?>> cachedResolver =
                method -> this.keysByMethod.computeIfAbsent(method, m -> resolveMethodKey(m, methodKeyResolver));
        this.inputGuardrails =
                new KeyedGuardrailExecutors<>(inputGuardrails, InputGuardrailResult::success, cachedResolver);
        this.outputGuardrails =
                new KeyedGuardrailExecutors<>(outputGuardrails, OutputGuardrailResult::success, cachedResolver);
    }

    @Override
    public Class<?> aiServiceClass() {
        return this.aiServiceClass;
    }

    @Override
    public <MethodKey> InputGuardrailResult executeInputGuardrails(MethodKey method, InputGuardrailRequest request) {
        return this.inputGuardrails.execute(method, request);
    }

    @Override
    public <MethodKey> CompletableFuture<InputGuardrailResult> executeInputGuardrailsAsync(
            MethodKey method, InputGuardrailRequest request) {
        return this.inputGuardrails.executeAsync(method, request);
    }

    @Override
    public <MethodKey> OutputGuardrailResult executeOutputGuardrails(MethodKey method, OutputGuardrailRequest request) {
        return this.outputGuardrails.execute(method, request);
    }

    @Override
    public <MethodKey> CompletableFuture<OutputGuardrailResult> executeOutputGuardrailsAsync(
            MethodKey method, OutputGuardrailRequest request) {
        return this.outputGuardrails.executeAsync(method, request);
    }

    Optional<OutputGuardrailExecutor> outputGuardrailExecutor(Object method) {
        return outputGuardrails.executor(method);
    }

    @Override
    public <MethodKey> boolean hasInputGuardrails(MethodKey method) {
        return this.inputGuardrails.hasGuardrails(method);
    }

    @Override
    public <MethodKey> boolean hasOutputGuardrails(MethodKey method) {
        return this.outputGuardrails.hasGuardrails(method);
    }

    // These methods below really only exist for testing purposes
    // That's why they are package-scoped
    int getInputGuardrailMethodCount() {
        return this.inputGuardrails.registeredCount();
    }

    int getOutputGuardrailMethodCount() {
        return this.outputGuardrails.registeredCount();
    }

    <MethodKey> Optional<dev.langchain4j.guardrail.config.InputGuardrailsConfig> getInputConfig(MethodKey method) {
        return this.inputGuardrails.executor(method).map(InputGuardrailExecutor::config);
    }

    <MethodKey> Optional<dev.langchain4j.guardrail.config.OutputGuardrailsConfig> getOutputConfig(MethodKey method) {
        return this.outputGuardrails.executor(method).map(OutputGuardrailExecutor::config);
    }

    <MethodKey> List<InputGuardrail> getInputGuardrails(MethodKey method) {
        return this.inputGuardrails
                .executor(method)
                .map(InputGuardrailExecutor::guardrails)
                .orElseGet(List::of);
    }

    <MethodKey> List<OutputGuardrail> getOutputGuardrails(MethodKey method) {
        return this.outputGuardrails
                .executor(method)
                .map(OutputGuardrailExecutor::guardrails)
                .orElseGet(List::of);
    }

    /**
     * Called, at most once per method, when no key is found for a {@link Method} and none of the registered keys is a
     * {@link Method}: the guardrails of that method, if it has any, do not run.
     */
    void warnNoKeyFor(Method method) {
        log.warn("""
                No guardrail method key was found for method {} of AI service {}, whose guardrails are \
                registered under keys that are not java.lang.reflect.Method, so the guardrails of that method, \
                if it has any, do not run. If the keys come from a ClassMetadataProviderFactory, override its \
                resolveMethodKey(Class, Method). If a subclass of AbstractGuardrailService registers them, \
                translate the Method into its key in every lookup it overrides, the non-blocking ones included.""", method, this.aiServiceClass.getName());
    }

    private Optional<?> resolveMethodKey(Method method, Function<Method, Optional<?>> methodKeyResolver) {
        var key = methodKeyResolver.apply(method);

        if (key.isEmpty() && this.hasOnlyKeysThatAreNotMethods) {
            warnNoKeyFor(method);
        }

        return key;
    }

    private static boolean hasOnlyKeysThatAreNotMethods(
            Map<Object, InputGuardrailExecutor> inputGuardrails,
            Map<Object, OutputGuardrailExecutor> outputGuardrails) {
        var keys = Stream.<Map<Object, ?>>of(inputGuardrails, outputGuardrails)
                .flatMap(executors -> Optional.ofNullable(executors).stream())
                .flatMap(executors -> executors.keySet().stream())
                .toList();

        return !keys.isEmpty() && keys.stream().noneMatch(key -> key instanceof Method);
    }
}
