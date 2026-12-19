package dev.langchain4j.model.ollama;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(NON_NULL)
class Parameters {

    private String type;
    private Map<String, Map<String, Object>> properties;
    private List<String> required;

    @JsonProperty("$defs")
    private Map<String, Map<String, Object>> defs;

    Parameters() {}

    Parameters(
            String type,
            Map<String, Map<String, Object>> properties,
            List<String> required,
            Map<String, Map<String, Object>> defs) {
        this.type = type;
        this.properties = properties;
        this.required = required;
        this.defs = defs;
    }

    static Builder builder() {
        return new Builder();
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public Map<String, Map<String, Object>> getProperties() {
        return properties;
    }

    public void setProperties(Map<String, Map<String, Object>> properties) {
        this.properties = properties;
    }

    public List<String> getRequired() {
        return required;
    }

    public void setRequired(List<String> required) {
        this.required = required;
    }

    public Map<String, Map<String, Object>> getDefs() {
        return defs;
    }

    public void setDefs(Map<String, Map<String, Object>> defs) {
        this.defs = defs;
    }

    static class Builder {

        private String type = "object";
        private Map<String, Map<String, Object>> properties;
        private List<String> required;
        private Map<String, Map<String, Object>> defs;

        Builder type(String type) {
            this.type = type;
            return this;
        }

        Builder properties(Map<String, Map<String, Object>> properties) {
            this.properties = properties;
            return this;
        }

        Builder required(List<String> required) {
            this.required = required;
            return this;
        }

        Builder defs(Map<String, Map<String, Object>> defs) {
            this.defs = defs;
            return this;
        }

        Parameters build() {
            return new Parameters(type, properties, required, defs);
        }
    }
}
