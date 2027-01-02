package dev.langchain4j.model.jina.internal.api;

import dev.langchain4j.Internal;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
@Internal
public class JinaDecisionUsage {

    public Integer inputTokens;
    public Integer outputTokens;
    public Integer totalTokens;
}
