package dev.langchain4j.model.elasticsearch;

import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch.inference.TaskType;
import co.elastic.clients.json.JsonData;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.listener.DecisionModelListener;
import dev.langchain4j.model.decision.listener.DecisionModelRequestContext;
import dev.langchain4j.model.decision.listener.DecisionModelResponseContext;
import dev.langchain4j.model.decision.request.ChoiceQuestion;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.DecisionRequestParameters;
import dev.langchain4j.model.decision.request.ScaleQuestion;
import dev.langchain4j.model.decision.request.YesNoQuestion;
import dev.langchain4j.model.decision.response.ChoiceAnswer;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.model.decision.response.ScaleAnswer;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Runs against an Elasticsearch cluster with the Elastic Inference Service (for example Elastic Cloud).
 * <p>
 * It uses the inference endpoint named by {@code ELASTICSEARCH_DECISION_INFERENCE_ID}. If that variable is not set,
 * it creates (once) a decision endpoint with the service {@code elastic} and the model {@code jina-decision-v1}.
 * <p>
 * It does not extend {@code AbstractDecisionModelIT}: those tests set a model name on the request, and this model
 * rejects model names (the inference endpoint chooses the model).
 */
@EnabledIfEnvironmentVariable(named = "ELASTICSEARCH_CLOUD_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "ELASTICSEARCH_CLOUD_API_KEY", matches = ".+")
class ElasticsearchDecisionModelIT {

    private static final String DEFAULT_INFERENCE_ID = "langchain4j-decision-it";

    private static final YesNoQuestion SPAM =
            YesNoQuestion.builder().text("Is this message spam?").build();

    private static final ChoiceQuestion TEAM = ChoiceQuestion.builder()
            .text("Which team should handle this ticket?")
            .option("billing", "Payments, payouts, charges, invoices, refunds")
            .option("support", "Problems using the product. Not for questions about charges")
            .option("sales", "Pricing, upgrades, new accounts")
            .build();

    private static final ScaleQuestion FRUSTRATION = ScaleQuestion.builder()
            .text("How frustrated is the customer?")
            .level("Calm")
            .level("Frustrated")
            .level("Angry")
            .build();

    private static ElasticsearchClient client;
    private static String inferenceId;

    @BeforeAll
    static void createClientAndEndpoint() throws IOException {
        client = ElasticsearchClient.of(config -> config.host(System.getenv("ELASTICSEARCH_CLOUD_URL"))
                .apiKey(System.getenv("ELASTICSEARCH_CLOUD_API_KEY")));

        String configuredInferenceId = System.getenv("ELASTICSEARCH_DECISION_INFERENCE_ID");
        inferenceId = isNullOrBlank(configuredInferenceId) ? DEFAULT_INFERENCE_ID : configuredInferenceId;
        if (isNullOrBlank(configuredInferenceId) && !endpointExists(inferenceId)) {
            client.inference()
                    .put(put -> put.inferenceId(inferenceId)
                            .taskType(TaskType.Decision)
                            .inferenceConfig(config -> config.service("elastic")
                                    .serviceSettings(JsonData.of(Map.of("model_id", "jina-decision-v1")))));
        }
    }

    private static boolean endpointExists(String id) throws IOException {
        try {
            return !client.inference().get(get -> get.inferenceId(id)).endpoints().isEmpty();
        } catch (ElasticsearchException e) {
            if (e.status() == 404) {
                return false;
            }
            throw e;
        }
    }

    @AfterAll
    static void closeClient() throws IOException {
        if (client != null) {
            client.close();
        }
    }

    private static ElasticsearchDecisionModel model() {
        return ElasticsearchDecisionModel.builder()
                .client(client)
                .inferenceId(inferenceId)
                .build();
    }

    private static DecisionRequest spamRequest(String input) {
        return DecisionRequest.builder().input(input).question("spam", SPAM).build();
    }

    @Test
    void should_answer_yes_no_question() {

        DecisionResponse spam = model().decide(spamRequest("Congratulations! You won a free cruise, click here!"));
        DecisionResponse notSpam = model().decide(spamRequest("Hi Anna, are we still meeting tomorrow at 10?"));

        assertThat(spam.yesNo("spam").probability()).isGreaterThan(notSpam.yesNo("spam").probability());
        assertThat(spam.metadata()).isInstanceOf(ElasticsearchDecisionResponseMetadata.class);
        assertThat(((ElasticsearchDecisionResponseMetadata) spam.metadata()).rawResponse())
                .isNotNull();
    }

    @Test
    void should_answer_several_questions_in_one_call() {

        DecisionResponse response = model().decide(DecisionRequest.builder()
                .inputFields(Map.of(
                        "ticket", "I was charged twice this month and nobody answers my emails!",
                        "customer", Map.of("plan", "enterprise")))
                .question("team", TEAM)
                .question("frustration", FRUSTRATION)
                .question("spam", SPAM)
                .build());

        ChoiceAnswer team = response.choice("team");
        assertThat(team.value()).isEqualTo("billing");
        assertThat(team.probabilities().keySet()).isSubsetOf("billing", "support", "sales");

        ScaleAnswer frustration = response.scale("frustration");
        assertThat(frustration.mean()).isBetween(0.0, 2.0);

        assertThat(response.yesNo("spam").probability()).isBetween(0.0, 1.0);
    }

    @Test
    void should_follow_request_instructions() {

        DecisionResponse response = model().decide(DecisionRequest.builder()
                .instructions("ZX-9 is the name of our invoicing system. "
                        + "Every ticket about ZX-9 goes to the billing team, whatever the problem is.")
                .input("ZX-9 is down again, please fix it today.")
                .question("team", TEAM)
                .build());

        assertThat(response.choice("team").value()).isEqualTo("billing");
    }

    @Test
    void should_place_input_on_scale() {

        ScaleAnswer calm = model().decide(DecisionRequest.builder()
                        .input("Thanks for the quick reply, no rush with the rest.")
                        .question("frustration", FRUSTRATION)
                        .build())
                .scale("frustration");
        ScaleAnswer angry = model().decide(DecisionRequest.builder()
                        .input("This is the THIRD time I write! Nobody answers, this is unacceptable!!!")
                        .question("frustration", FRUSTRATION)
                        .build())
                .scale("frustration");

        assertThat(angry.mean()).isGreaterThan(calm.mean());
    }

    @Test
    void should_decide_asynchronously() {

        DecisionResponse spam = model().decideAsync(spamRequest("Congratulations! You won a free cruise, click here!"))
                .join();
        DecisionResponse notSpam = model().decideAsync(spamRequest("Hi Anna, are we still meeting tomorrow at 10?"))
                .join();

        assertThat(spam.yesNo("spam").probability()).isGreaterThan(notSpam.yesNo("spam").probability());
    }

    @Test
    void should_reject_model_name() {

        DecisionModel model = model();

        assertThatThrownBy(() -> model.decide(DecisionRequest.builder()
                        .input("Hello")
                        .question("spam", SPAM)
                        .parameters(DecisionRequestParameters.builder()
                                .modelName("jina-decision-v1")
                                .build())
                        .build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("inferenceId(...)");
    }

    @Test
    void should_notify_listeners() {

        List<String> events = new CopyOnWriteArrayList<>();
        DecisionModel model = ElasticsearchDecisionModel.builder()
                .client(client)
                .inferenceId(inferenceId)
                .listeners(List.of(new DecisionModelListener() {
                    @Override
                    public void onRequest(DecisionModelRequestContext context) {
                        events.add("request " + context.modelProvider());
                    }

                    @Override
                    public void onResponse(DecisionModelResponseContext context) {
                        events.add("response");
                    }
                }))
                .build();

        model.decide(spamRequest("Hi Anna, are we still meeting tomorrow at 10?"));

        assertThat(events).containsExactly("request " + ModelProvider.ELASTIC, "response");
    }
}
