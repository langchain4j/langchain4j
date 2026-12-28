package dev.langchain4j.model.jina.internal.api;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;

import dev.langchain4j.Internal;
import com.fasterxml.jackson.annotation.JsonInclude;

@Internal
public class JinaDecisionQuestion {

    public String type;
    public String instructions;

    /**
     * The criteria, whose shape depends on the type: a map with the keys {@code true} and {@code false} for
     * {@code noul}, a map from option name to description (or {@code null}) for {@code choice}, and the list of
     * levels for {@code score}.
     */
    @JsonInclude(NON_NULL)
    public Object criteria;
}
