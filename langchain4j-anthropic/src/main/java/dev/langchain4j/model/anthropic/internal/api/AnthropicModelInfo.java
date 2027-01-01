package dev.langchain4j.model.anthropic.internal.api;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;
import java.util.Objects;

/**
 * Represents information about an Anthropic model.
 * <p>
 * This class contains metadata about available models returned by the Models API.
 */
@JsonInclude(NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public class AnthropicModelInfo {

    /**
     * The unique identifier for the model.
     */
    public String id;

    /**
     * The timestamp when the model was created.
     */
    public String createdAt;

    /**
     * The human-readable display name for the model.
     */
    public String displayName;

    /**
     * The type of the model.
     */
    public String type;

    /**
     * Maximum number of input tokens the model can accept.
     */
    public Integer maxInputTokens;

    /**
     * Maximum number of output tokens the model can generate.
     */
    @JsonProperty("max_tokens")
    public Integer maxOutputTokens;

    /**
     * The capabilities of the model as reported by the API, keyed by capability name.
     * Each capability is an object with a {@code supported} flag and possibly nested options of the same shape.
     */
    public Map<String, Object> capabilities;

    @Override
    public int hashCode() {
        return Objects.hash(id, createdAt, displayName, type, maxInputTokens, maxOutputTokens, capabilities);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof AnthropicModelInfo)) return false;
        AnthropicModelInfo that = (AnthropicModelInfo) obj;
        return Objects.equals(id, that.id)
                && Objects.equals(createdAt, that.createdAt)
                && Objects.equals(displayName, that.displayName)
                && Objects.equals(type, that.type)
                && Objects.equals(maxInputTokens, that.maxInputTokens)
                && Objects.equals(maxOutputTokens, that.maxOutputTokens)
                && Objects.equals(capabilities, that.capabilities);
    }

    @Override
    public String toString() {
        return "AnthropicModelInfo{" + "id='"
                + id + '\'' + ", createdAt='"
                + createdAt + '\'' + ", displayName='"
                + displayName + '\'' + ", type='"
                + type + '\'' + ", maxInputTokens="
                + maxInputTokens + ", maxOutputTokens="
                + maxOutputTokens + ", capabilities="
                + capabilities + '}';
    }
}
