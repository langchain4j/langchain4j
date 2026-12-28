package dev.langchain4j.model.jina.internal.api;

import dev.langchain4j.Internal;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
@Internal
public class JinaDecisionResponse {

    public String model;
    public Map<String, JinaDecisionAnswer> answers;
    public JinaDecisionUsage usage;

    @JsonIgnore
    public SuccessfulHttpResponse rawHttpResponse;
}
