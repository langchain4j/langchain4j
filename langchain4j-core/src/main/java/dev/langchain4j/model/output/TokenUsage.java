package dev.langchain4j.model.output;

import static dev.langchain4j.internal.Utils.getOrDefault;

import java.util.Objects;

/**
 * Represents the token usage of a response.
 */
public class TokenUsage {

    private final Integer inputTokenCount;
    private final Integer outputTokenCount;
    private final Integer totalTokenCount;

    /**
     * Creates a new {@link TokenUsage} instance with all fields set to null.
     */
    public TokenUsage() {
        this(null);
    }

    /**
     * Creates a new {@link TokenUsage} instance with the given input token count.
     *
     * @param inputTokenCount The input token count.
     */
    public TokenUsage(Integer inputTokenCount) {
        this(inputTokenCount, null);
    }

    /**
     * Creates a new {@link TokenUsage} instance with the given input and output token counts.
     *
     * @param inputTokenCount  The input token count, or null if unknown.
     * @param outputTokenCount The output token count, or null if unknown.
     */
    public TokenUsage(Integer inputTokenCount, Integer outputTokenCount) {
        this(inputTokenCount, outputTokenCount, sum(inputTokenCount, outputTokenCount));
    }

    /**
     * Creates a new {@link TokenUsage} instance with the given input, output and total token counts.
     *
     * @param inputTokenCount  The input token count, or null if unknown.
     * @param outputTokenCount The output token count, or null if unknown.
     * @param totalTokenCount  The total token count, or null if unknown.
     */
    public TokenUsage(Integer inputTokenCount, Integer outputTokenCount, Integer totalTokenCount) {
        this.inputTokenCount = inputTokenCount;
        this.outputTokenCount = outputTokenCount;
        this.totalTokenCount = totalTokenCount;
    }

    /**
     * Returns the input token count, or null if unknown.
     *
     * @return the input token count, or null if unknown.
     */
    public Integer inputTokenCount() {
        return inputTokenCount;
    }

    /**
     * Returns the output token count, or null if unknown.
     *
     * @return the output token count, or null if unknown.
     */
    public Integer outputTokenCount() {
        return outputTokenCount;
    }

    /**
     * Returns the output token count including the tokens the model generated while thinking (reasoning),
     * or null if unknown.
     *
     * <p>Some providers report thinking tokens separately from {@link #outputTokenCount()}, although both are
     * generated and billed as output. Subclasses for such providers override this method to add them, so
     * that consumers such as metrics can report every output token without knowing the provider.
     *
     * <p>By default, this returns {@link #outputTokenCount()}: either the provider includes thinking tokens
     * in the output token count already, or it does not report them.
     *
     * @return the output token count including thinking tokens, or null if unknown.
     */
    public Integer outputTokenCountIncludingThinking() {
        return outputTokenCount();
    }

    /**
     * Returns the total token count, or null if unknown.
     *
     * @return the total token count, or null if unknown.
     */
    public Integer totalTokenCount() {
        return totalTokenCount;
    }

    /**
     * Adds two token usages.
     * <br>
     * If one of the token usages is null, the other is returned without changes.
     * <br>
     * Fields which are null in both responses will be null in the result.
     *
     * @param first  The first token usage to add.
     * @param second The second token usage to add.
     * @return a new {@link TokenUsage} instance with the sum of token usages.
     */
    public static TokenUsage sum(TokenUsage first, TokenUsage second) {
        if (first == null) {
            return second;
        } else if (second == null) {
            return first;
        } else {
            return first.add(second);
        }
    }

    /**
     * Adds the token usage of two responses together.
     *
     * <p>Fields which are null in both responses will be null in the result.
     *
     * <p>When one of the two is an instance of a {@link TokenUsage} subclass, that subclass performs the
     * addition, so that the extra fields it carries are preserved. The result then has the type of that
     * subclass, no matter which of the two sides it was on.
     *
     * <p>A subclass carrying extra fields should therefore override this method and sum those fields as
     * well. When neither side overrides it, there is nothing that knows how to sum the extra fields and
     * the result is a plain {@link TokenUsage}.
     *
     * @param that The token usage to add to this one.
     * @return a new {@link TokenUsage} instance with the token usage of both responses added together.
     */
    public TokenUsage add(TokenUsage that) {
        if (that == null) {
            return this;
        }

        if (that.getClass() != TokenUsage.class) {
            // when adding TokenUsage ("this") and one of TokenUsage's subclasses ("that"),
            // we want to call "add" on the subclass to preserve extra information present in the subclass
            return that.add(asTokenUsage());
        }

        return new TokenUsage(
                sum(this.inputTokenCount, that.inputTokenCount),
                sum(this.outputTokenCount, that.outputTokenCount),
                sum(this.totalTokenCount, that.totalTokenCount));
    }

    /**
     * Returns this token usage as a plain {@link TokenUsage}.
     *
     * <p>{@link #add(TokenUsage)} hands "this" to a subclass argument, and a subclass that inherits that
     * method instead of overriding it would hand it straight back: passing an instance that is not a
     * subclass stops the two from delegating to each other until the stack overflows.
     */
    private TokenUsage asTokenUsage() {
        return getClass() == TokenUsage.class
                ? this
                : new TokenUsage(inputTokenCount, outputTokenCount, totalTokenCount);
    }

    /**
     * Sum two integers, returning null if both are null.
     *
     * @param first  The first integer, or null.
     * @param second The second integer, or null.
     * @return the sum of the two integers, or null if both are null.
     */
    protected static Integer sum(Integer first, Integer second) {
        if (first == null && second == null) {
            return null;
        }

        return getOrDefault(first, 0) + getOrDefault(second, 0);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        TokenUsage that = (TokenUsage) o;
        return Objects.equals(this.inputTokenCount, that.inputTokenCount)
                && Objects.equals(this.outputTokenCount, that.outputTokenCount)
                && Objects.equals(this.totalTokenCount, that.totalTokenCount);
    }

    @Override
    public int hashCode() {
        return Objects.hash(inputTokenCount, outputTokenCount, totalTokenCount);
    }

    @Override
    public String toString() {
        return "TokenUsage {" + " inputTokenCount = "
                + inputTokenCount + ", outputTokenCount = "
                + outputTokenCount + ", totalTokenCount = "
                + totalTokenCount + " }";
    }
}
