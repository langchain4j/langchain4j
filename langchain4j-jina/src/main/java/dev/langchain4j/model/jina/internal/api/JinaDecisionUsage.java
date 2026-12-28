package dev.langchain4j.model.jina.internal.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class JinaDecisionUsage {

    public Integer inputTokens;
    public Integer outputTokens;
    public Integer totalTokens;
}
