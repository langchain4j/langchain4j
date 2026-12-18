package dev.langchain4j.model.chat.request.json;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class JsonIntegerSchemaTest {

    @Test
    void should_have_no_enum_values_by_default() {
        assertThat(new JsonIntegerSchema().enumValues()).isEmpty();
        assertThat(JsonIntegerSchema.builder().build().enumValues()).isEmpty();
    }

    @Test
    void should_store_whole_enum_values_as_longs() {
        JsonIntegerSchema schema = JsonIntegerSchema.builder()
                .enumValues(List.of(1, 2L, 3.0, new BigInteger("4"), new BigDecimal("5.00"), (short) 6, (byte) 7))
                .build();

        assertThat(schema.enumValues()).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L);
    }

    @Test
    void should_be_equal_regardless_of_the_boxed_type_of_the_enum_values() {
        JsonIntegerSchema fromIntegers =
                JsonIntegerSchema.builder().enumValues(List.of(1, 2)).build();
        JsonIntegerSchema fromLongs =
                JsonIntegerSchema.builder().enumValues(List.of(1L, 2L)).build();

        assertThat(fromIntegers).isEqualTo(fromLongs).hasSameHashCodeAs(fromLongs);
    }

    @Test
    void should_accept_long_range_limits() {
        JsonIntegerSchema schema = JsonIntegerSchema.builder()
                .enumValues(List.of(Long.MIN_VALUE, new BigInteger(String.valueOf(Long.MAX_VALUE))))
                .build();

        assertThat(schema.enumValues()).containsExactly(Long.MIN_VALUE, Long.MAX_VALUE);
    }

    @Test
    void should_reject_enum_value_that_is_not_a_whole_number() {
        JsonIntegerSchema.Builder builder = JsonIntegerSchema.builder().enumValues(List.of(1, 1.5));

        assertThatThrownBy(builder::build)
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("JsonIntegerSchema enum value 1.5 is not a whole number in the range of long");
    }

    @Test
    void should_reject_enum_value_outside_long_range() {
        JsonIntegerSchema.Builder builder =
                JsonIntegerSchema.builder().enumValues(List.of(new BigInteger("9223372036854775808")));

        assertThatThrownBy(builder::build)
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "JsonIntegerSchema enum value 9223372036854775808 is not a whole number in the range of long");
    }

    @Test
    void should_reject_null_and_non_finite_enum_values() {
        assertThatThrownBy(() -> JsonIntegerSchema.builder()
                        .enumValues(Arrays.asList(1, null))
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JsonIntegerSchema.builder()
                        .enumValues(List.of(Double.NaN))
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JsonIntegerSchema.builder()
                        .enumValues(List.of(Double.POSITIVE_INFINITY))
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void should_not_allow_changing_enum_values() {
        JsonIntegerSchema schema =
                JsonIntegerSchema.builder().enumValues(List.of(1)).build();

        assertThatThrownBy(() -> schema.enumValues().add(2L)).isInstanceOf(UnsupportedOperationException.class);
    }
}
