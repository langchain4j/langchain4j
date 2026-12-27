package dev.langchain4j.store.embedding.filter.comparison;

import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.store.embedding.filter.comparison.NumberComparator.isEqualTo;
import static dev.langchain4j.store.embedding.filter.comparison.TypeChecker.ensureTypesAreCompatible;
import static dev.langchain4j.store.embedding.filter.comparison.TypeChecker.ensureTypesAreSupported;
import static dev.langchain4j.store.embedding.filter.comparison.UUIDComparator.containsAsUUID;
import static java.util.Collections.unmodifiableSet;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.store.embedding.filter.Filter;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public class IsIn implements Filter {

    private final String key;
    private final Collection<?> comparisonValues;

    /**
     * Creates a filter that matches when the value of the {@code key} metadata entry is one of the given values.
     *
     * @param key              the metadata key
     * @param comparisonValues the values to compare with, not empty, see {@link Filter} for the supported types
     * @throws IllegalArgumentException if {@code key} is blank, if {@code comparisonValues} is {@code null} or
     *                                  empty, or if a value in it is {@code null}, of an unsupported type
     *                                  (for example a nested collection) or not a finite number
     */
    public IsIn(String key, Collection<?> comparisonValues) {
        this.key = ensureNotBlank(key, "key");
        Set<?> copy = new HashSet<>(ensureNotEmpty(comparisonValues, "comparisonValues with key '" + key + "'"));
        ensureTypesAreSupported(copy, key);
        this.comparisonValues = unmodifiableSet(copy);
    }

    public String key() {
        return key;
    }

    public Collection<?> comparisonValues() {
        return comparisonValues;
    }

    @Override
    public boolean test(Object object) {
        if (!(object instanceof Metadata metadata)) {
            return false;
        }

        if (!metadata.containsKey(key)) {
            return false;
        }

        return contains(metadata.toMap().get(key), comparisonValues, key);
    }

    static boolean contains(Object actualValue, Collection<?> comparisonValues, String key) {
        if (comparisonValues.contains(actualValue)) {
            return true;
        }

        boolean hasCompatibleValue = false;
        for (Object comparisonValue : comparisonValues) {
            if (!areTypesCompatible(actualValue, comparisonValue)) {
                continue;
            }
            hasCompatibleValue = true;
            if (comparisonValue instanceof Number && isEqualTo(actualValue, comparisonValue)) {
                return true;
            }
            if (actualValue instanceof String text && comparisonValue instanceof UUID) {
                try {
                    if (containsAsUUID(text, List.of(comparisonValue))) {
                        return true;
                    }
                } catch (IllegalArgumentException e) {
                    // Plain text is valid when the collection also contains strings.
                    if (comparisonValues.stream().noneMatch(String.class::isInstance)) {
                        throw e;
                    }
                }
            }
        }

        if (!hasCompatibleValue) {
            ensureTypesAreCompatible(actualValue, comparisonValues.iterator().next(), key);
        }
        return false;
    }

    private static boolean areTypesCompatible(Object actualValue, Object comparisonValue) {
        return actualValue.getClass() == comparisonValue.getClass()
                || actualValue instanceof Number && comparisonValue instanceof Number
                || actualValue instanceof String && comparisonValue instanceof UUID;
    }

    public boolean equals(final Object o) {
        if (o == this) return true;
        if (!(o instanceof IsIn other)) return false;

        return Objects.equals(this.key, other.key) && Objects.equals(this.comparisonValues, other.comparisonValues);
    }

    public int hashCode() {
        return Objects.hash(key, comparisonValues);
    }

    public String toString() {
        return "IsIn(key=" + this.key + ", comparisonValues=" + this.comparisonValues + ")";
    }
}
