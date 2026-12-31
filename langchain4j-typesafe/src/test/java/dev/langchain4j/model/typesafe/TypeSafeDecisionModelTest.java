package dev.langchain4j.model.typesafe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import dev.langchain4j.internal.Json;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.exception.InvalidDecisionResponseException;
import dev.langchain4j.model.decision.listener.DecisionModelListener;
import dev.langchain4j.model.decision.listener.DecisionModelRequestContext;
import dev.langchain4j.model.decision.listener.DecisionModelResponseContext;
import dev.langchain4j.model.decision.request.ChoiceQuestion;
import dev.langchain4j.model.decision.request.DecisionInputType;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.DefaultDecisionRequestParameters;
import dev.langchain4j.model.decision.request.DecisionRequestParameters;
import dev.langchain4j.model.decision.request.YesNoQuestion;
import dev.langchain4j.model.decision.request.Question;
import dev.langchain4j.model.decision.request.ScaleQuestion;
import dev.langchain4j.model.decision.response.ChoiceAnswer;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.model.decision.response.YesNoAnswer;
import dev.langchain4j.model.decision.response.ScaleAnswer;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.model.decision.listener.DecisionModelErrorContext;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class TypeSafeDecisionModelTest {

    private static final String RESPONSE =
            """
            {
              "model": "jev-1.13.0",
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
              "usage": {"input_tokens": 318, "output_tokens": 34},
              "latency_ms": 95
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
    void should_reject_parameters_of_another_decision_model_without_calling_the_api() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = model(httpClient);
        DecisionRequest request =
                REQUEST.toBuilder().parameters(new OtherModelParameters()).build();

        // when-then
        assertThatThrownBy(() -> model.decide(request))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OtherModelParameters")
                .hasMessageContaining("TypeSafeDecisionRequestParameters");
        assertThat(model.decideAsync(request))
                .failsWithin(Duration.ZERO)
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(IllegalArgumentException.class);
        assertThat(httpClient.requests()).isEmpty();
    }

    @Test
    void should_send_custom_parameters_set_on_builder() throws Exception {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("jev-latest")
                .customParameters(Map.of(
                        "new_parameter", "value",
                        "model", "custom-model",
                        "state", "custom state",
                        "questions", List.of("custom question")))
                .build();

        // when
        model.decide(REQUEST);

        // then
        String body = httpClient.requests().get(0).body();
        assertThat(Json.fromJson(body, Map.class))
                .containsEntry("new_parameter", "value")
                .containsEntry("model", "custom-model")
                .containsEntry("state", "custom state")
                .containsEntry("questions", List.of("custom question"));
        assertThat(body).containsOnlyOnce("\"model\"");
        assertThat(body).containsOnlyOnce("\"state\"");
        assertThat(body).containsOnlyOnce("\"questions\"");
    }

    @ParameterizedTest
    @CsvSource({"state", "assets"})
    void should_reject_images_together_with_custom_state_or_assets_without_calling_the_api(String parameter) {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(DAMAGED_RESPONSE));
        TypeSafeDecisionModel model = model(httpClient);
        DecisionRequest request = DecisionRequest.builder()
                .inputFields(Map.of("photo", ImageContent.from("iVBORw0KGgo=", "image/png")))
                .question("damaged", YesNoQuestion.from("Is the item in `photo` damaged?"))
                .parameters(TypeSafeDecisionRequestParameters.builder()
                        .customParameters(Map.of(parameter, Map.of()))
                        .build())
                .build();

        // when-then
        assertThatThrownBy(() -> model.decide(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Images in the input of the DecisionRequest cannot be combined with the custom parameter "
                        + "'state' or 'assets': the images are sent as assets that the state refers to. Either send "
                        + "the images only in the input, or send both 'state' and 'assets' as custom parameters");
        assertThat(model.decideAsync(request))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(IllegalArgumentException.class);
        assertThat(httpClient.requests()).isEmpty();
    }

    @Test
    void should_send_images_header_with_custom_assets() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(DAMAGED_RESPONSE));
        Map<String, Object> assets =
                Map.of("{{photo}}", Map.of("type", "image", "format", "png", "data_base64", "iVBORw0KGgo="));
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("jev-latest")
                .customParameters(Map.of("state", Map.of("photo", "{{photo}}"), "assets", assets))
                .build();

        // when
        model.decide(DecisionRequest.builder()
                .input("replaced by the custom state")
                .question("damaged", YesNoQuestion.from("Is the item in `photo` damaged?"))
                .build());

        // then
        HttpRequest request = httpClient.request();
        assertThat(request.headers().get("TypeSafe-Danger-Zone-Images")).containsExactly("true");
        assertThat(Json.fromJson(request.body(), Map.class))
                .containsEntry("state", Map.of("photo", "{{photo}}"))
                .containsEntry("assets", assets);
        assertThat(request.body()).containsOnlyOnce("\"assets\"");
    }

    @Test
    void should_replace_builder_custom_parameters_per_request() throws Exception {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("jev-latest")
                .customParameters(Map.of("a", "1", "b", "2"))
                .build();

        // when
        model.decide(REQUEST.toBuilder()
                .parameters(TypeSafeDecisionRequestParameters.builder()
                        .customParameters(Map.of("b", "3"))
                        .build())
                .build());
        model.decide(REQUEST.toBuilder()
                .parameters(TypeSafeDecisionRequestParameters.builder().customParameters(Map.of()).build())
                .build());
        model.decide(REQUEST.toBuilder()
                .parameters(DecisionRequestParameters.builder().modelName("other-model").build())
                .build());

        // then
        assertThat(Json.fromJson(httpClient.requests().get(0).body(), Map.class))
                .containsEntry("b", "3")
                .doesNotContainKey("a");
        assertThat(Json.fromJson(httpClient.requests().get(1).body(), Map.class))
                .containsEntry("a", "1")
                .containsEntry("b", "2");
        assertThat(Json.fromJson(httpClient.requests().get(2).body(), Map.class))
                .containsEntry("a", "1")
                .containsEntry("b", "2")
                .containsEntry("model", "other-model");
    }

    @Test
    void should_send_request_in_system_one_format() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = model(httpClient);

        // when
        model.decide(REQUEST);

        // then
        HttpRequest request = httpClient.request();
        assertThat(request.url()).isEqualTo("https://api.typesafe.ai/v1/systemone");
        assertThat(request.headers().get("Authorization")).containsExactly("Bearer test-key");

        assertThat(Json.fromJson(request.body(), Map.class))
                .isEqualTo(Map.of(
                        "model", "jev-latest",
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
                                                        "criteria",
                                                                Map.of("true", "Money is not reaching the customer", "false", "")),
                                        "frustration",
                                                Map.of(
                                                        "type", "score",
                                                        "instructions", "How frustrated is the customer?",
                                                        "criteria", List.of("Calm", "Frustrated", "Angry")))));
    }

    @Test
    void should_omit_yes_no_criteria_when_not_set() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(
                """
                {"model": "jev-1.13.0", "answers": {"spam": {"type": "noul", "noul": 0.1}}}
                """));
        TypeSafeDecisionModel model = model(httpClient);

        // when
        model.decide(DecisionRequest.builder()
                .input("Hi, are we still meeting tomorrow?")
                .question("spam", YesNoQuestion.builder().text("Is this spam?").build())
                .build());

        // then
        Map<?, ?> body = Json.fromJson(httpClient.request().body(), Map.class);
        assertThat((Map<?, ?>) ((Map<?, ?>) body.get("questions")).get("spam"))
                .isEqualTo(Map.of("type", "noul", "instructions", "Is this spam?"));
    }

    @Test
    void should_send_names_as_descriptions_of_options_without_descriptions() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(
                """
                {"model": "jev-1.13.0", "answers": {"sentiment": {"type": "choice", "choice": "positive"}}}
                """));
        TypeSafeDecisionModel model = model(httpClient);

        // when
        model.decide(DecisionRequest.builder()
                .input("I love it!")
                .question("sentiment", ChoiceQuestion.from("What is the sentiment?", List.of("positive", "negative")))
                .build());

        // then
        assertThat(httpClient.request().body())
                .contains("\"criteria\":{\"positive\":\"positive\",\"negative\":\"negative\"}");
    }

    @Test
    void should_send_text_contents_as_text_state() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(
                """
                {"model": "jev-1.13.0", "answers": {"spam": {"type": "noul", "noul": 0.1}}}
                """));
        TypeSafeDecisionModel model = model(httpClient);

        // when
        model.decide(DecisionRequest.builder()
                .inputContents(List.of(TextContent.from("Hi,"), TextContent.from("are we still meeting tomorrow?")))
                .question("spam", YesNoQuestion.from("Is this spam?"))
                .build());

        // then
        Map<?, ?> body = Json.fromJson(httpClient.request().body(), Map.class);
        assertThat(body.get("state")).isEqualTo("Hi,\n\nare we still meeting tomorrow?");
    }

    @Test
    void should_reject_custom_input_without_calling_the_api() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        DecisionRequest request = DecisionRequest.builder()
                .input(() -> DecisionInputType.TEXT)
                .question("urgent", YesNoQuestion.from("Does this need attention today?"))
                .build();

        // when-then
        assertThatThrownBy(() -> model(httpClient).decide(request))
                .isInstanceOf(UnsupportedFeatureException.class)
                .hasMessageStartingWith("TypeSafe does not support ");
        assertThat(model(httpClient).decideAsync(request))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(UnsupportedFeatureException.class);
        assertThat(httpClient.requests()).isEmpty();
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

    @Test
    void should_reject_images_in_conversation_without_calling_the_api() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        DecisionRequest request = DecisionRequest.builder()
                .inputMessages(UserMessage.from(ImageContent.from("iVBORw0KGgo=", "image/png")))
                .question("damaged", YesNoQuestion.from("Is the item damaged?"))
                .build();

        // when-then
        assertThatThrownBy(() -> model(httpClient).decide(request))
                .isInstanceOf(UnsupportedFeatureException.class)
                .hasMessage("TypeSafe supports only text in a conversation, but it contains IMAGE");
        assertThat(httpClient.requests()).isEmpty();
    }

    private static final String DAMAGED_RESPONSE = """
            {"model": "jev-1.14.0", "answers": {"damaged": {"type": "noul", "noul": 0.9}}}
            """;

    @Test
    void should_send_images_as_assets() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(DAMAGED_RESPONSE));
        TypeSafeDecisionModel model = model(httpClient);

        // when
        model.decide(DecisionRequest.builder()
                .inputContents(List.of(
                        TextContent.from("Is it damaged?"),
                        ImageContent.from("iVBORw0KGgo=", "image/png"),
                        ImageContent.from("/9j/4AAQ", "image/jpeg")))
                .question("damaged", YesNoQuestion.from("Is the item damaged?"))
                .build());

        // then
        HttpRequest request = httpClient.request();
        assertThat(request.headers().get("TypeSafe-Danger-Zone-Images")).containsExactly("true");
        Map<?, ?> body = Json.fromJson(request.body(), Map.class);
        List<String> references = imageReferences(body);
        assertThat(references).hasSize(2).allMatch(reference -> reference.matches(IMAGE_REFERENCE));
        assertThat(body.get("state"))
                .isEqualTo("Is it damaged?\n\n" + references.get(0) + "\n\n" + references.get(1));
        assertThat(body.get("assets"))
                .isEqualTo(Map.of(
                        references.get(0), Map.of("type", "image", "format", "png", "data_base64", "iVBORw0KGgo="),
                        references.get(1), Map.of("type", "image", "format", "jpeg", "data_base64", "/9j/4AAQ")));
    }

    @Test
    void should_send_images_in_map_input_as_assets() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(DAMAGED_RESPONSE));
        TypeSafeDecisionModel model = model(httpClient);
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("comment", "Arrived like this");
        input.put("photo", ImageContent.from("iVBORw0KGgo=", "image/png"));
        input.put("photos", List.of(ImageContent.from("/9j/4AAQ", "image/jpg")));

        // when
        model.decide(DecisionRequest.builder()
                .inputFields(input)
                .question("damaged", YesNoQuestion.from("Is the item in `photo` damaged?"))
                .build());

        // then
        Map<?, ?> body = Json.fromJson(httpClient.request().body(), Map.class);
        List<String> references = imageReferences(body);
        assertThat(body.get("state"))
                .isEqualTo(Map.of(
                        "comment", "Arrived like this",
                        "photo", references.get(0),
                        "photos", references.get(1)));
        assertThat(body.get("assets"))
                .isEqualTo(Map.of(
                        references.get(0), Map.of("type", "image", "format", "png", "data_base64", "iVBORw0KGgo="),
                        references.get(1), Map.of("type", "image", "format", "jpg", "data_base64", "/9j/4AAQ")));
    }

    @Test
    void should_use_new_image_references_for_each_request_so_that_text_cannot_match_them() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(DAMAGED_RESPONSE));
        TypeSafeDecisionModel model = model(httpClient);
        DecisionRequest request = DecisionRequest.builder()
                .inputContents(List.of(
                        TextContent.from("Quoted from an earlier request: {{langchain4j-image-1}}"),
                        ImageContent.from("iVBORw0KGgo=", "image/png")))
                .question("damaged", YesNoQuestion.from("Is the item damaged?"))
                .build();

        // when
        model.decide(request);
        model.decide(request);

        // then
        Map<?, ?> first = Json.fromJson(httpClient.requests().get(0).body(), Map.class);
        Map<?, ?> second = Json.fromJson(httpClient.requests().get(1).body(), Map.class);
        String reference = imageReferences(first).get(0);
        assertThat(reference).isNotEqualTo(imageReferences(second).get(0));
        assertThat(first.get("state"))
                .isEqualTo("Quoted from an earlier request: {{langchain4j-image-1}}\n\n" + reference);
    }

    @Test
    void should_not_send_assets_or_images_header_without_images() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = model(httpClient);

        // when
        model.decide(REQUEST);

        // then
        assertThat(httpClient.request().headers()).doesNotContainKey("TypeSafe-Danger-Zone-Images");
        assertThat(httpClient.request().body()).doesNotContain("assets");
    }

    @Test
    void should_reject_unsupported_images_without_calling_the_api() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = model(httpClient);

        // when-then
        assertThatThrownBy(() -> model.decide(DecisionRequest.builder()
                        .inputContents(List.of(ImageContent.from("R0lGODlh", "image/gif")))
                        .question("damaged", YesNoQuestion.from("Is the item damaged?"))
                        .build()))
                .isInstanceOf(UnsupportedFeatureException.class)
                .hasMessage("TypeSafe supports only PNG and JPEG images, but the input contains image/gif");
        assertThatThrownBy(() -> model.decide(DecisionRequest.builder()
                        .inputFields(Map.of("photo", ImageContent.from("https://example.com/photo.png")))
                        .question("damaged", YesNoQuestion.from("Is the item damaged?"))
                        .build()))
                .isInstanceOf(UnsupportedFeatureException.class)
                .hasMessage("TypeSafe supports only images given as base64 data, not as URLs");
        assertThat(httpClient.requests()).isEmpty();
    }

    @Test
    void should_send_images_async() throws Exception {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(DAMAGED_RESPONSE));
        TypeSafeDecisionModel model = model(httpClient);

        // when
        DecisionResponse response = model.decideAsync(DecisionRequest.builder()
                        .inputFields(Map.of("photo", ImageContent.from("iVBORw0KGgo=", "image/png")))
                        .question("damaged", YesNoQuestion.from("Is the item in `photo` damaged?"))
                        .build())
                .get();

        // then
        assertThat(response.yesNo("damaged").probability()).isEqualTo(0.9);
        HttpRequest request = httpClient.request();
        assertThat(request.headers().get("TypeSafe-Danger-Zone-Images")).containsExactly("true");
        assertThat(imageReferences(Json.fromJson(request.body(), Map.class))).hasSize(1);
    }

    private static final String IMAGE_REFERENCE = "\\{\\{langchain4j-image-[0-9a-f-]{36}-\\d+}}";

    @SuppressWarnings("unchecked")
    private static List<String> imageReferences(Map<?, ?> body) {
        return new ArrayList<>(((Map<String, ?>) body.get("assets")).keySet());
    }

    @Test
    void should_add_request_instructions_in_front_of_each_question_and_keep_the_input() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(answers(
                "\"refund\": {\"type\": \"noul\", \"noul\": 0.9}",
                "\"team\": {\"type\": \"choice\", \"choice\": \"billing\"}",
                "\"severity\": {\"type\": \"score\", \"score\": 0.2}")));
        DecisionRequest request = DecisionRequest.builder()
                .instructions("Any message that asks for money back is a refund request, also a partial refund.")
                .input("I want 20 euros back.")
                .question(
                        "refund",
                        YesNoQuestion.builder()
                                .text("Is this a refund request?")
                                .yesWhen("They ask for money back")
                                .build())
                .question(
                        "team",
                        ChoiceQuestion.builder()
                                .text("Which team should handle this?")
                                .option("billing", "Payments and refunds")
                                .option("support", "Problems using the product")
                                .build())
                .question(
                        "severity",
                        ScaleQuestion.builder()
                                .text("How severe is it?")
                                .level("Minor")
                                .level("Major")
                                .build())
                .build();

        // when
        model(httpClient).decide(request);

        // then
        Map<?, ?> body = Json.fromJson(httpClient.request().body(), Map.class);
        assertThat(body.get("state")).isEqualTo("I want 20 euros back.");
        Map<?, ?> questions = (Map<?, ?>) body.get("questions");
        assertThat(((Map<?, ?>) questions.get("refund")).get("instructions"))
                .isEqualTo("Any message that asks for money back is a refund request, also a partial refund.\n\nIs this a refund request?");
        assertThat(((Map<?, ?>) questions.get("team")).get("instructions"))
                .isEqualTo("Any message that asks for money back is a refund request, also a partial refund.\n\nWhich team should handle this?");
        assertThat(((Map<?, ?>) questions.get("severity")).get("instructions"))
                .isEqualTo("Any message that asks for money back is a refund request, also a partial refund.\n\nHow severe is it?");
    }


    @Test
    void should_reject_instructions_together_with_custom_questions_without_calling_the_api() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        DecisionRequest request = REQUEST.toBuilder()
                .instructions("Any message that asks for money back is a refund request.")
                .parameters(TypeSafeDecisionRequestParameters.builder()
                        .customParameters(Map.of("questions", Map.of()))
                        .build())
                .build();

        // when-then
        assertThatThrownBy(() -> model(httpClient).decide(request))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("custom parameter 'questions'");
        assertThat(model(httpClient).decideAsync(request))
                .failsWithin(Duration.ZERO)
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(IllegalArgumentException.class);
        assertThat(httpClient.requests()).isEmpty();
    }
    @Test
    void should_send_levels_with_descriptions_as_objects() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(
                """
                {"model": "jev-1.13.0", "answers": {"severity": {"type": "score", "score": 1.0}}}
                """));
        TypeSafeDecisionModel model = model(httpClient);

        // when
        model.decide(DecisionRequest.builder()
                .input("The whole product is down.")
                .question(
                        "severity",
                        ScaleQuestion.builder()
                                .text("How severe is the incident?")
                                .level("Minor")
                                .level("Critical", "No customer can use the product")
                                .build())
                .build());

        // then
        Map<?, ?> body = Json.fromJson(httpClient.request().body(), Map.class);
        assertThat(((Map<?, ?>) ((Map<?, ?>) body.get("questions")).get("severity")).get("criteria"))
                .isEqualTo(List.of(
                        "Minor", Map.of("label", "Critical", "description", "No customer can use the product")));
    }

    @Test
    void should_send_text_contents_of_map_input_as_text() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(
                """
                {"model": "jev-1.13.0", "answers": {"spam": {"type": "noul", "noul": 0.1}}}
                """));
        TypeSafeDecisionModel model = model(httpClient);

        // when
        model.decide(DecisionRequest.builder()
                .inputFields(Map.of("message", TextContent.from("Hi, are we still meeting tomorrow?")))
                .question("spam", YesNoQuestion.from("Is this spam?"))
                .build());

        // then
        Map<?, ?> body = Json.fromJson(httpClient.request().body(), Map.class);
        assertThat(body.get("state")).isEqualTo(Map.of("message", "Hi, are we still meeting tomorrow?"));
    }

    @Test
    void should_keep_null_values_in_state() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = model(httpClient);
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("ticket", "Help! My payouts have been failing for 3 days.");
        state.put("assignee", null);

        // when
        model.decide(DecisionRequest.builder()
                .inputFields(state)
                .questions(REQUEST.questions())
                .build());

        // then
        assertThat(httpClient.request().body())
                .contains("\"state\":{\"ticket\":\"Help! My payouts have been failing for 3 days.\",\"assignee\":null}");
    }

    @Test
    void should_map_response() {

        // given
        TypeSafeDecisionModel model = model(MockHttpClient.thatAlwaysResponds(ok(RESPONSE)));

        // when
        DecisionResponse response = model.decide(REQUEST);

        // then
        assertThat(response.answers().keySet()).containsExactly("team", "urgent", "frustration");
        assertThat(response.answers().get("team"))
                .isEqualTo(ChoiceAnswer.builder()
                        .value("billing")
                        .probability("billing", 0.88)
                        .probability("support", 0.12)
                        .confidence(0.81)
                        .options(List.of("billing", "support"))
                        .build());
        assertThat(response.answers().get("urgent"))
                .isEqualTo(YesNoAnswer.builder().probability(0.95).build());
        assertThat(response.answers().get("frustration"))
                .isEqualTo(ScaleAnswer.builder()
                        .mean(1.44)
                        .probabilities(List.of(0.06, 0.44, 0.5))
                        .confidence(0.78)
                        .build());
        assertThat(response.modelName()).isEqualTo("jev-1.13.0");
        assertThat(response.tokenUsage()).isEqualTo(new TokenUsage(318, 34));
    }

    @Test
    void should_expose_request_id_and_raw_http_response_in_metadata() {

        // given
        SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                .statusCode(200)
                .headers(Map.of("X-TypeSafe-Request-Id", List.of("req_123")))
                .body(RESPONSE)
                .build();
        TypeSafeDecisionModel model = model(MockHttpClient.thatAlwaysResponds(httpResponse));

        // when
        DecisionResponse response = model.decide(REQUEST);

        // then
        assertThat(response.metadata()).isInstanceOf(TypeSafeDecisionResponseMetadata.class);
        TypeSafeDecisionResponseMetadata metadata = (TypeSafeDecisionResponseMetadata) response.metadata();
        assertThat(metadata.requestId()).isEqualTo("req_123");
        assertThat(metadata.rawHttpResponse()).isSameAs(httpResponse);
        assertThat(metadata.modelName()).isEqualTo("jev-1.13.0");
        assertThat(metadata.tokenUsage()).isEqualTo(new TokenUsage(318, 34));
    }

    @Test
    void should_expose_request_id_in_metadata_async() throws Exception {

        // given
        SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                .statusCode(200)
                .headers(Map.of("x-typesafe-request-id", List.of("req_456")))
                .body(RESPONSE)
                .build();
        TypeSafeDecisionModel model = model(MockHttpClient.thatAlwaysResponds(httpResponse));

        // when
        DecisionResponse response = model.decideAsync(REQUEST).get();

        // then
        TypeSafeDecisionResponseMetadata metadata = (TypeSafeDecisionResponseMetadata) response.metadata();
        assertThat(metadata.requestId()).isEqualTo("req_456");
        assertThat(metadata.rawHttpResponse()).isSameAs(httpResponse);
    }

    @Test
    void should_return_null_request_id_when_server_does_not_send_it() {

        // given
        TypeSafeDecisionModel model = model(MockHttpClient.thatAlwaysResponds(ok(RESPONSE)));

        // when
        DecisionResponse response = model.decide(REQUEST);

        // then
        TypeSafeDecisionResponseMetadata metadata = (TypeSafeDecisionResponseMetadata) response.metadata();
        assertThat(metadata.requestId()).isNull();
        assertThat(metadata.rawHttpResponse()).isNotNull();
    }

    @Test
    void should_not_retry_when_body_is_json_null() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok("null"));
        TypeSafeDecisionModel model = model(httpClient);

        // when-then
        assertThatThrownBy(() -> model.decide(REQUEST));
        assertThat(httpClient.requests()).hasSize(1);
    }

    @Test
    void should_accept_answers_without_probabilities_and_confidence() {

        // given
        TypeSafeDecisionModel model = model(MockHttpClient.thatAlwaysResponds(ok(
                """
                {
                  "model": "local",
                  "answers": {
                    "team": {"type": "choice", "choice": "support"},
                    "urgent": {"type": "noul", "noul": 1.0000000002},
                    "frustration": {"type": "score", "score": 0.2}
                  }
                }
                """)));

        // when
        DecisionResponse response = model.decide(REQUEST);

        // then
        ChoiceAnswer team = response.choice("team");
        assertThat(team.probabilities()).isEmpty();
        assertThat(team.confidence()).isNull();
        assertThat(response.yesNo("urgent").probability()).isEqualTo(1.0);
        assertThat(response.scale("frustration").probabilities())
                .isEmpty();
        assertThat(response.tokenUsage()).isNull();
    }

    @Test
    void should_use_custom_base_url_and_model_name() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .baseUrl("http://localhost:8000")
                .apiKey("test-key")
                .modelName("kev-latest")
                .build();

        // when
        model.decide(REQUEST);

        // then
        assertThat(httpClient.request().url()).isEqualTo("http://localhost:8000/v1/systemone");
        assertThat(Json.fromJson(httpClient.request().body(), Map.class)).containsEntry("model", "kev-latest");
    }

    @ParameterizedTest
    @CsvSource({
        "http://localhost:8100/gateway, v1/decision",
        "http://localhost:8100/gateway/, v1/decision",
        "http://localhost:8100/gateway, /v1/decision",
        "http://localhost:8100/gateway/, /v1/decision"
    })
    void should_use_custom_api_path(String baseUrl, String apiPath) {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .baseUrl(baseUrl)
                .apiPath(apiPath)
                .modelName("jev-latest")
                .build();

        // when
        model.decide(REQUEST);

        // then
        assertThat(httpClient.request().url()).isEqualTo("http://localhost:8100/gateway/v1/decision");
    }

    @Test
    void should_use_custom_api_path_with_default_base_url() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiPath("v2/systemone")
                .apiKey("test-key")
                .modelName("jev-latest")
                .build();

        // when
        model.decide(REQUEST);

        // then
        assertThat(httpClient.request().url()).isEqualTo("https://api.typesafe.ai/v2/systemone");
    }

    @Test
    void should_reject_blank_api_path() {

        assertThatThrownBy(() -> TypeSafeDecisionModel.builder()
                        .apiKey("test-key")
                        .apiPath(" ")
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("apiPath");
    }

    @Test
    void request_model_name_should_override_default() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = model(httpClient);

        // when
        model.decide(REQUEST.toBuilder()
                .parameters(DecisionRequestParameters.builder()
                        .modelName("jev-1.13.0")
                        .build())
                .build());

        // then
        assertThat(Json.fromJson(httpClient.request().body(), Map.class)).containsEntry("model", "jev-1.13.0");
    }

    @Test
    void should_decide_async() throws Exception {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = model(httpClient);

        // when
        DecisionResponse response = model.decideAsync(REQUEST).get();

        // then
        assertThat(response.answers()).containsOnlyKeys("team", "urgent", "frustration");
        assertThat(response.modelName()).isEqualTo("jev-1.13.0");
        assertThat(httpClient.request().url()).isEqualTo("https://api.typesafe.ai/v1/systemone");
    }

    @Test
    void should_reject_unsupported_question_type_before_sending_request() {

        // given
        record RankQuestion(String text) implements Question {}

        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = model(httpClient);
        DecisionRequest request = DecisionRequest.builder()
                .input("Refactor the parser")
                .question("next_step", new RankQuestion("Which step is best?"))
                .build();

        // when-then
        assertThatThrownBy(() -> model.decide(request))
                .isInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("RankQuestion");
        assertThat(model.decideAsync(request))
                .failsWithin(Duration.ZERO)
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(UnsupportedFeatureException.class);
        assertThat(httpClient.requests()).isEmpty();
    }

    @Test
    void should_map_http_errors() {

        // given
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(new FailingHttpClient(401)))
                .apiKey("wrong-key")
                .modelName("jev-latest")
                .maxRetries(0)
                .build();

        // when-then
        assertThatThrownBy(() -> model.decide(REQUEST)).isInstanceOf(AuthenticationException.class);
    }

    @Test
    void should_require_model_name() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .build();

        // when-then
        assertThatThrownBy(() -> model.decide(REQUEST))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("modelName");
        assertThat(httpClient.requests()).isEmpty();
    }

    @Test
    void should_use_model_name_from_request_when_not_set_on_model() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .build();

        // when
        model.decide(REQUEST.toBuilder()
                .parameters(DecisionRequestParameters.builder()
                        .modelName("jev-1.13.0")
                        .build())
                .build());

        // then
        assertThat(Json.fromJson(httpClient.request().body(), Map.class)).containsEntry("model", "jev-1.13.0");
    }

    @Test
    void should_require_api_key_for_default_base_url() {

        assertThatThrownBy(() -> TypeSafeDecisionModel.builder().build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("apiKey");
    }

    @Test
    void should_require_api_key_when_default_base_url_is_set_explicitly() {

        assertThatThrownBy(() -> TypeSafeDecisionModel.builder()
                        .baseUrl("https://api.typesafe.ai/")
                        .apiKey(" ")
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("apiKey");
    }

    @Test
    void should_not_send_blank_api_key_to_other_servers() {

        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .baseUrl("http://localhost:8000")
                .apiKey(" ")
                .modelName("local")
                .build();

        model.decide(REQUEST);

        assertThat(httpClient.request().headers()).doesNotContainKey("Authorization");
    }

    @Test
    void cancelling_decide_async_should_cancel_the_http_call() {

        // given
        CompletableFuture<SuccessfulHttpResponse> httpCall = new CompletableFuture<>();
        HttpClient httpClient = new HttpClient() {

            @Override
            public SuccessfulHttpResponse execute(HttpRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public CompletableFuture<SuccessfulHttpResponse> executeAsync(HttpRequest request) {
                return httpCall;
            }

            @Override
            public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
                throw new UnsupportedOperationException();
            }
        };
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("jev-latest")
                .build();

        // when
        model.decideAsync(REQUEST).cancel(true);

        // then
        assertThat(httpCall).isCancelled();
    }

    @Test
    void should_not_require_api_key_for_other_servers() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .baseUrl("http://localhost:8000")
                .modelName("local")
                .build();

        // when
        model.decide(REQUEST);

        // then
        assertThat(httpClient.request().headers()).doesNotContainKey("Authorization");
    }

    @Test
    void should_send_custom_headers() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("jev-latest")
                .customHeaders(Map.of("X-Tenant", "acme"))
                .build();

        // when
        model.decide(REQUEST);

        // then
        assertThat(httpClient.request().headers().get("X-Tenant")).containsExactly("acme");
    }

    @Test
    void should_notify_listeners_and_report_provider() {

        // given
        List<String> events = new ArrayList<>();
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(MockHttpClient.thatAlwaysResponds(ok(RESPONSE))))
                .apiKey("test-key")
                .modelName("jev-latest")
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
        assertThat(events).containsExactly("request:TYPESAFE:jev-latest", "response:jev-1.13.0");
        assertThat(model.provider()).isEqualTo(ModelProvider.TYPESAFE);
        assertThat(model.modelName()).isEqualTo("jev-latest");
    }

    @Test
    void should_retry_server_errors_twice_by_default() {

        // given
        FailingHttpClient httpClient = new FailingHttpClient(503);
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("jev-latest")
                .build();

        // when-then
        assertThatThrownBy(() -> model.decide(REQUEST)).isInstanceOf(InternalServerException.class);
        assertThat(httpClient.attempts).hasValue(3);
    }

    @Test
    void should_not_retry_client_errors() {

        // given
        FailingHttpClient httpClient = new FailingHttpClient(401);
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("wrong-key")
                .modelName("jev-latest")
                .build();

        // when-then
        assertThatThrownBy(() -> model.decide(REQUEST)).isInstanceOf(AuthenticationException.class);
        assertThat(httpClient.attempts).hasValue(1);
    }

    @Test
    void should_not_retry_responses_that_do_not_match_the_request() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(answers()));
        TypeSafeDecisionModel model = model(httpClient);

        // when-then
        assertThatThrownBy(() -> model.decide(REQUEST)).isInstanceOf(InvalidDecisionResponseException.class);
        assertThat(httpClient.requests()).hasSize(1);
    }

    @Test
    void should_reject_a_blank_choice_as_an_invalid_response() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(answers(
                "\"team\": {\"type\": \"choice\", \"choice\": \" \"}",
                "\"urgent\": {\"type\": \"noul\", \"noul\": 0.9}",
                "\"frustration\": {\"type\": \"score\", \"score\": 1.0}")));

        // when-then
        assertThatThrownBy(() -> model(httpClient).decide(REQUEST))
                .isExactlyInstanceOf(InvalidDecisionResponseException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void should_map_http_errors_async_and_notify_listeners_with_the_cause() {

        // given
        List<Throwable> errors = new ArrayList<>();
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(new FailingHttpClient(401)))
                .apiKey("wrong-key")
                .modelName("jev-latest")
                .maxRetries(0)
                .listeners(new DecisionModelListener() {
                    @Override
                    public void onError(DecisionModelErrorContext context) {
                        errors.add(context.error());
                    }
                })
                .build();

        // when
        CompletableFuture<DecisionResponse> future = model.decideAsync(REQUEST);

        // then
        assertThat(future)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(AuthenticationException.class);
        assertThat(errors).singleElement().isInstanceOf(AuthenticationException.class);
    }

    @Test
    void should_reject_async_responses_that_do_not_match_the_request_and_notify_listeners_with_the_cause() {

        // given
        List<Throwable> errors = new ArrayList<>();
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(MockHttpClient.thatAlwaysResponds(ok(answers()))))
                .apiKey("test-key")
                .modelName("jev-latest")
                .listeners(new DecisionModelListener() {
                    @Override
                    public void onError(DecisionModelErrorContext context) {
                        errors.add(context.error());
                    }
                })
                .build();

        // when
        CompletableFuture<DecisionResponse> future = model.decideAsync(REQUEST);

        // then
        assertThat(future)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(InvalidDecisionResponseException.class);
        assertThat(errors).singleElement().isInstanceOf(InvalidDecisionResponseException.class);
    }

    @Test
    void should_fill_missing_level_probabilities_with_zero() {

        // given
        TypeSafeDecisionModel model = model(MockHttpClient.thatAlwaysResponds(ok(answers(
                "\"urgent\": {\"type\": \"noul\", \"noul\": 0.9}",
                "\"team\": {\"type\": \"choice\", \"choice\": \"billing\"}",
                "\"frustration\": {\"type\": \"score\", \"score\": 0.6,"
                        + " \"probabilities\": {\"0\": 0.7, \"2\": 0.3}}"))));

        // when
        DecisionResponse response = model.decide(REQUEST);

        // then
        assertThat(response.scale("frustration").probabilities()).containsExactly(0.7, 0.0, 0.3);
    }

    @Test
    void should_accept_answers_without_type_and_clamp_rounding_errors_below_zero() {

        // given
        TypeSafeDecisionModel model = model(MockHttpClient.thatAlwaysResponds(ok(answers(
                "\"urgent\": {\"noul\": -0.0000000001}",
                "\"team\": {\"choice\": \"billing\"}",
                "\"frustration\": {\"score\": -0.0000000001}"))));

        // when
        DecisionResponse response = model.decide(REQUEST);

        // then
        assertThat(response.yesNo("urgent").probability()).isEqualTo(0.0);
        assertThat(response.choice("team").value()).isEqualTo("billing");
        assertThat(response.scale("frustration").mean()).isEqualTo(0.0);
    }

    @Test
    void should_call_custom_headers_supplier_for_each_request() {

        // given
        AtomicInteger calls = new AtomicInteger();
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("jev-latest")
                .customHeaders(() -> Map.of("X-Token", "token-" + calls.incrementAndGet()))
                .build();

        // when
        model.decide(REQUEST);
        model.decide(REQUEST);

        // then
        assertThat(httpClient.requests())
                .extracting(request -> request.headers().get("X-Token"))
                .containsExactly(List.of("token-1"), List.of("token-2"));
    }

    @ParameterizedTest
    @MethodSource("invalidResponses")
    void should_reject_responses_that_do_not_match_the_request(String body, String expectedMessage) {

        TypeSafeDecisionModel model = model(MockHttpClient.thatAlwaysResponds(ok(body)));

        assertThatThrownBy(() -> model.decide(REQUEST))
                .isInstanceOf(InvalidDecisionResponseException.class)
                .hasMessageContaining(expectedMessage);
    }

    static List<Arguments> invalidResponses() {
        String urgent = "\"urgent\": {\"type\": \"noul\", \"noul\": 0.9}";
        String frustration = "\"frustration\": {\"type\": \"score\", \"score\": 1.0}";
        String team = "\"team\": {\"type\": \"choice\", \"choice\": \"billing\"}";
        return List.of(
                Arguments.of("{\"model\": \"jev\"}", "no answer to question"),
                Arguments.of(answers(urgent, frustration), "no answer to question 'team'"),
                Arguments.of(
                        answers(urgent, frustration, "\"team\": {\"type\": \"choice\", \"choice\": \"sales\"}"),
                        "'sales', which is not one of the options"),
                Arguments.of(
                        answers(urgent, frustration, "\"team\": {\"type\": \"noul\", \"noul\": 0.5}"),
                        "has type 'noul' instead of 'choice'"),
                Arguments.of(
                        answers(frustration, team, "\"urgent\": {\"type\": \"noul\"}"), "'urgent' has no 'noul'"),
                Arguments.of(
                        answers(frustration, team, "\"urgent\": {\"type\": \"noul\", \"noul\": 1.3}"),
                        "invalid noul: 1.3"),
                Arguments.of(
                        answers(
                                urgent,
                                frustration,
                                "\"team\": {\"type\": \"choice\", \"choice\": \"billing\","
                                        + " \"probabilities\": {\"billing\": 0.9, \"sales\": 0.1}}"),
                        "probability for 'sales'"),
                Arguments.of(
                        answers(
                                urgent,
                                team,
                                "\"frustration\": {\"type\": \"score\", \"score\": 1.0,"
                                        + " \"probabilities\": {\"Calm\": 1.0}}"),
                        "level 'Calm', but the levels are 0 to 2"),
                Arguments.of(
                        answers(urgent, team, "\"frustration\": {\"type\": \"score\", \"score\": 7.0}"),
                        "invalid score: 7.0, but the levels are 0 to 2"),
                Arguments.of(
                        answers(urgent, team, "\"frustration\": {\"type\": \"score\", \"score\": -1.0}"),
                        "invalid score: -1.0, but the levels are 0 to 2"),
                Arguments.of(
                        answers(
                                urgent,
                                team,
                                "\"frustration\": {\"type\": \"score\", \"score\": 1.0,"
                                        + " \"probabilities\": {\"01\": 1.0}}"),
                        "level '01', but the levels are 0 to 2"),
                Arguments.of(
                        answers(
                                urgent,
                                frustration,
                                "\"team\": {\"type\": \"choice\", \"choice\": \"billing\","
                                        + " \"probabilities\": {\"billing\": 1.5}}"),
                        "invalid probability of 'billing': 1.5"),
                Arguments.of(
                        answers(
                                urgent,
                                frustration,
                                "\"team\": {\"type\": \"choice\", \"choice\": \"billing\", \"confidence\": 1.5}"),
                        "invalid confidence: 1.5"));
    }

    private static String answers(String... answers) {
        return "{\"model\": \"jev-1.13.0\", \"answers\": {" + String.join(", ", answers) + "}}";
    }

    @Test
    void do_decide_async_should_return_failed_future_instead_of_throwing() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(RESPONSE));
        TypeSafeDecisionModel model = model(httpClient);
        // doDecideAsync is called directly, so the model name of the builder is not applied
        DecisionRequest withoutModelName = DecisionRequest.builder()
                .input("Hi")
                .question("urgent", YesNoQuestion.from("Does this need attention today?"))
                .build();
        DecisionRequest withCustomInput = DecisionRequest.builder()
                .input(() -> DecisionInputType.TEXT)
                .question("urgent", YesNoQuestion.from("Does this need attention today?"))
                .parameters(DecisionRequestParameters.builder().modelName("jev-latest").build())
                .build();

        // when
        CompletableFuture<DecisionResponse> missingModelName = model.doDecideAsync(withoutModelName);
        CompletableFuture<DecisionResponse> customInput = model.doDecideAsync(withCustomInput);

        // then
        assertThat(missingModelName)
                .failsWithin(Duration.ZERO)
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(IllegalArgumentException.class);
        assertThat(customInput)
                .failsWithin(Duration.ZERO)
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(UnsupportedFeatureException.class);
        assertThat(httpClient.requests()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"not json", "[1, 2]"})
    void should_reject_unreadable_responses_without_retrying(String body) {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok(body));
        TypeSafeDecisionModel model = model(httpClient);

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

    @Test
    void should_reject_empty_response_without_retrying() {

        // given
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(ok("null"));
        TypeSafeDecisionModel model = model(httpClient);

        // when-then
        assertThatThrownBy(() -> model.decide(REQUEST))
                .isExactlyInstanceOf(InvalidDecisionResponseException.class)
                .hasMessageContaining("empty");
        assertThat(model.decideAsync(REQUEST))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(InvalidDecisionResponseException.class);
        assertThat(httpClient.requests()).hasSize(2);
    }

    private static TypeSafeDecisionModel model(MockHttpClient httpClient) {
        return TypeSafeDecisionModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("jev-latest")
                .build();
    }

    private static SuccessfulHttpResponse ok(String body) {
        return SuccessfulHttpResponse.builder().statusCode(200).body(body).build();
    }

    private static class FailingHttpClient implements HttpClient {

        private final int statusCode;
        private final AtomicInteger attempts = new AtomicInteger();

        FailingHttpClient(int statusCode) {
            this.statusCode = statusCode;
        }

        @Override
        public SuccessfulHttpResponse execute(HttpRequest request) {
            attempts.incrementAndGet();
            throw new HttpException(statusCode, "{\"detail\": \"error\"}");
        }

        @Override
        public CompletableFuture<SuccessfulHttpResponse> executeAsync(HttpRequest request) {
            attempts.incrementAndGet();
            return CompletableFuture.failedFuture(new HttpException(statusCode, "{\"detail\": \"error\"}"));
        }

        @Override
        public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
            throw new UnsupportedOperationException();
        }
    }

    static class OtherModelParameters extends DefaultDecisionRequestParameters {

        OtherModelParameters() {
            super(DefaultDecisionRequestParameters.builder().modelName("other-model"));
        }
    }

    @Test
    void should_leave_custom_parameter_values_out_of_to_string() {
        TypeSafeDecisionRequestParameters parameters = TypeSafeDecisionRequestParameters.builder()
                .customParameters(Map.of("input", "Patient John Doe"))
                .build();

        assertThat(parameters.toString()).contains("input").doesNotContain("John Doe");
    }
}
