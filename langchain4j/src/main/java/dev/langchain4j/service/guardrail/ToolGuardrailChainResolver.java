package dev.langchain4j.service.guardrail;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static java.util.function.Predicate.not;

import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailExecutor;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailExecutor;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.guardrail.config.ToolOutputGuardrailsConfig;
import dev.langchain4j.internal.ArgumentsRewriteNoteTemplates;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.spi.classloading.ClassInstanceFactory;
import dev.langchain4j.spi.classloading.ClassMetadataProviderFactory;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves the tool guardrail chains of the tools of an AI service: what {@link GuardrailServiceBuilder} does at build
 * time for the methods of an AI service, this does whenever a tool is bound (see {@link DefaultToolGuardrailService}
 * for why). It is created by {@link ToolGuardrailServiceBuilder#build()} and is immutable.
 * <p>
 *     The input chain of a tool is, in this order: the global guardrails (given to the builder), the guardrails of the
 *     nearest {@link ToolInputGuardrails} annotation of the class hierarchy of the tool, those of the nearest
 *     annotation of the tool method in its override chain, then the {@link AiServiceTool} guardrails. The output chain
 *     runs the levels in the reverse order (the {@link AiServiceTool} guardrails, the method, the class, then the
 *     global guardrails), so that the global guardrails check what the LLM gets. Within a level, the order is the one
 *     the guardrails are given in.
 * </p>
 * <p>
 *     Duplicates are removed from a chain, keeping the global position (first for input, last for output), and
 *     otherwise the first occurrence. A guardrail created from a class, by the builder or from an annotation, is
 *     identified by its class: these guardrails are created without arguments and the configuration is the same for
 *     the whole chain, so they are identical. A guardrail instance supplied by the user is only identified by itself.
 * </p>
 * <p>
 *     The executors of the global guardrails alone are created once, and shared by every tool that has no guardrails
 *     of its own (no annotations and no {@link AiServiceTool} guardrails), such as the tools of an MCP server, which
 *     are bound anew for every invocation. Executors are immutable, so sharing them is safe.
 * </p>
 */
final class ToolGuardrailChainResolver {

    private static final Logger log = LoggerFactory.getLogger(ToolGuardrailChainResolver.class);

    private final ClassInstanceFactory classInstanceFactory;
    private final List<GuardrailEntry<ToolInputGuardrail>> globalInputGuardrails;
    private final List<GuardrailEntry<ToolOutputGuardrail>> globalOutputGuardrails;
    private final ToolInputGuardrailsConfig inputConfig;
    private final ToolInputGuardrailsConfig effectiveInputConfig;
    private final ToolOutputGuardrailsConfig outputConfig;
    private final ClassMetadataProviderFactory<Object> classMetadataProviderFactory;
    private final Optional<ToolInputGuardrailExecutor> globalInputExecutor;
    private final Optional<ToolOutputGuardrailExecutor> globalOutputExecutor;
    private final Map<AnnotationSite, List<? extends GuardrailEntry<?>>> annotationGuardrails =
            new ConcurrentHashMap<>();

    /**
     * @param globalInputGuardrails        the input guardrails that apply to every tool, in the order they run
     * @param globalOutputGuardrails       the output guardrails that apply to every tool, in the order they run
     * @param inputConfig                  the configuration of the input executors. {@code null} means the default.
     * @param outputConfig                 the configuration of the output executors. {@code null} means the default.
     * @param classMetadataProviderFactory finds the annotations of the classes of the tools
     */
    ToolGuardrailChainResolver(
            List<GuardrailEntry<ToolInputGuardrail>> globalInputGuardrails,
            List<GuardrailEntry<ToolOutputGuardrail>> globalOutputGuardrails,
            ToolInputGuardrailsConfig inputConfig,
            ToolOutputGuardrailsConfig outputConfig,
            ClassMetadataProviderFactory<Object> classMetadataProviderFactory) {
        this(
                globalInputGuardrails,
                globalOutputGuardrails,
                inputConfig,
                outputConfig,
                classMetadataProviderFactory,
                null);
    }

    /**
     * Same as the other constructor, with the factory that creates the guardrails of the annotations.
     * {@code null} means the default.
     */
    ToolGuardrailChainResolver(
            List<GuardrailEntry<ToolInputGuardrail>> globalInputGuardrails,
            List<GuardrailEntry<ToolOutputGuardrail>> globalOutputGuardrails,
            ToolInputGuardrailsConfig inputConfig,
            ToolOutputGuardrailsConfig outputConfig,
            ClassMetadataProviderFactory<Object> classMetadataProviderFactory,
            @Nullable ClassInstanceFactory classInstanceFactory) {
        this.classInstanceFactory = classInstanceFactory;
        this.globalInputGuardrails = copy(globalInputGuardrails);
        this.globalOutputGuardrails = copy(globalOutputGuardrails);
        this.inputConfig = inputConfig;
        this.effectiveInputConfig = ensureValidNoteTemplate(Optional.ofNullable(inputConfig)
                .orElseGet(() -> ToolInputGuardrailsConfig.builder().build()));
        this.outputConfig = outputConfig;
        this.classMetadataProviderFactory = ensureNotNull(classMetadataProviderFactory, "classMetadataProviderFactory");
        this.globalInputExecutor = executor(
                chain(this.globalInputGuardrails, List.of()), guardrails -> newInputExecutor(inputConfig, guardrails));
        this.globalOutputExecutor = executor(
                outputChain(List.of(), this.globalOutputGuardrails),
                guardrails -> newOutputExecutor(outputConfig, guardrails));
    }

    /**
     * Checks the template of the arguments rewrite note of the configuration the tools run with, whoever built it (a
     * framework's builder factory, or an implementation of its own), so that a bad template fails when the AI service
     * is built, and not after a tool ran. The default template is known to be valid.
     */
    private static ToolInputGuardrailsConfig ensureValidNoteTemplate(ToolInputGuardrailsConfig config) {
        if (config.isArgumentsRewriteNoteEnabled()
                && (config.argumentsRewriteNoteTemplate()
                        != ToolInputGuardrailsConfig.DEFAULT_ARGUMENTS_REWRITE_NOTE_TEMPLATE)) {
            ArgumentsRewriteNoteTemplates.ensureValid(config.argumentsRewriteNoteTemplate());
        }
        return config;
    }

    ToolInputGuardrailsConfig inputConfig() {
        return this.effectiveInputConfig;
    }

    /**
     * Resolves the chains of the tool, and returns the key that holds their executors. The annotations are read when
     * the executor of the tool is a {@link DefaultToolExecutor}: the class hierarchy starts at the runtime class of
     * the object it invokes the method on (see {@link #annotatedClass}).
     *
     * @param owner the service the tool is bound to
     * @param tool  the tool
     */
    DefaultToolKey resolve(DefaultToolGuardrailService owner, AiServiceTool tool) {
        ensureNotNull(tool, "tool");
        var defaultToolExecutor = Optional.of(tool.toolExecutor())
                .filter(DefaultToolExecutor.class::isInstance)
                .map(DefaultToolExecutor.class::cast);
        var method =
                defaultToolExecutor.map(DefaultToolExecutor::originalMethod).orElse(null);

        Class<?> annotatedClass = defaultToolExecutor
                .<Class<?>>map(DefaultToolExecutor::targetClass)
                .map(clazz -> (method != null) ? annotatedClass(clazz, method) : clazz)
                .orElse(null);

        var ownInputGuardrails = ownGuardrails(
                annotationGuardrails(
                        annotatedClass,
                        method,
                        ToolInputGuardrails.class,
                        ToolInputGuardrails::value,
                        ToolGuardrailStage.INPUT),
                tool.toolInputGuardrails(),
                ToolGuardrailStage.INPUT);

        var ownOutputGuardrails = ownGuardrails(
                annotationGuardrails(
                        annotatedClass,
                        method,
                        ToolOutputGuardrails.class,
                        ToolOutputGuardrails::value,
                        ToolGuardrailStage.OUTPUT),
                tool.toolOutputGuardrails(),
                ToolGuardrailStage.OUTPUT);

        return new DefaultToolKey(
                owner,
                tool.toolSpecification(),
                tool.toolSource(),
                chainExecutor(
                        ownInputGuardrails,
                        this.globalInputExecutor,
                        () -> chain(this.globalInputGuardrails, ownInputGuardrails),
                        guardrails -> newInputExecutor(this.inputConfig, guardrails)),
                chainExecutor(
                        ownOutputGuardrails,
                        this.globalOutputExecutor,
                        () -> outputChain(ownOutputGuardrails, this.globalOutputGuardrails),
                        guardrails -> newOutputExecutor(this.outputConfig, guardrails)));
    }

    private static <G, E> Optional<E> chainExecutor(
            List<GuardrailEntry<G>> own,
            Optional<E> globalExecutor,
            Supplier<List<G>> chain,
            Function<List<G>, E> newExecutor) {
        return own.isEmpty() ? globalExecutor : executor(chain.get(), newExecutor);
    }

    private static <G, E> Optional<E> executor(List<G> guardrails, Function<List<G>, E> newExecutor) {
        return Optional.of(guardrails).filter(not(List::isEmpty)).map(newExecutor);
    }

    static ToolInputGuardrailExecutor newInputExecutor(
            ToolInputGuardrailsConfig config, List<ToolInputGuardrail> guardrails) {

        return ToolInputGuardrailExecutor.builder()
                .config(config)
                .guardrails(guardrails)
                .build();
    }

    static ToolOutputGuardrailExecutor newOutputExecutor(
            ToolOutputGuardrailsConfig config, List<ToolOutputGuardrail> guardrails) {

        return ToolOutputGuardrailExecutor.builder()
                .config(config)
                .guardrails(guardrails)
                .build();
    }

    /**
     * The class whose hierarchy holds the annotations of a tool method: the class of the object the method is invoked
     * on when it is the declaring class of the method or a subclass of it (a proxy that subclasses the class of the
     * application, such as a CGLIB proxy, reaches the annotations of that class through its hierarchy). Otherwise,
     * and always for a JDK dynamic proxy, the declaring class of the method: a JDK proxy only implements interfaces,
     * so the annotations of the class of the application would be lost, and those of the other interfaces of the
     * proxy, which have nothing to do with the tool, would apply.
     */
    private static Class<?> annotatedClass(Class<?> runtimeClass, Method method) {
        return (method.getDeclaringClass().isAssignableFrom(runtimeClass) && !Proxy.isProxyClass(runtimeClass))
                ? runtimeClass
                : method.getDeclaringClass();
    }

    /**
     * The annotations of the tool, in the order their levels run: for input, the nearest one of its class hierarchy,
     * then the nearest one of its method in the override chain; for output, the method one, then the class one. The
     * two levels add up; within a level, the nearest declaration wins.
     *
     * @param toolClass the class of the tool, {@code null} if it has none
     * @param method    the method of the tool, {@code null} if it has none
     */
    private <A extends Annotation> List<A> annotations(
            Class<?> toolClass, Method method, Class<A> annotationType, ToolGuardrailStage stage) {
        var classAnnotation =
                Optional.ofNullable(toolClass).flatMap(clazz -> findClassAnnotation(clazz, annotationType));
        var methodAnnotation = Optional.ofNullable(method)
                .flatMap(toolMethod -> findMethodAnnotation(
                        Optional.<Class<?>>ofNullable(toolClass).orElseGet(toolMethod::getDeclaringClass),
                        toolMethod,
                        annotationType));
        return (stage == ToolGuardrailStage.OUTPUT)
                ? Stream.concat(methodAnnotation.stream(), classAnnotation.stream())
                        .toList()
                : Stream.concat(classAnnotation.stream(), methodAnnotation.stream())
                        .toList();
    }

    /**
     * The guardrails created from the annotations of the tool, in the order their levels run. They are created once per
     * class and method, so a tool that is bound again (for example a tool of a {@link ToolProvider}, bound for every
     * invocation) gets the same guardrails.
     */
    @SuppressWarnings("unchecked")
    private <A extends Annotation, G> List<GuardrailEntry<G>> annotationGuardrails(
            Class<?> toolClass,
            Method method,
            Class<A> annotationType,
            Function<A, Class<? extends G>[]> guardrailClasses,
            ToolGuardrailStage stage) {
        return (List<GuardrailEntry<G>>) this.annotationGuardrails.computeIfAbsent(
                new AnnotationSite(toolClass, method, annotationType),
                site -> annotations(toolClass, method, annotationType, stage).stream()
                        .flatMap(annotation -> Stream.of(guardrailClasses.apply(annotation)))
                        .map(guardrailClass -> GuardrailEntry.fromClass(
                                guardrailClass,
                                GuardrailBuilderSettings.instantiate(guardrailClass, this.classInstanceFactory)))
                        .toList());
    }

    /**
     * The guardrails that belong to the tool itself, in the order they run: for input, those of its annotations
     * (class, then method), then the {@link AiServiceTool} guardrails; for output, the reverse order of the levels.
     *
     * @param fromAnnotations the guardrails of the annotations, already in the order of {@code stage}
     */
    private static <G> List<GuardrailEntry<G>> ownGuardrails(
            List<GuardrailEntry<G>> fromAnnotations, List<? extends G> guardrailInstances, ToolGuardrailStage stage) {
        var fromInstances =
                guardrailInstances.stream().map(GuardrailEntry::<G>fromInstance).toList();
        return (stage == ToolGuardrailStage.OUTPUT)
                ? Stream.concat(fromInstances.stream(), fromAnnotations.stream())
                        .toList()
                : Stream.concat(fromAnnotations.stream(), fromInstances.stream())
                        .toList();
    }

    /**
     * Finds the annotation on the class, then on its superclasses, then on its interfaces, through
     * {@link ClassMetadataProviderFactory#getDeclaredAnnotation(Class, Class)}: the nearest one wins, so an annotation
     * on a subclass replaces the one of its parents (and an annotation with no guardrails removes them). The answer of
     * the factory is final: a class it returns no annotation for has none.
     */
    private <A extends Annotation> Optional<A> findClassAnnotation(Class<?> clazz, Class<A> annotationType) {
        return nearest(
                hierarchy(clazz)
                        .flatMap(
                                c -> this.classMetadataProviderFactory.getDeclaredAnnotation(c, annotationType).stream()
                                        .map(annotation -> new Declared<>(c.getName(), annotation)))
                        .toList(),
                clazz.getName(),
                annotationType);
    }

    /**
     * Finds the annotation of a tool method in its override chain, by reflection: on the method of {@code clazz} (the
     * class the tool runs on) that is the tool method or overrides it, then on the methods it overrides in the
     * superclasses, then in the interfaces. {@code @Tool} can be on any method of the chain. The nearest annotation
     * wins, so an annotation on an implementation applies when {@code @Tool} is on an interface, and the reverse.
     * An overload with the same name is not part of the chain.
     */
    private static <A extends Annotation> Optional<A> findMethodAnnotation(
            Class<?> clazz, Method method, Class<A> annotationType) {
        // Read by reflection for now: the ClassMetadataProviderFactory identifies methods by its own keys, and has no
        // way yet to find the key of a Method. Going through the factory for methods too comes with that.
        return nearest(
                hierarchy(clazz)
                        .flatMap(c -> sameMethodIn(c, method).stream())
                        .flatMap(m -> Optional.ofNullable(m.getAnnotation(annotationType)).stream()
                                .map(annotation -> new Declared<>(
                                        "%s#%s".formatted(m.getDeclaringClass().getName(), m.getName()), annotation)))
                        .toList(),
                "%s#%s".formatted(clazz.getName(), method.getName()),
                annotationType);
    }

    /**
     * The method of {@code clazz} that is {@code method}, overrides it, or is overridden by it: the same name and
     * parameter types, or, for a method of a generic type (whose parameters are erased), an override that the compiler
     * bridged (see {@link #overridesThroughABridge}). An overload is not part of the override chain, and neither is a
     * method that cannot override or be overridden (see {@link #canBeInOverrideChain}). When more than one method of
     * the class could be the generic override, none is taken. Bridge methods themselves are skipped.
     */
    private static Optional<Method> sameMethodIn(Class<?> clazz, Method method) {
        var candidates = Stream.of(clazz.getDeclaredMethods())
                .filter(not(Method::isBridge))
                .filter(candidate -> candidate.equals(method) || canBeInOverrideChain(candidate, method))
                .filter(candidate -> candidate.getName().equals(method.getName()))
                .filter(candidate -> candidate.getParameterCount() == method.getParameterCount())
                .toList();
        return candidates.stream()
                .filter(candidate -> Arrays.equals(candidate.getParameterTypes(), method.getParameterTypes()))
                .findFirst()
                .or(() -> Optional.of(candidates.stream()
                                .filter(candidate -> overridesThroughABridge(candidate, method))
                                .toList())
                        .filter(overrides -> overrides.size() == 1)
                        .map(overrides -> overrides.get(0)));
    }

    /**
     * Whether a method with the same signature as {@code method} in another class can override it or be overridden by
     * it: neither is private or static, and a package-private one is in the same package as the other.
     */
    private static boolean canBeInOverrideChain(Method candidate, Method method) {
        var samePackage = candidate
                .getDeclaringClass()
                .getPackageName()
                .equals(method.getDeclaringClass().getPackageName());
        return isOverridable(candidate)
                && isOverridable(method)
                && ((!isPackagePrivate(candidate) && !isPackagePrivate(method)) || samePackage);
    }

    private static boolean isOverridable(Method method) {
        return !Modifier.isPrivate(method.getModifiers()) && !Modifier.isStatic(method.getModifiers());
    }

    private static boolean isPackagePrivate(Method method) {
        int modifiers = method.getModifiers();
        return !Modifier.isPublic(modifiers) && !Modifier.isProtected(modifiers) && !Modifier.isPrivate(modifiers);
    }

    /**
     * Whether two methods with the same name and different parameter types override each other through generics: one
     * is declared by a subtype of the declaring type of the other, their parameter types are assignable, and the
     * subtype declares the bridge method that the compiler adds for such an override, with the erased parameter types
     * of the overridden method. An overload has no such bridge.
     */
    private static boolean overridesThroughABridge(Method first, Method second) {
        var firstClass = first.getDeclaringClass();
        var secondClass = second.getDeclaringClass();
        var isFirstTheOverride = (firstClass != secondClass) && secondClass.isAssignableFrom(firstClass);
        var isSecondTheOverride = (firstClass != secondClass) && firstClass.isAssignableFrom(secondClass);
        return hasAssignableParameters(first, second)
                && ((isFirstTheOverride && declaresBridge(firstClass, second))
                        || (isSecondTheOverride && declaresBridge(secondClass, first)));
    }

    private static boolean hasAssignableParameters(Method candidate, Method method) {
        var candidateTypes = candidate.getParameterTypes();
        var methodTypes = method.getParameterTypes();
        return IntStream.range(0, methodTypes.length)
                .allMatch(i -> candidateTypes[i].isAssignableFrom(methodTypes[i])
                        || methodTypes[i].isAssignableFrom(candidateTypes[i]));
    }

    private static boolean declaresBridge(Class<?> clazz, Method overridden) {
        return Stream.of(clazz.getDeclaredMethods())
                .filter(Method::isBridge)
                .anyMatch(bridge -> bridge.getName().equals(overridden.getName())
                        && Arrays.equals(bridge.getParameterTypes(), overridden.getParameterTypes()));
    }

    private static <A extends Annotation> Optional<A> nearest(
            List<Declared<A>> declarations, String site, Class<A> annotationType) {
        if ((declarations.size() > 1) && log.isDebugEnabled()) {
            log.debug(
                    "@{} of {} applies to {}, and hides the one(s) of {}",
                    annotationType.getSimpleName(),
                    declarations.get(0).site(),
                    site,
                    declarations.stream().skip(1).map(Declared::site).toList());
        }
        return declarations.stream().findFirst().map(Declared::annotation);
    }

    private record Declared<A extends Annotation>(String site, A annotation) {}

    /**
     * The class, its superclasses up to {@code Object} (excluded: it declares no tool), then their interfaces, nearest
     * first: the interfaces the classes implement, then the interfaces those extend, level by level, so an interface
     * comes before the interfaces it extends, also when another interface of the class extends them too.
     */
    private static Stream<Class<?>> hierarchy(Class<?> clazz) {
        var classes = new ArrayList<Class<?>>();

        Class<?> current = clazz;
        while ((current != null) && (current != Object.class)) {
            classes.add(current);
            current = current.getSuperclass();
        }

        var interfaces = new LinkedHashSet<Class<?>>();

        for (List<Class<?>> level = classes; !level.isEmpty(); ) {
            level = level.stream()
                    .flatMap(c -> Stream.of(c.getInterfaces()))
                    .filter(interfaces::add)
                    .toList();
        }

        return Stream.concat(classes.stream(), interfaces.stream());
    }

    /**
     * The input chain: the global guardrails, then the ones of the tool, removing duplicates and keeping the first
     * occurrence (so the global position wins).
     */
    static <G> List<G> chain(List<GuardrailEntry<G>> global, List<GuardrailEntry<G>> own) {
        return withoutDuplicates(Stream.concat(global.stream(), own.stream()));
    }

    /**
     * The output chain: the ones of the tool, then the global guardrails, removing duplicates. A duplicate of a global
     * guardrail runs at the global position (last); any other duplicate at its first occurrence.
     */
    static <G> List<G> outputChain(List<GuardrailEntry<G>> own, List<GuardrailEntry<G>> global) {
        var globalIdentities =
                global.stream().map(ToolGuardrailChainResolver::identity).collect(Collectors.toUnmodifiableSet());
        return withoutDuplicates(Stream.concat(
                own.stream().filter(entry -> !globalIdentities.contains(identity(entry))), global.stream()));
    }

    /**
     * The guardrails, without duplicates, keeping the first occurrence. This is the one place that decides what a
     * duplicate is: a guardrail created from a class is identified by its class, a user-supplied instance by its
     * identity.
     */
    private static <G> List<G> withoutDuplicates(Stream<GuardrailEntry<G>> entries) {
        return entries
                .collect(Collectors.toMap(
                        ToolGuardrailChainResolver::identity,
                        GuardrailEntry::guardrail,
                        (first, duplicate) -> first,
                        LinkedHashMap::new))
                .values()
                .stream()
                .toList();
    }

    private static Object identity(GuardrailEntry<?> entry) {
        return entry.fromClass() ? entry.guardrailClass() : new SameInstance(entry.guardrail());
    }

    private record AnnotationSite(Class<?> toolClass, Method method, Class<? extends Annotation> annotationType) {}

    private record SameInstance(Object guardrail) {

        @Override
        public boolean equals(Object o) {
            return (o instanceof SameInstance other) && (guardrail == other.guardrail);
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(guardrail);
        }
    }
}
