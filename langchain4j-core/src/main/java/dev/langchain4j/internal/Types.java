package dev.langchain4j.internal;

import dev.langchain4j.Internal;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Builds {@link Type} instances for generic types, so that a caller can ask a
 * {@link Json.JsonCodec} for a {@code List<Foo>} without a JSON library's type token.
 *
 * <p>{@code TypeReference} and its equivalents belong to a particular library and moved package in
 * Jackson 3, which is exactly what the codec SPI exists to avoid depending on.
 */
@Internal
public final class Types {

    private Types() {}

    /**
     * The type of a {@code List<T>}.
     */
    public static Type listOf(Type elementType) {
        return parameterized(List.class, elementType);
    }

    /**
     * The type of {@code raw<typeArguments...>}, for example {@code Map<String, Object>}.
     */
    public static Type parameterized(Class<?> raw, Type... typeArguments) {
        Type[] arguments = typeArguments.clone();
        return new ParameterizedType() {

            @Override
            public Type[] getActualTypeArguments() {
                return arguments.clone();
            }

            @Override
            public Type getRawType() {
                return raw;
            }

            @Override
            public Type getOwnerType() {
                return null;
            }

            @Override
            public boolean equals(Object other) {
                return other instanceof ParameterizedType that
                        && Objects.equals(raw, that.getRawType())
                        && Objects.equals(getOwnerType(), that.getOwnerType())
                        && Arrays.equals(arguments, that.getActualTypeArguments());
            }

            @Override
            public int hashCode() {
                return Arrays.hashCode(arguments) ^ Objects.hashCode(raw);
            }

            @Override
            public String toString() {
                return raw.getTypeName() + "<"
                        + Arrays.stream(arguments).map(Type::getTypeName).collect(Collectors.joining(", "))
                        + ">";
            }
        };
    }
}
