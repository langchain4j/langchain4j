package dev.langchain4j.service.tool.policy.chat;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.model.chat.Capability.RESPONSE_FORMAT_JSON_SCHEMA;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.internal.DecisionModelInputUtils;
import dev.langchain4j.internal.Json;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.ResponseFormatType;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicyUtils;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Asks a chat model for a verdict and a reason for each of some tool calls of an LLM response, in one request. Shared
 * by {@link ChatModelToolCallPolicy} and {@link ChatModelToolCallApprover}, which differ in their verdicts and in what
 * they make of them.
 */
final class ToolCallReviewer {

    static final PromptTemplate DEFAULT_TOOL_CALL_TEMPLATE = PromptTemplate.from(
            "Call {{number}}: tool '{{name}}' (what the tool does: {{description}}), arguments: {{arguments}}");

    static final PromptTemplate DEFAULT_DENY_TOOL_RESULT_TEMPLATE =
            PromptTemplate.from("The tool was not called, because a reviewer denied the call: {{reason}}");

    static final String REVIEWER_REASON_ATTRIBUTE = "reviewerReason";

    static final int DEFAULT_MAX_MESSAGES = 30;
    static final int DEFAULT_MAX_MESSAGE_LENGTH = 2000;

    private static final Pattern WHOLE_NUMBER = Pattern.compile("-?\\d{1,9}");
    private static final List<String> TOOL_CALL_VARIABLES = List.of("number", "name", "description", "arguments");

    record Review(String verdict, String reason) {}

    private final ChatModel chatModel;
    private final String instructions;
    private final PromptTemplate userMessageTemplate;
    private final PromptTemplate toolCallTemplate;
    private final @Nullable PromptTemplate retrievedContentTemplate;
    private final int maxMessages;
    private final int maxMessageLength;
    private final Predicate<? super ChatMessage> messageFilter;
    private final List<String> verdicts;
    private final ResponseFormat responseFormat;

    /**
     * Validates the settings and fills in the defaults of the ones that are not set.
     *
     * @param verdicts the verdicts the chat model can give, from the least to the most strict.
     */
    ToolCallReviewer(
            ChatModel chatModel,
            String instructions,
            PromptTemplate userMessageTemplate,
            @Nullable PromptTemplate toolCallTemplate,
            boolean markRetrievedContent,
            @Nullable PromptTemplate retrievedContentTemplate,
            @Nullable Integer maxMessages,
            @Nullable Integer maxMessageLength,
            @Nullable Predicate<? super ChatMessage> messageFilter,
            List<String> verdicts) {
        this.chatModel = ensureNotNull(chatModel, "chatModel");
        this.instructions = ensureNotBlank(instructions, "instructions");
        this.userMessageTemplate = ensureOnlyVariables(
                ensureVariables(userMessageTemplate, "userMessageTemplate", "conversation", "toolCalls"),
                "userMessageTemplate",
                "conversation",
                "toolCalls");
        this.toolCallTemplate = ensureOnlyToolCallVariables(ensureVariables(
                getOrDefault(toolCallTemplate, DEFAULT_TOOL_CALL_TEMPLATE),
                "toolCallTemplate",
                "number",
                "name",
                "arguments"));
        this.retrievedContentTemplate =
                ToolCallPolicyUtils.retrievedContentTemplate(markRetrievedContent, retrievedContentTemplate);
        this.maxMessages = ensureGreaterThanZero(getOrDefault(maxMessages, DEFAULT_MAX_MESSAGES), "maxMessages");
        this.maxMessageLength =
                ensureGreaterThanZero(getOrDefault(maxMessageLength, DEFAULT_MAX_MESSAGE_LENGTH), "maxMessageLength");
        this.messageFilter = messageFilter != null ? messageFilter : ToolCallPolicyUtils::isNotToolResult;
        this.verdicts = List.copyOf(verdicts);
        this.responseFormat = responseFormat(verdicts);
    }

    /**
     * The review of each reviewed call, in the same order.
     *
     * @throws RuntimeException if the chat model fails, or its answer cannot be read or has no valid review of a call.
     */
    List<Review> review(ToolCallPolicyRequest request, List<Integer> reviewed) {
        ChatResponse response = chatModel.chat(chatRequest(request, reviewed));
        return reviews(response, request, reviewed);
    }

    /**
     * Like {@link #review(ToolCallPolicyRequest, List)}, without blocking: every failure completes the future.
     */
    CompletableFuture<List<Review>> reviewAsync(ToolCallPolicyRequest request, List<Integer> reviewed) {
        // possibly on the thread of a wrapped policy: the listeners of the chat model see this invocation
        CompletableFuture<ChatResponse> response = failOnThrow(() -> CurrentInvocation.callWith(
                request.invocationContext(), () -> chatModel.chatAsync(chatRequest(request, reviewed))));
        CompletableFuture<List<Review>> reviews = response.thenApply(answer -> reviews(answer, request, reviewed));
        propagateCancellation(reviews, response);
        return reviews;
    }

    private ChatRequest chatRequest(ToolCallPolicyRequest request, List<Integer> reviewed) {
        List<ChatMessage> conversation = new ArrayList<>(ToolCallPolicyUtils.conversationForReview(
                request, messageFilter, maxMessages, maxMessageLength, retrievedContentTemplate));
        AiMessage llmReply = (AiMessage) conversation.get(conversation.size() - 1);
        conversation.set(conversation.size() - 1, numbered(llmReply));
        Map<String, Object> variables = new HashMap<>();
        variables.put(
                "conversation",
                Json.toJson(DecisionModelInputUtils.transcript(conversation, "The reviewer")
                        .messages()));
        variables.put("toolCalls", toolCalls(request, reviewed, llmReply));
        ChatRequest.Builder chatRequest = ChatRequest.builder()
                .messages(
                        SystemMessage.from(instructions),
                        UserMessage.from(userMessageTemplate.apply(variables).text()));
        if (chatModel.supportedCapabilities().contains(RESPONSE_FORMAT_JSON_SCHEMA)) {
            chatRequest.responseFormat(responseFormat);
        }
        return chatRequest.build();
    }

    /**
     * The LLM response with the id of each call replaced by its number, by which the chat model answers: the ids of the
     * calls are not needed to review them, and an id such as {@code call_8} would be taken for a number.
     */
    private static AiMessage numbered(AiMessage llmReply) {
        List<ToolExecutionRequest> calls = new ArrayList<>();
        for (ToolExecutionRequest call : llmReply.toolExecutionRequests()) {
            calls.add(call.toBuilder().id(String.valueOf(calls.size() + 1)).build());
        }
        return AiMessage.from(calls);
    }

    /**
     * One line per reviewed call: its number in the LLM response, the tool, what the tool does, and the arguments.
     */
    private String toolCalls(ToolCallPolicyRequest request, List<Integer> reviewed, AiMessage llmReply) {
        List<String> lines = new ArrayList<>();
        for (int position : reviewed) {
            int number = ToolCallPolicyUtils.positionInLlmReply(request, position);
            ToolExecutionRequest call = llmReply.toolExecutionRequests().get(number - 1);
            AiServiceTool tool = request.toolByName(call.name());
            String description = (tool == null
                            || isNullOrBlank(tool.toolSpecification().description()))
                    ? "no description"
                    : tool.toolSpecification().description();
            Map<String, Object> variables = new HashMap<>();
            variables.put("number", number);
            variables.put("name", call.name());
            variables.put("description", description);
            variables.put("arguments", call.arguments() == null ? "" : call.arguments());
            lines.add(toolCallTemplate.apply(variables).text());
        }
        return String.join("\n", lines);
    }

    /**
     * The review of each reviewed call, in the same order.
     *
     * @throws IllegalStateException if the answer cannot be read or a call has no valid review.
     */
    private List<Review> reviews(ChatResponse response, ToolCallPolicyRequest request, List<Integer> reviewed) {
        String text = response == null || response.aiMessage() == null
                ? null
                : response.aiMessage().text();
        Map<Integer, Review> byNumber = parse(text);
        List<Review> reviews = new ArrayList<>();
        for (int position : reviewed) {
            int number = ToolCallPolicyUtils.positionInLlmReply(request, position);
            Review review = byNumber.get(number);
            if (review == null) {
                throw new IllegalStateException("The reviewer gave no valid review of call " + number + " in its answer"
                        + " of " + text.length() + " characters");
            }
            reviews.add(review);
        }
        return reviews;
    }

    /**
     * The reviews of the answer, by call number. The answer is untrusted: when it reviews a call more than once, the
     * strictest verdict counts, and a call number that is not a whole number counts for no call.
     */
    private Map<Integer, Review> parse(@Nullable String text) {
        if (isNullOrBlank(text) || text.indexOf('{') < 0 || text.lastIndexOf('}') < text.indexOf('{')) {
            throw new IllegalStateException("The answer of the reviewer is not JSON ("
                    + (text == null ? "no text" : text.length() + " characters") + ")");
        }
        Map<?, ?> answer = Json.fromJson(text.substring(text.indexOf('{'), text.lastIndexOf('}') + 1), Map.class);
        if (!(answer.get("reviews") instanceof List<?> reviews)) {
            throw new IllegalStateException(
                    "The answer of the reviewer has no reviews (" + text.length() + " characters)");
        }
        Map<Integer, Review> byNumber = new HashMap<>();
        for (Object item : reviews) {
            Integer number = (item instanceof Map<?, ?> map) ? callNumber(map.get("call")) : null;
            if (number != null
                    && item instanceof Map<?, ?> review
                    && review.get("verdict") instanceof String verdictText
                    && verdicts.contains(verdictText.strip().toUpperCase(Locale.ROOT))) {
                Object reason = review.get("reason");
                Review parsed = new Review(
                        verdictText.strip().toUpperCase(Locale.ROOT),
                        reason == null ? "" : reason.toString().strip());
                byNumber.merge(
                        number.intValue(),
                        parsed,
                        (first, second) ->
                                verdicts.indexOf(second.verdict()) > verdicts.indexOf(first.verdict()) ? second : first);
            }
        }
        return byNumber;
    }

    /**
     * The call number of a review: a whole number, also when the reviewer sent it as a string ({@code "1"}), as models
     * without JSON schema support often do; {@code null} otherwise.
     */
    private static @Nullable Integer callNumber(@Nullable Object call) {
        double value;
        if (call instanceof Number number) {
            value = number.doubleValue();
        } else if (call instanceof String text && WHOLE_NUMBER.matcher(text.strip()).matches()) {
            value = Integer.parseInt(text.strip());
        } else {
            return null;
        }
        return (value == Math.rint(value) && Math.abs(value) < Integer.MAX_VALUE) ? (int) value : null;
    }

    private static ResponseFormat responseFormat(List<String> verdicts) {
        return ResponseFormat.builder()
                .type(ResponseFormatType.JSON)
                .jsonSchema(JsonSchema.builder()
                        .name("ToolCallReviews")
                        .rootElement(JsonObjectSchema.builder()
                                .addProperty(
                                        "reviews",
                                        JsonArraySchema.builder()
                                                .items(JsonObjectSchema.builder()
                                                        .addIntegerProperty("call")
                                                        .addEnumProperty("verdict", verdicts)
                                                        .addStringProperty("reason")
                                                        .required("call", "verdict", "reason")
                                                        .additionalProperties(false)
                                                        .build())
                                                .build())
                                .required("reviews")
                                .additionalProperties(false)
                                .build())
                        .build())
                .build();
    }

    private static PromptTemplate ensureOnlyToolCallVariables(PromptTemplate template) {
        Map<String, Object> variables = new HashMap<>();
        TOOL_CALL_VARIABLES.forEach(variable -> variables.put(variable, variable));
        try {
            template.apply(variables);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "The toolCallTemplate can only use the variables " + TOOL_CALL_VARIABLES + ", but was: "
                            + template.template(),
                    e);
        }
        return template;
    }

    /**
     * Fails when {@code template} uses a variable other than {@code variables}, so that a typo fails when the policy or
     * the approver is built, not later, when a decision would fall back.
     */
    static PromptTemplate ensureOnlyVariables(PromptTemplate template, String name, String... variables) {
        Map<String, Object> values = new HashMap<>();
        for (String variable : variables) {
            values.put(variable, "");
        }
        try {
            template.apply(values);
        } catch (RuntimeException e) {
            List<String> allowed = Stream.of(variables)
                    .map(variable -> "{{" + variable + "}}")
                    .toList();
            throw new IllegalArgumentException(
                    "The " + name + " can only use the variables " + String.join(", ", allowed) + ", but was: "
                            + template.template(),
                    e);
        }
        return template;
    }

    static PromptTemplate ensureVariables(PromptTemplate template, String name, String... required) {
        for (String variable : required) {
            if (!template.template().contains("{{" + variable + "}}")) {
                throw new IllegalArgumentException(
                        "The " + name + " must contain {{" + variable + "}}, but was: " + template.template());
            }
        }
        return template;
    }
}
