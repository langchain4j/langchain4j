package dev.langchain4j.invocation;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.output.TokenUsage;
import java.util.Objects;

/**
 * What an AI Service invocation, including the invocations nested in it, has used so far: see {@link UsageLimits}.
 *
 * @param modelRequests the number of model requests issued
 * @param toolCalls     the number of tool calls started
 * @param tokenUsage    the sum of the token usage reported by the model responses received
 * @since 1.26.0
 */
@Experimental
public record InvocationUsage(int modelRequests, int toolCalls, TokenUsage tokenUsage) {

    public InvocationUsage {
        tokenUsage = tokenUsage == null ? new TokenUsage() : tokenUsage;
    }

    /**
     * @return the total token count of {@link #tokenUsage()}, or the sum of its input and output token counts when it
     *         has no total
     */
    public int totalTokens() {
        return totalTokens(tokenUsage);
    }

    static int totalTokens(TokenUsage tokenUsage) {
        if (tokenUsage == null) {
            return 0;
        }
        if (tokenUsage.totalTokenCount() != null) {
            return tokenUsage.totalTokenCount();
        }
        return Objects.requireNonNullElse(tokenUsage.inputTokenCount(), 0)
                + Objects.requireNonNullElse(tokenUsage.outputTokenCount(), 0);
    }
}
