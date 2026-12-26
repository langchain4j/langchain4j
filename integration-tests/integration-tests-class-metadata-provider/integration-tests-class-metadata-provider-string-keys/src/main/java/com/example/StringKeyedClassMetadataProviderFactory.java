package com.example;

import dev.langchain4j.spi.classloading.ClassMetadataProviderFactory;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * A {@link ClassMetadataProviderFactory} whose method keys are strings, as a framework that does not work with
 * {@link Method}s would have. A key belongs to the class that was scanned (or, for a tool method, the class that
 * declares it), so the inherited methods of two AI services have different keys.
 * {@link #resolveMethodKey(Class, Method)} tells the guardrail services how a {@link Method} maps to those keys, also
 * for tool classes, which are not scanned beforehand with {@link #getNonStaticMethodsOnClass(Class)}.
 */
public class StringKeyedClassMetadataProviderFactory implements ClassMetadataProviderFactory<String> {
    private final Map<String, Method> methodsByKey = new ConcurrentHashMap<>();

    @Override
    public <T extends Annotation> Optional<T> getAnnotation(String methodKey, Class<T> annotationClass) {
        return Optional.ofNullable(methodsByKey.get(methodKey)).map(method -> method.getAnnotation(annotationClass));
    }

    @Override
    public <T extends Annotation> Optional<T> getAnnotation(Class<?> clazz, Class<T> annotationClass) {
        return Optional.ofNullable(clazz.getAnnotation(annotationClass));
    }

    @Override
    public <T extends Annotation> Optional<T> getDeclaredAnnotation(Class<?> clazz, Class<T> annotationClass) {
        return Optional.ofNullable(clazz.getDeclaredAnnotation(annotationClass));
    }

    @Override
    public Iterable<String> getNonStaticMethodsOnClass(Class<?> clazz) {
        return Stream.of(clazz.getMethods())
                .filter(method -> !Modifier.isStatic(method.getModifiers()))
                .map(method -> {
                    var key = keyOf(clazz, method);
                    methodsByKey.put(key, method);
                    return key;
                })
                .toList();
    }

    @Override
    public Optional<String> resolveMethodKey(Class<?> clazz, Method method) {
        var key = keyOf(clazz, method);
        methodsByKey.putIfAbsent(key, method);
        return Optional.of(key);
    }

    private static String keyOf(Class<?> clazz, Method method) {
        return "%s#%s%s".formatted(clazz.getName(), method.getName(), Arrays.toString(method.getParameterTypes()));
    }
}
