package dev.langchain4j.spi.classloading;

import dev.langchain4j.Experimental;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.Optional;

/**
 * A factory interface for providing access to class metadata. Intended to be implemented by downstream frameworks.
 * <p>
 *     {@code dev.langchain4j.classloading.ReflectionBasedClassMetadataProviderFactory}
 *     provides an implementation that uses reflection, which is probably fine in most cases, but this provides hooks for
 *     other frameworks (like Quarkus) which don't use reflection to provide class metadata.
 * </p>
 * <p>
 *     It is asked about AI service classes and their methods, for the AI service guardrail annotations, and also about
 *     tool classes, for the tool guardrail annotations ({@code ToolInputGuardrails} and {@code ToolOutputGuardrails}):
 *     {@link #getDeclaredAnnotation(Class, Class)} is called with the class of the object a {@code @Tool} method is
 *     invoked on (for a JDK dynamic proxy, which only implements interfaces, the class that declares the method), and
 *     with each of its superclasses and interfaces, in the order LangChain4j defines. A factory must return {@link Optional#empty()} for an
 *     annotation or a class it has no metadata for, and must not throw.
 * </p>
 * <p>
 *     The method keys this factory returns from {@link #getNonStaticMethodsOnClass(Class)} identify methods wherever
 *     the caller needs to refer to a method of a class it scanned. Code that is handed a {@link Method} instead (for
 *     example the AI service method being invoked) uses {@link #resolveMethodKey(Class, Method)} to find the key that
 *     corresponds to it, which matters for a factory whose keys are not {@link Method}s.
 * </p>
 *
 * @param <MethodKey> The type of the method key, representing a unique identifier for methods. Can be whatever it needs to be.
 */
public interface ClassMetadataProviderFactory<MethodKey> {
    /**
     * Retrieves an annotation of the specified type from the given method.
     *
     * @param <T> The type of the annotation to locate, which must extend {@link Annotation}.
     * @param method The method from which the annotation is to be retrieved.
     * @param annotationClass The class object corresponding to the annotation type to find.
     * @return An {@code Optional} containing the located annotation, or an empty {@code Optional} if the annotation
     *         is not present on the specified method.
     */
    <T extends Annotation> Optional<T> getAnnotation(MethodKey method, Class<T> annotationClass);

    /**
     * Retrieves an annotation of the specified type from the given class.
     *
     * @param <T> The type of the annotation to locate, which must extend {@link Annotation}.
     * @param clazz The class from which the annotation is to be retrieved.
     * @param annotationClass The class object corresponding to the annotation type to find.
     * @return An {@code Optional} containing the located annotation, or an empty {@code Optional} if the annotation
     *         is not present on the specified class.
     */
    <T extends Annotation> Optional<T> getAnnotation(Class<?> clazz, Class<T> annotationClass);

    /**
     * Retrieves an annotation of the specified type declared on the given class itself, like
     * {@link Class#getDeclaredAnnotation(Class)}: not one the class inherits from a superclass, and not one of its
     * interfaces. LangChain4j calls it where it walks a class hierarchy itself, in an order it defines, so an answer
     * found on a supertype would change that order.
     *
     * @implSpec The default implementation returns {@link #getAnnotation(Class, Class)}, which is right for a factory
     *           whose {@code getAnnotation(Class, Class)} only returns annotations declared on the class. A factory
     *           whose {@code getAnnotation(Class, Class)} also searches superclasses or interfaces (as Spring's
     *           {@code AnnotationUtils.findAnnotation} does) must override this method.
     *
     * @param <T> The type of the annotation to locate, which must extend {@link Annotation}.
     * @param clazz The class from which the annotation is to be retrieved.
     * @param annotationClass The class object corresponding to the annotation type to find.
     * @return An {@code Optional} containing the annotation, or an empty {@code Optional} if the annotation is not
     *         declared on the specified class.
     * @since 1.25.0
     */
    @Experimental
    default <T extends Annotation> Optional<T> getDeclaredAnnotation(Class<?> clazz, Class<T> annotationClass) {
        return getAnnotation(clazz, annotationClass);
    }

    /**
     * Retrieves an iterable containing method keys for all non-static methods defined in the specified class.
     *
     * @param clazz The class from which to retrieve methods.
     * @return An iterable of method keys corresponding to the methods of the specified class.
     */
    Iterable<MethodKey> getNonStaticMethodsOnClass(Class<?> clazz);

    /**
     * Resolves the method key of this factory that corresponds to a {@link Method} of a class it scanned.
     * <p>
     *     The keys returned by {@link #getNonStaticMethodsOnClass(Class)} are what this factory uses to identify
     *     methods. A caller that only has the {@link Method} (for example, the AI service method being invoked) calls
     *     this method with the class it scanned and the {@link Method} to find the corresponding key, which must be
     *     equal to the key {@link #getNonStaticMethodsOnClass(Class)} returns for that method of that class.
     * </p>
     * <p>
     *     The class is the one that was scanned, which is not always the class that declares the method: for a
     *     {@code ServiceA extends Base} whose {@code chat()} is declared in {@code Base}, the method is
     *     {@code Base.chat()}, the same {@link Method} as for any other class that inherits it. A factory whose keys
     *     belong to one scanned class uses the class to tell them apart.
     * </p>
     * <p>
     *     A factory whose keys are not {@link Method}s must override this method. Otherwise the guardrail service
     *     cannot match the AI service method being invoked to the guardrails declared for it, and those guardrails do
     *     not run (LangChain4j logs a warning when that happens). A factory whose keys are {@link Method}s does not
     *     need to override it.
     * </p>
     * <p>
     *     This method is called when AI service methods are invoked, possibly concurrently and on threads that must
     *     not block, so it must be thread-safe and fast, and must not block. Callers may cache the result, so the
     *     same class and method must always resolve to the same key.
     * </p>
     *
     * @param clazz  The class that was scanned with {@link #getNonStaticMethodsOnClass(Class)}. Never {@code null}.
     * @param method The method to resolve the key of. Never {@code null}.
     * @return An {@code Optional} containing the key this factory uses for the method of the class, or an empty
     *         {@code Optional} if this factory has no key of its own for it, which is what the default implementation
     *         returns. Never {@code null}. On an empty result, a caller may still look the {@link Method} itself up
     *         among keys it compares with {@code equals}, but never passes it to the methods of this factory that take
     *         a method key.
     * @since 1.25.0
     */
    @Experimental
    default Optional<MethodKey> resolveMethodKey(Class<?> clazz, Method method) {
        return Optional.empty();
    }
}
