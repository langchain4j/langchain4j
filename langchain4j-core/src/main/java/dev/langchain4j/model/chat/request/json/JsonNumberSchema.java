package dev.langchain4j.model.chat.request.json;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.quoted;

import dev.langchain4j.Experimental;
import java.util.List;
import java.util.Objects;

public class JsonNumberSchema implements JsonSchemaElement {

    private final String description;
    private final List<Number> enumValues;

    public JsonNumberSchema() {
        this.description = null;
        this.enumValues = List.of();
    }

    public JsonNumberSchema(Builder builder) {
        this.description = builder.description;
        this.enumValues = copy(builder.enumValues);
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
    public List<Number> enumValues() {
        return enumValues;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private String description;
        private List<? extends Number> enumValues;

        /**
         * Limits this element to the given values (the JSON Schema {@code enum} keyword).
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

        public JsonNumberSchema build() {
            return new JsonNumberSchema(this);
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        JsonNumberSchema that = (JsonNumberSchema) o;
        return Objects.equals(this.description, that.description) && Objects.equals(this.enumValues, that.enumValues);
    }

    @Override
    public int hashCode() {
        return Objects.hash(description, enumValues);
    }

    @Override
    public String toString() {
        return "JsonNumberSchema {" + "description = " + quoted(description) + ", enumValues = " + enumValues + " }";
    }
}
