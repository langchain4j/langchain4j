package dev.langchain4j.spi.classloading;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.annotation.Annotation;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ClassMetadataProviderFactoryTest {

    @Retention(RetentionPolicy.RUNTIME)
    @interface Marker {}

    @Marker
    static class Annotated {}

    /** A factory that only implements the abstract methods. */
    private static final class ClassLookupOnly implements ClassMetadataProviderFactory<Method> {

        @Override
        public <T extends Annotation> Optional<T> getAnnotation(Method method, Class<T> annotationClass) {
            return Optional.empty();
        }

        @Override
        public <T extends Annotation> Optional<T> getAnnotation(Class<?> clazz, Class<T> annotationClass) {
            return Optional.ofNullable(clazz.getAnnotation(annotationClass));
        }

        @Override
        public Iterable<Method> getNonStaticMethodsOnClass(Class<?> clazz) {
            return List.of();
        }
    }

    @Test
    void the_declared_lookup_delegates_to_the_class_lookup_by_default() {
        var factory = new ClassLookupOnly();

        assertThat(factory.getDeclaredAnnotation(Annotated.class, Marker.class))
                .isEqualTo(factory.getAnnotation(Annotated.class, Marker.class))
                .isPresent();
        assertThat(factory.getDeclaredAnnotation(Object.class, Marker.class)).isEmpty();
    }

    @Test
    void by_default_a_method_has_no_key_so_callers_fall_back_to_the_method_itself() throws Exception {
        var method = Object.class.getMethod("toString");

        assertThat(new ClassLookupOnly().resolveMethodKey(Object.class, method)).isEmpty();
    }
}
