package dev.langchain4j.model.chat.request.json;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.quoted;

import java.util.List;
import java.util.Objects;

public class JsonBooleanSchema implements JsonSchemaElement {

    private final String description;
    private final List<Boolean> enumValues;

    public JsonBooleanSchema() {
        this.description = null;
        this.enumValues = List.of();
    }

    public JsonBooleanSchema(Builder builder) {
        this.description = builder.description;
        this.enumValues = copy(builder.enumValues);
    }

    @Override
    public String description() {
        return description;
    }

    /** Returns the permitted values, or an empty list when unrestricted. */
    public List<Boolean> enumValues() {
        return enumValues;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private String description;
        private List<? extends Boolean> enumValues;

        public Builder enumValues(List<? extends Boolean> enumValues) {
            this.enumValues = enumValues;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        public JsonBooleanSchema build() {
            return new JsonBooleanSchema(this);
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        JsonBooleanSchema that = (JsonBooleanSchema) o;
        return Objects.equals(this.description, that.description) && Objects.equals(this.enumValues, that.enumValues);
    }

    @Override
    public int hashCode() {
        return Objects.hash(description, enumValues);
    }

    @Override
    public String toString() {
        return "JsonBooleanSchema {" + "description = " + quoted(description) + ", enumValues = " + enumValues + " }";
    }
}
