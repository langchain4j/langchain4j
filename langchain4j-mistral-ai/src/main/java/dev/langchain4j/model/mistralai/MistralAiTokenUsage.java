package dev.langchain4j.model.mistralai;

import dev.langchain4j.model.output.TokenUsage;
import java.util.Objects;

/**
 * Token usage reported by Mistral AI, including the input tokens read from the prompt cache.
 *
 * @since 1.26.0
 */
public class MistralAiTokenUsage extends TokenUsage {

    private final Integer cachedTokens;

    private MistralAiTokenUsage(Builder builder) {
        super(builder.inputTokenCount, builder.outputTokenCount, builder.totalTokenCount);
        this.cachedTokens = builder.cachedTokens;
    }

    /**
     * Returns the number of input tokens read from the prompt cache, as reported by
     * {@code usage.prompt_tokens_details.cached_tokens}, or by {@code usage.num_cached_tokens} in responses
     * that carry no {@code prompt_tokens_details}.
     * <p>
     * Returns {@code null} when Mistral AI did not report it, which is distinct from a reported zero.
     */
    public Integer cachedTokens() {
        return cachedTokens;
    }

    @Override
    public MistralAiTokenUsage add(TokenUsage that) {
        if (that == null) {
            return this;
        }

        return builder()
                .inputTokenCount(sum(this.inputTokenCount(), that.inputTokenCount()))
                .outputTokenCount(sum(this.outputTokenCount(), that.outputTokenCount()))
                .totalTokenCount(sum(this.totalTokenCount(), that.totalTokenCount()))
                .cachedTokens(addCachedTokens(that))
                .build();
    }

    private Integer addCachedTokens(TokenUsage that) {
        if (that instanceof MistralAiTokenUsage thatMistralAiTokenUsage) {
            return sum(this.cachedTokens, thatMistralAiTokenUsage.cachedTokens);
        }
        return this.cachedTokens;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        if (!super.equals(o)) return false;
        MistralAiTokenUsage that = (MistralAiTokenUsage) o;
        return Objects.equals(cachedTokens, that.cachedTokens);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), cachedTokens);
    }

    @Override
    public String toString() {
        return "MistralAiTokenUsage {" + " inputTokenCount = "
                + inputTokenCount() + ", outputTokenCount = "
                + outputTokenCount() + ", totalTokenCount = "
                + totalTokenCount() + ", cachedTokens = "
                + cachedTokens + " }";
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private Integer inputTokenCount;
        private Integer outputTokenCount;
        private Integer totalTokenCount;
        private Integer cachedTokens;

        public Builder inputTokenCount(Integer inputTokenCount) {
            this.inputTokenCount = inputTokenCount;
            return this;
        }

        public Builder outputTokenCount(Integer outputTokenCount) {
            this.outputTokenCount = outputTokenCount;
            return this;
        }

        public Builder totalTokenCount(Integer totalTokenCount) {
            this.totalTokenCount = totalTokenCount;
            return this;
        }

        public Builder cachedTokens(Integer cachedTokens) {
            this.cachedTokens = cachedTokens;
            return this;
        }

        public MistralAiTokenUsage build() {
            return new MistralAiTokenUsage(this);
        }
    }
}
