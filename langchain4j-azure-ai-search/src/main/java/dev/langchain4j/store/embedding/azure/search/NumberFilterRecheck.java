package dev.langchain4j.store.embedding.azure.search;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.filter.comparison.IsEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsGreaterThan;
import dev.langchain4j.store.embedding.filter.comparison.IsGreaterThanOrEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsIn;
import dev.langchain4j.store.embedding.filter.comparison.IsLessThan;
import dev.langchain4j.store.embedding.filter.comparison.IsLessThanOrEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsNotEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsNotIn;
import dev.langchain4j.store.embedding.filter.logical.And;
import dev.langchain4j.store.embedding.filter.logical.Not;
import dev.langchain4j.store.embedding.filter.logical.Or;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Checks on the client that a document returned by Azure AI Search satisfies a {@link Filter} with the number
 * semantics of {@link Filter#test(Object)}.
 * <p>
 * The default index stores every metadata value as text, so Azure compares numbers as text and can return documents
 * that do not satisfy a number comparison, for example {@code "9"} for {@code clearance > 10}.
 * This class evaluates the filter again on the stored attributes. Each stored value is converted to the type of the
 * value it is compared with. A stored value that cannot be converted counts as an absent key.
 * <p>
 * A comparison with a value of another type (for example a {@code Boolean} or a date) cannot be evaluated on the
 * stored text, so its result is unknown. A document is dropped only when the filter is false whatever the unknown
 * comparisons are; otherwise the decision of Azure is kept.
 */
final class NumberFilterRecheck {

    private static final Pattern INTEGER = Pattern.compile("-?\\d+");
    private static final Pattern DECIMAL = Pattern.compile("-?\\d+\\.\\d+(E-?\\d+)?|NaN|-?Infinity");

    private enum ValueType {
        NUMBER,
        UUID,
        STRING
    }

    @FunctionalInterface
    private interface Check {

        /**
         * @return {@code true} or {@code false}, or {@code null} when the result is unknown
         */
        @Nullable
        Boolean evaluate(Map<String, Object> storedAttributes);
    }

    private final Check check;

    private NumberFilterRecheck(Check check) {
        this.check = check;
    }

    /**
     * Returns the re-check for the given filter, or {@code null} when the Azure result needs no re-check: when the
     * filter is {@code null} or compares no numbers.
     */
    static @Nullable NumberFilterRecheck from(@Nullable Filter filter) {
        if (filter == null || !comparesNumbers(filter)) {
            return null;
        }
        return new NumberFilterRecheck(checkOf(filter));
    }

    /**
     * @param storedMetadata the metadata attributes of a document as stored by Azure AI Search, with text values
     * @return {@code false} only when the document does not satisfy the filter
     */
    boolean matches(Metadata storedMetadata) {
        return check.evaluate(storedMetadata.toMap()) != Boolean.FALSE;
    }

    private static boolean comparesNumbers(Filter filter) {
        if (filter instanceof And and) {
            return comparesNumbers(and.left()) || comparesNumbers(and.right());
        }
        if (filter instanceof Or or) {
            return comparesNumbers(or.left()) || comparesNumbers(or.right());
        }
        if (filter instanceof Not not) {
            return comparesNumbers(not.expression());
        }
        return valueTypeOf(filter) == ValueType.NUMBER;
    }

    private static Check checkOf(Filter filter) {
        if (filter instanceof And and) {
            Check left = checkOf(and.left());
            Check right = checkOf(and.right());
            return attributes -> and(left.evaluate(attributes), right.evaluate(attributes));
        }
        if (filter instanceof Or or) {
            Check left = checkOf(or.left());
            Check right = checkOf(or.right());
            return attributes -> or(left.evaluate(attributes), right.evaluate(attributes));
        }
        if (filter instanceof Not not) {
            Check expression = checkOf(not.expression());
            return attributes -> {
                Boolean result = expression.evaluate(attributes);
                return result == null ? null : !result;
            };
        }
        ValueType valueType = valueTypeOf(filter);
        if (valueType == null) {
            return attributes -> null;
        }
        String key = keyOf(filter);
        return attributes -> {
            Metadata metadata = typedMetadata(key, valueType, attributes);
            if (metadata.toMap().get(key) instanceof Double number && (number.isNaN() || number.isInfinite())) {
                return null; // Filter.test(...) cannot compare NaN or Infinity in this version
            }
            return filter.test(metadata);
        };
    }

    private static @Nullable Boolean and(@Nullable Boolean left, @Nullable Boolean right) {
        if (Boolean.FALSE.equals(left) || Boolean.FALSE.equals(right)) {
            return false;
        }
        return left == null || right == null ? null : true;
    }

    private static @Nullable Boolean or(@Nullable Boolean left, @Nullable Boolean right) {
        if (Boolean.TRUE.equals(left) || Boolean.TRUE.equals(right)) {
            return true;
        }
        return left == null || right == null ? null : false;
    }

    private static @Nullable String keyOf(Filter filter) {
        if (filter instanceof IsEqualTo f) return f.key();
        if (filter instanceof IsNotEqualTo f) return f.key();
        if (filter instanceof IsGreaterThan f) return f.key();
        if (filter instanceof IsGreaterThanOrEqualTo f) return f.key();
        if (filter instanceof IsLessThan f) return f.key();
        if (filter instanceof IsLessThanOrEqualTo f) return f.key();
        if (filter instanceof IsIn f) return f.key();
        if (filter instanceof IsNotIn f) return f.key();
        return null;
    }

    private static @Nullable ValueType valueTypeOf(Filter filter) {
        if (filter instanceof IsEqualTo f) return valueTypeOf(List.of(f.comparisonValue()));
        if (filter instanceof IsNotEqualTo f) return valueTypeOf(List.of(f.comparisonValue()));
        if (filter instanceof IsGreaterThan f) return valueTypeOf(List.of(f.comparisonValue()));
        if (filter instanceof IsGreaterThanOrEqualTo f) return valueTypeOf(List.of(f.comparisonValue()));
        if (filter instanceof IsLessThan f) return valueTypeOf(List.of(f.comparisonValue()));
        if (filter instanceof IsLessThanOrEqualTo f) return valueTypeOf(List.of(f.comparisonValue()));
        if (filter instanceof IsIn f) return valueTypeOf(f.comparisonValues());
        if (filter instanceof IsNotIn f) return valueTypeOf(f.comparisonValues());
        return null;
    }

    private static @Nullable ValueType valueTypeOf(Collection<?> values) {
        if (values.stream().allMatch(Number.class::isInstance)) {
            return ValueType.NUMBER;
        }
        if (values.stream().allMatch(UUID.class::isInstance)) {
            return ValueType.UUID;
        }
        if (values.stream().allMatch(String.class::isInstance)) {
            return ValueType.STRING;
        }
        return null;
    }

    private static Metadata typedMetadata(String key, ValueType valueType, Map<String, Object> storedAttributes) {
        Object typedValue = storedAttributes.get(key) instanceof String text ? typed(text, valueType) : null;
        return typedValue == null ? new Metadata() : Metadata.from(Map.of(key, typedValue));
    }

    private static @Nullable Object typed(String text, ValueType valueType) {
        return switch (valueType) {
            case NUMBER -> toNumber(text);
            case UUID -> toUuid(text);
            case STRING -> text;
        };
    }

    private static @Nullable Number toNumber(String text) {
        if (INTEGER.matcher(text).matches()) {
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (DECIMAL.matcher(text).matches()) {
            return Double.parseDouble(text);
        }
        return null;
    }

    private static @Nullable UUID toUuid(String text) {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
