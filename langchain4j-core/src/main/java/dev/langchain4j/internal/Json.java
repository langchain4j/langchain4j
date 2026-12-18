package dev.langchain4j.internal;

import static dev.langchain4j.spi.ServiceHelper.loadFactory;

import dev.langchain4j.Internal;
import dev.langchain4j.exception.JsonException;
import dev.langchain4j.exception.JsonReadException;
import dev.langchain4j.exception.JsonWriteException;
import dev.langchain4j.spi.json.JsonCodecFactory;
import java.lang.reflect.Type;

/**
 * JSON helper class. It is supposed to be used by "tools" and "structured output" functionalities.
 */
@Internal
public class Json {

    private Json() {}

    /**
     * The abstract JSON codec interface.
     *
     * <p>A new implementation should report every failure as a {@link JsonException}: a
     * {@link JsonReadException} when reading, a {@link JsonWriteException} when writing, keeping
     * its JSON library's own exception as the {@linkplain Throwable#getCause() cause}. That is what
     * lets one implementation stand in for another without callers noticing which library is
     * underneath.
     *
     * <p>The Jackson 2 implementations shipped here do not do that yet - they wrap the library's
     * exception in a plain {@link RuntimeException}, as they always have, and will move in the next
     * major version. So a caller that must work against any implementation catches
     * {@link RuntimeException}.
     */
    @Internal
    public interface JsonCodec {

        /**
         * Convert the given object to JSON.
         *
         * @param o the object to convert.
         * @return the JSON string.
         * @throws JsonWriteException if the object has no JSON representation, from an implementation
         *         that reports the typed exceptions; otherwise a {@link RuntimeException}.
         */
        String toJson(Object o);

        /**
         * Convert the given JSON string to an object of the given class.
         *
         * @param json the JSON string.
         * @param type the class of the object.
         * @param <T>  the type of the object.
         * @return the object.
         * @throws JsonReadException if the JSON is malformed or does not describe the given type, from an
         *         implementation that reports the typed exceptions; otherwise a {@link RuntimeException}.
         */
        <T> T fromJson(String json, Class<T> type);

        /**
         * Convert the given JSON string to an object of the given type.
         *
         * @param json the JSON string.
         * @param type the type of the object.
         * @param <T>  the type of the object.
         * @return the object.
         * @throws JsonReadException if the JSON is malformed or does not describe the given type, from an
         *         implementation that reports the typed exceptions; otherwise a {@link RuntimeException}.
         */
        <T> T fromJson(String json, Type type);

        /**
         * Convert the given JSON string to an object of the given type, reading every floating-point JSON
         * number as a {@link java.math.BigDecimal} when the target type does not determine the numeric Java
         * type (for example {@code Object}, {@code Map<String, Object>} or {@code List<Object>}).
         * This keeps the decimal digits of the JSON text exactly as written, instead of rounding them to the
         * nearest {@code double} (for example {@code 0.10000000000000001} would otherwise become {@code 0.1}).
         * Integral numbers, strings, booleans and null are read as by {@link #fromJson(String, Type)}.
         *
         * <p>The default implementation delegates to {@link #fromJson(String, Type)}; implementations that can
         * preserve the decimal digits override it.
         *
         * @param json the JSON string.
         * @param type the type of the object.
         * @param <T>  the type of the object.
         * @return the object.
         * @throws JsonReadException if the JSON is malformed or does not describe the given type, from an
         *         implementation that reports the typed exceptions; otherwise a {@link RuntimeException}.
         */
        default <T> T fromJsonWithBigDecimalsForFloats(String json, Type type) {
            return fromJson(json, type);
        }
    }

    private static final JsonCodec CODEC = loadCodec();

    private static JsonCodec loadCodec() {
        // Substituted by quarkus-langchain4j for native image (@TargetClass/@Substitute in its
        // Substitutions), so this name and signature are depended on from outside despite being
        // private. Renaming it breaks that build with no compile error here.
        JsonCodecFactory factory = loadFactory(JsonCodecFactory.class);
        return factory != null ? factory.create() : new JacksonJsonCodec();
    }

    /**
     * Convert the given object to JSON.
     *
     * @param o the object to convert.
     * @return the JSON string.
     * @throws JsonWriteException if the object has no JSON representation, from an implementation
     *         that reports the typed exceptions; otherwise a {@link RuntimeException}.
     */
    public static String toJson(Object o) {
        return CODEC.toJson(o);
    }

    /**
     * Convert the given JSON string to an object of the given class.
     *
     * @param json the JSON string.
     * @param type the class of the object.
     * @param <T>  the type of the object.
     * @return the object.
     * @throws JsonReadException if the JSON is malformed or does not describe the given type, from an
     *         implementation that reports the typed exceptions; otherwise a {@link RuntimeException}.
     */
    public static <T> T fromJson(String json, Class<T> type) {
        return CODEC.fromJson(json, type);
    }

    /**
     * Convert the given JSON string to an object of the given type.
     *
     * @param json the JSON string.
     * @param type the type of the object.
     * @param <T>  the type of the object.
     * @return the object.
     * @throws JsonReadException if the JSON is malformed or does not describe the given type, from an
     *         implementation that reports the typed exceptions; otherwise a {@link RuntimeException}.
     */
    public static <T> T fromJson(String json, Type type) {
        return CODEC.fromJson(json, type);
    }

    /**
     * Convert the given JSON string to an object of the given type, reading every floating-point JSON number
     * as a {@link java.math.BigDecimal} when the target type does not determine the numeric Java type.
     * Unlike {@link #fromJson(String, Type)}, this keeps the decimal digits of the JSON text exactly as written
     * instead of rounding them to the nearest {@code double}.
     *
     * @param json the JSON string.
     * @param type the type of the object.
     * @param <T>  the type of the object.
     * @return the object.
     * @throws JsonReadException if the JSON is malformed or does not describe the given type, from an
     *         implementation that reports the typed exceptions; otherwise a {@link RuntimeException}.
     */
    public static <T> T fromJsonWithBigDecimalsForFloats(String json, Type type) {
        return CODEC.fromJsonWithBigDecimalsForFloats(json, type);
    }
}
