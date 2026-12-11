package dev.langchain4j.service;

import static dev.langchain4j.internal.Utils.copy;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolCallApprover;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Represents the result of an AI Service invocation.
 * It contains actual content (LLM response) and additional information associated with it,
 * such as:
 * <pre>
 * - Aggregate {@link TokenUsage} over all calls to the {@link ChatModel}
 * - {@link FinishReason} of the final {@link ChatResponse}
 * - sources ({@link Content}s) retrieved during RAG retrieval
 * - all executed tools (both requests and results)
 * - all intermediate {@link ChatResponse}s
 * - final {@link ChatResponse}
 * </pre>
 *
 * @param <T> The type of the content. Can be of any return type supported by AI Services,
 *            such as String, Enum, MyCustomPojo, etc.
 */
public class Result<T> {

    private final T content;
    private final TokenUsage tokenUsage;
    private final List<Content> sources;
    private final FinishReason finishReason;
    private final List<ToolExecution> toolExecutions;
    private final List<ChatResponse> intermediateResponses;
    private final ChatResponse finalResponse;
    private final ToolApprovalRequest toolApprovalRequest;

    /**
     * @since 1.2.0
     */
    public Result(ResultBuilder<T> builder) {
        this.content = builder.content;
        this.tokenUsage = builder.tokenUsage;
        this.sources = copy(builder.sources);
        this.finishReason = builder.finishReason;
        this.toolExecutions = copy(builder.toolExecutions);
        this.intermediateResponses = copy(builder.intermediateResponses);
        this.finalResponse = builder.finalResponse;
        this.toolApprovalRequest = builder.toolApprovalRequest;
    }

    public Result(
            T content,
            TokenUsage tokenUsage,
            List<Content> sources,
            FinishReason finishReason,
            List<ToolExecution> toolExecutions) {
        this.content = content;
        this.tokenUsage = tokenUsage;
        this.sources = copy(sources);
        this.finishReason = finishReason;
        this.toolExecutions = copy(toolExecutions);
        this.intermediateResponses = List.of();
        this.finalResponse = null;
        this.toolApprovalRequest = null;
    }

    public static <T> ResultBuilder<T> builder() {
        return new ResultBuilder<>();
    }

    /**
     * Returns the answer of the AI Service, as the method's return type asks for it. {@code null} when the invocation
     * was suspended because tool calls wait for approval (see {@link #toolApprovalRequest()}).
     */
    public T content() {
        return content;
    }

    /**
     * Returns aggregate token usage over all calls to the {@link ChatModel}.
     * <p>
     * When an invocation was suspended because tool calls wait for approval, the result of the resume reports only
     * the calls that the resume made: the usage of the calls before the suspension is in the result of the suspended
     * invocation.
     */
    public TokenUsage tokenUsage() {
        return tokenUsage;
    }

    /**
     * Returns all sources returned during RAG retrieval.
     */
    public List<Content> sources() {
        return sources;
    }

    /**
     * Returns finish reason of the final {@link ChatModel} response (taken from {@link #finalResponse()}). When the
     * invocation suspended because tool calls wait for approval, it is {@link FinishReason#TOOL_EXECUTION}.
     */
    public FinishReason finishReason() {
        return finishReason;
    }

    /**
     * Returns all tool executions that happened during AI Service invocation.
     * <p>
     * A call that the tool call policy denied, that the automatic tool call approver or your application rejected, or
     * that still waits for approval is not listed. The {@link ToolCallDecidedEvent} reports the calls that were
     * decided.
     */
    public List<ToolExecution> toolExecutions() {
        return toolExecutions;
    }

    /**
     * Returns all intermediate chat responses that were returned by the {@link ChatModel}.
     * All of these responses contain {@link ToolExecutionRequest}s.
     *
     * @since 1.2.0
     */
    public List<ChatResponse> intermediateResponses() {
        return intermediateResponses;
    }

    /**
     * Returns final chat response returned by the {@link ChatModel}.
     * This response does not contain {@link ToolExecutionRequest}s.
     * <p>
     * It is {@code null} when the invocation was suspended because a tool call requires approval (see
     * {@link #toolApprovalRequest()}): there is no final answer yet, and the response with the tool calls is the last
     * of the {@link #intermediateResponses()}.
     *
     * @since 1.2.0
     */
    public ChatResponse finalResponse() {
        return finalResponse;
    }

    /**
     * Returns the tool calls that wait for approval when the invocation was suspended.
     * <p>
     * When a tool call the LLM made must be approved (see {@link Tool#requiresApproval()} and
     * {@link AiServices#toolCallPolicy(ToolCallPolicy)}), and no automatic tool call approver approved or rejected it
     * (see {@link AiServices#toolCallApprover(ToolCallApprover)}), the AI Service does not run the calls of that LLM
     * response. It ends the invocation with this result instead: {@link #content()} and {@link #finalResponse()} are
     * {@code null}, {@link #finishReason()} is {@link FinishReason#TOOL_EXECUTION}, the response with the tool calls is
     * the last of the {@link #intermediateResponses()}, and this method returns the pending calls. Let
     * your application approve or reject them, then continue the conversation with the resume method of the AI
     * Service, which takes the {@link ToolApprovalResponse}.
     *
     * @return the calls that wait for approval, or {@code null} when the invocation did not suspend.
     * @since 1.25.0
     */
    @Experimental
    public @Nullable ToolApprovalRequest toolApprovalRequest() {
        return toolApprovalRequest;
    }

    public static class ResultBuilder<T> {

        private T content;
        private TokenUsage tokenUsage;
        private List<Content> sources;
        private FinishReason finishReason;
        private List<ToolExecution> toolExecutions;
        private List<ChatResponse> intermediateResponses;
        private ChatResponse finalResponse;
        private ToolApprovalRequest toolApprovalRequest;

        ResultBuilder() {}

        public ResultBuilder<T> content(T content) {
            this.content = content;
            return this;
        }

        public ResultBuilder<T> tokenUsage(TokenUsage tokenUsage) {
            this.tokenUsage = tokenUsage;
            return this;
        }

        public ResultBuilder<T> sources(List<Content> sources) {
            this.sources = sources;
            return this;
        }

        public ResultBuilder<T> finishReason(FinishReason finishReason) {
            this.finishReason = finishReason;
            return this;
        }

        public ResultBuilder<T> toolExecutions(List<ToolExecution> toolExecutions) {
            this.toolExecutions = toolExecutions;
            return this;
        }

        /**
         * @since 1.2.0
         */
        public ResultBuilder<T> intermediateResponses(List<ChatResponse> intermediateResponses) {
            this.intermediateResponses = intermediateResponses;
            return this;
        }

        /**
         * @since 1.2.0
         */
        public ResultBuilder<T> finalResponse(ChatResponse finalResponse) {
            this.finalResponse = finalResponse;
            return this;
        }

        /**
         * Sets the tool calls that wait for approval (see {@link Result#toolApprovalRequest()}).
         *
         * @param toolApprovalRequest the calls that wait for approval; {@code null} when the invocation did not suspend.
         * @return this builder
         * @since 1.25.0
         */
        @Experimental
        public ResultBuilder<T> toolApprovalRequest(@Nullable ToolApprovalRequest toolApprovalRequest) {
            this.toolApprovalRequest = toolApprovalRequest;
            return this;
        }

        public Result<T> build() {
            return new Result<>(this);
        }
    }
}
