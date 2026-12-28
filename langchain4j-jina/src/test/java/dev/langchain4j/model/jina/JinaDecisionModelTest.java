package dev.langchain4j.model.jina;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.InvalidDecisionResponseException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.internal.Json;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.decision.listener.DecisionModelErrorContext;
import dev.langchain4j.model.decision.listener.DecisionModelListener;
import dev.langchain4j.model.decision.listener.DecisionModelRequestContext;
import dev.langchain4j.model.decision.listener.DecisionModelResponseContext;
import dev.langchain4j.model.decision.request.ChoiceQuestion;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.DecisionRequestParameters;
import dev.langchain4j.model.decision.request.DefaultDecisionRequestParameters;
import dev.langchain4j.model.decision.request.ScaleQuestion;
import dev.langchain4j.model.decision.request.YesNoQuestion;
import dev.langchain4j.model.decision.response.ChoiceAnswer;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.model.decision.response.ScaleAnswer;
import dev.langchain4j.model.decision.response.YesNoAnswer;
import dev.langchain4j.model.output.TokenUsage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;
import dev.langchain4j.model.jina.internal.api.JinaDecisionAnswer;
import dev.langchain4j.model.jina.internal.api.JinaDecisionQuestion;
import dev.langchain4j.model.jina.internal.api.JinaDecisionRequest;
import dev.langchain4j.model.jina.internal.api.JinaDecisionResponse;
import dev.langchain4j.model.jina.internal.api.JinaDecisionUsage;

class JinaDecisionModelTest {

    private static final String RESPONSE =
            """
            {
              "model": "jina-decision-v1",
              "answers": {
                "team": {
                  "type": "choice",
                  "choice": "billing",
                  "probabilities": {"billing": 0.88, "support": 0.12},
                  "confidence": 0.81
                },
                "urgent": {"type": "noul", "noul": 0.95},
                "frustration": {
                  "type": "score",
                  "score": 1.44,
                  "legend": {"0": "Calm", "1": "Frustrated", "2": "Angry"},
                  "probabilities": {"0": 0.06, "1": 0.44, "2": 0.5},
                  "confidence": 0.78
                }
              },
              "usage": {"input_tokens": 318, "output_tokens": 34, "total_tokens": 352}
            }
            """;

    private static final DecisionRequest REQUEST = DecisionRequest.builder()
            .inputFields(Map.of("ticket", "Help! My payouts have been failing for 3 days."))
            .question(
                    "team",
                    ChoiceQuestion.builder()
                            .text("Which team should handle this?")
                            .option("billing", "Payments, invoicing, refunds")
                            .option("support", "Bugs. Not for invoices")
                            .build())
            .question(
                    "urgent",
                    YesNoQuestion.builder()
                            .text("Does this need attention today?")
                            .yesWhen("Money is not reaching the customer")
                            .build())
            .question(
                    "frustration",
                    ScaleQuestion.builder()
                            .text("How frustrated is the customer?")
                            .level("Calm")
                            .level("Frustrated")
                            .level("Angry")
                            .build())
            .build();

    @Test
    void should_send_request_in_jina_format() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));

        // when
        model(httpClient).decide(REQUEST);

        // then
        HttpRequest request = httpClient.request();
        assertThat(request.url()).isEqualTo("https://api.jina.ai/v1/decisions");
        assertThat(request.headers().get("Authorization")).containsExactly("Bearer test-key");
        assertThat(request.headers().get("Content-Type")).containsExactly("application/json");
        assertThat(Json.fromJson(request.body(), Map.class))
                .isEqualTo(Map.of(
                        "model", "jina-decision-v1",
                        "state", Map.of("ticket", "Help! My payouts have been failing for 3 days."),
                        "questions",
                                Map.of(
                                        "team",
                                                Map.of(
                                                        "type", "choice",
                                                        "instructions", "Which team should handle this?",
                                                        "criteria",
                                                                Map.of(
                                                                        "billing", "Payments, invoicing, refunds",
                                                                        "support", "Bugs. Not for invoices")),
                                        "urgent",
                                                Map.of(
                                                        "type", "noul",
                                                        "instructions", "Does this need attention today?",
                                                        "criteria", Map.of("true", "Money is not reaching the customer")),
                                        "frustration",
                                                Map.of(
                                                        "type", "score",
                                                        "instructions", "How frustrated is the customer?",
                                                        "criteria", List.of("Calm", "Frustrated", "Angry")))));
    }

    @Test
    void should_send_only_the_yes_no_criteria_that_are_set() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(answers("\"a\": {\"noul\": 0.1}, "
                + "\"b\": {\"noul\": 0.2}, \"c\": {\"noul\": 0.3}")));
        DecisionRequest request = DecisionRequest.builder()
                .input("text")
                .question("a", YesNoQuestion.from("Plain?"))
                .question("b", YesNoQuestion.builder().text("No side?").noWhen("It is fine").build())
                .question(
                        "c",
                        YesNoQuestion.builder()
                                .text("Both sides?")
                                .yesWhen("It is bad")
                                .noWhen("It is fine")
                                .build())
                .build();

        // when
        model(httpClient).decide(request);

        // then
        Map<?, ?> questions = (Map<?, ?>) Json.fromJson(httpClient.request().body(), Map.class).get("questions");
        assertThat(questions.get("a")).isEqualTo(Map.of("type", "noul", "instructions", "Plain?"));
        assertThat(questions.get("b"))
                .isEqualTo(Map.of("type", "noul", "instructions", "No side?", "criteria", Map.of("false", "It is fine")));
        assertThat(questions.get("c"))
                .isEqualTo(Map.of(
                        "type",
                        "noul",
                        "instructions",
                        "Both sides?",
                        "criteria",
                        Map.of("true", "It is bad", "false", "It is fine")));
    }

    @Test
    void should_send_levels_with_descriptions_as_objects() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(answers("\"risk\": {\"score\": 0.5}")));
        DecisionRequest request = DecisionRequest.builder()
                .input("text")
                .question(
                        "risk",
                        ScaleQuestion.builder()
                                .text("How risky?")
                                .level("Low")
                                .level("High", "Money or data can be lost")
                                .build())
                .build();

        // when
        model(httpClient).decide(request);

        // then
        Map<?, ?> questions = (Map<?, ?>) Json.fromJson(httpClient.request().body(), Map.class).get("questions");
        assertThat(((Map<?, ?>) questions.get("risk")).get("criteria"))
                .isEqualTo(List.of("Low", Map.of("label", "High", "description", "Money or data can be lost")));
    }

    @Test
    void should_add_request_instructions_in_front_of_each_question() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(answers("\"spam\": {\"noul\": 0.1}")));
        DecisionRequest request = DecisionRequest.builder()
                .input("Buy now!")
                .instructions("The input is an email.")
                .question("spam", YesNoQuestion.from("Is this spam?"))
                .build();

        // when
        model(httpClient).decide(request);

        // then
        Map<?, ?> body = Json.fromJson(httpClient.request().body(), Map.class);
        assertThat(body.get("state")).isEqualTo("Buy now!");
        String instructions = (String) ((Map<?, ?>) ((Map<?, ?>) body.get("questions")).get("spam")).get("instructions");
        assertThat(instructions).startsWith("The input is an email.").endsWith("Is this spam?");
    }

    @Test
    void should_send_text_contents_as_text() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(answers("\"spam\": {\"noul\": 0.1}")));
        DecisionRequest request = DecisionRequest.builder()
                .inputContents(TextContent.from("first"), TextContent.from("second"))
                .question("spam", YesNoQuestion.from("Is this spam?"))
                .build();

        // when
        model(httpClient).decide(request);

        // then
        assertThat(Json.fromJson(httpClient.request().body(), Map.class).get("state"))
                .isEqualTo("first\n\nsecond");
    }

    @Test
    void should_send_conversation_as_transcript_in_state() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        ToolExecutionRequest getOrder = ToolExecutionRequest.builder()
                .id("call_1")
                .name("getOrder")
                .arguments("{}")
                .build();

        // when
        model(httpClient)
                .decide(DecisionRequest.builder()
                        .inputMessages(
                                UserMessage.from("Where is my order?"),
                                AiMessage.from(getOrder),
                                ToolExecutionResultMessage.from(getOrder, "shipped"))
                        .questions(REQUEST.questions())
                        .build());

        // then
        assertThat(Json.fromJson(httpClient.request().body(), Map.class).get("state"))
                .isEqualTo(Map.of(
                        "messages",
                        List.of(
                                Map.of("role", "user", "text", "Where is my order?"),
                                Map.of(
                                        "role",
                                        "assistant",
                                        "tool_calls",
                                        List.of(Map.of("id", "call_1", "name", "getOrder", "arguments", "{}"))),
                                Map.of("role", "tool", "tool_call_id", "call_1", "name", "getOrder", "text", "shipped"))));
    }

    static List<DecisionRequest> requestsWithImages() {
        ImageContent image = ImageContent.from(
                Image.builder().base64Data("iVBORw0KGgo=").mimeType("image/png").build());
        YesNoQuestion question = YesNoQuestion.from("Is this spam?");
        return List.of(
                DecisionRequest.builder()
                        .inputContents(TextContent.from("text"), image)
                        .question("spam", question)
                        .build(),
                DecisionRequest.builder()
                        .inputFields(Map.of("photo", image))
                        .question("spam", question)
                        .build(),
                DecisionRequest.builder()
                        .inputMessages(UserMessage.from(TextContent.from("text"), image))
                        .question("spam", question)
                        .build());
    }

    @ParameterizedTest
    @MethodSource("requestsWithImages")
    void should_reject_images_without_calling_the_api(DecisionRequest request) {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        JinaDecisionModel model = model(httpClient);

        // when-then
        assertThatThrownBy(() -> model.decide(request)).isExactlyInstanceOf(UnsupportedFeatureException.class);
        assertThat(model.decideAsync(request))
                .failsWithin(Duration.ZERO)
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(UnsupportedFeatureException.class);
        assertThat(httpClient.requests()).isEmpty();
    }

    @Test
    void should_map_response() {

        // given
        SuccessfulHttpResponse httpResponse = ok(RESPONSE);
        JinaDecisionModel model = model(MockHttpClient.thatAlwaysResponds(httpResponse));

        // when
        DecisionResponse response = model.decide(REQUEST);

        // then
        ChoiceAnswer team = response.answer("team", ChoiceAnswer.class);
        assertThat(team.value()).isEqualTo("billing");
        assertThat(team.probabilities()).containsEntry("billing", 0.88).containsEntry("support", 0.12);
        assertThat(team.confidence()).isEqualTo(0.81);

        assertThat(response.answer("urgent", YesNoAnswer.class).probability()).isEqualTo(0.95);

        ScaleAnswer frustration = response.answer("frustration", ScaleAnswer.class);
        assertThat(frustration.mean()).isEqualTo(1.44);
        assertThat(frustration.probabilities()).containsExactly(0.06, 0.44, 0.5);
        assertThat(frustration.confidence()).isEqualTo(0.78);

        assertThat(response.modelName()).isEqualTo("jina-decision-v1");
        assertThat(response.tokenUsage()).isEqualTo(new TokenUsage(318, 34, 352));
        assertThat(response.metadata()).isInstanceOf(JinaDecisionResponseMetadata.class);
        assertThat(((JinaDecisionResponseMetadata) response.metadata()).rawHttpResponse())
                .isSameAs(httpResponse);
    }

    @Test
    void should_accept_answers_without_probabilities_confidence_and_usage() {

        // given
        JinaDecisionModel model = model(MockHttpClient.thatAlwaysResponds(ok(
                """
                {
                  "answers": {
                    "team": {"choice": "billing"},
                    "urgent": {"noul": 1.0000000002},
                    "frustration": {"score": -0.0000000001}
                  }
                }
                """)));

        // when
        DecisionResponse response = model.decide(REQUEST);

        // then
        assertThat(response.answer("team", ChoiceAnswer.class).probabilities()).isEmpty();
        assertThat(response.answer("team", ChoiceAnswer.class).confidence()).isNull();
        assertThat(response.answer("urgent", YesNoAnswer.class).probability()).isEqualTo(1.0);
        assertThat(response.answer("frustration", ScaleAnswer.class).mean()).isEqualTo(0.0);
        assertThat(response.answer("frustration", ScaleAnswer.class).probabilities())
                .isEmpty();
        assertThat(response.tokenUsage()).isNull();
        assertThat(response.modelName()).isNull();
    }

    @Test
    void should_fill_missing_level_probabilities_with_zero() {

        // given
        JinaDecisionModel model = model(MockHttpClient.thatAlwaysResponds(ok(RESPONSE.replace("\"score\": 1.44", "\"score\": 2.0")
                .replace(
                        "\"probabilities\": {\"0\": 0.06, \"1\": 0.44, \"2\": 0.5}",
                        "\"probabilities\": {\"2\": 1.0}"))));

        // when
        DecisionResponse response = model.decide(REQUEST);

        // then
        ScaleAnswer frustration = response.answer("frustration", ScaleAnswer.class);
        assertThat(frustration.probabilities()).containsExactly(0.0, 0.0, 1.0);
        assertThat(frustration.mean()).isEqualTo(2.0);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "'\"urgent\": {\"noul\": 0.5}, \"frustration\": {\"score\": 1}' | no answer to question 'team'",
                "'\"team\": {\"choice\": \"billing\"}, \"urgent\": {\"type\": \"choice\", \"noul\": 0.5}, \"frustration\": {\"score\": 1}' | has type 'choice' instead of 'noul'",
                "'\"team\": {\"choice\": \"billing\"}, \"urgent\": {\"noul\": 1.5}, \"frustration\": {\"score\": 1}' | has an invalid noul: 1.5",
                "'\"team\": {\"choice\": \"billing\"}, \"urgent\": {}, \"frustration\": {\"score\": 1}' | has no 'noul'",
                "'\"team\": {\"choice\": \"billing\"}, \"urgent\": {\"noul\": 0.5}, \"frustration\": {\"score\": 3}' | has an invalid score: 3.0",
                "'\"team\": {\"choice\": \"billing\"}, \"urgent\": {\"noul\": 0.5}, \"frustration\": {\"score\": 1, \"probabilities\": {\"3\": 1}}' | has a probability for level '3'",
                "'\"team\": {\"choice\": \" \"}, \"urgent\": {\"noul\": 0.5}, \"frustration\": {\"score\": 1}' | is invalid",
            })
    void should_reject_responses_that_do_not_match_the_request(String answers, String expectedMessage) {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(answers(answers)));
        JinaDecisionModel model = model(httpClient);

        // when-then
        assertThatThrownBy(() -> model.decide(REQUEST))
                .isExactlyInstanceOf(InvalidDecisionResponseException.class)
                .hasMessageContaining(expectedMessage);
        assertThat(httpClient.requests()).hasSize(1);
    }

    @Test
    void should_reject_a_json_null_body_without_retrying() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok("null"));
        JinaDecisionModel model = model(httpClient);

        // when-then
        assertThatThrownBy(() -> model.decide(REQUEST))
                .isExactlyInstanceOf(InvalidDecisionResponseException.class)
                .hasMessageContaining("empty");
        assertThat(httpClient.requests()).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {"{\"answers\": {\"urgent\": {\"noul\": {}}}}", "not json"})
    void should_reject_unreadable_responses_without_retrying(String body) {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(body));
        JinaDecisionModel model = model(httpClient);

        // when-then
        assertThatThrownBy(() -> model.decide(REQUEST))
                .isExactlyInstanceOf(InvalidDecisionResponseException.class)
                .hasMessageContaining("cannot be read");
        assertThat(model.decideAsync(REQUEST))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(InvalidDecisionResponseException.class);
        assertThat(httpClient.requests()).hasSize(2);
    }

    @ParameterizedTest
    @CsvSource(value = {"''", "' '"})
    void should_reject_blank_request_model_name_without_calling_the_api(String modelName) {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        JinaDecisionModel model = model(httpClient);
        DecisionRequest request = REQUEST.toBuilder()
                .parameters(DecisionRequestParameters.builder().modelName(modelName).build())
                .build();

        // when-then
        assertThatThrownBy(() -> model.decide(request))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DecisionRequestParameters.builder().modelName(...)");
        assertThat(model.decideAsync(request))
                .failsWithin(Duration.ZERO)
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(IllegalArgumentException.class);
        assertThat(httpClient.requests()).isEmpty();
    }

    @Test
    void do_decide_async_should_return_failed_future_instead_of_throwing() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        JinaDecisionModel model = model(httpClient);
        DecisionRequest request = DecisionRequest.builder()
                .inputContents(
                        TextContent.from("text"),
                        ImageContent.from(Image.builder()
                                .base64Data("iVBORw0KGgo=")
                                .mimeType("image/png")
                                .build()))
                .question("spam", YesNoQuestion.from("Is this spam?"))
                .parameters(DecisionRequestParameters.builder()
                        .modelName("jina-decision-v1")
                        .build())
                .build();

        // when
        CompletableFuture<DecisionResponse> future = model.doDecideAsync(request);

        // then
        assertThat(future)
                .failsWithin(Duration.ZERO)
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(UnsupportedFeatureException.class);
        assertThat(httpClient.requests()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"''", "' '"})
    void should_reject_blank_base_url(String baseUrl) {
        assertThatThrownBy(() -> JinaDecisionModel.builder()
                        .baseUrl(baseUrl)
                        .apiKey("test-key")
                        .modelName("jina-decision-v1")
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("baseUrl");
    }

    @Test
    void should_mask_credentials_of_base_url_in_builder_to_string() {
        assertThat(JinaDecisionModel.builder()
                        .baseUrl("https://user:password@gateway.example.com/v1/")
                        .toString())
                .doesNotContain("password");
    }

    @Test
    void should_require_model_name() {
        assertThatThrownBy(() ->
                        JinaDecisionModel.builder().apiKey("test-key").build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("JinaDecisionModel.builder().modelName(...)");
    }

    @Test
    void should_require_api_key() {
        assertThatThrownBy(() -> JinaDecisionModel.builder()
                        .modelName("jina-decision-v1")
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("apiKey");
    }

    @Test
    void should_take_model_name_from_default_request_parameters() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        JinaDecisionModel model = JinaDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .defaultRequestParameters(DecisionRequestParameters.builder()
                        .modelName("jina-decision-v1")
                        .build())
                .build();

        // when
        model.decide(REQUEST);

        // then
        assertThat(model.modelName()).isEqualTo("jina-decision-v1");
        assertThat(Json.fromJson(httpClient.request().body(), Map.class).get("model"))
                .isEqualTo("jina-decision-v1");
    }

    @Test
    void builder_model_name_and_custom_parameters_should_replace_default_request_parameters() {

        // when
        JinaDecisionModel model = JinaDecisionModel.builder()
                .apiKey("test-key")
                .modelName("model-of-builder")
                .customParameters(Map.of("of", "builder"))
                .defaultRequestParameters(JinaDecisionRequestParameters.builder()
                        .modelName("model-of-defaults")
                        .customParameters(Map.of("of", "defaults"))
                        .build())
                .build();

        // then
        assertThat(model.defaultRequestParameters().modelName()).isEqualTo("model-of-builder");
        assertThat(model.defaultRequestParameters().customParameters()).isEqualTo(Map.of("of", "builder"));
    }

    @Test
    void should_reject_default_request_parameters_of_another_decision_model() {
        assertThatThrownBy(() -> JinaDecisionModel.builder()
                        .apiKey("test-key")
                        .modelName("jina-decision-v1")
                        .defaultRequestParameters(new OtherModelParameters())
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OtherModelParameters");
    }

    @Test
    void request_model_name_should_override_default() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        DecisionRequest request = REQUEST.toBuilder()
                .parameters(DecisionRequestParameters.builder()
                        .modelName("jina-decision-v2")
                        .build())
                .build();

        // when
        model(httpClient).decide(request);

        // then
        assertThat(Json.fromJson(httpClient.request().body(), Map.class).get("model"))
                .isEqualTo("jina-decision-v2");
    }

    @ParameterizedTest
    @CsvSource({"http://localhost:8080/v1", "http://localhost:8080/v1/"})
    void should_use_custom_base_url(String baseUrl) {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        JinaDecisionModel model = JinaDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .baseUrl(baseUrl)
                .apiKey("test-key")
                .modelName("jina-decision-v1")
                .build();

        // when
        model.decide(REQUEST);

        // then
        assertThat(httpClient.request().url()).isEqualTo("http://localhost:8080/v1/decisions");
    }

    @Test
    void should_send_custom_parameters_set_on_builder_and_let_them_replace_fields() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        JinaDecisionModel model = JinaDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("jina-decision-v1")
                .customParameters(Map.of("model", "custom-model", "new_feature", true))
                .build();

        // when
        model.decide(REQUEST);

        // then
        Map<?, ?> body = Json.fromJson(httpClient.request().body(), Map.class);
        assertThat(body.get("model")).isEqualTo("custom-model");
        assertThat(body.get("new_feature")).isEqualTo(true);
        assertThat(httpClient.request().body().split("\"model\"")).hasSize(2); // sent once
    }

    @Test
    void should_replace_builder_custom_parameters_per_request() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        JinaDecisionModel model = JinaDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("jina-decision-v1")
                .customParameters(Map.of("of_builder", 1))
                .build();
        DecisionRequest request = REQUEST.toBuilder()
                .parameters(JinaDecisionRequestParameters.builder()
                        .customParameters(Map.of("of_request", 2))
                        .build())
                .build();

        // when
        model.decide(request);

        // then
        Map<?, ?> body = Json.fromJson(httpClient.request().body(), Map.class);
        assertThat(body.get("of_request")).isEqualTo(2);
        assertThat(body.containsKey("of_builder")).isFalse();
    }

    @Test
    void should_reject_instructions_together_with_custom_questions_without_calling_the_api() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        DecisionRequest request = REQUEST.toBuilder()
                .instructions("The input is a ticket.")
                .parameters(JinaDecisionRequestParameters.builder()
                        .customParameters(Map.of("questions", Map.of()))
                        .build())
                .build();

        // when-then
        assertThatThrownBy(() -> model(httpClient).decide(request))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'questions'");
        assertThat(httpClient.requests()).isEmpty();
    }

    @Test
    void should_reject_parameters_of_another_decision_model_without_calling_the_api() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        JinaDecisionModel model = model(httpClient);
        DecisionRequest request =
                REQUEST.toBuilder().parameters(new OtherModelParameters()).build();

        // when-then
        assertThatThrownBy(() -> model.decide(request))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OtherModelParameters")
                .hasMessageContaining("JinaDecisionRequestParameters");
        assertThat(model.decideAsync(request))
                .failsWithin(Duration.ZERO)
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(IllegalArgumentException.class);
        assertThat(httpClient.requests()).isEmpty();
    }

    @Test
    void should_send_custom_headers_and_copy_the_map() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        Map<String, String> headers = new HashMap<>(Map.of("X-Custom", "value"));
        JinaDecisionModel model = JinaDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("jina-decision-v1")
                .customHeaders(headers)
                .build();
        headers.put("X-Later", "ignored");

        // when
        model.decide(REQUEST);

        // then
        assertThat(httpClient.request().headers().get("X-Custom")).containsExactly("value");
        assertThat(httpClient.request().headers()).doesNotContainKey("X-Later");
    }

    @Test
    void should_call_custom_headers_supplier_for_each_request() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        AtomicInteger calls = new AtomicInteger();
        JinaDecisionModel model = JinaDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("jina-decision-v1")
                .customHeaders(() -> Map.of("X-Token", "token-" + calls.incrementAndGet()))
                .build();

        // when
        model.decide(REQUEST);
        model.decideAsync(REQUEST).join();

        // then
        assertThat(httpClient.requests().get(0).headers().get("X-Token")).containsExactly("token-1");
        assertThat(httpClient.requests().get(1).headers().get("X-Token")).containsExactly("token-2");
    }

    @Test
    void should_notify_listeners_and_report_provider() {

        // given
        List<String> events = new ArrayList<>();
        JinaDecisionModel model = JinaDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(MockHttpClient.thatAlwaysResponds(ok(RESPONSE))))
                .apiKey("test-key")
                .modelName("jina-decision-v1")
                .listeners(new DecisionModelListener() {

                    @Override
                    public void onRequest(DecisionModelRequestContext context) {
                        events.add("request:" + context.modelProvider() + ":" + context.decisionRequest().modelName());
                    }

                    @Override
                    public void onResponse(DecisionModelResponseContext context) {
                        events.add("response:" + context.decisionResponse().modelName());
                    }
                })
                .build();

        // when
        model.decide(REQUEST);

        // then
        assertThat(events).containsExactly("request:JINA:jina-decision-v1", "response:jina-decision-v1");
        assertThat(model.provider()).isEqualTo(ModelProvider.JINA);
        assertThat(model.modelName()).isEqualTo("jina-decision-v1");
    }

    @Test
    void should_retry_server_errors_twice_by_default() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysFails(new HttpException(503, "{\"detail\": \"busy\"}"));
        JinaDecisionModel model = model(httpClient);

        // when-then
        assertThatThrownBy(() -> model.decide(REQUEST)).isInstanceOf(InternalServerException.class);
        assertThat(httpClient.requests()).hasSize(3);
    }

    @Test
    void should_not_retry_client_errors_and_map_them() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysFails(new HttpException(401, "{\"detail\": \"bad key\"}"));
        JinaDecisionModel model = model(httpClient);

        // when-then
        assertThatThrownBy(() -> model.decide(REQUEST)).isExactlyInstanceOf(AuthenticationException.class);
        assertThat(httpClient.requests()).hasSize(1);
    }

    @Test
    void should_decide_async() throws Exception {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));

        // when
        DecisionResponse response = model(httpClient).decideAsync(REQUEST).get();

        // then
        assertThat(response.answer("urgent", YesNoAnswer.class).probability()).isEqualTo(0.95);
        assertThat(response.tokenUsage()).isEqualTo(new TokenUsage(318, 34, 352));
        assertThat(httpClient.request().url()).isEqualTo("https://api.jina.ai/v1/decisions");
    }

    @Test
    void should_map_http_errors_async_and_notify_listeners_with_the_cause() {

        // given
        List<Throwable> errors = new ArrayList<>();
        JinaDecisionModel model = JinaDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(
                        MockHttpClient.thatAlwaysFails(new HttpException(401, "{\"detail\": \"bad key\"}"))))
                .apiKey("wrong-key")
                .modelName("jina-decision-v1")
                .listeners(new DecisionModelListener() {
                    @Override
                    public void onError(DecisionModelErrorContext context) {
                        errors.add(context.error());
                    }
                })
                .build();

        // when-then
        assertThat(model.decideAsync(REQUEST))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(AuthenticationException.class);
        assertThat(errors).singleElement().isInstanceOf(AuthenticationException.class);
    }

    @Test
    void should_reject_invalid_async_responses_through_the_future() {

        // given
        String responseWithWrongAnswerType = RESPONSE.replaceFirst("\"type\": \"choice\"", "\"type\": \"noul\"");
        JinaDecisionModel model = model(MockHttpClient.thatAlwaysResponds(ok(responseWithWrongAnswerType)));

        // when-then
        assertThat(model.decideAsync(REQUEST))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(InvalidDecisionResponseException.class)
                .withMessageContaining("team");
    }

    @Test
    void cancelling_decide_async_should_cancel_the_http_call() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatNeverResponds();
        JinaDecisionModel model = model(httpClient);

        // when
        CompletableFuture<DecisionResponse> future = model.decideAsync(REQUEST);
        future.cancel(true);

        // then
        assertThat(httpClient.pendingResponses()).singleElement().satisfies(response -> assertThat(response)
                .isCancelled());
    }

    @Test
    void should_leave_custom_parameter_values_out_of_to_string() {
        JinaDecisionRequestParameters parameters = JinaDecisionRequestParameters.builder()
                .customParameters(Map.of("input", "Patient John Doe"))
                .build();

        assertThat(parameters.toString()).contains("input").doesNotContain("John Doe");
    }

    @Test
    void should_mask_api_key_in_builder_to_string() {
        assertThat(JinaDecisionModel.builder().apiKey("secret-key").toString())
                .contains("********")
                .doesNotContain("secret-key");
    }


    @Test
    void should_list_every_decision_class_in_native_image_config() throws Exception {

        // given
        String config;
        try (InputStream in = getClass()
                .getResourceAsStream("/META-INF/native-image/dev.langchain4j/langchain4j-jina/reflect-config.json")) {
            config = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        // when
        List<String> classNames = Stream.of(
                        JinaDecisionRequest.class,
                        JinaDecisionQuestion.class,
                        JinaDecisionResponse.class,
                        JinaDecisionAnswer.class,
                        JinaDecisionUsage.class)
                .map(Class::getName)
                .toList();

        // then
        assertThat(classNames).allSatisfy(className -> assertThat(config).contains("\"" + className + "\""));
    }
    private static JinaDecisionModel model(MockHttpClient httpClient) {
        return JinaDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("jina-decision-v1")
                .build();
    }

    private static String answers(String answers) {
        return "{\"model\": \"jina-decision-v1\", \"answers\": {" + answers + "}}";
    }

    private static SuccessfulHttpResponse ok(String body) {
        return SuccessfulHttpResponse.builder().statusCode(200).body(body).build();
    }

    static class OtherModelParameters extends DefaultDecisionRequestParameters {

        OtherModelParameters() {
            super(DefaultDecisionRequestParameters.builder().modelName("other-model"));
        }
    }
}
