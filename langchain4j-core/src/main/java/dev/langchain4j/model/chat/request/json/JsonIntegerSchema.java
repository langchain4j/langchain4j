package dev.langchain4j.model.chat.request.json;

import static dev.langchain4j.internal.Exceptions.illegalArgument;
import static dev.langchain4j.internal.Utils.quoted;

import dev.langchain4j.Experimental;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

public class JsonIntegerSchema implements JsonSchemaElement {

    private final String description;
    private final List<Long> enumValues;

    public JsonIntegerSchema() {
        this.description = null;
        this.enumValues = List.of();
    }

    public JsonIntegerSchema(Builder builder) {
        this.description = builder.description;
        this.enumValues = toLongValues(builder.enumValues);
    }

    @Override
    public String description() {
        return description;
    }

    /**
     * Returns the values this element is limited to (the JSON Schema {@code enum} keyword),
     * or an empty list when any value of this type is allowed.
     */
    @Experimental
    public List<Long> enumValues() {
        return enumValues;
    }

    private static List<Long> toLongValues(List<? extends Number> values) {
        if (values == null) {
            return List.of();
        }
        List<Long> longValues = new ArrayList<>(values.size());
        for (Number value : values) {
            longValues.add(toLongValue(value));
        }
        return Collections.unmodifiableList(longValues);
    }

    private static Long toLongValue(Number value) {
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return value.longValue();
        }
        try {
            return new BigDecimal(String.valueOf(value)).longValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            throw illegalArgument(
                    "JsonIntegerSchema enum value %s is not a whole number in the range of long", value);
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private String description;
        private List<? extends Number> enumValues;

        /**
         * Limits this element to the given values (the JSON Schema {@code enum} keyword).
         * Each value must be a whole number in the range of {@code long}, for example {@code 1} or {@code 2.0};
         * it is stored as a {@link Long}. Otherwise {@link #build()} throws an {@link IllegalArgumentException}.
         * When not set, or set to an empty list, any value of this type is allowed.
         *
         * @param enumValues the allowed values
         * @return this builder
         */
        @Experimental
        public Builder enumValues(List<? extends Number> enumValues) {
            this.enumValues = enumValues;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        public JsonIntegerSchema build() {
            return new JsonIntegerSchema(this);
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        JsonIntegerSchema that = (JsonIntegerSchema) o;
        return Objects.equals(this.description, that.description) && Objects.equals(this.enumValues, that.enumValues);
    }

    @Override
    public int hashCode() {
        return Objects.hash(description, enumValues);
    }

    @Override
    public String toString() {
        return "JsonIntegerSchema {" + "description = " + quoted(description) + ", enumValues = " + enumValues + " }";
    }
}
