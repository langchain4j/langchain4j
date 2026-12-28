package dev.langchain4j.model.typesafe;

import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.common.AbstractDecisionModelIT;
import dev.langchain4j.model.decision.listener.DecisionModelListener;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Runs the common decision model tests against the Jina API, which serves the System One API at
 * {@code POST /v1/decisions}.
 */
@EnabledIfEnvironmentVariable(named = "JINA_API_KEY", matches = ".+")
class TypeSafeDecisionModelJinaIT extends AbstractDecisionModelIT {

    static TypeSafeDecisionModel.TypeSafeDecisionModelBuilder jina() {
        return TypeSafeDecisionModel.builder()
                .baseUrl("https://api.jina.ai")
                .apiPath("v1/decisions")
                .apiKey(System.getenv("JINA_API_KEY"))
                .modelName("jina-decision-v1");
    }

    @Override
    protected DecisionModel model() {
        return jina().logRequests(true).logResponses(true).build();
    }

    @Override
    protected boolean reportsProbabilities() {
        return true;
    }

    @Override
    protected DecisionModel modelWithListener(DecisionModelListener listener) {
        return jina().listeners(listener).build();
    }

    @Override
    protected String requestModelName() {
        return "jina-decision-v1";
    }
}
