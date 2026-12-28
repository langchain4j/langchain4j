package dev.langchain4j.model.jina;

import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.common.AbstractDecisionModelIT;
import dev.langchain4j.model.decision.listener.DecisionModelListener;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "JINA_API_KEY", matches = ".+")
class JinaDecisionModelIT extends AbstractDecisionModelIT {

    static JinaDecisionModel.JinaDecisionModelBuilder jina() {
        return JinaDecisionModel.builder()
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
    protected boolean reportsTokenUsage() {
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
