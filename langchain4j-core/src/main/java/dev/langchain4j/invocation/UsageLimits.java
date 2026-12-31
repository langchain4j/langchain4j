package dev.langchain4j.invocation;

import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;

import dev.langchain4j.Experimental;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Limits on what a single AI Service invocation may use, across everything it does: the model requests of the tool
 * loop, of guardrail retries and reprompts, the tool calls, and the AI Service invocations nested in it (for example
 * an AI Service or an agent called from a tool), which share the budget of the invocation they are nested in.
 * <p>
 * Model request and tool call limits are checked before each model request and each tool call. The token limit is
 * checked against the usage reported by the responses received so far, before the next model request and before each
 * tool call: the response that crosses it is not stopped, so the total can end up higher than the limit by up to
 * one response.
 * <p>
 * When a limit is reached, the invocation fails with a {@link UsageLimitExceededException} that tells which limit it
 * was and carries the usage so far. Each limit is optional: a limit that is not set is not checked.
 *
 * @since 1.26.0
 */
@Experimental
public final class UsageLimits {

    /**
     * The kinds of limits.
     */
    public enum Limit {
        MODEL_REQUESTS,
        TOTAL_TOKENS,
        TOOL_CALLS
    }

    private final @Nullable Integer maxModelRequests;
    private final @Nullable Integer maxTotalTokens;
    private final @Nullable Integer maxToolCalls;

    private UsageLimits(Builder builder) {
        this.maxModelRequests = builder.maxModelRequests == null
                ? null
                : ensureGreaterThanZero(builder.maxModelRequests, "maxModelRequests");
        this.maxTotalTokens =
                builder.maxTotalTokens == null ? null : ensureGreaterThanZero(builder.maxTotalTokens, "maxTotalTokens");
        this.maxToolCalls =
                builder.maxToolCalls == null ? null : ensureGreaterThanZero(builder.maxToolCalls, "maxToolCalls");
    }

    /**
     * @return the maximum number of model requests, or {@code null} if not limited
     */
    public @Nullable Integer maxModelRequests() {
        return maxModelRequests;
    }

    /**
     * @return the maximum number of tokens (as reported by the model responses), or {@code null} if not limited
     */
    public @Nullable Integer maxTotalTokens() {
        return maxTotalTokens;
    }

    /**
     * @return the maximum number of tool calls, or {@code null} if not limited
     */
    public @Nullable Integer maxToolCalls() {
        return maxToolCalls;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof UsageLimits that)) return false;
        return Objects.equals(maxModelRequests, that.maxModelRequests)
                && Objects.equals(maxTotalTokens, that.maxTotalTokens)
                && Objects.equals(maxToolCalls, that.maxToolCalls);
    }

    @Override
    public int hashCode() {
        return Objects.hash(maxModelRequests, maxTotalTokens, maxToolCalls);
    }

    @Override
    public String toString() {
        return "UsageLimits{" + "maxModelRequests=" + maxModelRequests + ", maxTotalTokens=" + maxTotalTokens
                + ", maxToolCalls=" + maxToolCalls + '}';
    }

    public static final class Builder {

        private Integer maxModelRequests;
        private Integer maxTotalTokens;
        private Integer maxToolCalls;

        private Builder() {}

        /**
         * @param maxModelRequests the maximum number of model requests per invocation
         */
        public Builder maxModelRequests(Integer maxModelRequests) {
            this.maxModelRequests = maxModelRequests;
            return this;
        }

        /**
         * @param maxTotalTokens the maximum number of tokens per invocation, summed from the token usage of the model
         *                       responses (their total token count, or input plus output when the total is missing)
         */
        public Builder maxTotalTokens(Integer maxTotalTokens) {
            this.maxTotalTokens = maxTotalTokens;
            return this;
        }

        /**
         * @param maxToolCalls the maximum number of tool calls per invocation
         */
        public Builder maxToolCalls(Integer maxToolCalls) {
            this.maxToolCalls = maxToolCalls;
            return this;
        }

        public UsageLimits build() {
            return new UsageLimits(this);
        }
    }
}
