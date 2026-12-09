package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A tool call of an LLM response that suspended an AI Service invocation and that waits for a decision: its status is
 * always {@link Status#APPROVAL_REQUIRED}. Your application approves or rejects it when it resumes the invocation (see
 * {@link ToolApprovalRequest#pendingToolCalls()}), and a {@link ToolCallApprover} may decide about it before
 * that (see {@link ToolCallApproverRequest#pendingToolCalls()}). {@link #approvalRequiredReason()} may say
 * why the call must be approved.
 * <p>
 * The other calls of the same LLM response are {@link DecidedToolCall}s. Both kinds are {@link ToolCallWithStatus}.
 * <p>
 * AI Services create it for you. Build one yourself with {@link #builder()}, for example to test the code that shows
 * pending calls to a user.
 *
 * @since 1.25.0
 */
@Experimental
public final class PendingToolCall implements ToolCallWithStatus {

    private final ToolExecutionRequest toolExecutionRequest;
    private final @Nullable String approvalRequiredReason;
    private final @Nullable String toolSource;

    private PendingToolCall(Builder builder) {
        this.toolExecutionRequest = ensureNotNull(builder.toolExecutionRequest, "toolExecutionRequest");
        this.approvalRequiredReason = builder.approvalRequiredReason == null
                ? null
                : ensureNotBlank(builder.approvalRequiredReason, "approvalRequiredReason");
        this.toolSource = builder.toolSource;
    }

    /**
     * Where the tool of the call came from when the invocation was suspended (see {@code ToolApprovalMarker.toolSourceId}),
     * so that a resume runs the call with the tool that was approved; {@code null} when not known.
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
     * Returns {@link Status#APPROVAL_REQUIRED}, always.
     */
    @Override
    public Status status() {
        return Status.APPROVAL_REQUIRED;
    }

    /**
     * Returns why the call must be approved. It is meant for whoever approves the call and is never sent to the LLM.
     * It is the reason of the tool call policy, or, when the tool call approver escalated the call with a reason, the
     * reason of the approver, which replaces the one of the policy.
     *
     * @return the reason, or {@code null} if neither the policy nor the approver gave one.
     */
    public @Nullable String approvalRequiredReason() {
        return approvalRequiredReason;
    }

    /**
     * Creates a builder for a {@link PendingToolCall}.
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof PendingToolCall that)) return false;
        return toolExecutionRequest.equals(that.toolExecutionRequest)
                && Objects.equals(approvalRequiredReason, that.approvalRequiredReason)
                && Objects.equals(toolSource, that.toolSource);
    }

    @Override
    public int hashCode() {
        return Objects.hash(toolExecutionRequest, approvalRequiredReason, toolSource);
    }

    @Override
    public String toString() {
        return "PendingToolCall{toolExecutionRequest=" + toolExecutionRequest
                + ", approvalRequiredReason=" + (approvalRequiredReason == null ? null : "\"" + approvalRequiredReason + "\"")
                + ", toolSource=" + (toolSource == null ? null : "\"" + toolSource + "\"")
                + "}";
    }

    /**
     * Builds a {@link PendingToolCall}.
     *
     * @since 1.25.0
     */
    @Experimental
    public static final class Builder {

        private ToolExecutionRequest toolExecutionRequest;
        private String approvalRequiredReason;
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
         * Sets why the call must be approved. Optional; not blank when set.
         */
        public Builder approvalRequiredReason(@Nullable String approvalRequiredReason) {
            this.approvalRequiredReason = approvalRequiredReason;
            return this;
        }

        /**
         * Builds the pending tool call.
         *
         * @throws IllegalArgumentException if {@code toolExecutionRequest} is not set, or if
         *                                  {@code approvalRequiredReason} is blank.
         */
        public PendingToolCall build() {
            return new PendingToolCall(this);
        }
    }
}
