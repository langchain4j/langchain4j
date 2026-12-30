package dev.langchain4j.model.elasticsearch;

import static dev.langchain4j.internal.DecisionModelInputUtils.questionInstructions;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static java.nio.charset.StandardCharsets.UTF_8;

import dev.langchain4j.data.audio.Audio;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.VideoContent;
import dev.langchain4j.exception.InvalidDecisionResponseException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.internal.DecisionModelInputUtils;
import dev.langchain4j.internal.Json;
import dev.langchain4j.internal.ProviderJson;
import dev.langchain4j.internal.ProviderJsonSpec;
import dev.langchain4j.model.decision.request.ChoiceQuestion;
import dev.langchain4j.model.decision.request.ContentsInput;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.FieldsInput;
import dev.langchain4j.model.decision.request.MessagesInput;
import dev.langchain4j.model.decision.request.Question;
import dev.langchain4j.model.decision.request.ScaleQuestion;
import dev.langchain4j.model.decision.request.TextInput;
import dev.langchain4j.model.decision.request.YesNoQuestion;
import dev.langchain4j.model.decision.response.ChoiceAnswer;
import dev.langchain4j.model.decision.response.DecisionAnswer;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.model.decision.response.ScaleAnswer;
import dev.langchain4j.model.decision.response.YesNoAnswer;
import java.net.URI;
import java.net.URLEncoder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Converts between the LangChain4j decision requests and responses and those of the decision task of the
 * Elasticsearch inference API.
 */
class ElasticsearchDecisionMapper {

    static final String PROVIDER = "The Elasticsearch decision task";

    private static final Json.JsonCodec CODEC = ProviderJson.codec(ProviderJsonSpec.builder().build());
    private static final double PROBABILITY_TOLERANCE = 1e-6;
    static final String MODEL_NAME_NOT_SUPPORTED = "ElasticsearchDecisionModel does not use a model name: the "
            + "model is defined by the Elasticsearch inference endpoint. Remove the model name from the request and "
            + "from the default request parameters, and set the endpoint with ElasticsearchDecisionModel.builder()"
            + ".inferenceId(...)";

    private final String path;
    private final Map<String, String> queryParameters;
    private final Function<YesNoQuestion, String> yesNoInstructions;

    ElasticsearchDecisionMapper(
            String inferenceId, @Nullable Duration timeout, Function<YesNoQuestion, String> yesNoInstructions) {
        this.path = "/_inference/decision/" + URLEncoder.encode(inferenceId, UTF_8).replace("+", "%20");
        this.queryParameters = timeout == null ? Map.of() : Map.of("timeout", timeout.toMillis() + "ms");
        this.yesNoInstructions = yesNoInstructions;
    }

    static String defaultYesNoInstructions(YesNoQuestion question) {
        StringBuilder instructions = new StringBuilder(question.text());
        if (question.yesWhen() != null) {
            instructions.append("\nAnswer yes when: ").append(question.yesWhen());
        }
        if (question.noWhen() != null) {
            instructions.append("\nAnswer no when: ").append(question.noWhen());
        }
        return instructions.toString();
    }

    ElasticsearchDecisionCall toCall(DecisionRequest request) {
        if (request.modelName() != null) {
            throw new IllegalArgumentException(MODEL_NAME_NOT_SUPPORTED);
        }
        Object input = toInput(request);
        Map<String, Object> questions = new LinkedHashMap<>();
        request.questions()
                .forEach((name, question) -> questions.put(name, toQuestion(name, question, request.instructions())));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("input", input);
        body.put("task_settings", Map.of("questions", questions));
        if (request.parameters() instanceof ElasticsearchDecisionRequestParameters parameters
                && !isNullOrEmpty(parameters.customParameters())) {
            Map<String, Object> customParameters = parameters.customParameters();
            if (customParameters.containsKey("task_settings") && request.instructions() != null) {
                throw new IllegalArgumentException("The instructions of the DecisionRequest cannot be combined with "
                        + "the custom parameter 'task_settings': they are added to the instructions of each question "
                        + "in 'task_settings'. Either add the instructions to the questions in the custom "
                        + "'task_settings', or remove the custom 'task_settings'");
            }
            body.putAll(customParameters);
        }
        return new ElasticsearchDecisionCall(path, queryParameters, CODEC.toJson(body).getBytes(UTF_8));
    }

    private static Object toInput(DecisionRequest request) {
        if (request.input() instanceof TextInput text) {
            return text.text();
        } else if (request.input() instanceof FieldsInput fields) {
            return toFieldsText(fields.fields());
        } else if (request.input() instanceof MessagesInput messages) {
            return toTranscriptText(messages);
        } else if (request.input() instanceof ContentsInput contents) {
            return toInput(contents);
        }
        throw new UnsupportedFeatureException(PROVIDER + " does not support "
                + request.input().getClass().getName() + " as input");
    }

    private static String toFieldsText(Map<String, Object> fields) {
        List<String> lines = new ArrayList<>();
        fields.forEach((name, value) -> {
            if (value instanceof TextContent text) {
                lines.add(name + ": " + CODEC.toJson(text.text()));
            } else if (value instanceof Content || isContents(value)) {
                throw new UnsupportedFeatureException(PROVIDER + " takes a single input, so the field '" + name
                        + "' can hold only text. To decide on an image, audio, video or PDF file, use a list with "
                        + "this single content as input");
            } else {
                lines.add(name + ": " + CODEC.toJson(value));
            }
        });
        return String.join("\n", lines);
    }

    private static boolean isContents(Object value) {
        return value instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Content;
    }

    private static String toTranscriptText(MessagesInput messages) {
        DecisionModelInputUtils.Transcript transcript =
                DecisionModelInputUtils.transcript(messages.messages(), PROVIDER, Set.of());
        return "messages: " + CODEC.toJson(transcript.messages());
    }

    private static Object toInput(ContentsInput input) {
        List<Content> contents = input.contents();
        if (contents.size() != 1) {
            throw new UnsupportedFeatureException(PROVIDER + " takes a single input, but the input has "
                    + contents.size() + " contents");
        }
        Content content = contents.get(0);
        if (content instanceof TextContent text) {
            return text.text();
        } else if (content instanceof ImageContent image) {
            if (image.detailLevelSpecified() && image.detailLevel() != ImageContent.DetailLevel.AUTO) {
                throw new UnsupportedFeatureException(PROVIDER + " does not support the detail level "
                        + image.detailLevel() + " of an image. Create the ImageContent without a detail level");
            }
            return media("image", image.image().base64Data(), image.image().mimeType(),
                    image.image().url());
        } else if (content instanceof PdfFileContent pdf) {
            return media("pdf", pdf.pdfFile().base64Data(), pdf.pdfFile().mimeType(),
                    pdf.pdfFile().url());
        } else if (content instanceof AudioContent audio) {
            return media("audio", base64Data(audio.audio()), audio.audio().mimeType(), audio.audio().url());
        } else if (content instanceof VideoContent video) {
            return media("video", video.video().base64Data(), video.video().mimeType(),
                    video.video().url());
        }
        throw new UnsupportedFeatureException(PROVIDER + " supports text, image, audio, video and PDF input, but the "
                + "input contains " + content.type());
    }

    private static @Nullable String base64Data(Audio audio) {
        if (audio.base64Data() != null || audio.binaryData() == null) {
            return audio.base64Data();
        }
        return Base64.getEncoder().encodeToString(audio.binaryData());
    }

    private static Map<String, Object> media(
            String type, @Nullable String base64Data, @Nullable String mimeType, @Nullable URI url) {
        if (base64Data != null) {
            if (isNullOrBlank(mimeType)) {
                throw new IllegalArgumentException("The MIME type of a " + type + " content in base64 must be set");
            }
            return Map.of("type", type, "format", "base64", "value", "data:" + mimeType + ";base64," + base64Data);
        }
        if (url == null) {
            throw new IllegalArgumentException("A " + type + " content needs base64 data or a URL");
        }
        return Map.of("type", type, "format", "url", "value", url.toString());
    }

    private Map<String, Object> toQuestion(String name, Question question, @Nullable String requestInstructions) {
        if (question instanceof YesNoQuestion yesNo) {
            String text = yesNoInstructions.apply(yesNo);
            if (isNullOrBlank(text)) {
                throw new IllegalArgumentException(
                        "The yesNoInstructions function returned no text for the question '" + name + "'");
            }
            return Map.of("type", "predicate", "instructions", questionInstructions(requestInstructions, text));
        } else if (question instanceof ChoiceQuestion choice) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("type", "choice");
            result.put("instructions", questionInstructions(requestInstructions, choice.text()));
            result.put("choices", choice.options());
            return result;
        } else if (question instanceof ScaleQuestion scale) {
            List<Object> levels = new ArrayList<>();
            for (int i = 0; i < scale.levels().size(); i++) {
                String label = scale.levels().get(i);
                String description = scale.levelDescriptions().get(i);
                levels.add(description == null ? label : Map.of("label", label, "description", description));
            }
            return Map.of(
                    "type", "score",
                    "instructions", questionInstructions(requestInstructions, scale.text()),
                    "levels", levels);
        }
        throw new UnsupportedFeatureException(
                PROVIDER + " does not support " + question.getClass().getName() + " questions");
    }

    DecisionResponse toDecisionResponse(String responseBody, DecisionRequest request) {
        try {
            return mapDecisionResponse(responseBody, request);
        } catch (InvalidDecisionResponseException e) {
            throw e;
        } catch (RuntimeException e) {
            // an answer that cannot be read or built, for example a blank choice, is an invalid response
            throw new InvalidDecisionResponseException(
                    "The response of " + PROVIDER + " is invalid: " + e.getMessage(), e);
        }
    }

    private static DecisionResponse mapDecisionResponse(String responseBody, DecisionRequest request) {
        Map<?, ?> response = CODEC.fromJson(responseBody, Map.class);
        Map<?, ?> answers = map(map(response, "decision", "the response"), "answers", "the decision");
        DecisionResponse.Builder builder = DecisionResponse.builder()
                .metadata(ElasticsearchDecisionResponseMetadata.builder()
                        .rawResponseBody(responseBody)
                        .build());
        answers.forEach((key, value) -> {
            String name = String.valueOf(key);
            Question question = request.questions().get(name);
            if (question == null) {
                throw new InvalidDecisionResponseException(
                        "The response contains an answer to the question '%s', which was not asked".formatted(name));
            }
            if (!(value instanceof Map<?, ?> answer)) {
                throw new InvalidDecisionResponseException(
                        "The answer to question '%s' is not a JSON object".formatted(name));
            }
            builder.answer(name, toAnswer(name, answer, question));
        });
        return builder.build();
    }

    private static DecisionAnswer toAnswer(String name, Map<?, ?> answer, Question question) {
        Object type = answer.get("type");
        if ("predicate".equals(type)) {
            return YesNoAnswer.from(probability(name, number(name, answer, "probability"), "probability"));
        } else if ("choice".equals(type)) {
            return toChoiceAnswer(name, answer);
        } else if ("score".equals(type)) {
            return toScaleAnswer(name, answer, question);
        }
        throw new InvalidDecisionResponseException(
                "The answer to question '%s' has the unknown type '%s'".formatted(name, type));
    }

    private static ChoiceAnswer toChoiceAnswer(String name, Map<?, ?> answer) {
        if (!(answer.get("choice") instanceof String choice)) {
            throw new InvalidDecisionResponseException("The answer to question '%s' has no choice".formatted(name));
        }
        ChoiceAnswer.Builder builder = ChoiceAnswer.builder().value(choice);
        Double confidence = optionalNumber(name, answer, "confidence");
        if (confidence != null) {
            builder.confidence(probability(name, confidence, "confidence"));
        }
        for (Map<?, ?> probability : probabilities(name, answer)) {
            if (!(probability.get("value") instanceof String option)) {
                throw new InvalidDecisionResponseException(
                        "The answer to question '%s' has a probability without an option".formatted(name));
            }
            builder.probability(option, probability(name, number(name, probability, "probability"), "probability"));
        }
        return builder.build();
    }

    private static ScaleAnswer toScaleAnswer(String name, Map<?, ?> answer, Question question) {
        double score = number(name, answer, "score");
        ScaleAnswer.Builder builder = ScaleAnswer.builder()
                .mean(question instanceof ScaleQuestion scale ? level(name, score, scale.levels().size()) : score);
        Double confidence = optionalNumber(name, answer, "confidence");
        if (confidence != null) {
            builder.confidence(probability(name, confidence, "confidence"));
        }
        List<Map<?, ?>> levelProbabilities = probabilities(name, answer);
        if (!levelProbabilities.isEmpty() && question instanceof ScaleQuestion scale) {
            // the value of a level probability is the index of the level, starting at 0
            Double[] probabilities = new Double[scale.levels().size()];
            Arrays.fill(probabilities, 0.0);
            for (Map<?, ?> probability : levelProbabilities) {
                double value = number(name, probability, "value");
                int index = (int) value;
                if (index != value || index < 0 || index >= probabilities.length) {
                    throw new InvalidDecisionResponseException(
                            "The answer to question '%s' has a probability for the level %s, but the levels are 0 to %s"
                                    .formatted(name, probability.get("value"), probabilities.length - 1));
                }
                Object label = probability.get("label");
                if (label != null && !label.equals(scale.levels().get(index))) {
                    throw new InvalidDecisionResponseException(
                            "The answer to question '%s' has a probability for the level %s with the label '%s', "
                                            .formatted(name, index, label)
                                    + "but the label of this level is '%s'".formatted(scale.levels().get(index)));
                }
                probabilities[index] = probability(name, number(name, probability, "probability"), "probability");
            }
            builder.probabilities(Arrays.asList(probabilities));
        }
        return builder.build();
    }

    private static Map<?, ?> map(Map<?, ?> parent, String field, String what) {
        if (parent != null && parent.get(field) instanceof Map<?, ?> child) {
            return child;
        }
        throw new InvalidDecisionResponseException(
                "The response of %s is invalid: %s has no '%s' object".formatted(PROVIDER, what, field));
    }

    private static List<Map<?, ?>> probabilities(String name, Map<?, ?> answer) {
        Object probabilities = answer.get("probabilities");
        if (probabilities == null) {
            return List.of();
        }
        if (!(probabilities instanceof List<?> list)) {
            throw new InvalidDecisionResponseException(
                    "The answer to question '%s' has probabilities that are not a list".formatted(name));
        }
        List<Map<?, ?>> result = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> probability)) {
                throw new InvalidDecisionResponseException(
                        "The answer to question '%s' has a probability that is not a JSON object".formatted(name));
            }
            result.add(probability);
        }
        return result;
    }

    private static double number(String name, Map<?, ?> object, String field) {
        Double value = optionalNumber(name, object, field);
        if (value == null) {
            throw new InvalidDecisionResponseException(
                    "The answer to question '%s' has no %s".formatted(name, field));
        }
        return value;
    }

    private static @Nullable Double optionalNumber(String name, Map<?, ?> object, String field) {
        Object value = object.get(field);
        if (value == null) {
            return null;
        }
        if (!(value instanceof Number number)) {
            throw new InvalidDecisionResponseException(
                    "The answer to question '%s' has a %s that is not a number: %s".formatted(name, field, value));
        }
        return number.doubleValue();
    }

    private static double probability(String name, double value, String field) {
        if (Double.isNaN(value) || value < -PROBABILITY_TOLERANCE || value > 1 + PROBABILITY_TOLERANCE) {
            throw new InvalidDecisionResponseException(
                    "The answer to question '%s' has an invalid %s: %s".formatted(name, field, value));
        }
        return Math.min(1.0, Math.max(0.0, value)); // absorbs rounding errors such as 1.0000000002
    }

    private static double level(String name, double value, int levels) {
        if (Double.isNaN(value) || value < -PROBABILITY_TOLERANCE || value > levels - 1 + PROBABILITY_TOLERANCE) {
            throw new InvalidDecisionResponseException(
                    "The answer to question '%s' has an invalid score: %s, but the levels are 0 to %s"
                            .formatted(name, value, levels - 1));
        }
        return Math.min(levels - 1, Math.max(0.0, value));
    }
}
