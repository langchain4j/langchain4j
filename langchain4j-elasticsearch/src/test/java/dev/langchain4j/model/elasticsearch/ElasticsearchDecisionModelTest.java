package dev.langchain4j.model.elasticsearch;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.audio.Audio;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.message.VideoContent;
import dev.langchain4j.exception.InvalidDecisionResponseException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.decision.DecisionModel;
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
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ElasticsearchDecisionModelTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final String YES_NO_RESPONSE =
            """
            {"decision": {"answers": {"spam": {"type": "predicate", "probability": 0.87}}}}
            """;

    private HttpServer server;
    private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    private volatile int status = 200;
    private volatile String responseBody = YES_NO_RESPONSE;
    private volatile CountDownLatch responseGate = new CountDownLatch(0);
    private ElasticsearchClient client;

    record RecordedRequest(
            String method, String path, String rawPath, String query, Map<String, List<String>> headers, String body) {

        JsonNode json() {
            try {
                return OBJECT_MAPPER.readTree(body);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        String header(String name) {
            return headers.entrySet().stream()
                    .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                    .map(entry -> entry.getValue().get(0))
                    .findFirst()
                    .orElse(null);
        }
    }

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
            requests.add(new RecordedRequest(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(),
                    exchange.getRequestURI().getRawPath(),
                    exchange.getRequestURI().getQuery(),
                    new LinkedHashMap<>(exchange.getRequestHeaders()),
                    body));
            try {
                responseGate.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] response = responseBody.getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("X-Elastic-Product", "Elasticsearch");
            exchange.sendResponseHeaders(status, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        server.start();
        client = ElasticsearchClient.of(
                config -> config.host("http://localhost:" + server.getAddress().getPort()));
    }

    @AfterEach
    void stopServer() throws IOException {
        responseGate.countDown();
        client.close();
        server.stop(0);
    }

    private ElasticsearchDecisionModel.Builder modelBuilder() {
        return ElasticsearchDecisionModel.builder().client(client).inferenceId("my-decision");
    }

    private static DecisionRequest spamRequest() {
        return DecisionRequest.builder()
                .input("You won a free cruise, click here!")
                .question("spam", YesNoQuestion.from("Is this message spam?"))
                .build();
    }

    private RecordedRequest lastRequest() {
        assertThat(requests).isNotEmpty();
        return requests.get(requests.size() - 1);
    }

    @Test
    void should_answer_yes_no_question() {
        DecisionResponse response = modelBuilder().build().decide(spamRequest());

        assertThat(response.yesNo("spam").probability()).isEqualTo(0.87);
        RecordedRequest request = lastRequest();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/_inference/decision/my-decision");
        JsonNode json = request.json();
        assertThat(json.get("input").asText()).isEqualTo("You won a free cruise, click here!");
        JsonNode question = json.get("task_settings").get("questions").get("spam");
        assertThat(question.get("type").asText()).isEqualTo("predicate");
        assertThat(question.get("instructions").asText()).isEqualTo("Is this message spam?");
    }

    @Test
    void should_add_yes_no_criteria_to_instructions_by_default() {
        DecisionRequest request = DecisionRequest.builder()
                .input("Refund my order now!")
                .question(
                        "angry",
                        YesNoQuestion.builder()
                                .text("Is the customer angry?")
                                .yesWhen("the customer threatens to leave")
                                .noWhen("the customer is calm")
                                .build())
                .build();
        responseBody =
                """
                {"decision": {"answers": {"angry": {"type": "predicate", "probability": 0.4}}}}
                """;

        modelBuilder().build().decide(request);

        assertThat(lastRequest().json().at("/task_settings/questions/angry/instructions").asText())
                .isEqualTo("Is the customer angry?\nAnswer yes when: the customer threatens to leave\n"
                        + "Answer no when: the customer is calm");
    }

    @Test
    void should_use_custom_yes_no_instructions() {
        DecisionRequest request = DecisionRequest.builder()
                .input("Refund my order now!")
                .question(
                        "spam",
                        YesNoQuestion.builder()
                                .text("Is this spam?")
                                .yesWhen("it advertises")
                                .build())
                .build();

        modelBuilder()
                .yesNoInstructions(question -> question.text() + " (yes if " + question.yesWhen() + ")")
                .build()
                .decide(request);
        assertThat(lastRequest().json().at("/task_settings/questions/spam/instructions").asText())
                .isEqualTo("Is this spam? (yes if it advertises)");

        modelBuilder().yesNoInstructions(YesNoQuestion::text).build().decide(request);
        assertThat(lastRequest().json().at("/task_settings/questions/spam/instructions").asText())
                .isEqualTo("Is this spam?");
    }

    @Test
    void should_fail_when_yes_no_instructions_are_blank() {
        ElasticsearchDecisionModel model =
                modelBuilder().yesNoInstructions(question -> " ").build();

        assertThatThrownBy(() -> model.decide(spamRequest()))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("yesNoInstructions")
                .hasMessageContaining("'spam'");
        assertThat(requests).isEmpty();
    }

    @Test
    void should_answer_choice_question() {
        Map<String, String> options = new LinkedHashMap<>();
        options.put("billing", "Invoices and payments");
        options.put("technical", null);
        DecisionRequest request = DecisionRequest.builder()
                .input("My invoice is wrong")
                .question("team", ChoiceQuestion.from("Which team should handle this ticket?", options))
                .build();
        responseBody =
                """
                {"decision": {"answers": {"team": {"type": "choice", "choice": "billing", "confidence": 0.8,
                  "probabilities": [{"value": "billing", "probability": 0.9}, {"value": "technical", "probability": 0.1}]
                }}}}
                """;

        ChoiceAnswer answer = modelBuilder().build().decide(request).choice("team");

        assertThat(answer.value()).isEqualTo("billing");
        assertThat(answer.confidence()).isEqualTo(0.8);
        assertThat(answer.probabilities()).containsExactly(Map.entry("billing", 0.9), Map.entry("technical", 0.1));
        JsonNode question = lastRequest().json().at("/task_settings/questions/team");
        assertThat(question.get("type").asText()).isEqualTo("choice");
        assertThat(question.get("instructions").asText()).isEqualTo("Which team should handle this ticket?");
        assertThat(question.get("choices").get("billing").asText()).isEqualTo("Invoices and payments");
        // an option without a description is described by its name, see ChoiceQuestion.Builder.option(String)
        assertThat(question.get("choices").get("technical").asText()).isEqualTo("technical");
    }

    @Test
    void should_answer_scale_question() {
        DecisionRequest request = DecisionRequest.builder()
                .input("This is the third time I am asking!")
                .question(
                        "mood",
                        ScaleQuestion.builder()
                                .text("How upset is the customer?")
                                .level("calm")
                                .level("annoyed")
                                .level("furious", "Threatens to leave")
                                .build())
                .build();
        responseBody =
                """
                {"decision": {"answers": {"mood": {"type": "score", "score": 1.4, "confidence": 0.6,
                  "probabilities": [{"value": 0, "label": "calm", "probability": 0.1},
                                    {"value": 1, "label": "annoyed", "probability": 0.4},
                                    {"value": 2, "label": "furious", "probability": 0.5}]
                }}}}
                """;

        ScaleAnswer answer = modelBuilder().build().decide(request).scale("mood");

        assertThat(answer.mean()).isEqualTo(1.4);
        assertThat(answer.probabilities()).containsExactly(0.1, 0.4, 0.5);
        assertThat(answer.confidence()).isEqualTo(0.6);
        JsonNode question = lastRequest().json().at("/task_settings/questions/mood");
        assertThat(question.get("type").asText()).isEqualTo("score");
        JsonNode levels = question.get("levels");
        assertThat(levels).hasSize(3);
        assertThat(levels.get(0).asText()).isEqualTo("calm");
        assertThat(levels.get(1).asText()).isEqualTo("annoyed");
        assertThat(levels.get(2).get("label").asText()).isEqualTo("furious");
        assertThat(levels.get(2).get("description").asText()).isEqualTo("Threatens to leave");
    }

    @Test
    void should_put_request_instructions_before_each_question() {
        DecisionRequest request = spamRequest().toBuilder()
                .instructions("You moderate a support inbox.")
                .build();

        modelBuilder().build().decide(request);

        assertThat(lastRequest().json().at("/task_settings/questions/spam/instructions").asText())
                .isEqualTo("You moderate a support inbox.\n\nIs this message spam?");
    }

    @Test
    void should_send_fields_as_text() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("subject", "Free cruise");
        fields.put("attachments", 3);
        fields.put("body", TextContent.from("Click here"));
        DecisionRequest request = spamRequest().toBuilder().inputFields(fields).build();

        modelBuilder().build().decide(request);

        assertThat(lastRequest().json().get("input").asText())
                .isEqualTo("subject: \"Free cruise\"\nattachments: 3\nbody: \"Click here\"");
    }

    @Test
    void should_reject_fields_with_contents_other_than_text() {
        DecisionRequest request = spamRequest().toBuilder()
                .inputFields(Map.of("photo", ImageContent.from("https://example.com/cat.png")))
                .build();

        assertThatThrownBy(() -> modelBuilder().build().decide(request))
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("'photo'");
        assertThat(requests).isEmpty();
    }

    @Test
    void should_send_conversation_as_json_transcript() {
        DecisionRequest request = spamRequest().toBuilder()
                .inputMessages(UserMessage.from("Hi"), AiMessage.from("Hello, how can I help?"))
                .build();

        modelBuilder().build().decide(request);

        assertThat(lastRequest().json().get("input").asText())
                .isEqualTo("messages: [{\"role\":\"user\",\"text\":\"Hi\"},"
                        + "{\"role\":\"assistant\",\"text\":\"Hello, how can I help?\"}]");
    }

    @Test
    void should_reject_images_in_conversation() {
        DecisionRequest request = spamRequest().toBuilder()
                .inputMessages(UserMessage.from(
                        TextContent.from("Look"), ImageContent.from("https://example.com/cat.png")))
                .build();

        assertThatThrownBy(() -> modelBuilder().build().decide(request))
                .isExactlyInstanceOf(UnsupportedFeatureException.class);
        assertThat(requests).isEmpty();
    }

    @Test
    void should_send_image_in_base64_as_data_uri() {
        DecisionRequest request = spamRequest().toBuilder()
                .inputContents(ImageContent.from("aGVsbG8=", "image/png"))
                .build();

        modelBuilder().build().decide(request);

        JsonNode input = lastRequest().json().get("input");
        assertThat(input.get("type").asText()).isEqualTo("image");
        assertThat(input.get("format").asText()).isEqualTo("base64");
        assertThat(input.get("value").asText()).isEqualTo("data:image/png;base64,aGVsbG8=");
    }

    @Test
    void should_send_pdf_by_url() {
        DecisionRequest request = spamRequest().toBuilder()
                .inputContents(PdfFileContent.from("https://example.com/invoice.pdf"))
                .build();

        modelBuilder().build().decide(request);

        JsonNode input = lastRequest().json().get("input");
        assertThat(input.get("type").asText()).isEqualTo("pdf");
        assertThat(input.get("format").asText()).isEqualTo("url");
        assertThat(input.get("value").asText()).isEqualTo("https://example.com/invoice.pdf");
    }

    @Test
    void should_send_single_text_content_as_text() {
        DecisionRequest request =
                spamRequest().toBuilder().inputContents(TextContent.from("Hello")).build();

        modelBuilder().build().decide(request);

        assertThat(lastRequest().json().get("input").asText()).isEqualTo("Hello");
    }

    @Test
    void should_reject_several_contents_before_sending() {
        DecisionRequest request = spamRequest().toBuilder()
                .inputContents(TextContent.from("Look"), ImageContent.from("https://example.com/cat.png"))
                .build();
        ElasticsearchDecisionModel model = modelBuilder().build();

        assertThatThrownBy(() -> model.decide(request))
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("single input")
                .hasMessageContaining("2 contents");
        assertThat(model.decideAsync(request))
                .failsWithin(Duration.ofSeconds(10))
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(UnsupportedFeatureException.class);
        assertThat(requests).isEmpty();
    }

    @Test
    void should_send_timeout() {
        modelBuilder().timeout(Duration.ofMillis(1500)).build().decide(spamRequest());

        assertThat(lastRequest().query()).contains("timeout=1500ms");
    }

    @Test
    void should_send_custom_headers() {
        modelBuilder().customHeaders(Map.of("X-Team", "support")).build().decide(spamRequest());
        assertThat(lastRequest().header("X-Team")).isEqualTo("support");

        AtomicInteger counter = new AtomicInteger();
        ElasticsearchDecisionModel model = modelBuilder()
                .customHeaders(() -> Map.of("X-Call", String.valueOf(counter.incrementAndGet())))
                .build();
        model.decide(spamRequest());
        assertThat(lastRequest().header("X-Call")).isEqualTo("1");
        model.decideAsync(spamRequest()).join();
        assertThat(lastRequest().header("X-Call")).isEqualTo("2");
    }

    @Test
    void should_add_custom_parameters_to_top_level_of_body() {
        Map<String, Object> customParameters = new LinkedHashMap<>();
        customParameters.put("new_flag", true);
        customParameters.put("new_settings", Map.of("depth", 2));

        modelBuilder().customParameters(customParameters).build().decide(spamRequest());

        JsonNode body = lastRequest().json();
        assertThat(body.get("new_flag").asBoolean()).isTrue();
        assertThat(body.at("/new_settings/depth").asInt()).isEqualTo(2);
        assertThat(body.get("input").asText()).isEqualTo("You won a free cruise, click here!");
        assertThat(body.at("/task_settings/questions/spam/type").asText()).isEqualTo("predicate");
    }

    @Test
    void custom_parameter_should_replace_field_of_same_name() {
        Map<String, Object> taskSettings = Map.of(
                "questions", Map.of("spam", Map.of("type", "predicate", "instructions", "Custom question?")));

        modelBuilder()
                .customParameters(Map.of("input", "Custom input", "task_settings", taskSettings))
                .build()
                .decide(spamRequest());

        JsonNode body = lastRequest().json();
        assertThat(body.get("input").asText()).isEqualTo("Custom input");
        assertThat(body.at("/task_settings/questions/spam/instructions").asText())
                .isEqualTo("Custom question?");
        assertThat(body.size()).isEqualTo(2);
    }

    @Test
    void custom_parameters_of_request_should_replace_those_of_builder() {
        ElasticsearchDecisionModel model = modelBuilder()
                .customParameters(Map.of("from_builder", 1))
                .build();
        DecisionRequest request = spamRequest().toBuilder()
                .parameters(ElasticsearchDecisionRequestParameters.builder()
                        .customParameters(Map.of("from_request", 2))
                        .build())
                .build();

        model.decide(request);

        JsonNode body = lastRequest().json();
        assertThat(body.get("from_request").asInt()).isEqualTo(2);
        assertThat(body.has("from_builder")).isFalse();
    }

    @Test
    void empty_custom_parameters_of_request_should_keep_those_of_builder() {
        ElasticsearchDecisionModel model = modelBuilder()
                .customParameters(Map.of("from_builder", 1))
                .build();
        DecisionRequest request = spamRequest().toBuilder()
                .parameters(ElasticsearchDecisionRequestParameters.builder()
                        .customParameters(Map.of())
                        .build())
                .build();

        model.decide(request);

        assertThat(lastRequest().json().get("from_builder").asInt()).isEqualTo(1);
    }

    @Test
    void should_take_custom_parameters_from_default_request_parameters() {
        ElasticsearchDecisionModel model = modelBuilder()
                .defaultRequestParameters(ElasticsearchDecisionRequestParameters.builder()
                        .customParameters(Map.of("from_defaults", 1))
                        .build())
                .build();

        model.decide(spamRequest());

        assertThat(lastRequest().json().get("from_defaults").asInt()).isEqualTo(1);
        assertThat(model.defaultRequestParameters())
                .isEqualTo(ElasticsearchDecisionRequestParameters.builder()
                        .customParameters(Map.of("from_defaults", 1))
                        .build());
    }

    @Test
    void custom_parameters_of_builder_should_replace_those_of_default_request_parameters() {
        ElasticsearchDecisionModel model = modelBuilder()
                .defaultRequestParameters(ElasticsearchDecisionRequestParameters.builder()
                        .customParameters(Map.of("from_defaults", 1))
                        .build())
                .customParameters(Map.of("from_builder", 2))
                .build();

        model.decide(spamRequest());

        JsonNode body = lastRequest().json();
        assertThat(body.get("from_builder").asInt()).isEqualTo(2);
        assertThat(body.has("from_defaults")).isFalse();
    }

    @Test
    void should_reject_custom_task_settings_with_request_instructions_before_sending() {
        ElasticsearchDecisionModel model = modelBuilder()
                .customParameters(Map.of("task_settings", Map.of("questions", Map.of())))
                .build();
        DecisionRequest request = spamRequest().toBuilder()
                .instructions("You moderate a support inbox.")
                .build();

        assertThatThrownBy(() -> model.decide(request))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'task_settings'");
        assertThat(model.decideAsync(request))
                .failsWithin(Duration.ofSeconds(10))
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(IllegalArgumentException.class);
        assertThat(requests).isEmpty();
    }

    @Test
    void should_reject_parameters_of_another_model() {
        ElasticsearchDecisionModel model = modelBuilder().build();
        DecisionRequest request =
                spamRequest().toBuilder().parameters(new OtherModelParameters()).build();

        assertThatThrownBy(() -> model.decide(request))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OtherModelParameters")
                .hasMessageContaining("ElasticsearchDecisionRequestParameters");
        assertThatThrownBy(() -> modelBuilder()
                        .defaultRequestParameters(new OtherModelParameters())
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OtherModelParameters");
        assertThat(requests).isEmpty();
    }

    @Test
    void should_encode_inference_id_in_path() {
        ElasticsearchDecisionModel.builder()
                .client(client)
                .inferenceId("my decision/v1")
                .build()
                .decide(spamRequest());

        assertThat(lastRequest().rawPath()).isEqualTo("/_inference/decision/my%20decision%2Fv1");
    }

    @Test
    void should_reject_model_name_from_request_before_sending() {
        DecisionRequest request = spamRequest().toBuilder()
                .parameters(DecisionRequestParameters.builder()
                        .modelName("jina-decision-v1")
                        .build())
                .build();
        ElasticsearchDecisionModel model = modelBuilder().build();

        assertThatThrownBy(() -> model.decide(request))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("inferenceId(...)");
        assertThat(model.decideAsync(request))
                .failsWithin(Duration.ofSeconds(10))
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(IllegalArgumentException.class);
        assertThat(requests).isEmpty();
    }

    @Test
    void should_reject_model_name_from_default_parameters_when_built() {
        ElasticsearchDecisionModel.Builder builder = modelBuilder()
                .defaultRequestParameters(DecisionRequestParameters.builder()
                        .modelName("jina-decision-v1")
                        .build());

        assertThatThrownBy(builder::build)
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("inferenceId(...)");
    }

    @Test
    void should_have_no_model_name() {
        assertThat(modelBuilder().build().modelName()).isNull();
    }

    @Test
    void should_fail_without_inference_id() {
        assertThatThrownBy(() -> ElasticsearchDecisionModel.builder().client(client).build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("inferenceId(...)");
    }

    @Test
    void should_fail_without_client() {
        assertThatThrownBy(() ->
                        ElasticsearchDecisionModel.builder().inferenceId("my-decision").build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("client(...)");
    }

    @ParameterizedTest
    @CsvSource({
        "400, dev.langchain4j.exception.InvalidRequestException",
        "401, dev.langchain4j.exception.AuthenticationException",
        "403, dev.langchain4j.exception.AuthenticationException",
        "404, dev.langchain4j.exception.ModelNotFoundException",
        "429, dev.langchain4j.exception.RateLimitException",
        "500, dev.langchain4j.exception.InternalServerException"
    })
    void should_map_error_responses(int httpStatus, Class<? extends Exception> expected) {
        status = httpStatus;
        responseBody = "{\"error\": {\"type\": \"some_exception\", \"reason\": \"something failed\"}, \"status\": "
                + httpStatus + "}";
        ElasticsearchDecisionModel model = modelBuilder().build();

        assertThatThrownBy(() -> model.decide(spamRequest())).isExactlyInstanceOf(expected);
        assertThat(model.decideAsync(spamRequest()))
                .failsWithin(Duration.ofSeconds(10))
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(expected);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "{\"decision\": {\"answers\": {\"spam\": {\"type\": \"predicate\", \"probability\": 1.5}}}}",
                "{\"decision\": {\"answers\": {\"spam\": {\"type\": \"predicate\", \"probability\": 0.5}, \"other\": {\"type\": \"predicate\", \"probability\": 0.5}}}}",
                "{\"decision\": {\"answers\": {}}}",
                "{\"decision\": {\"answers\": {\"spam\": {\"type\": \"choice\", \"choice\": \"x\", \"probabilities\": []}}}}"
            })
    void should_fail_on_invalid_response(String invalidResponse) {
        responseBody = invalidResponse;
        ElasticsearchDecisionModel model = modelBuilder().build();

        assertThatThrownBy(() -> model.decide(spamRequest()))
                .isInstanceOf(InvalidDecisionResponseException.class);
        assertThat(model.decideAsync(spamRequest()))
                .failsWithin(Duration.ofSeconds(10))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(InvalidDecisionResponseException.class);
    }

    @Test
    void should_fail_on_score_outside_levels() {
        DecisionRequest request = DecisionRequest.builder()
                .input("text")
                .question("mood", ScaleQuestion.from("How upset?", List.of("calm", "angry")))
                .build();
        responseBody =
                """
                {"decision": {"answers": {"mood": {"type": "score", "score": 3.0, "confidence": 0.6,
                  "probabilities": []}}}}
                """;

        assertThatThrownBy(() -> modelBuilder().build().decide(request))
                .isExactlyInstanceOf(InvalidDecisionResponseException.class)
                .hasMessageContaining("score");
    }

    @Test
    void should_decide_asynchronously() {
        CompletableFuture<DecisionResponse> future = modelBuilder().build().decideAsync(spamRequest());

        assertThat(future.join().yesNo("spam").probability()).isEqualTo(0.87);
    }

    @Test
    void should_expose_raw_response_and_no_model_name_or_token_usage() {
        DecisionModel model = modelBuilder().build();

        DecisionResponse response = model.decide(spamRequest());

        assertThat(model.provider()).isEqualTo(ModelProvider.ELASTIC);
        assertThat(model.modelName()).isNull();
        assertThat(response.modelName()).isNull();
        assertThat(response.tokenUsage()).isNull();
        ElasticsearchDecisionResponseMetadata metadata = (ElasticsearchDecisionResponseMetadata) response.metadata();
        assertThat(metadata.rawResponseBody()).isEqualTo(YES_NO_RESPONSE);
    }

    @Test
    void should_notify_listeners() {
        List<String> events = new ArrayList<>();
        DecisionModelListener listener = new DecisionModelListener() {
            @Override
            public void onRequest(DecisionModelRequestContext context) {
                events.add("request " + context.modelProvider());
            }

            @Override
            public void onResponse(DecisionModelResponseContext context) {
                events.add("response");
            }
        };

        modelBuilder().listeners(listener).build().decide(spamRequest());

        assertThat(events).containsExactly("request ELASTIC", "response");
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "401 | {\"message\": \"denied\"} | dev.langchain4j.exception.AuthenticationException",
                "429 | \"slow down\" | dev.langchain4j.exception.RateLimitException",
                "502 | {} | dev.langchain4j.exception.InternalServerException"
            })
    void should_map_error_responses_that_are_not_standard_elasticsearch_errors(
            int httpStatus, String body, Class<? extends Exception> expected) {
        status = httpStatus;
        responseBody = body;
        ElasticsearchDecisionModel model = modelBuilder().build();

        assertThatThrownBy(() -> model.decide(spamRequest()))
                .isExactlyInstanceOf(expected)
                .hasMessageContaining(String.valueOf(httpStatus));
        assertThat(model.decideAsync(spamRequest()))
                .failsWithin(Duration.ofSeconds(10))
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(expected);
    }

    @Test
    void should_map_socket_timeout_to_timeout_exception() {
        RuntimeException mapped =
                ElasticsearchDecisionExceptionMapper.INSTANCE.mapException(new SocketTimeoutException("Read timed out"));

        assertThat(mapped).isExactlyInstanceOf(TimeoutException.class);
    }

    @Test
    void should_fill_levels_without_probability_with_zero() {
        DecisionRequest request = DecisionRequest.builder()
                .input("text")
                .question("mood", ScaleQuestion.from("How upset?", List.of("calm", "annoyed", "furious")))
                .build();
        responseBody =
                """
                {"decision": {"answers": {"mood": {"type": "score", "score": 1.8,
                  "probabilities": [{"value": 2, "label": "furious", "probability": 0.8},
                                    {"value": 1, "label": "annoyed", "probability": 0.2}]
                }}}}
                """;

        ScaleAnswer answer = modelBuilder().build().decide(request).scale("mood");

        assertThat(answer.probabilities()).containsExactly(0.0, 0.2, 0.8);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "{\"value\": 3, \"label\": \"calm\", \"probability\": 1.0}",
                "{\"value\": 0.5, \"label\": \"calm\", \"probability\": 1.0}",
                "{\"value\": 1, \"label\": \"calm\", \"probability\": 1.0}"
            })
    void should_fail_on_invalid_level_probability(String levelProbability) {
        DecisionRequest request = DecisionRequest.builder()
                .input("text")
                .question("mood", ScaleQuestion.from("How upset?", List.of("calm", "annoyed")))
                .build();
        responseBody = "{\"decision\": {\"answers\": {\"mood\": {\"type\": \"score\", \"score\": 0.5, "
                + "\"probabilities\": [" + levelProbability + "]}}}}";

        assertThatThrownBy(() -> modelBuilder().build().decide(request))
                .isExactlyInstanceOf(InvalidDecisionResponseException.class)
                .hasMessageContaining("level");
    }

    @Test
    void should_reject_image_detail_level_before_sending() {
        DecisionRequest request = spamRequest().toBuilder()
                .inputContents(ImageContent.from("https://example.com/cat.png", ImageContent.DetailLevel.HIGH))
                .build();
        ElasticsearchDecisionModel model = modelBuilder().build();

        assertThatThrownBy(() -> model.decide(request))
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("HIGH");
        assertThat(model.decideAsync(request))
                .failsWithin(Duration.ofSeconds(10))
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(UnsupportedFeatureException.class);
        assertThat(requests).isEmpty();
    }

    @Test
    void should_accept_auto_image_detail_level() {
        DecisionRequest request = spamRequest().toBuilder()
                .inputContents(ImageContent.from("https://example.com/cat.png", ImageContent.DetailLevel.AUTO))
                .build();

        modelBuilder().build().decide(request);

        assertThat(lastRequest().json().at("/input/value").asText()).isEqualTo("https://example.com/cat.png");
    }

    @Test
    void should_send_binary_audio_in_base64() {
        DecisionRequest request = spamRequest().toBuilder()
                .inputContents(AudioContent.from(Audio.builder()
                        .binaryData("hello".getBytes(UTF_8))
                        .mimeType("audio/wav")
                        .build()))
                .build();

        modelBuilder().build().decide(request);

        JsonNode input = lastRequest().json().get("input");
        assertThat(input.get("type").asText()).isEqualTo("audio");
        assertThat(input.get("format").asText()).isEqualTo("base64");
        assertThat(input.get("value").asText()).isEqualTo("data:audio/wav;base64,aGVsbG8=");
    }

    @Test
    void should_send_video_by_url() {
        DecisionRequest request = spamRequest().toBuilder()
                .inputContents(VideoContent.from("https://example.com/clip.mp4"))
                .build();

        modelBuilder().build().decide(request);

        JsonNode input = lastRequest().json().get("input");
        assertThat(input.get("type").asText()).isEqualTo("video");
        assertThat(input.get("format").asText()).isEqualTo("url");
    }

    @Test
    void should_reject_base64_content_without_mime_type_before_sending() {
        DecisionRequest request = spamRequest().toBuilder()
                .inputContents(ImageContent.from(Image.builder().base64Data("aGVsbG8=").build()))
                .build();

        assertThatThrownBy(() -> modelBuilder().build().decide(request))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MIME type");
        assertThat(requests).isEmpty();
    }

    @Test
    void should_copy_custom_headers() {
        Map<String, String> headers = new HashMap<>(Map.of("X-Team", "support"));
        ElasticsearchDecisionModel model = modelBuilder().customHeaders(headers).build();
        headers.put("X-Team", "sales");

        model.decide(spamRequest());

        assertThat(lastRequest().header("X-Team")).isEqualTo("support");
    }

    @Test
    void should_not_block_and_should_cancel_pending_request() throws Exception {
        responseGate = new CountDownLatch(1);
        ElasticsearchDecisionModel model = modelBuilder().build();

        CompletableFuture<DecisionResponse> pending = model.decideAsync(spamRequest());
        assertThat(pending).isNotDone();
        pending.cancel(true);
        assertThat(pending).isCancelled();

        CompletableFuture<DecisionResponse> released = model.decideAsync(spamRequest());
        responseGate.countDown();
        assertThat(released.get(10, TimeUnit.SECONDS).yesNo("spam").probability()).isEqualTo(0.87);
    }

    @Test
    void should_fail_async_when_custom_headers_supplier_throws() {
        ElasticsearchDecisionModel model = modelBuilder()
                .customHeaders(() -> {
                    throw new IllegalStateException("no token");
                })
                .build();

        assertThat(model.decideAsync(spamRequest()))
                .failsWithin(Duration.ofSeconds(10))
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(IllegalStateException.class);
        assertThat(requests).isEmpty();
    }

    static class OtherModelParameters extends DefaultDecisionRequestParameters {

        OtherModelParameters() {
            super(DefaultDecisionRequestParameters.builder());
        }
    }

    @Test
    void should_leave_custom_parameter_values_out_of_to_string() {
        ElasticsearchDecisionRequestParameters parameters = ElasticsearchDecisionRequestParameters.builder()
                .customParameters(Map.of("input", "Patient John Doe"))
                .build();

        assertThat(parameters.toString()).contains("input").doesNotContain("John Doe");
    }
}
