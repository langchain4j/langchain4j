package dev.langchain4j.internal;

import static dev.langchain4j.internal.Exceptions.illegalArgument;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;

import dev.langchain4j.Internal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Utility class for validating method arguments.
 */
@Internal
public class ValidationUtils {

    private ValidationUtils() {}

    /**
     * Ensure that the two values are equal.
     * @param lhs the left hand side value.
     * @param rhs the right hand side value.
     * @param format the format string for the exception message.
     * @param args the format arguments for the exception message.
     */
    public static void ensureEq(Object lhs, Object rhs, String format, Object... args) {
        if (!Objects.equals(lhs, rhs)) {
            throw illegalArgument(format, args);
        }
    }

    /**
     * Ensures that the IDs, embeddings and embedded contents passed to
     * {@link dev.langchain4j.store.embedding.EmbeddingStore#addAll(java.util.List, java.util.List, java.util.List)}
     * describe the same number of entries.
     *
     * <p>The three lists are positional: the i-th ID, the i-th embedding and the i-th embedded content belong
     * together. An embedding store cannot store entries whose lists disagree in size, so this method rejects such
     * input before any of it reaches the store.
     *
     * <p>A {@code null} list of IDs or embeddings counts as an empty list, so that passing embeddings without IDs
     * (or the other way around) is reported as a mismatch rather than silently ignored. A {@code null} list of
     * embedded contents means that no contents were provided at all and is always accepted; an empty one is not,
     * unless there are no embeddings either.
     *
     * @param ids        The IDs, or {@code null}.
     * @param embeddings The embeddings, or {@code null}.
     * @param embedded   The embedded contents, or {@code null} if they were not provided.
     * @throws IllegalArgumentException if the sizes do not match.
     */
    public static void ensureConsistentSizes(List<?> ids, List<?> embeddings, List<?> embedded) {
        int idsSize = ids == null ? 0 : ids.size();
        int embeddingsSize = embeddings == null ? 0 : embeddings.size();
        ensureEq(
                idsSize, embeddingsSize, "ids size (%s) is not equal to embeddings size (%s)", idsSize, embeddingsSize);
        if (embedded != null) {
            ensureEq(
                    embeddingsSize,
                    embedded.size(),
                    "embeddings size (%s) is not equal to embedded size (%s)",
                    embeddingsSize,
                    embedded.size());
        }
    }

    /**
     * Ensures that the given object is not null.
     * @param object The object to check.
     * @param name The name of the object to be used in the exception message.
     * @return The object if it is not null.
     * @param <T> The type of the object.
     * @throws IllegalArgumentException if the object is null.
     */
    public static <T> T ensureNotNull(T object, String name) {
        return ensureNotNull(object, "%s cannot be null", name);
    }

    /**
     * Ensures that the given object is not null.
     * @param object The object to check.
     * @param format The format of the exception message.
     * @param args The arguments for the exception message.
     * @return The object if it is not null.
     * @param <T> The type of the object.
     */
    public static <T> T ensureNotNull(T object, String format, Object... args) {
        if (object == null) {
            throw illegalArgument(format, args);
        }
        return object;
    }

    /**
     * Ensures that the given collection is not null and not empty.
     * @param collection The collection to check.
     * @param name The name of the collection to be used in the exception message.
     * @return The collection if it is not null and not empty.
     * @param <T> The type of the collection.
     *           @throws IllegalArgumentException if the collection is null or empty.
     */
    public static <T extends Collection<?>> T ensureNotEmpty(T collection, String name) {
        if (isNullOrEmpty(collection)) {
            throw illegalArgument("%s cannot be null or empty", name);
        }

        return collection;
    }

    /**
     * Ensures that the given array is not null and not empty.
     * @param array The array to check.
     * @param name The name of the array to be used in the exception message.
     * @return The array if it is not null and not empty.
     * @param <T> The component type of the array.
     * @throws IllegalArgumentException if the array is null or empty.
     */
    public static <T> T[] ensureNotEmpty(T[] array, String name) {
        return ensureNotEmpty(array, "%s cannot be null or empty", name);
    }

    /**
     * Ensures that the given array is not null and not empty.
     * @param array The array to check.
     * @param format The format of the exception message.
     * @param args The arguments for the exception message.
     * @return The array if it is not null and not empty.
     * @param <T> The component type of the array.
     * @throws IllegalArgumentException if the array is null or empty.
     */
    public static <T> T[] ensureNotEmpty(T[] array, String format, Object... args) {
        if (array == null || array.length == 0) {
            throw illegalArgument(format, args);
        }
        return array;
    }

    /**
     * Ensures that the given collection has no null elements. A null collection is accepted.
     * Use {@link #ensureNotNullAndNoNullElements(Collection, String)} to reject a null collection too.
     * To also reject an empty collection, pass the result to {@link #ensureNotEmpty(Collection, String)}.
     *
     * @param collection The collection to check, or {@code null}.
     * @param name The name of the collection to be used in the exception message.
     * @return The collection.
     * @param <T> The type of the collection.
     * @throws IllegalArgumentException if an element is null, naming it by its position: {@code "name[1] cannot be null"}.
     */
    public static <T extends Collection<?>> @Nullable T ensureNoNullElements(@Nullable T collection, String name) {
        if (collection != null) {
            int index = 0;
            for (Object element : collection) {
                if (element == null) {
                    throw illegalArgument("%s[%s] cannot be null", name, index);
                }
                index++;
            }
        }
        return collection;
    }

    /**
     * Ensures that the collection is not null and contains no null elements.
     * Unlike {@link #ensureNotEmpty(Collection, String)}, this method accepts an empty collection.
     *
     * @param collection The collection to check.
     * @param name The name of the collection to use in the exception message.
     * @param <T> The type of the collection.
     * @return The original collection.
     * @throws IllegalArgumentException if the collection or any of its elements is null.
     * @since 1.26.0
     */
    public static <T extends Collection<?>> T ensureNotNullAndNoNullElements(@Nullable T collection, String name) {
        return ensureNotNull(ensureNoNullElements(collection, name), name);
    }

    /**
     * Ensures that the given array has no null element. A null array is accepted: use
     * {@link #ensureNotEmpty(Object[], String)} to reject it too.
     *
     * @param array The array to check, or {@code null}.
     * @param name The name of the array to be used in the exception message.
     * @return The array.
     * @param <T> The component type of the array.
     * @throws IllegalArgumentException if an element is null, naming it by its position: {@code "name[1] cannot be null"}.
     */
    public static <T> T @Nullable [] ensureNoNullElements(T @Nullable [] array, String name) {
        if (array != null) {
            for (int i = 0; i < array.length; i++) {
                if (array[i] == null) {
                    throw illegalArgument("%s[%s] cannot be null", name, i);
                }
            }
        }
        return array;
    }

    /**
     * Ensures that the given map is not null and not empty.
     *
     * @param map  The map to check.
     * @param name The name of the map to be used in the exception message.
     * @param <K>  The type of the key.
     * @param <V>  The type of the value.
     * @return The map if it is not null and not empty.
     * @throws IllegalArgumentException if the collection is null or empty.
     */
    public static <K, V> Map<K, V> ensureNotEmpty(Map<K, V> map, String name) {
        if (isNullOrEmpty(map)) {
            throw illegalArgument("%s cannot be null or empty", name);
        }

        return map;
    }

    /**
     * Ensures that the given string is not null and not empty.
     * @param string The string to check.
     * @param name The name of the string to be used in the exception message.
     * @return The string if it is not null and not empty.
     * @throws IllegalArgumentException if the string is null or empty.
     */
    public static String ensureNotEmpty(String string, String name) {
        return ensureNotEmpty(string, "%s cannot be null or empty", name);
    }

    /**
     * Ensures that the given string is not null and not empty.
     * @param string The string to check.
     * @param format The format of the exception message.
     * @param args The arguments for the exception message.
     * @return The string if it is not null and not empty.
     * @throws IllegalArgumentException if the string is null or empty.
     */
    public static String ensureNotEmpty(String string, String format, Object... args) {
        if (isNullOrEmpty(string)) {
            throw illegalArgument(format, args);
        }
        return string;
    }

    /**
     * Ensures that the given string is not null and not blank.
     * @param string The string to check.
     * @param name The name of the string to be used in the exception message.
     * @return The string if it is not null and not blank.
     * @throws IllegalArgumentException if the string is null or blank.
     */
    public static String ensureNotBlank(String string, String name) {
        return ensureNotBlank(string, "%s cannot be null or blank", name);
    }

    /**
     * Ensures that the given string is not null and not blank.
     * @param string The string to check.
     * @param format The format of the exception message.
     * @param args The arguments for the exception message.
     * @return The string if it is not null and not blank.
     * @throws IllegalArgumentException if the string is null or blank.
     */
    public static String ensureNotBlank(String string, String format, Object... args) {
        if (isNullOrBlank(string)) {
            throw illegalArgument(format, args);
        }
        return string;
    }

    /**
     * Ensures that the given expression is true.
     * @param expression The expression to check.
     * @param msg The message to be used in the exception.
     * @throws IllegalArgumentException if the expression is false.
     */
    public static void ensureTrue(boolean expression, String msg) {
        if (!expression) {
            throw illegalArgument(msg);
        }
    }

    /**
     * Ensures that the given integer is not negative.
     * @param i The integer to check.
     * @param name The logical name of the integer, to be used in the exception.
     * @return The value if it is not negative.
     * @throws IllegalArgumentException if the integer is negative.
     */
    public static int ensureNotNegative(Integer i, String name) {
        if (i == null || i < 0) {
            throw illegalArgument("%s must not be negative, but is: %s", name, i);
        }

        return i;
    }

    /**
     * Ensures that the given expression is true.
     * @param i The expression to check.
     * @param name The message to be used in the exception.
     * @return The value if it is greater than zero.
     * @throws IllegalArgumentException if the expression is false.
     */
    public static int ensureGreaterThanZero(Integer i, String name) {
        if (i == null || i <= 0) {
            throw illegalArgument("%s must be greater than zero, but is: %s", name, i);
        }

        return i;
    }

    /**
     * Ensures that the given expression is true.
     * @param i The expression to check.
     * @param name The message to be used in the exception.
     * @return The value if it is greater than zero.
     * @throws IllegalArgumentException if the expression is false.
     */
    public static double ensureGreaterThanZero(Double i, String name) {
        if (i == null || i <= 0) {
            throw illegalArgument("%s must be greater than zero, but is: %s", name, i);
        }

        return i;
    }

    /**
     * Ensures that the given Double value is in {@code [min, max]}.
     * @param d The value to check.
     * @param min The minimum value.
     * @param max The maximum value.
     * @param name The value name to be used in the exception.
     * @return The value if it is in {@code [min, max]}.
     * @throws IllegalArgumentException if the value is not in {@code [min, max]}.
     */
    public static double ensureBetween(Double d, double min, double max, String name) {
        if (d == null || d < min || d > max) {
            throw illegalArgument("%s must be between %s and %s, but is: %s", name, min, max, d);
        }
        return d;
    }

    /**
     * Ensures that the given Integer value is in {@code [min, max]}.
     * @param i The value to check.
     * @param min The minimum value.
     * @param max The maximum value.
     * @param name The value name to be used in the exception.
     * @return The value if it is in {@code [min, max]}.
     * @throws IllegalArgumentException if the value is not in {@code [min, max]}.
     */
    public static int ensureBetween(Integer i, int min, int max, String name) {
        if (i == null || i < min || i > max) {
            throw illegalArgument("%s must be between %s and %s, but is: %s", name, min, max, i);
        }
        return i;
    }

    /**
     * Ensures that the given Long value is in {@code [min, max]}.
     * @param i The value to check.
     * @param min The minimum value.
     * @param max The maximum value.
     * @param name The value name to be used in the exception.
     * @return The value if it is in {@code [min, max]}.
     * @throws IllegalArgumentException if the value is not in {@code [min, max]}.
     */
    public static long ensureBetween(Long i, long min, long max, String name) {
        if (i == null || i < min || i > max) {
            throw illegalArgument("%s must be between %s and %s, but is: %s", name, min, max, i);
        }
        return i;
    }

    /**
     * Ensures that the given integer is either null or greater than zero.
     *
     * @param i The integer to check.
     * @param name The logical name of the integer, used in the exception message.
     * @return The value if it is null or greater than zero.
     * @throws IllegalArgumentException if the value is zero or negative.
     */
    public static Integer ensureGreaterThanZeroIfNotNull(Integer i, String name) {
        if (i != null && i <= 0) {
            throw illegalArgument("%s must be greater than zero, but is: %s", name, i);
        }
        return i;
    }
}
