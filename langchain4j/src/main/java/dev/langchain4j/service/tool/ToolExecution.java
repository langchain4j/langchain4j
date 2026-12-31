package dev.langchain4j.service.tool;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.invocation.InvocationContext;
import org.jspecify.annotations.Nullable;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

/**
 * Represents the execution of a tool, including the request and the result.
 */
public class ToolExecution {

    private final ToolExecutionRequest request;
    private final ToolExecutionResult result;
    private final LocalDateTime startTime;
    private final LocalDateTime finishTime;
    private final InvocationContext invocationContext;
    private final boolean isResultReplaced;

    private ToolExecution(Builder builder) {
        this.request = ensureNotNull(builder.request, "request");
        this.result = ensureNotNull(builder.result, "result");
        this.startTime = builder.startTime;
        this.finishTime = builder.finishTime;
        this.invocationContext = ensureNotNull(builder.invocationContext, "invocationContext");
        this.isResultReplaced = builder.isResultReplaced;
    }

    /**
     * Returns the request of the tool execution.
     *
     * @return the request of the tool execution.
     */
    public ToolExecutionRequest request() {
        return request;
    }

    /**
     * Returns the tool execution result as text.
     *
     * @return the result of the tool execution.
     * @throws IllegalStateException if the result contains non-text or multiple content elements.
     *                               Use {@link #resultContents()} instead.
     * @see #resultContents()
     * @see #resultObject()
     */
    public String result() {
        return result.resultText();
    }

    /**
     * Returns the contents of the tool execution result.
     * When the result is a text, the list contains a single {@link TextContent}.
     * When a tool output guardrail rewrote or rejected the result, these are the contents after the guardrail:
     * see {@link #isResultReplaced()}.
     *
     * @return the contents.
     * @see #result()
     * @see #resultObject()
     * @since 1.13.0
     */
    public List<Content> resultContents() {
        return result.resultContents();
    }

    /**
     * Returns the tool execution result as object.
     * This object is the actual value returned by the tool.
     *
     * @return the result of the tool execution, or {@code null} when the tool returned none, and when a tool output
     *         guardrail rewrote or rejected the result (the object no longer matches what the LLM sees):
     *         {@link #isResultReplaced()} tells the two apart
     * @see #result()
     */
    public @Nullable Object resultObject() {
        return result.result();
    }

    /**
     * Returns the attributes associated with the tool execution.
     * Attributes can be set by the tool itself or, in case of MCP tools,
     * originate from the {@code _meta} field of the tool call response.
     * They are not part of the content sent to the LLM: see {@link ToolExecutionResultMessage#attributes()}.
     *
     * @return an unmodifiable map of attributes, or an empty map if none were set.
     * @since 1.19.0
     */
    public Map<String, Object> attributes() {
        return result.attributes();
    }

    /**
     * Indicates whether the tool execution result represents an error.
     */
    public boolean hasFailed() {
        return result.isError();
    }

    /**
     * Returns the time when the tool execution started, or {@code null} if not recorded.
     */
    public LocalDateTime startTime() {
        return startTime;
    }

    /**
     * Returns the time when the tool execution finished, or {@code null} if not recorded.
     */
    public LocalDateTime finishTime() {
        return finishTime;
    }

    /**
     * Returns the duration of the tool execution, or {@code null} if timing was not recorded.
     */
    public Duration duration() {
        if (startTime == null || finishTime == null) {
            return null;
        }
        return Duration.between(startTime, finishTime);
    }

    /**
     * Returns the invocation context of the tool execution.
     */
    public InvocationContext invocationContext() {
        return invocationContext;
    }

    /**
     * Whether a tool output guardrail replaced the result of a tool that ran: with a rewrite, or with the message of a
     * non-fatal failure. {@link #resultObject()} then no longer holds the object the tool returned (it is dropped,
     * since it does not match what the LLM sees), even when the tool returned one. That is also the case when an output
     * guardrail rewrote the error result of a tool that failed on its own.
     * <p>
     *     {@code false} when no guardrail replaced the result (also for a tool that failed on its own and whose error
     *     result was sent as it is), and when an input guardrail rejected the call (the tool did not run, and
     *     {@link #hasFailed()} is {@code true}). A fatal guardrail failure gives no execution.
     * </p>
     *
     * @return whether a tool output guardrail replaced the result of the tool
     * @since 1.25.0
     */
    @Experimental
    public boolean isResultReplaced() {
        return isResultReplaced;
    }

    @Override
    public boolean equals(final Object object) {
        if (this == object) return true;
        if (object == null || getClass() != object.getClass()) return false;
        ToolExecution that = (ToolExecution) object;
        return Objects.equals(request, that.request)
                && Objects.equals(result, that.result)
                && Objects.equals(startTime, that.startTime)
                && Objects.equals(finishTime, that.finishTime)
                && (isResultReplaced == that.isResultReplaced);
    }

    @Override
    public int hashCode() {
        return Objects.hash(request, result, startTime, finishTime, isResultReplaced);
    }

    @Override
    public String toString() {
        return "ToolExecution{" +
                "request=" + request +
                ", result=" + result +
                ", startTime=" + startTime +
                ", finishTime=" + finishTime +
                ", isResultReplaced=" + isResultReplaced +
                '}';
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {

        private ToolExecutionRequest request;
        private ToolExecutionResult result;
        private LocalDateTime startTime;
        private LocalDateTime finishTime;
        private InvocationContext invocationContext;
        private boolean isResultReplaced;

        private Builder() {
        }

        public Builder request(ToolExecutionRequest request) {
            this.request = request;
            return this;
        }

        public Builder result(ToolExecutionResult result) {
            this.result = result;
            return this;
        }

        public Builder startTime(LocalDateTime startTime) {
            this.startTime = startTime;
            return this;
        }

        public Builder finishTime(LocalDateTime finishTime) {
            this.finishTime = finishTime;
            return this;
        }

        public Builder invocationContext(InvocationContext invocationContext) {
            this.invocationContext = invocationContext;
            return this;
        }

        /**
         * Sets whether a tool output guardrail replaced the result of the tool. {@code false} by default. A framework
         * that runs its own tool loop passes {@code GuardedToolExecution.isResultReplaced()}.
         *
         * @param isResultReplaced whether a tool output guardrail replaced the result of the tool
         * @return this builder
         * @see ToolExecution#isResultReplaced()
         * @since 1.25.0
         */
        @Experimental
        public Builder resultReplaced(boolean isResultReplaced) {
            this.isResultReplaced = isResultReplaced;
            return this;
        }

        /**
         * @deprecated Please use {@link #result(ToolExecutionResult)} instead
         */
        @Deprecated(since = "1.5.0")
        public Builder result(String result) {
            this.result = ToolExecutionResult.builder()
                    .resultText(result)
                    .build();
            return this;
        }

        public ToolExecution build() {
            return new ToolExecution(this);
        }
    }
}
