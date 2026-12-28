package dev.langchain4j.model.jina.internal.api;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;

import dev.langchain4j.Internal;
import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;

@Internal
public class JinaDecisionRequest {

    @JsonInclude(NON_NULL)
    public String model;

    @JsonInclude(NON_NULL)
    public Object state;

    @JsonInclude(NON_NULL)
    public Map<String, JinaDecisionQuestion> questions;

    @JsonIgnore
    public Map<String, Object> customParameters;

    @JsonAnyGetter
    Map<String, Object> customParameters() {
        return customParameters;
    }
}
