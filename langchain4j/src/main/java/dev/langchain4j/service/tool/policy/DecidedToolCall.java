package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A tool call of an LLM response that suspended an AI Service invocation and that was already decided before the
 * suspension: by the tool call policy, by a {@link ToolCallApprover} or by a tool input guardrail. Its
 * {@link #status()} says what was decided:
 * <ul>
 *     <li>{@link Status#ALLOWED} and {@link Status#APPROVED}: the call runs when the invocation resumes. It has
 *     <b>not</b> run yet.</li>
 *     <li>{@link Status#DENIED}, {@link Status#REJECTED} and {@link Status#BLOCKED_BY_GUARDRAIL}: the call never runs;
 *     the LLM gets {@link #toolResultText()} as the tool result of the call when the invocation resumes.</li>
 * </ul>
 * The calls that still wait for a decision are {@link PendingToolCall}s. Both kinds are {@link ToolCallWithStatus}.
 * <p>
 * AI Services create it for you. Build one yourself with {@link #builder()}, for example to test the code that shows
 * the calls of a suspended invocation to a user.
 *
 * @since 1.25.0
 */
@Experimental
public final class DecidedToolCall implements ToolCallWithStatus {

    private final ToolExecutionRequest toolExecutionRequest;
    private final Status status;
    private final @Nullable String toolResultText;
    private final @Nullable String toolSource;

    private DecidedToolCall(Builder builder) {
        this.toolExecutionRequest = ensureNotNull(builder.toolExecutionRequest, "toolExecutionRequest");
        this.status = ensureNotNull(builder.status, "status");
        this.toolResultText = validateResultText(builder.toolResultText, status);
        this.toolSource = builder.toolSource;
    }

    private static @Nullable String validateResultText(@Nullable String toolResultText, Status status) {
        return switch (status) {
            case DENIED, REJECTED ->
                ensureNotBlank(toolResultText, "toolResultText cannot be null or blank when status is %s", status);
            case BLOCKED_BY_GUARDRAIL ->
                ensureNotNull(toolResultText, "toolResultText cannot be null when status is %s", status);
            case ALLOWED, APPROVED -> {
                if (toolResultText != null) {
                    throw new IllegalArgumentException("toolResultText must be null when status is " + status);
                }
                yield null;
            }
            case APPROVAL_REQUIRED ->
                throw new IllegalArgumentException(
                        "A DecidedToolCall cannot have the status APPROVAL_REQUIRED: use a PendingToolCall for a call"
                                + " that waits for a decision");
        };
    }

    /**
     * Where the tool of the call came from when the invocation was suspended (see {@code ToolApprovalMarker.toolSourceId}),
     * so that a resume runs the call with the tool that was decided about; {@code null} when not known.
     */
    @Nullable
    String toolSource() {
        return toolSource;
    }

    @Override
    public ToolExecutionRequest toolExecutionRequest() {
        return toolExecutionRequest;
    }

    /**
     * Returns what was decided about the call: any {@link Status} except {@link Status#APPROVAL_REQUIRED}.
     */
    @Override
    public Status status() {
        return status;
    }

    /**
     * Returns the text the LLM gets as the tool result of the call, instead of running it.
     *
     * @return for a {@link Status#DENIED} call, the tool call policy's text; for a {@link Status#REJECTED} call,
     * the approver's text; for a {@link Status#BLOCKED_BY_GUARDRAIL} call, the guardrail's failure message;
     * {@code null} for an {@link Status#ALLOWED} or {@link Status#APPROVED} call, which runs.
     */
    public @Nullable String toolResultText() {
        return toolResultText;
    }

    /**
     * Creates a builder for a {@link DecidedToolCall}.
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof DecidedToolCall that)) return false;
        return toolExecutionRequest.equals(that.toolExecutionRequest)
                && status == that.status
                && Objects.equals(toolResultText, that.toolResultText)
                && Objects.equals(toolSource, that.toolSource);
    }

    @Override
    public int hashCode() {
        return Objects.hash(toolExecutionRequest, status, toolResultText, toolSource);
    }

    @Override
    public String toString() {
        return "DecidedToolCall{toolExecutionRequest=" + toolExecutionRequest
                + ", status=" + status
                + ", toolResultText=" + (toolResultText == null ? null : "\"" + toolResultText + "\"")
                + ", toolSource=" + (toolSource == null ? null : "\"" + toolSource + "\"")
                + "}";
    }

    /**
     * Builds a {@link DecidedToolCall}.
     *
     * @since 1.25.0
     */
    @Experimental
    public static final class Builder {

        private ToolExecutionRequest toolExecutionRequest;
        private Status status;
        private String toolResultText;
        private String toolSource;

        private Builder() {}

        Builder toolSource(@Nullable String toolSource) {
            this.toolSource = toolSource;
            return this;
        }

        /**
         * Sets the tool call. Required.
         */
        public Builder toolExecutionRequest(ToolExecutionRequest toolExecutionRequest) {
            this.toolExecutionRequest = toolExecutionRequest;
            return this;
        }

        /**
         * Sets what was decided about the call. Required; any {@link Status} except {@link Status#APPROVAL_REQUIRED}.
         */
        public Builder status(Status status) {
            this.status = status;
            return this;
        }

        /**
         * Sets the text the LLM gets as the tool result of the call, instead of running it. Required (not blank) for
         * {@link Status#DENIED} and {@link Status#REJECTED}, required (not {@code null}) for
         * {@link Status#BLOCKED_BY_GUARDRAIL}, and must not be set for {@link Status#ALLOWED} and
         * {@link Status#APPROVED}.
         */
        public Builder toolResultText(@Nullable String toolResultText) {
            this.toolResultText = toolResultText;
            return this;
        }

        /**
         * Builds the decided tool call.
         *
         * @throws IllegalArgumentException if {@code toolExecutionRequest} or {@code status} is not set, if the status
         *                                  is {@link Status#APPROVAL_REQUIRED}, or if {@code toolResultText} does not fit
         *                                  the status.
         */
        public DecidedToolCall build() {
            return new DecidedToolCall(this);
        }
    }
}
