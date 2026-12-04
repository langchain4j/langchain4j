package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.AiServiceTool;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * What a {@link ToolCallPolicy} gets to decide about one round of tool calls: the calls of one LLM response, the tools
 * they refer to, and the conversation so far.
 * <p>
 * AI Services create it for you. Build one yourself with {@link #builder()}, for example to unit-test your own policy.
 *
 * @since 1.25.0
 */
@Experimental
public final class ToolCallPolicyRequest {

    private final List<ToolExecutionRequest> toolExecutionRequests;
    private final Map<String, AiServiceTool> tools;
    private final List<RequestedToolCall> toolCalls;
    private final AiMessage aiMessage;
    private final List<ChatMessage> messages;
    private final InvocationContext invocationContext;
    private final @Nullable List<Integer> positionsInAiMessage;
    private final @Nullable UserMessage userMessageForReview;
    private final List<String> retrievedTextsForReview;
    private final @Nullable List<ToolExecutionRequest> callsOfTheTurn;

    private ToolCallPolicyRequest(Builder builder) {
        ensureNotEmpty(builder.toolExecutionRequests, "toolExecutionRequests");
        for (int i = 0; i < builder.toolExecutionRequests.size(); i++) {
            ensureNotNull(builder.toolExecutionRequests.get(i), "toolExecutionRequests[%s] cannot be null", i);
        }
        this.toolExecutionRequests = List.copyOf(builder.toolExecutionRequests);
        this.tools = toMapByName(builder.tools);
        this.toolCalls = toolExecutionRequests.stream()
                .map(call -> new RequestedToolCall(call, call.name() == null ? null : tools.get(call.name())))
                .toList();
        this.aiMessage = ensureNotNull(builder.aiMessage, "aiMessage");
        this.messages = copy(builder.messages);
        this.invocationContext = ensureNotNull(builder.invocationContext, "invocationContext");
        this.positionsInAiMessage = builder.positionsStillApply()
                ? positions(builder.positionsInAiMessage, toolExecutionRequests, aiMessage)
                : null;
        this.userMessageForReview = builder.userMessageForReview;
        this.retrievedTextsForReview = copy(builder.retrievedTextsForReview);
        this.callsOfTheTurn = builder.callsOfTheTurn == null ? null : List.copyOf(builder.callsOfTheTurn);
    }

    private static @Nullable List<Integer> positions(
            @Nullable List<Integer> positions, List<ToolExecutionRequest> calls, AiMessage aiMessage) {
        if (positions == null) {
            return null;
        }
        if (positions.size() != calls.size()) {
            throw new IllegalArgumentException("positionsInAiMessage must have one position per tool call");
        }
        int previous = -1;
        for (Integer position : positions) {
            if (position == null
                    || position <= previous
                    || position >= aiMessage.toolExecutionRequests().size()) {
                throw new IllegalArgumentException(
                        "positionsInAiMessage must be increasing positions of the tool calls of aiMessage");
            }
            previous = position;
        }
        return List.copyOf(positions);
    }

    /**
     * The position of each call of {@link #toolCalls()} among the calls of {@link #aiMessage()}, when known.
     */
    @Nullable
    List<Integer> positionsInAiMessage() {
        return positionsInAiMessage;
    }

    /**
     * The user message of the current turn as reviewers get it, when it differs from the stored one: the message as the
     * user wrote it, before retrieved content was added (see {@link #retrievedTextsForReview()}).
     */
    @Nullable
    UserMessage userMessageForReview() {
        return userMessageForReview;
    }

    /**
     * The texts retrieved for the user message of the current turn, which reviewers get marked as not written by the
     * user; empty when none.
     */
    List<String> retrievedTextsForReview() {
        return retrievedTextsForReview;
    }

    /**
     * The calls the LLM made in the current turn before {@link #aiMessage()}, as the tool loop saw them, when known:
     * the chat memory may no longer hold them all.
     */
    @Nullable
    List<ToolExecutionRequest> callsOfTheTurn() {
        return callsOfTheTurn;
    }

    private static Map<String, AiServiceTool> toMapByName(@Nullable Collection<AiServiceTool> tools) {
        if (tools == null) {
            return Map.of();
        }
        Map<String, AiServiceTool> toolsByName = new LinkedHashMap<>();
        int index = 0;
        for (AiServiceTool tool : tools) {
            ensureNotNull(tool, "tools[%s] cannot be null", index++);
            if (toolsByName.putIfAbsent(tool.name(), tool) != null) {
                throw new IllegalArgumentException("tools contains more than one tool named '" + tool.name() + "'");
            }
        }
        return Map.copyOf(toolsByName);
    }

    /**
     * Returns the tool calls of the round to decide about, in the order the LLM requested them. The arguments are the
     * ones the tool input guardrails left (a guardrail may have rewritten them), and calls a guardrail rejected are not
     * included.
     *
     * @return the calls, never empty. The list cannot be modified.
     */
    public List<RequestedToolCall> toolCalls() {
        return toolCalls;
    }

    /**
     * Returns the tool with the given name, for example to read its {@link AiServiceTool#toolSpecification()}.
     * <p>
     * The tools are the ones available to this round: the AI Service's own tools, the tools a tool provider gave for
     * this invocation, and the tools a tool search found so far. Calls of the built-in tool search tool itself never
     * reach a policy: they only search for tools.
     *
     * @param toolName the name of the tool, usually {@link RequestedToolCall#toolName()} of a call.
     * @return the tool, or {@code null} if this round has no tool with this name (for example when the LLM made up a
     * tool name).
     */
    public @Nullable AiServiceTool toolByName(String toolName) {
        return tools.get(ensureNotNull(toolName, "toolName"));
    }

    /**
     * Returns the LLM response that contains the tool calls, as the LLM sent it (with the arguments before any tool
     * input guardrail ran).
     */
    public AiMessage aiMessage() {
        return aiMessage;
    }

    /**
     * Returns the conversation before the LLM response, as kept in the chat memory.
     *
     * @return the messages; the list cannot be modified.
     */
    public List<ChatMessage> messages() {
        return messages;
    }

    /**
     * Returns the context of the AI Service invocation: the user message, the memory id, the method,
     * the invocation parameters and more.
     */
    public InvocationContext invocationContext() {
        return invocationContext;
    }

    /**
     * Returns a builder with the values of this request, for example to give a policy you wrap a request with only some
     * of the calls.
     * <p>
     * What AI Services add for the reviewing policies (such as the user message as the user wrote it, the content
     * retrieved for it, and the calls made earlier in the turn) is kept. The position of each call in the LLM response
     * is kept as long as the calls and the LLM response stay the same; when you change them, a reviewing policy matches
     * the calls with the calls of the LLM response by their ids.
     *
     * @return a new builder; changing it does not change this request.
     */
    public Builder toBuilder() {
        Builder builder = new Builder()
                .toolExecutionRequests(toolExecutionRequests)
                .tools(tools.values())
                .aiMessage(aiMessage)
                .messages(messages)
                .invocationContext(invocationContext)
                .userMessageForReview(userMessageForReview)
                .retrievedTextsForReview(retrievedTextsForReview)
                .callsOfTheTurn(callsOfTheTurn);
        if (positionsInAiMessage != null) {
            builder.positionsInAiMessage(positionsInAiMessage);
            builder.positionsFor(toolExecutionRequests, aiMessage);
        }
        return builder;
    }

    @Override
    public String toString() {
        return "ToolCallPolicyRequest{toolCalls=" + toolCalls + "}";
    }

    /**
     * Creates a builder for a {@link ToolCallPolicyRequest}.
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builds a {@link ToolCallPolicyRequest}.
     *
     * @since 1.25.0
     */
    @Experimental
    public static final class Builder {

        private List<ToolExecutionRequest> toolExecutionRequests;
        private Collection<AiServiceTool> tools;
        private AiMessage aiMessage;
        private List<ChatMessage> messages;
        private InvocationContext invocationContext;
        private List<Integer> positionsInAiMessage;
        private UserMessage userMessageForReview;
        private List<String> retrievedTextsForReview;
        private List<ToolExecutionRequest> callsOfTheTurn;
        private @Nullable List<ToolExecutionRequest> positionsForCalls;
        private @Nullable AiMessage positionsForAiMessage;

        private Builder() {}

        Builder positionsInAiMessage(List<Integer> positionsInAiMessage) {
            this.positionsInAiMessage = positionsInAiMessage;
            this.positionsForCalls = null;
            this.positionsForAiMessage = null;
            return this;
        }

        private void positionsFor(List<ToolExecutionRequest> calls, AiMessage aiMessage) {
            this.positionsForCalls = calls;
            this.positionsForAiMessage = aiMessage;
        }

        /**
         * Positions copied by {@link ToolCallPolicyRequest#toBuilder()} apply only to the calls and the LLM response
         * they were copied with.
         */
        private boolean positionsStillApply() {
            return positionsForCalls == null
                    || (positionsForCalls.equals(toolExecutionRequests) && positionsForAiMessage.equals(aiMessage));
        }

        Builder userMessageForReview(@Nullable UserMessage userMessageForReview) {
            this.userMessageForReview = userMessageForReview;
            return this;
        }

        Builder retrievedTextsForReview(@Nullable List<String> retrievedTextsForReview) {
            this.retrievedTextsForReview = retrievedTextsForReview;
            return this;
        }

        Builder callsOfTheTurn(@Nullable List<ToolExecutionRequest> callsOfTheTurn) {
            this.callsOfTheTurn = callsOfTheTurn;
            return this;
        }

        /**
         * Sets the tool calls to decide about, as the LLM requested them ({@link AiMessage#toolExecutionRequests()}).
         * Required, must not be empty. {@link ToolCallPolicyRequest#toolCalls()} returns them with their tools.
         */
        public Builder toolExecutionRequests(List<ToolExecutionRequest> toolExecutionRequests) {
            this.toolExecutionRequests = toolExecutionRequests;
            return this;
        }

        /**
         * Sets the tools available to the round, which {@link ToolCallPolicyRequest#toolByName(String)} looks up by
         * name. Optional: without it, {@code toolByName(String)} returns {@code null} for every name. Two tools must
         * not have the same name.
         */
        public Builder tools(Collection<AiServiceTool> tools) {
            this.tools = tools;
            return this;
        }

        /**
         * Sets the LLM response that contains the tool calls. Required.
         */
        public Builder aiMessage(AiMessage aiMessage) {
            this.aiMessage = aiMessage;
            return this;
        }

        /**
         * Sets the conversation before the LLM response. Optional: an empty list when not set.
         */
        public Builder messages(List<ChatMessage> messages) {
            this.messages = messages;
            return this;
        }

        /**
         * Sets the context of the AI Service invocation. Required.
         */
        public Builder invocationContext(InvocationContext invocationContext) {
            this.invocationContext = invocationContext;
            return this;
        }

        /**
         * Builds the request.
         *
         * @throws IllegalArgumentException if {@code toolExecutionRequests} is not set, is empty or contains
         *                                  {@code null}, if {@code aiMessage} or {@code invocationContext} is not set,
         *                                  or if {@code tools} contains {@code null} or two tools with the same name.
         */
        public ToolCallPolicyRequest build() {
            return new ToolCallPolicyRequest(this);
        }
    }
}
