package dev.langchain4j.model.mistralai.internal.api;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder;
import java.util.Objects;
import java.util.StringJoiner;

@JsonInclude(NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonDeserialize(builder = MistralAiToolCall.MistralAiToolCallBuilder.class)
public class MistralAiToolCall {
    private String id;
    private MistralAiToolType type;
    private MistralAiFunctionCall function;
    private Integer index;

    @JsonCreator
    private MistralAiToolCall(MistralAiToolCallBuilder builder) {
        this.id = builder.id;
        this.type = builder.type;
        this.function = builder.function;
        this.index = builder.index;
    }

    public String getId() {
        return this.id;
    }

    public MistralAiToolType getType() {
        return this.type;
    }

    public MistralAiFunctionCall getFunction() {
        return this.function;
    }

    public Integer getIndex() {
        return this.index;
    }

    @Override
    public int hashCode() {
        int hash = 7;
        hash = 29 * hash + Objects.hashCode(this.id);
        hash = 29 * hash + Objects.hashCode(this.type);
        hash = 29 * hash + Objects.hashCode(this.function);
        hash = 29 * hash + Objects.hashCode(this.index);
        return hash;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (obj == null || getClass() != obj.getClass()) return false;
        final MistralAiToolCall other = (MistralAiToolCall) obj;
        return Objects.equals(this.id, other.id)
                && this.type == other.type
                && Objects.equals(this.function, other.function)
                && Objects.equals(this.index, other.index);
    }

    @Override
    public String toString() {
        return new StringJoiner(", ", "MistralAiToolCall [", "]")
                .add("id=" + this.getId())
                .add("type=" + this.getType())
                .add("function=" + this.getFunction())
                .add("index=" + this.getIndex())
                .toString();
    }

    public static MistralAiToolCallBuilder builder() {
        return new MistralAiToolCallBuilder();
    }

    @JsonPOJOBuilder(withPrefix = "")
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    public static class MistralAiToolCallBuilder {
        private String id;

        // Defaulted here rather than in build(): a codec that binds the builder's fields directly,
        // as Jackson 3 does through the @JsonCreator below, never calls build().
        private MistralAiToolType type = MistralAiToolType.FUNCTION;

        private MistralAiFunctionCall function;

        private Integer index;

        private MistralAiToolCallBuilder() {}

        /**
         * @return {@code this}.
         */
        public MistralAiToolCallBuilder id(String id) {
            this.id = id;
            return this;
        }

        /**
         * @return {@code this}.
         */
        public MistralAiToolCallBuilder type(MistralAiToolType type) {
            this.type = type;
            return this;
        }

        /**
         * @return {@code this}.
         */
        public MistralAiToolCallBuilder function(MistralAiFunctionCall function) {
            this.function = function;
            return this;
        }

        /**
         * @return {@code this}.
         */
        public MistralAiToolCallBuilder index(Integer index) {
            this.index = index;
            return this;
        }

        public MistralAiToolCall build() {
            return new MistralAiToolCall(this);
        }
    }
}
