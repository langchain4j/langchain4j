package dev.langchain4j.store.embedding.filter.comparison;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;

import dev.langchain4j.data.document.Metadata;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class IsInTest {

    @Test
    void shouldReturnFalseWhenNotMetadata() {
        IsIn isIn = new IsIn("key", List.of("value"));
        assertThat(isIn.test("notMetadata")).isFalse();
    }

    @Test
    void shouldReturnFalseWhenKeyNotFound() {
        IsIn isIn = new IsIn("key", List.of("value"));
        Metadata metadata = new Metadata(Map.of());
        assertThat(isIn.test(metadata)).isFalse();
    }

    @Test
    void shouldReturnTrueWhenValueIsInCollection() {
        IsIn isIn = new IsIn("key", List.of("value1", "value2"));
        Metadata metadata = new Metadata(Map.of("key", "value2"));
        assertThat(isIn.test(metadata)).isTrue();
    }

    @Test
    void shouldReturnFalseWhenValueIsNotInCollection() {
        IsIn isIn = new IsIn("key", List.of("value1", "value2"));
        Metadata metadata = new Metadata(Map.of("key", "value3"));
        assertThat(isIn.test(metadata)).isFalse();
    }

    @Test
    void shouldCompareOnlyCompatibleValuesInMixedCollection() {
        IsIn isIn = new IsIn("key", List.of(1, "text"));

        assertThat(isIn.test(Metadata.from("key", "text"))).isTrue();
        assertThat(isIn.test(Metadata.from("key", "1"))).isFalse();
        assertThat(isIn.test(new Metadata().put("key", 1))).isTrue();
        assertThat(isIn.test(new Metadata().put("key", 2))).isFalse();
    }

    @Test
    void shouldCompareMixedNumbersWithoutParsingStrings() {
        IsIn isIn = new IsIn("key", List.of(1, 2L, "3"));

        assertThat(isIn.test(new Metadata().put("key", 2.0))).isTrue();
        assertThat(isIn.test(new Metadata().put("key", 3))).isFalse();
        assertThat(isIn.test(new Metadata().put("key", Double.NaN))).isFalse();
    }

    @Test
    void shouldCompareBothUUIDsAndPlainStrings() {
        String uuidText = "ABCDEFAB-1234-5678-9ABC-0123456789AB";
        UUID uuid = UUID.fromString(uuidText);
        IsIn isIn = new IsIn("key", List.of(uuid, "text"));

        assertThat(isIn.test(new Metadata().put("key", uuid))).isTrue();
        assertThat(isIn.test(Metadata.from("key", uuidText))).isTrue();
        assertThat(isIn.test(Metadata.from("key", "text"))).isTrue();
        assertThat(isIn.test(Metadata.from("key", "other"))).isFalse();
    }

    @Test
    void shouldMatchEitherUUIDInMixedCollection() {
        UUID first = new UUID(0, 1);
        UUID second = new UUID(0, 2);
        IsIn isIn = new IsIn("key", List.of(first, "text", second));

        assertThat(isIn.test(Metadata.from("key", first.toString()))).isTrue();
        assertThat(isIn.test(Metadata.from("key", second.toString()))).isTrue();
        assertThat(isIn.test(Metadata.from("key", "other"))).isFalse();
    }

    @Test
    void shouldRejectInvalidUUIDTextWhenComparingOnlyWithUUIDs() {
        IsIn isIn = new IsIn("key", List.of(UUID.randomUUID()));

        assertThatThrownBy(() -> isIn.test(Metadata.from("key", "text")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid UUID string: text");
    }

    @Test
    void shouldThrowWhenNoComparisonValueIsCompatible() {
        IsIn isIn = new IsIn("key", List.of(1, true));

        assertThatThrownBy(() -> isIn.test(Metadata.from("key", "text")))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Type mismatch:");
    }

    @Test
    void shouldReturnTrueWhenActualValueIsUUIDAsString() {
        UUID uuid = UUID.randomUUID();
        IsIn isIn = new IsIn("key", List.of(uuid));
        Metadata metadata = new Metadata(Map.of("key", uuid.toString()));
        assertThat(isIn.test(metadata)).isTrue();
    }

    @Test
    void shouldReturnTrueWhenComparingDifferentNumberTypes() {
        IsIn isIn = new IsIn("key", List.of(1L));
        Metadata metadata = new Metadata(Map.of("key", 1));
        assertThat(isIn.test(metadata)).isTrue();
    }

    @Test
    void shouldBeConsistentWithIsEqualToForFloatMetadata() {
        // given: a Float metadata value and a Double comparison value that are numerically equal
        IsEqualTo isEqualTo = new IsEqualTo("key", 1.1);
        IsIn isIn = new IsIn("key", List.of(1.1));
        Metadata metadata = new Metadata(Map.of("key", 1.1f));

        // then: isIn(x) must match whenever isEqualTo(x) matches
        assertThat(isEqualTo.test(metadata)).isTrue();
        assertThat(isIn.test(metadata)).isTrue();
    }

    @Test
    void shouldReturnFalseWhenTestingNullObject() {
        IsIn isIn = new IsIn("key", List.of("value"));
        assertThat(isIn.test(null)).isFalse();
    }

    @Test
    void shouldThrowExceptionWhenComparisonValuesIsNull() {
        assertThatThrownBy(() -> new IsIn("key", null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldThrowExceptionWhenComparisonValuesIsEmpty() {
        assertThatThrownBy(() -> new IsIn("key", List.of())).isInstanceOf(IllegalArgumentException.class);
    }
}
