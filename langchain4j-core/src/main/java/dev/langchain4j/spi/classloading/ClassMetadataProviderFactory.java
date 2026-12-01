package dev.langchain4j.spi.classloading;

import dev.langchain4j.Experimental;
import java.lang.annotation.Annotation;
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
}
