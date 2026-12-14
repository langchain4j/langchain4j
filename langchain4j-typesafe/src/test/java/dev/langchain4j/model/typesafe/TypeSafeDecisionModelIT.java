package dev.langchain4j.model.typesafe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.common.AbstractDecisionModelIT;
import dev.langchain4j.model.decision.listener.DecisionModelListener;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.YesNoQuestion;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.model.decision.request.DecisionRequestParameters;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "TYPESAFE_API_KEY", matches = ".+")
class TypeSafeDecisionModelIT extends AbstractDecisionModelIT {

    DecisionModel model = TypeSafeDecisionModel.builder()
            .apiKey(System.getenv("TYPESAFE_API_KEY"))
            .modelName("jev-1.13.0")
            .logRequests(true)
            .logResponses(true)
            .build();

    @Override
    protected DecisionModel model() {
        return model;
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
        return TypeSafeDecisionModel.builder()
                .apiKey(System.getenv("TYPESAFE_API_KEY"))
                .modelName("jev-1.13.0")
                .listeners(listener)
                .build();
    }

    @Test
    void should_decide_async_with_model_name_from_request() throws Exception {

        // given
        DecisionRequest request = DecisionRequest.builder()
                .input("Congratulations! You won a free cruise, click here to claim your prize.")
                .question(
                        "spam",
                        YesNoQuestion.builder().text("Is this message spam?").build())
                .parameters(DecisionRequestParameters.builder()
                        .modelName("jev-1.13.0")
                        .build())
                .build();

        // when
        DecisionResponse response = model.decideAsync(request).get();

        // then
        assertThat(response.yesNo("spam").probability()).isGreaterThan(0.5);
        assertThat(response.modelName()).isEqualTo("jev-1.13.0");
    }

    // 400 × 400 pixels: TypeSafe needs at least 280 pixels on each side
    private static final String RED_SQUARE_ON_WHITE_PNG =
            "iVBORw0KGgoAAAANSUhEUgAAAZAAAAGQAQMAAAC6caSPAAAABlBMVEX////cFBTlJRwCAAAAQklEQVR42u3LMQ0AAAgDsPk3DQYQsJD2bwIAAAAAAAAAAAC0moOiKIqiKIqiKIqiKIqiKIqiKIqiKIqiKF0FAPhrAe2WdDU3mpMPAAAAAElFTkSuQmCC";

    @Test
    void should_decide_about_images() {

        // given
        DecisionRequest request = DecisionRequest.builder()
                .inputFields(Map.of(
                        "comment", "The photo of my order",
                        "photo", ImageContent.from(RED_SQUARE_ON_WHITE_PNG, "image/png")))
                .question("red", YesNoQuestion.from("Does `photo` show a red square?"))
                .question("blue", YesNoQuestion.from("Does `photo` show a blue circle?"))
                .build();

        // when
        DecisionResponse response = model.decide(request);

        // then
        assertThat(response.yesNo("red").probability()).isGreaterThan(0.5);
        assertThat(response.yesNo("blue").probability()).isLessThan(0.5);
    }

    @Test
    void should_expose_request_id() {

        // given
        DecisionRequest request = DecisionRequest.builder()
                .input("Congratulations! You won a free cruise, click here to claim your prize.")
                .question(
                        "spam",
                        YesNoQuestion.builder().text("Is this message spam?").build())
                .build();

        // when
        DecisionResponse response = model.decide(request);

        // then
        TypeSafeDecisionResponseMetadata metadata = (TypeSafeDecisionResponseMetadata) response.metadata();
        assertThat(metadata.requestId()).startsWith("req_");
        assertThat(metadata.rawHttpResponse().statusCode()).isEqualTo(200);
    }

    @Test
    void should_fail_with_wrong_api_key() {

        // given
        DecisionModel model = TypeSafeDecisionModel.builder()
                .apiKey("wrong-key")
                .modelName("jev-latest")
                .build();

        DecisionRequest request = DecisionRequest.builder()
                .input("Hello")
                .question(
                        "greeting",
                        YesNoQuestion.builder().text("Is this a greeting?").build())
                .build();

        // when-then
        assertThatThrownBy(() -> model.decide(request)).isInstanceOf(AuthenticationException.class);
    }

    @Override
    protected String requestModelName() {
        return "jev-latest";
    }
}
