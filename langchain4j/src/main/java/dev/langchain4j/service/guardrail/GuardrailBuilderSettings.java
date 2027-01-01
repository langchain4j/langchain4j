package dev.langchain4j.service.guardrail;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.classinstance.ClassInstanceLoader;
import dev.langchain4j.guardrail.Guardrail;
import dev.langchain4j.guardrail.config.GuardrailsConfig;
import dev.langchain4j.spi.classloading.ClassInstanceFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * What a guardrail service builder has been given for one kind of guardrail (for example the input guardrails of AI
 * services, or the output guardrails of tools): a configuration, guardrail instances and guardrail classes.
 * <p>
 *     Setting guardrails or guardrail classes replaces what was set before, and {@code null} clears them. The guardrails
 *     the builder resolves are the instances first, followed by the guardrails created from the classes.
 * </p>
 *
 * @param <G> The type of {@link Guardrail}
 * @param <C> The type of {@link GuardrailsConfig}
 */
final class GuardrailBuilderSettings<G extends Guardrail<?, ?>, C extends GuardrailsConfig> {

    private C config;
    private ClassInstanceFactory classInstanceFactory;
    private final List<G> guardrails = new ArrayList<>();
    private final List<Class<? extends G>> guardrailClasses = new ArrayList<>();

    void classInstanceFactory(@Nullable ClassInstanceFactory classInstanceFactory) {
        this.classInstanceFactory = classInstanceFactory;
    }

    GuardrailBuilderSettings<G, C> config(C config) {
        this.config = ensureNotNull(config, "config");
        return this;
    }

    GuardrailBuilderSettings<G, C> guardrails(List<? extends G> guardrails) {
        this.guardrails.clear();

        if (guardrails != null) {
            this.guardrails.addAll(guardrails);
        }

        return this;
    }

    GuardrailBuilderSettings<G, C> guardrailClasses(List<? extends Class<? extends G>> guardrailClasses) {
        this.guardrailClasses.clear();

        if (guardrailClasses != null) {
            this.guardrailClasses.addAll(guardrailClasses);
        }

        return this;
    }

    Optional<C> config() {
        return Optional.ofNullable(this.config);
    }

    boolean hasConfig() {
        return this.config != null;
    }

    boolean hasGuardrails() {
        return !this.guardrails.isEmpty() || !this.guardrailClasses.isEmpty();
    }

    boolean hasGuardrailsAndConfig() {
        return hasGuardrails() && hasConfig();
    }

    /**
     * The guardrails to run: the instances that were set, then the guardrails created from the classes that were set.
     * The classes are instantiated on every call.
     */
    List<G> resolveGuardrails() {
        return Stream.concat(this.guardrails.stream(), instantiateGuardrailClasses().stream())
                .collect(Collectors.toCollection(ArrayList::new));
    }

    List<Class<? extends G>> guardrailClasses() {
        return List.copyOf(this.guardrailClasses);
    }

    List<G> guardrailInstances() {
        return List.copyOf(this.guardrails);
    }

    private List<G> instantiateGuardrailClasses() {
        return this.guardrailClasses.stream().<G>map(this::create).toList();
    }

    List<G> createAll(Class<? extends G>[] guardrailClasses) {
        ensureNotNull(guardrailClasses, "guardrailClasses");
        return Stream.of(guardrailClasses).<G>map(this::create).toList();
    }

    G create(Class<? extends G> guardrailClass) {
        return instantiate(guardrailClass, this.classInstanceFactory);
    }

    static <G> G instantiate(Class<? extends G> guardrailClass, @Nullable ClassInstanceFactory classInstanceFactory) {
        ensureNotNull(guardrailClass, "guardrailClass");
        if (classInstanceFactory == null) {
            return ClassInstanceLoader.getClassInstance(guardrailClass);
        }
        // the executors skip a null guardrail, so it must be rejected here
        return ensureNotNull(
                classInstanceFactory.getInstanceOfClass(guardrailClass),
                "The ClassInstanceFactory returned no instance of %s",
                guardrailClass.getName());
    }
}
