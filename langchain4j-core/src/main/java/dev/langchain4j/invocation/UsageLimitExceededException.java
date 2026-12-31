package dev.langchain4j.invocation;

import dev.langchain4j.Experimental;
import dev.langchain4j.exception.LangChain4jException;

/**
 * Thrown when an AI Service invocation reaches one of its {@link UsageLimits}.
 *
 * @since 1.26.0
 */
@Experimental
public class UsageLimitExceededException extends LangChain4jException {

    private final UsageLimits.Limit limit;
    private final int limitValue;
    private final InvocationUsage usage;

    public UsageLimitExceededException(UsageLimits.Limit limit, int limitValue, InvocationUsage usage) {
        super(message(limit, limitValue, usage));
        this.limit = limit;
        this.limitValue = limitValue;
        this.usage = usage;
    }

    /**
     * @return which limit was reached
     */
    public UsageLimits.Limit limit() {
        return limit;
    }

    /**
     * @return the value of the limit that was reached
     */
    public int limitValue() {
        return limitValue;
    }

    /**
     * @return the usage when the limit was reached. With {@link UsageLimits.Limit#TOTAL_TOKENS}, the tokens can be
     *         higher than the limit, because the token usage of a response is only known once it is received.
     */
    public InvocationUsage usage() {
        return usage;
    }

    private static String message(UsageLimits.Limit limit, int limitValue, InvocationUsage usage) {
        return switch (limit) {
            case MODEL_REQUESTS ->
                "The limit of " + limitValue + " model requests per invocation was reached: " + usage.modelRequests()
                        + " requests were already issued";
            case TOTAL_TOKENS ->
                "The limit of " + limitValue + " tokens per invocation was reached: " + usage.totalTokens()
                        + " tokens were used";
            case TOOL_CALLS ->
                "The limit of " + limitValue + " tool calls per invocation was reached: " + usage.toolCalls()
                        + " tools were already called";
        };
    }
}
