package dev.langchain4j.model.jina;

import static dev.langchain4j.internal.DecisionModelInputUtils.questionInstructions;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.exception.InvalidDecisionResponseException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.internal.DecisionModelInputUtils;
import dev.langchain4j.model.decision.request.ChoiceQuestion;
import dev.langchain4j.model.decision.request.ContentsInput;
import dev.langchain4j.model.decision.request.DecisionInput;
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
import dev.langchain4j.model.jina.internal.api.JinaDecisionAnswer;
import dev.langchain4j.model.jina.internal.api.JinaDecisionQuestion;
import dev.langchain4j.model.jina.internal.api.JinaDecisionRequest;
import dev.langchain4j.model.jina.internal.api.JinaDecisionResponse;
import dev.langchain4j.model.jina.internal.client.JinaClient;
import dev.langchain4j.model.output.TokenUsage;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Maps {@link DecisionRequest}s to the request format of the Jina Decisions API and its responses to
 * {@link DecisionResponse}s.
 */
class JinaDecisionMapper {

    private static final double PROBABILITY_TOLERANCE = 1e-6;

    private JinaDecisionMapper() {}

    static JinaDecisionRequest toJinaRequest(DecisionRequest request) {
        if (isNullOrBlank(request.modelName())) {
            throw new IllegalArgumentException("The model name must not be blank: set it with "
                    + "JinaDecisionModel.builder().modelName(...), or on the request with "
                    + "DecisionRequestParameters.builder().modelName(...)");
        }
        JinaDecisionRequest jinaRequest = new JinaDecisionRequest();
        jinaRequest.model = request.modelName();
        jinaRequest.state = state(request.input());
        jinaRequest.questions = new LinkedHashMap<>();
        request.questions()
                .forEach((name, question) ->
                        jinaRequest.questions.put(name, toQuestion(question, request.instructions())));
        if (request.parameters() instanceof JinaDecisionRequestParameters parameters
                && !isNullOrEmpty(parameters.customParameters())) {
            Map<String, Object> customParameters = parameters.customParameters();
            if (customParameters.containsKey("questions") && request.instructions() != null) {
                throw new IllegalArgumentException("The instructions of the DecisionRequest cannot be combined with "
                        + "the custom parameter 'questions': they are added to the text of each question in 'questions'. "
                        + "Either add the instructions to the questions in the custom 'questions', "
                        + "or remove the custom 'questions'");
            }
            jinaRequest.customParameters = customParameters;
            // a custom parameter replaces the field of the same name, which is then omitted (not sent twice)
            if (customParameters.containsKey("model")) jinaRequest.model = null;
            if (customParameters.containsKey("state")) jinaRequest.state = null;
            if (customParameters.containsKey("questions")) jinaRequest.questions = null;
        }
        return jinaRequest;
    }

    private static Object state(DecisionInput input) {
        if (input instanceof TextInput text) {
            return text.text();
        } else if (input instanceof FieldsInput fields) {
            Map<String, Object> state = new LinkedHashMap<>();
            fields.fields().forEach((name, value) -> {
                if (value instanceof Content content) {
                    state.put(name, text(List.of(content)));
                } else if (value instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Content) {
                    state.put(name, text(list));
                } else {
                    state.put(name, value);
                }
            });
            return state;
        } else if (input instanceof ContentsInput contents) {
            return text(contents.contents());
        } else if (input instanceof MessagesInput messages) {
            // a conversation is sent as a transcript
            return Map.of(
                    "messages",
                    DecisionModelInputUtils.transcript(messages.messages(), "Jina", Set.of())
                            .messages());
        }
        throw new UnsupportedFeatureException("Jina does not support " + input.getClass().getName() + " as input");
    }

    private static String text(List<?> contents) {
        StringBuilder text = new StringBuilder();
        for (Object content : contents) {
            if (!(content instanceof TextContent textContent)) {
                throw new UnsupportedFeatureException(
                        "Jina supports only text input, but the input contains " + ((Content) content).type());
            }
            if (!text.isEmpty()) {
                text.append("\n\n");
            }
            text.append(textContent.text());
        }
        return text.toString();
    }

    private static JinaDecisionQuestion toQuestion(Question question, @Nullable String instructions) {
        JinaDecisionQuestion result = new JinaDecisionQuestion();
        result.instructions = questionInstructions(instructions, question.text());
        if (question instanceof YesNoQuestion yesNo) {
            result.type = "noul";
            if (yesNo.yesWhen() != null || yesNo.noWhen() != null) {
                // a side that is left out keeps its plain yes or no meaning
                Map<String, String> criteria = new LinkedHashMap<>();
                if (yesNo.yesWhen() != null) criteria.put("true", yesNo.yesWhen());
                if (yesNo.noWhen() != null) criteria.put("false", yesNo.noWhen());
                result.criteria = criteria;
            }
        } else if (question instanceof ChoiceQuestion choice) {
            result.type = "choice";
            result.criteria = choice.options();
        } else if (question instanceof ScaleQuestion scale) {
            result.type = "score";
            result.criteria = levels(scale);
        } else {
            throw new UnsupportedFeatureException(
                    "Jina does not support " + question.getClass().getName() + " questions");
        }
        return result;
    }

    private static List<Object> levels(ScaleQuestion scale) {
        List<Object> levels = new ArrayList<>();
        for (int i = 0; i < scale.levels().size(); i++) {
            String description = scale.levelDescriptions().get(i);
            if (description == null) {
                levels.add(scale.levels().get(i));
            } else {
                Map<String, String> level = new LinkedHashMap<>();
                level.put("label", scale.levels().get(i));
                level.put("description", description);
                levels.add(level);
            }
        }
        return levels;
    }

    static DecisionResponse toDecisionResponse(SuccessfulHttpResponse httpResponse, DecisionRequest request) {
        JinaDecisionResponse response;
        try {
            response = JinaClient.parseDecisionResponse(httpResponse);
        } catch (RuntimeException e) {
            throw new InvalidDecisionResponseException(
                    "The response of the Jina Decisions API cannot be read: " + e.getMessage(), e);
        }
        if (response == null) {
            throw new InvalidDecisionResponseException("The response of the Jina Decisions API is empty");
        }
        try {
            return mapDecisionResponse(response, request);
        } catch (IllegalArgumentException e) {
            // an answer that cannot be built, for example a blank choice, is an invalid response, not an invalid argument
            throw new InvalidDecisionResponseException(
                    "The response of the Jina Decisions API is invalid: " + e.getMessage(), e);
        }
    }

    private static DecisionResponse mapDecisionResponse(JinaDecisionResponse response, DecisionRequest request) {
        Map<String, JinaDecisionAnswer> answers = getOrDefault(response.answers, Map.of());
        JinaDecisionResponseMetadata.Builder metadata = JinaDecisionResponseMetadata.builder()
                .modelName(response.model)
                .rawHttpResponse(response.rawHttpResponse);
        if (response.usage != null) {
            metadata.tokenUsage(new TokenUsage(
                    response.usage.inputTokens, response.usage.outputTokens, response.usage.totalTokens));
        }
        DecisionResponse.Builder builder = DecisionResponse.builder().metadata(metadata.build());
        request.questions().forEach((name, question) -> {
            JinaDecisionAnswer answer = answers.get(name);
            if (answer == null) {
                throw new InvalidDecisionResponseException(
                        "The response contains no answer to question '%s'".formatted(name));
            }
            builder.answer(name, toAnswer(name, answer, question));
        });
        return builder.build();
    }

    private static DecisionAnswer toAnswer(String name, JinaDecisionAnswer answer, Question question) {
        if (question instanceof YesNoQuestion) {
            ensureType(name, answer, "noul");
            return YesNoAnswer.builder()
                    .probability(probability(name, "noul", required(name, "noul", answer.noul)))
                    .build();
        }
        if (question instanceof ChoiceQuestion) {
            ensureType(name, answer, "choice");
            String value = required(name, "choice", answer.choice);
            Map<String, Double> probabilities = new LinkedHashMap<>();
            if (answer.probabilities != null) {
                answer.probabilities.forEach((option, probability) ->
                        probabilities.put(option, probability(name, "probability of '" + option + "'", probability)));
            }
            return ChoiceAnswer.builder()
                    .value(value)
                    .probabilities(probabilities)
                    .confidence(answer.confidence == null ? null : probability(name, "confidence", answer.confidence))
                    .build();
        }
        ScaleQuestion scale = (ScaleQuestion) question;
        ensureType(name, answer, "score");
        int levels = scale.levels().size();
        List<Double> probabilities = new ArrayList<>();
        if (answer.probabilities != null && !answer.probabilities.isEmpty()) {
            answer.probabilities.keySet().forEach(level -> {
                if (!isLevelIndex(level, levels)) {
                    throw invalid(name, "has a probability for level '%s', but the levels are 0 to %s", level, levels - 1);
                }
            });
            for (int level = 0; level < levels; level++) {
                Double probability = answer.probabilities.getOrDefault(String.valueOf(level), 0.0);
                probabilities.add(probability(name, "probability of level " + level, probability));
            }
        }
        return ScaleAnswer.builder()
                .mean(level(name, required(name, "score", answer.score), levels))
                .probabilities(probabilities)
                .confidence(answer.confidence == null ? null : probability(name, "confidence", answer.confidence))
                .build();
    }

    private static void ensureType(String name, JinaDecisionAnswer answer, String expectedType) {
        if (answer.type != null && !answer.type.equals(expectedType)) {
            throw invalid(name, "has type '%s' instead of '%s'", answer.type, expectedType);
        }
    }

    private static <T> T required(String name, String field, T value) {
        if (value == null) {
            throw invalid(name, "has no '%s'", field);
        }
        return value;
    }

    private static double probability(String name, String field, Double value) {
        if (value == null || value.isNaN() || value < -PROBABILITY_TOLERANCE || value > 1 + PROBABILITY_TOLERANCE) {
            throw invalid(name, "has an invalid %s: %s", field, value);
        }
        return Math.min(1.0, Math.max(0.0, value)); // absorbs rounding errors such as 1.0000000002
    }

    private static double level(String name, double value, int levels) {
        if (Double.isNaN(value) || value < -PROBABILITY_TOLERANCE || value > levels - 1 + PROBABILITY_TOLERANCE) {
            throw invalid(name, "has an invalid score: %s, but the levels are 0 to %s", value, levels - 1);
        }
        return Math.min(levels - 1, Math.max(0.0, value));
    }

    private static boolean isLevelIndex(String level, int levels) {
        try {
            int index = Integer.parseInt(level);
            return index >= 0 && index < levels && String.valueOf(index).equals(level);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static InvalidDecisionResponseException invalid(String name, String format, Object... args) {
        return new InvalidDecisionResponseException(
                "The answer to question '%s' %s".formatted(name, format.formatted(args)));
    }
}
