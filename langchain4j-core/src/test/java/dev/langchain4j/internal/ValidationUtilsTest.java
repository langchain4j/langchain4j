package dev.langchain4j.internal;

import static dev.langchain4j.internal.ValidationUtils.ensureBetween;
import static dev.langchain4j.internal.ValidationUtils.ensureConsistentSizes;
import static dev.langchain4j.internal.ValidationUtils.ensureEq;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNegative;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNullAndNoNullElements;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.WithAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

@SuppressWarnings("ConstantConditions")
class ValidationUtilsTest implements WithAssertions {
    @Test
    void ensure_eq() {
        ensureEq(1, 1, "test");
        ensureEq("abc", "abc", "test");
        ensureEq(null, null, "test");

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ensureEq(1, 2, "test %d", 7))
                .withMessageContaining("test 7");

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ensureEq(1, null, "test"))
                .withMessageContaining("test");
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ensureEq(null, 1, "test"))
                .withMessageContaining("test");
    }

    @Test
    void ensure_not_null() {
        {
            Object obj = new Object();
            assertThat(ValidationUtils.ensureNotNull(obj, "test")).isSameAs(obj);
        }

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ValidationUtils.ensureNotNull(null, "test"))
                .withMessage("test cannot be null");

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ValidationUtils.ensureNotNull(null, "test %d", 7))
                .withMessage("test 7");
    }

    @Test
    void ensure_not_empty_string() {
        {
            String str = " abc  ";
            assertThat(ValidationUtils.ensureNotEmpty(str, "test")).isSameAs(str);
        }

        {
            String str = "";
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureNotEmpty(str, "test"))
                    .withMessageContaining("test cannot be null or empty");
        }

        {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureNotEmpty((String) null, "test"))
                    .withMessageContaining("test cannot be null or empty");
        }
    }

    @Test
    void ensure_not_empty_collection() {
        {
            List<Object> list = new ArrayList<>();
            list.add(new Object());
            assertThat(ValidationUtils.ensureNotEmpty(list, "test")).isSameAs(list);
        }

        {
            List<Object> list = new ArrayList<>();
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureNotEmpty(list, "test"))
                    .withMessageContaining("test cannot be null or empty");
        }

        {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureNotEmpty((Collection<?>) null, "test"))
                    .withMessageContaining("test cannot be null or empty");
        }
    }

    @Test
    void ensure_no_null_elements_collection() {
        List<Object> list = new ArrayList<>(List.of("a", "b"));
        assertThat(ValidationUtils.ensureNoNullElements(list, "guardrails")).isSameAs(list);
        assertThat(ValidationUtils.ensureNoNullElements((List<Object>) null, "guardrails"))
                .isNull();

        list.add(1, null);
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ValidationUtils.ensureNoNullElements(list, "guardrails"))
                .withMessage("guardrails[1] cannot be null");
    }

    @Test
    void ensure_not_null_and_no_null_elements_returns_the_original_collection() {
        var list = List.of("a", "b");

        assertThat(ensureNotNullAndNoNullElements(list, "guardrails"))
                .isSameAs(list);
    }

    @Test
    void ensure_not_null_and_no_null_elements_accepts_an_empty_collection() {
        var empty = List.of();

        assertThat(ensureNotNullAndNoNullElements(empty, "guardrails"))
                .isSameAs(empty);
    }

    @Test
    void ensure_not_null_and_no_null_elements_rejects_a_null_collection() {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ensureNotNullAndNoNullElements(null, "guardrails"))
                .withMessage("guardrails cannot be null");
    }

    @Test
    void ensure_not_null_and_no_null_elements_reports_the_null_element_index() {
        var list = new ArrayList<>(List.of("a", "b"));
        list.add(1, null);

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ensureNotNullAndNoNullElements(list, "guardrails"))
                .withMessage("guardrails[1] cannot be null");
    }

    @Test
    void ensure_no_null_elements_array() {
        String[] array = {"a", "b"};
        assertThat(ValidationUtils.ensureNoNullElements(array, "guardrails")).isSameAs(array);
        assertThat(ValidationUtils.ensureNoNullElements((String[]) null, "guardrails")).isNull();

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ValidationUtils.ensureNoNullElements(new String[] {null, "b"}, "guardrails"))
                .withMessage("guardrails[0] cannot be null");
    }

    @Test
    void ensure_not_empty_array() {
        {
            Object[] array = {new Object()};
            assertThat(ValidationUtils.ensureNotEmpty(array, "test")).isSameAs(array);
        }

        {
            Object[] array = {};
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureNotEmpty(array, "test"))
                    .withMessageContaining("test cannot be null or empty");
        }

        {
            Object[] array = {};
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() ->
                            ValidationUtils.ensureNotEmpty(array, "%s", "Parameterized type has no type arguments."))
                    .withMessageContaining("Parameterized type has no type arguments.");
        }

        {
            Object[] array = null;
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureNotEmpty(array, "test"))
                    .withMessageContaining("test cannot be null or empty");
        }
    }

    @Test
    void ensure_not_empty_map() {
        {
            Map<Object, Object> map = new HashMap<>();
            map.put(new Object(), new Object());
            assertThat(ValidationUtils.ensureNotEmpty(map, "test")).isSameAs(map);
        }

        {
            Map<Object, Object> map = new HashMap<>();
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureNotEmpty(map, "test"))
                    .withMessageContaining("test cannot be null or empty");
        }

        {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureNotEmpty((Map<?, ?>) null, "test"))
                    .withMessageContaining("test cannot be null or empty");
        }
    }

    @Test
    void ensure_not_blank() {
        {
            String str = " abc  ";
            assertThat(ValidationUtils.ensureNotBlank(str, "test")).isSameAs(str);
        }

        {
            String str = "  ";
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureNotBlank(str, "test"))
                    .withMessageContaining("test cannot be null or blank");
        }

        {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureNotBlank(null, "test"))
                    .withMessageContaining("test cannot be null or blank");
        }
    }

    @Test
    void ensure_true() {
        {
            ValidationUtils.ensureTrue(true, "test");
        }

        {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureTrue(false, "test"))
                    .withMessageContaining("test");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, Integer.MAX_VALUE})
    void should_not_throw_when_positive(Integer i) {
        ensureNotNegative(i, "integer");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {Integer.MIN_VALUE, -1})
    void should_throw_when_negative(Integer i) {
        assertThatThrownBy(() -> ensureNotNegative(i, "integer"))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("integer must not be negative, but is: " + i);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, Integer.MAX_VALUE})
    void should_not_throw_when_greater_than_0(Integer i) {
        ensureGreaterThanZero(i, "integer");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {Integer.MIN_VALUE, 0})
    void should_throw_when_when_not_greater_than_0(Integer i) {
        assertThatThrownBy(() -> ensureGreaterThanZero(i, "integer"))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("integer must be greater than zero, but is: " + i);
    }

    @ParameterizedTest
    @ValueSource(doubles = {0.0, 0.5, 1.0})
    void should_not_throw_when_between(Double d) {
        ensureBetween(d, 0.0, 1.0, "test");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(doubles = {-0.1, 1.1})
    void should_throw_when_not_between(Double d) {
        assertThatThrownBy(() -> ensureBetween(d, 0.0, 1.0, "test"))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("test must be between 0.0 and 1.0, but is: " + d);
    }

    @Test
    void ensure_between_int() {
        {
            ValidationUtils.ensureBetween(1, 0, 1, "test");
        }
        {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureBetween(2, 0, 1, "test"))
                    .withMessageContaining("test must be between 0 and 1, but is: 2");
        }
        {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureBetween(-1, 0, 1, "test"))
                    .withMessageContaining("test must be between 0 and 1, but is: -1");
        }
    }

    @Test
    void ensure_between_long() {
        {
            ValidationUtils.ensureBetween(1L, 0, 1, "test");
        }
        {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureBetween(2L, 0, 1, "test"))
                    .withMessageContaining("test must be between 0 and 1, but is: 2");
        }
        {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> ValidationUtils.ensureBetween(-1L, 0, 1, "test"))
                    .withMessageContaining("test must be between 0 and 1, but is: -1");
        }
    }

    @Test
    void ensure_consistent_sizes_accepts_matching_sizes() {
        ensureConsistentSizes(List.of("id1", "id2"), List.of("e1", "e2"), List.of("s1", "s2"));
        ensureConsistentSizes(List.of("id1", "id2"), List.of("e1", "e2"), null);
    }

    @Test
    void ensure_consistent_sizes_accepts_empty_input() {
        ensureConsistentSizes(List.of(), List.of(), List.of());
        ensureConsistentSizes(List.of(), List.of(), null);
        ensureConsistentSizes(null, null, null);
    }

    @Test
    void ensure_consistent_sizes_rejects_ids_size_mismatch() {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ensureConsistentSizes(List.of("id1"), List.of("e1", "e2"), null))
                .withMessage("ids size (1) is not equal to embeddings size (2)");

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ensureConsistentSizes(List.of("id1", "id2"), List.of("e1"), null))
                .withMessage("ids size (2) is not equal to embeddings size (1)");
    }

    @Test
    void ensure_consistent_sizes_treats_null_ids_and_embeddings_as_empty() {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ensureConsistentSizes(null, List.of("e1"), null))
                .withMessage("ids size (0) is not equal to embeddings size (1)");

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ensureConsistentSizes(List.of("id1"), null, null))
                .withMessage("ids size (1) is not equal to embeddings size (0)");
    }

    @Test
    void ensure_consistent_sizes_rejects_embedded_size_mismatch() {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ensureConsistentSizes(List.of("id1", "id2"), List.of("e1", "e2"), List.of("s1")))
                .withMessage("embeddings size (2) is not equal to embedded size (1)");

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> ensureConsistentSizes(List.of("id1"), List.of("e1"), List.of()))
                .withMessage("embeddings size (1) is not equal to embedded size (0)");
    }
}
