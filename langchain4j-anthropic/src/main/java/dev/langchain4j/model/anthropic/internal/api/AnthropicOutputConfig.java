package dev.langchain4j.model.anthropic.internal.api;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder;
import java.util.Objects;

@JsonDeserialize(builder = AnthropicOutputConfig.Builder.class)
@JsonInclude(NON_NULL)
public class AnthropicOutputConfig {

    @JsonProperty
    private final AnthropicFormat format;

    @JsonProperty
    private final String effort;

    @JsonCreator
    private AnthropicOutputConfig(Builder builder) {
        this.format = builder.format;
        this.effort = builder.effort;
    }

    public AnthropicFormat getFormat() {
        return format;
    }

    public String getEffort() {
        return effort;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public String toString() {
        return "AnthropicOutputConfig[" + "format=" + format + ", effort=" + effort + "]";
    }

    @Override
    public int hashCode() {
        return Objects.hash(format, effort);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof AnthropicOutputConfig outputConfig && equalsTo(outputConfig);
    }

    public boolean equalsTo(AnthropicOutputConfig other) {
        return Objects.equals(format, other.format) && Objects.equals(effort, other.effort);
    }

    @JsonPOJOBuilder(withPrefix = "")
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    public static class Builder {

        private AnthropicFormat format;
        private String effort;

        public Builder format(AnthropicFormat format) {
            this.format = format;
            return this;
        }

        public Builder effort(String effort) {
            this.effort = effort;
            return this;
        }

        public AnthropicOutputConfig build() {
            return new AnthropicOutputConfig(this);
        }
    }
}
