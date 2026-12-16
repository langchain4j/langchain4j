package dev.langchain4j.model.anthropic.internal.api;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A content block that is sent exactly as the API returned it earlier,
 * for example, a block of an assistant turn that is sent back.
 */
@JsonInclude(NON_NULL)
public class AnthropicRawContent extends AnthropicMessageContent {

    private final Map<String, Object> fields;

    public AnthropicRawContent(Map<String, ?> block) {
        super((String) block.get("type"));
        this.fields = new LinkedHashMap<>(block);
        this.fields.remove("type");
        this.fields.remove("cache_control"); // set only from the "cache_control" attribute of the message
    }

    @JsonAnyGetter
    public Map<String, Object> fields() {
        return fields;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) return true;
        if (object == null || getClass() != object.getClass()) return false;
        if (!super.equals(object)) return false;
        AnthropicRawContent that = (AnthropicRawContent) object;
        return Objects.equals(fields, that.fields);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), fields);
    }

    @Override
    public String toString() {
        return "AnthropicRawContent{" + "type='" + type + '\'' + ", fields=" + fields + '}';
    }
}
