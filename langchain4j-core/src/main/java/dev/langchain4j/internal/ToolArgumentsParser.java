package dev.langchain4j.internal;

import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static java.util.function.Predicate.not;

import dev.langchain4j.Internal;
import dev.langchain4j.exception.ToolArgumentsException;
import java.lang.reflect.Type;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Leniently parses the JSON arguments of a tool execution request.
 * Shared by the tool executor and the tool guardrail requests so both interpret arguments identically.
 *
 * @since 1.25.0
 */
@Internal
public class ToolArgumentsParser {

    private static final Pattern TRAILING_COMMA_PATTERN = Pattern.compile(",(\\s*[}\\]])");
    private static final Pattern LEADING_TRAILING_QUOTE_PATTERN = Pattern.compile("^\"|\"$");
    private static final Pattern ESCAPED_QUOTE_PATTERN = Pattern.compile("\\\\\"");

    private static final Type MAP_TYPE = Types.parameterized(Map.class, String.class, Object.class);

    private ToolArgumentsParser() {}

    /**
     * Converts a JSON arguments string to a map. Null or blank input, and the JSON literal {@code null}, give an
     * empty map.
     * If the first parse fails, the input is normalized (surrounding quotes removed, escaped quotes
     * unescaped, trailing commas removed) and parsed once more; a second failure propagates.
     *
     * @param arguments json string
     * @return the parsed map (mutable, unless it is empty), never {@code null}
     */
    public static Map<String, Object> argumentsAsMap(@Nullable String arguments) {
        // the JSON literal null parses to a null map, which Optional.map turns into an empty Optional
        return Optional.ofNullable(arguments)
                .filter(not(Utils::isNullOrBlank))
                .map(ToolArgumentsParser::parseLeniently)
                .orElseGet(Map::of);
    }

    /**
     * Parses the arguments like {@link #argumentsAsMap(String)}, but reads every floating-point number as a
     * {@link java.math.BigDecimal} when the position in the JSON does not determine the numeric Java type.
     * The decimal digits of the JSON text are kept exactly as written, instead of being rounded to the nearest
     * {@code double} (for example {@code 0.10000000000000001} would otherwise become {@code 0.1}).
     * Integral numbers, strings, booleans and null are parsed as by {@link #argumentsAsMap(String)}; floating-point
     * numbers are read as {@link java.math.BigDecimal} at any depth of the JSON object.
     *
     * @param arguments json string
     * @return the parsed map (mutable, unless it is empty), never {@code null}
     */
    public static Map<String, Object> argumentsAsExactMap(@Nullable String arguments) {
        return Optional.ofNullable(arguments)
                .filter(not(Utils::isNullOrBlank))
                .map(ToolArgumentsParser::parseLenientlyExact)
                .orElseGet(Map::of);
    }

    /**
     * Parses the arguments like {@link #argumentsAsMap(String)}, into a deep, unmodifiable map: nested objects are maps,
     * nested arrays are lists, and JSON {@code null} values are kept as {@code null} map values.
     *
     * @throws ToolArgumentsException if the arguments are not a valid JSON object
     */
    public static Map<String, Object> argumentsAsReadOnlyMap(@Nullable String arguments) {
        try {
            return readOnlyMap(argumentsAsMap(arguments));
        } catch (RuntimeException e) {
            throw new ToolArgumentsException(
                    "Tool arguments are not a valid JSON object: %s".formatted(e.getMessage()), e);
        }
    }

    private static Map<String, Object> readOnlyMap(Map<?, ?> map) {
        // JSON null values are kept, which the map collectors do not allow
        Map<String, Object> copy = new LinkedHashMap<>();
        map.forEach((key, value) -> copy.put(String.valueOf(key), readOnly(value)));
        return Collections.unmodifiableMap(copy);
    }

    private static Object readOnly(Object value) {
        Object readOnly = value;

        if (value instanceof Map<?, ?> map) {
            readOnly = readOnlyMap(map);
        } else if (value instanceof List<?> list) {
            readOnly = list.stream().map(ToolArgumentsParser::readOnly).toList();
        }

        return readOnly;
    }

    private static @Nullable Map<String, Object> parseLeniently(String arguments) {
        return parseLeniently(arguments, Json::fromJson);
    }

    private static @Nullable Map<String, Object> parseLenientlyExact(String arguments) {
        return parseLeniently(arguments, Json::fromJsonWithBigDecimalsForFloats);
    }

    private static @Nullable Map<String, Object> parseLeniently(String arguments, ArgumentsMapReader reader) {
        try {
            return reader.read(arguments, MAP_TYPE);
        } catch (Exception ignored) {
            return reader.read(removeTrailingComma(normalizeJsonString(arguments)), MAP_TYPE);
        }
    }

    @FunctionalInterface
    private interface ArgumentsMapReader {
        @Nullable
        Map<String, Object> read(String json, Type type);
    }

    /**
     * Removes trailing commas before closing braces or brackets in JSON strings.
     *
     * @param json the JSON string
     * @return the corrected JSON string
     */
    static String removeTrailingComma(String json) {
        if (isNullOrEmpty(json)) {
            return json;
        }
        return TRAILING_COMMA_PATTERN.matcher(json).replaceAll("$1");
    }

    /**
     * Normalizes a JSON string by removing leading and trailing quotes and unescaping internal double quotes.
     *
     * @param arguments the raw JSON string
     * @return the normalized JSON string
     */
    static String normalizeJsonString(String arguments) {
        if (isNullOrEmpty(arguments)) {
            return arguments;
        }

        Matcher leadingTrailingMatcher = LEADING_TRAILING_QUOTE_PATTERN.matcher(arguments);
        String normalizedJson = leadingTrailingMatcher.replaceAll("");
        return ESCAPED_QUOTE_PATTERN.matcher(normalizedJson).replaceAll("\"");
    }
}
