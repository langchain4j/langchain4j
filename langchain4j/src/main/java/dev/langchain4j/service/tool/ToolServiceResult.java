package dev.langchain4j.service.tool;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.service.tool.loop.ToolLoopContexts;
import dev.langchain4j.service.tool.loop.ToolLoopRequest;
import dev.langchain4j.service.tool.loop.ToolLoopResult;
import dev.langchain4j.service.tool.loop.ToolLoopRunner;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import org.jspecify.annotations.Nullable;

@Internal
public class ToolServiceResult {

    private final List<ChatResponse> intermediateResponses;
    private final ChatResponse finalResponse;
    private final List<ToolExecution> toolExecutions;
    private final TokenUsage aggregateTokenUsage;
    private final boolean immediateToolReturn;
    private final List<ChatMessage> messages;
    private final ChatRequest lastChatRequest;
    private final ToolApprovalRequest toolApprovalRequest;
    private final List<ToolExecution> lastRoundToolExecutions;
    private final ToolServiceContext toolServiceContext;
    private final ToolLoopResult.@Nullable ReturnedImmediately immediateResult;
    private final @Nullable RepromptSource repromptSource;

    private record RepromptSource(ToolLoopRequest request, ToolLoopResult result) {}

    /**
     * @since 1.2.0
     */
    public ToolServiceResult(Builder builder) {
        this.intermediateResponses = copy(builder.intermediateResponses);
        this.finalResponse = ensureNotNull(builder.finalResponse, "finalResponse");
        this.toolExecutions = ensureNotNull(builder.toolExecutions, "toolExecutions");
        this.aggregateTokenUsage = builder.aggregateTokenUsage;
        this.immediateToolReturn = builder.immediateToolReturn;
        this.messages = copy(builder.messages);
        this.lastChatRequest = builder.lastChatRequest;
        this.toolApprovalRequest = builder.toolApprovalRequest;
        // an integration that runs its own tool loop may not tell them: every tool execution then counts for an
        // immediate return, as it did before they were told
        this.lastRoundToolExecutions = (builder.lastRoundToolExecutions != null)
                ? copy(builder.lastRoundToolExecutions)
                : (builder.immediateToolReturn ? copy(this.toolExecutions) : List.of());
        this.toolServiceContext = builder.toolServiceContext;
        this.immediateResult = builder.immediateResult;
        this.repromptSource = builder.repromptSource;
    }

    /**
     * @deprecated Please use {@link #ToolServiceResult(Builder)} instead
     */
    @Deprecated(since = "1.2.0")
    public ToolServiceResult(ChatResponse chatResponse,
                             List<ToolExecution> toolExecutions) {
        this.intermediateResponses = List.of();
        this.finalResponse = ensureNotNull(chatResponse, "chatResponse");
        this.toolExecutions = ensureNotNull(toolExecutions, "toolExecutions");
        this.aggregateTokenUsage = chatResponse.tokenUsage();
        this.immediateToolReturn = false;
        this.messages = List.of();
        this.lastChatRequest = null;
        this.toolApprovalRequest = null;
        this.lastRoundToolExecutions = List.of();
        this.toolServiceContext = null;
        this.immediateResult = null;
        this.repromptSource = null;
    }

    /**
     * The suspended round when the invocation was suspended because a tool call requires approval: then no call of the last
     * LLM response ran, and {@link #finalResponse()} is the response with the calls.
     *
     * @return the suspended round, or {@code null} when the invocation did not suspend
     * @since 1.25.0
     */
    public @Nullable ToolApprovalRequest toolApprovalRequest() {
        return toolApprovalRequest;
    }

    /**
     * @since 1.2.0
     */
    public List<ChatResponse> intermediateResponses() {
        return intermediateResponses;
    }

    /**
     * @since 1.2.0
     */
    public ChatResponse finalResponse() {
        return finalResponse;
    }

    /**
     * @since 1.2.0
     */
    public ChatResponse aggregateResponse() {
        return ChatResponse.builder()
                .aiMessage(finalResponse.aiMessage())
                .metadata(finalResponse.metadata().toBuilder()
                        .tokenUsage(aggregateTokenUsage)
                        .build())
                .build();
    }

    /**
     * @deprecated Please use {@link #aggregateResponse()} instead for clarity
     */
    @Deprecated(since = "1.2.0")
    public ChatResponse chatResponse() {
        return aggregateResponse();
    }

    public List<ToolExecution> toolExecutions() {
        return toolExecutions;
    }

    /**
     * @since 1.2.0
     */
    public TokenUsage aggregateTokenUsage() {
        return aggregateTokenUsage;
    }

    /**
     * @since 1.4.0
     */
    public boolean immediateToolReturn() {
        return immediateToolReturn;
    }

    /**
     * The tool executions of the LLM response that ended the loop, when the loop ended with an immediate return (see
     * {@link #immediateToolReturn()}): the immediate-return rule is applied to the tool calls of each LLM response, so
     * these are the executions whose results are returned. {@link #toolExecutions()} also has the ones of the earlier
     * rounds. Empty when the loop did not end with an immediate return. A result that an integration built without
     * them has all its {@link #toolExecutions()} here when it ended with an immediate return.
     *
     * @since 1.26.0
     */
    public List<ToolExecution> lastRoundToolExecutions() {
        return lastRoundToolExecutions;
    }

    /**
     * The context of the tools when the loop ended, which also has the tools that a dynamic {@link ToolProvider} or
     * a tool search added after the first LLM response. {@code null} when the result was not created by the tool
     * loop of the {@link ToolService}.
     *
     * @since 1.26.0
     */
    public @Nullable ToolServiceContext toolServiceContext() {
        return toolServiceContext;
    }

    /**
     * The conversation the tool loop ended with (the messages sent, every tool round trip and the final response),
     * when the AI Service has no chat memory. Empty when it has one: the chat memory holds the conversation then.
     *
     * @since 1.23.0
     */
    public List<ChatMessage> messages() {
        return messages;
    }

    /**
     * The last request the tool loop sent to the model, whose response is {@link #finalResponse()}: its messages
     * include the tool calls and tool results of all rounds. {@code null} when the loop sent no request, because the
     * response of the call that started the loop had no tool calls.
     *
     * @since 1.23.0
     */
    public ChatRequest lastChatRequest() {
        return lastChatRequest;
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == this) return true;
        if (obj == null || obj.getClass() != this.getClass()) return false;
        var that = (ToolServiceResult) obj;
        return Objects.equals(this.intermediateResponses, that.intermediateResponses)
                && Objects.equals(this.finalResponse, that.finalResponse)
                && Objects.equals(this.toolExecutions, that.toolExecutions)
                && Objects.equals(this.aggregateTokenUsage, that.aggregateTokenUsage)
                && Objects.equals(this.immediateToolReturn, that.immediateToolReturn)
                && Objects.equals(this.messages, that.messages)
                && Objects.equals(this.lastChatRequest, that.lastChatRequest)
                && Objects.equals(this.toolApprovalRequest, that.toolApprovalRequest)
                && Objects.equals(this.lastRoundToolExecutions, that.lastRoundToolExecutions)
                && Objects.equals(this.toolServiceContext, that.toolServiceContext);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                intermediateResponses,
                finalResponse,
                toolExecutions,
                aggregateTokenUsage,
                immediateToolReturn,
                messages,
                lastChatRequest,
                toolApprovalRequest,
                lastRoundToolExecutions,
                toolServiceContext);
    }

    @Override
    public String toString() {
        return "ToolServiceResult{" +
                "intermediateResponses=" + intermediateResponses +
                ", finalResponse=" + finalResponse +
                ", toolExecutions=" + toolExecutions +
                ", aggregateTokenUsage=" + aggregateTokenUsage +
                ", immediateToolReturn=" + immediateToolReturn +
                ", messages=" + messages +
                ", lastChatRequest=" + lastChatRequest +
                ", toolApprovalRequest=" + toolApprovalRequest +
                ", lastRoundToolExecutions=" + lastRoundToolExecutions +
                ", toolServiceContext=" + toolServiceContext +
                '}';
    }

    /**
     * Uses the runner result's return behavior, falling back to the available tool context for legacy results.
     *
     * @since 1.26.0
     */
    public ReturnBehavior returnBehavior(String toolName, ToolServiceContext initialTools) {
        if (immediateResult != null) {
            return immediateResult.returnBehavior(toolName);
        }
        var tools = (toolServiceContext != null) ? toolServiceContext : initialTools;
        return tools.returnBehavior(toolName);
    }

    /**
     * Builds the request for a guardrail reprompt that reuses the original invocation's tools.
     * Results built by older integrations have no runner state to reuse.
     *
     * @deprecated Temporary bridge for legacy results. Use {@link ToolLoopRunner#run} with
     * {@link ToolLoopRequest.Builder#firstResponse(ChatResponse) firstResponse}
     * and {@link ToolLoopRequest.Builder#reusingToolsOf(ToolLoopResult) reusingToolsOf}
     * to reuse the original runner result. This method will be removed when frameworks migrate to the runner.
     * @since 1.26.0
     */
    @Deprecated(since = "1.26.0", forRemoval = true)
    public Optional<ToolLoopRequest> buildRepromptRequest(ChatResponse response, List<ChatMessage> messages) {
        return Optional.ofNullable(repromptSource)
                .map(source -> ToolLoopContexts.withoutBridgeInputs(source.request())
                        .firstRequest(null)
                        .resume(null)
                        .firstResponse(response)
                        .messages(messages)
                        .chatMemory(null)
                        .userMessageForModel(null)
                        .staticToolResolver(null)
                        .reusingToolsOf(source.result())
                        .build());
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private List<ChatResponse> intermediateResponses;
        private ChatResponse finalResponse;
        private List<ToolExecution> toolExecutions;
        private TokenUsage aggregateTokenUsage;
        private boolean immediateToolReturn;
        private List<ChatMessage> messages;
        private ChatRequest lastChatRequest;
        private ToolApprovalRequest toolApprovalRequest;
        private @Nullable List<ToolExecution> lastRoundToolExecutions;
        private ToolServiceContext toolServiceContext;
        private ToolLoopResult.@Nullable ReturnedImmediately immediateResult;
        private @Nullable RepromptSource repromptSource;

        Builder immediateResult(ToolLoopResult.ReturnedImmediately result) {
            this.immediateResult = result;
            return this;
        }

        Builder repromptSource(ToolLoopRequest request, ToolLoopResult result) {
            this.repromptSource = new RepromptSource(request, result);
            return this;
        }

        public Builder intermediateResponses(List<ChatResponse> intermediateResponses) {
            this.intermediateResponses = intermediateResponses;
            return this;
        }

        public Builder finalResponse(ChatResponse finalResponse) {
            this.finalResponse = finalResponse;
            return this;
        }

        public Builder toolExecutions(List<ToolExecution> toolExecutions) {
            this.toolExecutions = toolExecutions;
            return this;
        }

        public Builder aggregateTokenUsage(TokenUsage aggregateTokenUsage) {
            this.aggregateTokenUsage = aggregateTokenUsage;
            return this;
        }

        public Builder immediateToolReturn(boolean immediateToolReturn) {
            this.immediateToolReturn = immediateToolReturn;
            return this;
        }

        /**
         * @since 1.23.0
         */
        public Builder messages(List<ChatMessage> messages) {
            this.messages = messages;
            return this;
        }

        /**
         * @since 1.23.0
         */
        public Builder lastChatRequest(ChatRequest lastChatRequest) {
            this.lastChatRequest = lastChatRequest;
            return this;
        }

        /**
         * @since 1.25.0
         */
        public Builder toolApprovalRequest(@Nullable ToolApprovalRequest toolApprovalRequest) {
            this.toolApprovalRequest = toolApprovalRequest;
            return this;
        }

        /**
         * @param lastRoundToolExecutions the tool executions of the LLM response that ended the loop; {@code null}
         *                                when the integration does not know them: then all
         *                                {@link #toolExecutions(List)} count when the loop ended with an immediate
         *                                return, as they did before 1.26.0
         * @since 1.26.0
         */
        public Builder lastRoundToolExecutions(@Nullable List<ToolExecution> lastRoundToolExecutions) {
            this.lastRoundToolExecutions = lastRoundToolExecutions;
            return this;
        }

        /**
         * @since 1.26.0
         */
        public Builder toolServiceContext(@Nullable ToolServiceContext toolServiceContext) {
            this.toolServiceContext = toolServiceContext;
            return this;
        }

        public ToolServiceResult build() {
            return new ToolServiceResult(this);
        }
    }
}
