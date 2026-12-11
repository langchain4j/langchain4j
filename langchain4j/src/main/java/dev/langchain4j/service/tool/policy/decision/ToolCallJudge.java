package dev.langchain4j.service.tool.policy.decision;

import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Utils.isNullOrBlank;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.internal.DecisionModelInputUtils;
import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.MessagesInput;
import dev.langchain4j.model.decision.request.YesNoQuestion;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicyUtils;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Asks a {@link DecisionModel} one or two yes/no questions about each of some tool calls of an LLM response, shared by
 * {@link DecisionModelToolCallPolicy} and {@link DecisionModelToolCallApprover}.
 * <p>
 * The decision model gets the conversation as messages: the earlier messages shaped by
 * {@link DecisionModelInputUtils#window(List, Predicate, int, int)}, and the tool calls of the LLM response in full,
 * since a shortened call can hide what it does. The responses of the LLM are sent as their tool calls only, without
 * their text. The arguments of each call are the arguments the LLM sent, with the values
 * the tool input guardrails gave them; arguments the guardrails added are left out, since they can hold values that
 * must not leave the application. The policies do not ask about a call whose arguments the guardrails restructured
 * (see {@link ToolCallPolicyUtils#canBeReviewed(ToolCallPolicyRequest, int)}).
 */
final class ToolCallJudge {

    private static final Logger log = LoggerFactory.getLogger(ToolCallJudge.class);

    static final String DEFAULT_CALL_TEXT_WITH_ID =
            "the call of the tool '{{name}}' (id {{id}}, number {{position}} in the last message; what the tool does:"
                    + " {{description}})";
    static final String DEFAULT_CALL_TEXT_WITHOUT_ID =
            "the call of the tool '{{name}}' (number {{position}} in the last message; what the tool does:"
                    + " {{description}})";

    private static final Set<String> VARIABLES = Set.of("call", "name", "id", "position", "description");

    /**
     * The answers about one call: the probability of "yes" to the main question, and to the deny question if it was
     * asked ({@code null} otherwise).
     */
    record Answer(double probability, @Nullable Double denyProbability) {}

    private final DecisionModel decisionModel;
    private final YesNoQuestion question;
    private final @Nullable YesNoQuestion denyQuestion;
    private final int maxMessages;
    private final int maxMessageLength;
    private final Predicate<? super ChatMessage> messageFilter;
    private final int maxToolCallsPerDecisionRequest;
    private final @Nullable PromptTemplate retrievedContentTemplate;

    ToolCallJudge(
            DecisionModel decisionModel,
            YesNoQuestion question,
            @Nullable YesNoQuestion denyQuestion,
            int maxMessages,
            int maxMessageLength,
            Predicate<? super ChatMessage> messageFilter,
            int maxToolCallsPerDecisionRequest,
            @Nullable PromptTemplate retrievedContentTemplate) {
        this.decisionModel = decisionModel;
        this.question = ensureValidTemplate(question, "question");
        this.denyQuestion = denyQuestion == null ? null : ensureValidTemplate(denyQuestion, "denyQuestion");
        this.maxMessages = maxMessages;
        this.maxMessageLength = maxMessageLength;
        this.messageFilter = messageFilter;
        this.maxToolCallsPerDecisionRequest = maxToolCallsPerDecisionRequest;
        this.retrievedContentTemplate = retrievedContentTemplate;
    }

    /**
     * Asks about the calls at the given positions of {@link ToolCallPolicyRequest#toolCalls()}.
     *
     * @return one answer per given position, in the same order.
     */
    List<Answer> judge(ToolCallPolicyRequest request, List<Integer> positions) {
        List<ChatMessage> input = input(request);
        List<Answer> answers = new ArrayList<>();
        for (List<Integer> batch : batches(positions)) {
            DecisionResponse response = decisionModel.decide(decisionRequest(request, input, batch));
            answers.addAll(answers(response, batch));
        }
        return answers;
    }

    /**
     * Like {@link #judge(ToolCallPolicyRequest, List)}, without blocking: the batches are sent at once. When one batch
     * fails, the others are cancelled and the returned future fails with the failure of that batch.
     */
    CompletableFuture<List<Answer>> judgeAsync(ToolCallPolicyRequest request, List<Integer> positions) {
        List<ChatMessage> input = input(request);
        List<List<Integer>> batches = batches(positions);
        List<CompletableFuture<DecisionResponse>> responses = new ArrayList<>();
        try {
            for (List<Integer> batch : batches) {
                responses.add(decisionModel.decideAsync(decisionRequest(request, input, batch)));
            }
        } catch (RuntimeException | Error e) {
            responses.forEach(response -> response.cancel(true));
            throw e;
        }
        CompletableFuture<List<Answer>> answered = new CompletableFuture<>();
        AtomicInteger pending = new AtomicInteger(responses.size());
        for (CompletableFuture<DecisionResponse> response : responses) {
            response.whenComplete((ignored, error) -> {
                if (error != null) {
                    if (answered.completeExceptionally(error)) {
                        responses.forEach(other -> other.cancel(true));
                    }
                } else if (pending.decrementAndGet() == 0) {
                    try {
                        List<Answer> answers = new ArrayList<>();
                        for (int i = 0; i < batches.size(); i++) {
                            answers.addAll(answers(responses.get(i).join(), batches.get(i)));
                        }
                        answered.complete(answers);
                    } catch (Throwable t) {
                        answered.completeExceptionally(t);
                    }
                }
            });
        }
        responses.forEach(response -> propagateCancellation(answered, response));
        return answered;
    }

    private List<List<Integer>> batches(List<Integer> positions) {
        List<List<Integer>> batches = new ArrayList<>();
        for (int start = 0; start < positions.size(); start += maxToolCallsPerDecisionRequest) {
            batches.add(positions.subList(start, Math.min(positions.size(), start + maxToolCallsPerDecisionRequest)));
        }
        return batches;
    }

    private DecisionRequest decisionRequest(
            ToolCallPolicyRequest request, List<ChatMessage> input, List<Integer> batch) {
        DecisionRequest.Builder builder = DecisionRequest.builder().input(MessagesInput.from(input));
        for (int position : batch) {
            Map<String, Object> variables = variables(request, position);
            builder.question("call" + position, render(question, variables));
            if (denyQuestion != null) {
                builder.question("deny" + position, render(denyQuestion, variables));
            }
        }
        return builder.build();
    }

    /**
     * The answers of the batch. A refused answer throws a {@code ContentFilteredException}: a check that was not done
     * counts as failed, never as a "no".
     */
    private List<Answer> answers(DecisionResponse response, List<Integer> batch) {
        List<Answer> answers = new ArrayList<>();
        for (int position : batch) {
            double probability = response.yesNo("call" + position).probability();
            Double denyProbability =
                    denyQuestion == null ? null : response.yesNo("deny" + position).probability();
            log.debug("Tool call {}: probability {}, deny probability {}", position + 1, probability, denyProbability);
            answers.add(new Answer(probability, denyProbability));
        }
        return answers;
    }

    private List<ChatMessage> input(ToolCallPolicyRequest request) {
        return ToolCallPolicyUtils.conversationForReview(
                request, messageFilter, maxMessages, maxMessageLength, retrievedContentTemplate);
    }

    private static Map<String, Object> variables(ToolCallPolicyRequest request, int position) {
        ToolExecutionRequest call = request.toolCalls().get(position).toolExecutionRequest();
        AiServiceTool tool = request.toolByName(call.name());
        String description = (tool == null || isNullOrBlank(tool.toolSpecification().description()))
                ? "no description"
                : tool.toolSpecification().description();
        int positionInMessage = ToolCallPolicyUtils.positionInLlmReply(request, position);
        Map<String, Object> variables = new HashMap<>();
        variables.put("name", call.name());
        variables.put("id", call.id() == null ? "" : call.id());
        variables.put("position", positionInMessage);
        variables.put("description", description);
        String callText = call.id() == null ? DEFAULT_CALL_TEXT_WITHOUT_ID : DEFAULT_CALL_TEXT_WITH_ID;
        variables.put("call", PromptTemplate.from(callText).apply(variables).text());
        return variables;
    }

    private static YesNoQuestion render(YesNoQuestion template, Map<String, Object> variables) {
        return YesNoQuestion.builder()
                .text(render(template.text(), variables))
                .yesWhen(render(template.yesWhen(), variables))
                .noWhen(render(template.noWhen(), variables))
                .build();
    }

    private static @Nullable String render(@Nullable String template, Map<String, Object> variables) {
        return template == null ? null : PromptTemplate.from(template).apply(variables).text();
    }

    private static YesNoQuestion ensureValidTemplate(YesNoQuestion question, String name) {
        Map<String, Object> variables = new HashMap<>();
        VARIABLES.forEach(variable -> variables.put(variable, variable));
        for (String text : new String[] {question.text(), question.yesWhen(), question.noWhen()}) {
            try {
                render(text, variables);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException(
                        "The texts of " + name + " can only use the variables " + VARIABLES.stream().sorted().toList()
                                + ", but one was: " + text,
                        e);
            }
        }
        return question;
    }

    /**
     * A threshold: a probability, from 0 to 1.
     */
    static double ensureProbability(double value, String name) {
        if (!(value >= 0 && value <= 1)) {
            throw new IllegalArgumentException(name + " must be between 0 and 1, but is: " + value);
        }
        return value;
    }
}
