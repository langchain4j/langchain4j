package dev.langchain4j.store.embedding.filter.comparison;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;

import dev.langchain4j.data.document.Metadata;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class IsNotInTest {

    @Test
    void shouldReturnFalseWhenNotMetadata() {
        IsNotIn isNotIn = new IsNotIn("key", List.of("value"));
        assertThat(isNotIn.test("notMetadata")).isFalse();
    }

    @Test
    void shouldReturnTrueWhenKeyNotFound() {
        IsNotIn isNotIn = new IsNotIn("key", List.of("value"));
        Metadata metadata = new Metadata(Map.of());
        assertThat(isNotIn.test(metadata)).isTrue();
    }

    @Test
    void shouldReturnFalseWhenValueIsInCollection() {
        IsNotIn isNotIn = new IsNotIn("key", List.of("value1", "value2"));
        Metadata metadata = new Metadata(Map.of("key", "value2"));
        assertThat(isNotIn.test(metadata)).isFalse();
    }

    @Test
    void shouldReturnTrueWhenValueIsNotInCollection() {
        IsNotIn isNotIn = new IsNotIn("key", List.of("value1", "value2"));
        Metadata metadata = new Metadata(Map.of("key", "value3"));
        assertThat(isNotIn.test(metadata)).isTrue();
    }

    @Test
    void shouldCompareOnlyCompatibleValuesInMixedCollection() {
        IsNotIn isNotIn = new IsNotIn("key", List.of(1, "text"));

        assertThat(isNotIn.test(Metadata.from("key", "text"))).isFalse();
        assertThat(isNotIn.test(Metadata.from("key", "1"))).isTrue();
        assertThat(isNotIn.test(new Metadata().put("key", 1))).isFalse();
        assertThat(isNotIn.test(new Metadata().put("key", 2))).isTrue();
    }

    @Test
    void shouldCompareMixedNumbersWithoutParsingStrings() {
        IsNotIn isNotIn = new IsNotIn("key", List.of(1, 2L, "3"));

        assertThat(isNotIn.test(new Metadata().put("key", 2.0))).isFalse();
        assertThat(isNotIn.test(new Metadata().put("key", 3))).isTrue();
        assertThat(isNotIn.test(new Metadata().put("key", Double.NaN))).isTrue();
    }

    @Test
    void shouldCompareBothUUIDsAndPlainStrings() {
        String uuidText = "ABCDEFAB-1234-5678-9ABC-0123456789AB";
        UUID uuid = UUID.fromString(uuidText);
        IsNotIn isNotIn = new IsNotIn("key", List.of(uuid, "text"));

        assertThat(isNotIn.test(new Metadata().put("key", uuid))).isFalse();
        assertThat(isNotIn.test(Metadata.from("key", uuidText))).isFalse();
        assertThat(isNotIn.test(Metadata.from("key", "text"))).isFalse();
        assertThat(isNotIn.test(Metadata.from("key", "other"))).isTrue();
    }

    @Test
    void shouldThrowWhenNoComparisonValueIsCompatible() {
        IsNotIn isNotIn = new IsNotIn("key", List.of(1, true));

        assertThatThrownBy(() -> isNotIn.test(Metadata.from("key", "text")))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Type mismatch:");
    }

    @Test
    void shouldBeConsistentWithIsNotEqualToForFloatMetadata() {
        // given: a Float metadata value and a Double comparison value that are numerically equal
        IsNotIn isNotIn = new IsNotIn("key", List.of(1.1));
        Metadata metadata = new Metadata(Map.of("key", 1.1f));

        // then: since isEqualTo(1.1) matches this metadata, isNotIn(1.1) must not match
        assertThat(isNotIn.test(metadata)).isFalse();
    }

    @Test
    void shouldReturnFalseWhenTestingNullObject() {
        IsNotIn isNotIn = new IsNotIn("key", List.of("value"));
        assertThat(isNotIn.test(null)).isFalse();
    }

    @Test
    void shouldThrowExceptionWhenComparisonValuesIsNull() {
        assertThatThrownBy(() -> new IsNotIn("key", null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldThrowExceptionWhenComparisonValuesIsEmpty() {
        assertThatThrownBy(() -> new IsNotIn("key", List.of())).isInstanceOf(IllegalArgumentException.class);
    }
}
