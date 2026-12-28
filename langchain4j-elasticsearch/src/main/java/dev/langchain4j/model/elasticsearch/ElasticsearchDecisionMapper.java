package dev.langchain4j.model.elasticsearch;

import static dev.langchain4j.internal.DecisionModelInputUtils.questionInstructions;
import static dev.langchain4j.internal.Utils.isNullOrBlank;

import co.elastic.clients.elasticsearch._types.Time;
import co.elastic.clients.elasticsearch.inference.ChoiceDecisionAnswer;
import co.elastic.clients.elasticsearch.inference.ChoiceDecisionProbability;
import co.elastic.clients.elasticsearch.inference.EmbeddingContentFormat;
import co.elastic.clients.elasticsearch.inference.EmbeddingContentType;
import co.elastic.clients.elasticsearch.inference.ScoreDecisionAnswer;
import co.elastic.clients.elasticsearch.inference.ScoreDecisionProbability;
import co.elastic.clients.elasticsearch.inference.decision.DecisionInput;
import co.elastic.clients.elasticsearch.inference.decision.DecisionQuestion;
import co.elastic.clients.elasticsearch.inference.decision.DecisionScoreLevel;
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
import dev.langchain4j.model.decision.request.ChoiceQuestion;
import dev.langchain4j.model.decision.request.ContentsInput;
import dev.langchain4j.model.decision.request.DecisionInputType;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Converts between the LangChain4j decision requests and responses and those of the decision task of the
 * Elasticsearch inference API.
 */
class ElasticsearchDecisionMapper {

    static final String PROVIDER = "The Elasticsearch decision task";

    private static final double PROBABILITY_TOLERANCE = 1e-6;
    private static final String MODEL_NAME_NOT_SUPPORTED = "ElasticsearchDecisionModel does not use a model name: the "
            + "model is defined by the Elasticsearch inference endpoint. Remove the model name from the request and "
            + "from the default request parameters, and set the endpoint with ElasticsearchDecisionModel.builder()"
            + ".inferenceId(...)";

    private final String inferenceId;
    private final @Nullable Duration timeout;
    private final Function<YesNoQuestion, String> yesNoInstructions;
    private final @Nullable Consumer<co.elastic.clients.elasticsearch.inference.DecisionRequest.Builder>
            requestCustomizer;

    ElasticsearchDecisionMapper(
            String inferenceId,
            @Nullable Duration timeout,
            Function<YesNoQuestion, String> yesNoInstructions,
            @Nullable Consumer<co.elastic.clients.elasticsearch.inference.DecisionRequest.Builder> requestCustomizer) {
        this.inferenceId = inferenceId;
        this.timeout = timeout;
        this.yesNoInstructions = yesNoInstructions;
        this.requestCustomizer = requestCustomizer;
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

    co.elastic.clients.elasticsearch.inference.DecisionRequest toElasticRequest(DecisionRequest request) {
        if (request.modelName() != null) {
            throw new IllegalArgumentException(MODEL_NAME_NOT_SUPPORTED);
        }
        DecisionInput input = toInput(request);
        Map<String, DecisionQuestion> questions = new LinkedHashMap<>();
        request.questions()
                .forEach((name, question) -> questions.put(name, toQuestion(name, question, request.instructions())));

        var builder = new co.elastic.clients.elasticsearch.inference.DecisionRequest.Builder()
                .inferenceId(inferenceId)
                .input(input)
                .taskSettings(settings -> settings.questions(questions));
        if (timeout != null) {
            builder.timeout(Time.of(time -> time.time(timeout.toMillis() + "ms")));
        }
        if (requestCustomizer != null) {
            requestCustomizer.accept(builder);
        }
        return builder.build();
    }

    private static DecisionInput toInput(DecisionRequest request) {
        if (request.input() instanceof TextInput text) {
            return DecisionInput.of(input -> input.string(text.text()));
        } else if (request.input() instanceof FieldsInput fields) {
            return DecisionInput.of(input -> input.string(toFieldsText(fields.fields())));
        } else if (request.input() instanceof MessagesInput messages) {
            return DecisionInput.of(input -> input.string(toTranscriptText(messages)));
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
                lines.add(name + ": " + Json.toJson(text.text()));
            } else if (value instanceof Content || isContents(value)) {
                throw new UnsupportedFeatureException(PROVIDER + " takes a single input, so the field '" + name
                        + "' can hold only text. To decide on an image, audio, video or PDF file, use a list with "
                        + "this single content as input");
            } else {
                lines.add(name + ": " + Json.toJson(value));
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
        return "messages: " + Json.toJson(transcript.messages());
    }

    private static DecisionInput toInput(ContentsInput input) {
        List<Content> contents = input.contents();
        if (contents.size() != 1) {
            throw new UnsupportedFeatureException(PROVIDER + " takes a single input, but the input has "
                    + contents.size() + " contents");
        }
        Content content = contents.get(0);
        if (content instanceof TextContent text) {
            return DecisionInput.of(builder -> builder.string(text.text()));
        } else if (content instanceof ImageContent image) {
            return media(EmbeddingContentType.Image, image.image().base64Data(), image.image().mimeType(),
                    image.image().url());
        } else if (content instanceof PdfFileContent pdf) {
            return media(EmbeddingContentType.Pdf, pdf.pdfFile().base64Data(), pdf.pdfFile().mimeType(),
                    pdf.pdfFile().url());
        } else if (content instanceof AudioContent audio) {
            return media(EmbeddingContentType.Audio, audio.audio().base64Data(), audio.audio().mimeType(),
                    audio.audio().url());
        } else if (content instanceof VideoContent video) {
            return media(EmbeddingContentType.Video, video.video().base64Data(), video.video().mimeType(),
                    video.video().url());
        }
        throw new UnsupportedFeatureException(PROVIDER + " supports text, image, audio, video and PDF input, but the "
                + "input contains " + content.type());
    }

    private static DecisionInput media(
            EmbeddingContentType type, @Nullable String base64Data, @Nullable String mimeType, @Nullable URI url) {
        if (base64Data != null) {
            if (isNullOrBlank(mimeType)) {
                throw new IllegalArgumentException(
                        "The MIME type of a " + type.jsonValue() + " content in base64 must be set");
            }
            String dataUri = "data:" + mimeType + ";base64," + base64Data;
            return DecisionInput.of(input -> input.object(object ->
                    object.type(type).format(EmbeddingContentFormat.Base64).value(dataUri)));
        }
        if (url == null) {
            throw new IllegalArgumentException("A " + type.jsonValue() + " content needs base64 data or a URL");
        }
        return DecisionInput.of(input -> input.object(object ->
                object.type(type).format(EmbeddingContentFormat.Url).value(url.toString())));
    }

    private DecisionQuestion toQuestion(String name, Question question, @Nullable String requestInstructions) {
        if (question instanceof YesNoQuestion yesNo) {
            String text = yesNoInstructions.apply(yesNo);
            if (isNullOrBlank(text)) {
                throw new IllegalArgumentException(
                        "The yesNoInstructions function returned no text for the question '" + name + "'");
            }
            String instructions = questionInstructions(requestInstructions, text);
            return DecisionQuestion.of(q -> q.predicate(predicate -> predicate.instructions(instructions)));
        } else if (question instanceof ChoiceQuestion choice) {
            String instructions = questionInstructions(requestInstructions, choice.text());
            return DecisionQuestion.of(q -> q.choice(c -> c.instructions(instructions).choices(choice.options())));
        } else if (question instanceof ScaleQuestion scale) {
            String instructions = questionInstructions(requestInstructions, scale.text());
            List<DecisionScoreLevel> levels = new ArrayList<>();
            for (int i = 0; i < scale.levels().size(); i++) {
                String label = scale.levels().get(i);
                String description = scale.levelDescriptions().get(i);
                levels.add(description == null
                        ? DecisionScoreLevel.of(level -> level.label(label))
                        : DecisionScoreLevel.of(
                                level -> level.object(object -> object.label(label).description(description))));
            }
            return DecisionQuestion.of(q -> q.score(s -> s.instructions(instructions).levels(levels)));
        }
        throw new UnsupportedFeatureException(
                PROVIDER + " does not support " + question.getClass().getName() + " questions");
    }

    DecisionResponse toDecisionResponse(
            co.elastic.clients.elasticsearch.inference.DecisionResponse response, DecisionRequest request) {
        try {
            return mapDecisionResponse(response, request);
        } catch (IllegalArgumentException e) {
            // an answer that cannot be built, for example a blank choice, is an invalid response, not an invalid argument
            throw new InvalidDecisionResponseException(
                    "The response of " + PROVIDER + " is invalid: " + e.getMessage(), e);
        }
    }

    private static DecisionResponse mapDecisionResponse(
            co.elastic.clients.elasticsearch.inference.DecisionResponse response, DecisionRequest request) {
        DecisionResponse.Builder builder = DecisionResponse.builder()
                .metadata(ElasticsearchDecisionResponseMetadata.builder()
                        .rawResponse(response)
                        .build());
        response.decision().answers().forEach((name, answer) -> {
            Question question = request.questions().get(name);
            if (question == null) {
                throw new InvalidDecisionResponseException(
                        "The response contains an answer to the question '%s', which was not asked".formatted(name));
            }
            builder.answer(name, toAnswer(name, answer, question));
        });
        return builder.build();
    }

    private static DecisionAnswer toAnswer(
            String name, co.elastic.clients.elasticsearch.inference.DecisionAnswer answer, Question question) {
        if (answer.isPredicate()) {
            return YesNoAnswer.from(probability(name, answer.predicate().probability(), "probability"));
        } else if (answer.isChoice()) {
            return toChoiceAnswer(name, answer.choice());
        } else if (answer.isScore()) {
            return toScaleAnswer(name, answer.score(), question);
        }
        throw new InvalidDecisionResponseException(
                "The answer to question '%s' has the unknown type '%s'".formatted(name, answer._kind().jsonValue()));
    }

    private static ChoiceAnswer toChoiceAnswer(String name, ChoiceDecisionAnswer answer) {
        ChoiceAnswer.Builder builder = ChoiceAnswer.builder()
                .value(answer.choice())
                .confidence(probability(name, answer.confidence(), "confidence"));
        for (ChoiceDecisionProbability probability : answer.probabilities()) {
            builder.probability(probability.value(), probability(name, probability.probability(), "probability"));
        }
        return builder.build();
    }

    private static ScaleAnswer toScaleAnswer(String name, ScoreDecisionAnswer answer, Question question) {
        ScaleAnswer.Builder builder = ScaleAnswer.builder()
                .mean(question instanceof ScaleQuestion scale
                        ? level(name, answer.score(), scale.levels().size())
                        : answer.score())
                .confidence(probability(name, answer.confidence(), "confidence"));
        if (!answer.probabilities().isEmpty() && question instanceof ScaleQuestion scale) {
            // the value of a level probability is the index of the level, starting at 0
            Double[] probabilities = new Double[scale.levels().size()];
            Arrays.fill(probabilities, 0.0);
            for (ScoreDecisionProbability probability : answer.probabilities()) {
                int index = probability.value();
                if (index < 0 || index >= probabilities.length) {
                    throw new InvalidDecisionResponseException(
                            "The answer to question '%s' has a probability for the level %s, but the levels are 0 to %s"
                                    .formatted(name, index, probabilities.length - 1));
                }
                probabilities[index] = probability(name, probability.probability(), "probability");
            }
            builder.probabilities(Arrays.asList(probabilities));
        }
        return builder.build();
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
