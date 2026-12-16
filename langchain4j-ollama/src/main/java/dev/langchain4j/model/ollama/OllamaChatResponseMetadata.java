package dev.langchain4j.model.ollama;

import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import java.time.Duration;
import java.util.Objects;

/**
 * Metadata reported by Ollama for a completed chat response.
 * Durations retain nanosecond precision. Fields omitted by the server are {@code null}.
 * Prompt and generated token counts are available through {@link #tokenUsage()}.
 */
public class OllamaChatResponseMetadata extends ChatResponseMetadata {

    private final String createdAt;
    private final Duration totalDuration;
    private final Duration loadDuration;
    private final Integer promptEvalCachedCount;
    private final Duration promptEvalDuration;
    private final Duration evalDuration;

    private OllamaChatResponseMetadata(Builder builder) {
        super(builder);
        this.createdAt = builder.createdAt;
        this.totalDuration = builder.totalDuration;
        this.loadDuration = builder.loadDuration;
        this.promptEvalCachedCount = builder.promptEvalCachedCount;
        this.promptEvalDuration = builder.promptEvalDuration;
        this.evalDuration = builder.evalDuration;
    }

    /** The timestamp as returned by Ollama, including any fractional seconds. */
    public String createdAt() {
        return createdAt;
    }

    public Duration totalDuration() {
        return totalDuration;
    }

    public Duration loadDuration() {
        return loadDuration;
    }

    /** The number of prompt tokens read from the cache. */
    public Integer promptEvalCachedCount() {
        return promptEvalCachedCount;
    }

    /** Time spent evaluating uncached prompt tokens. */
    public Duration promptEvalDuration() {
        return promptEvalDuration;
    }

    /** Time spent generating output tokens. */
    public Duration evalDuration() {
        return evalDuration;
    }

    @Override
    public Builder toBuilder() {
        return ((Builder) super.toBuilder(builder()))
                .createdAt(createdAt)
                .totalDuration(totalDuration)
                .loadDuration(loadDuration)
                .promptEvalCachedCount(promptEvalCachedCount)
                .promptEvalDuration(promptEvalDuration)
                .evalDuration(evalDuration);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!super.equals(o)) return false;
        OllamaChatResponseMetadata that = (OllamaChatResponseMetadata) o;
        return Objects.equals(createdAt, that.createdAt)
                && Objects.equals(totalDuration, that.totalDuration)
                && Objects.equals(loadDuration, that.loadDuration)
                && Objects.equals(promptEvalCachedCount, that.promptEvalCachedCount)
                && Objects.equals(promptEvalDuration, that.promptEvalDuration)
                && Objects.equals(evalDuration, that.evalDuration);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                super.hashCode(),
                createdAt,
                totalDuration,
                loadDuration,
                promptEvalCachedCount,
                promptEvalDuration,
                evalDuration);
    }

    @Override
    public String toString() {
        return "OllamaChatResponseMetadata{"
                + "id=" + id()
                + ", modelName=" + modelName()
                + ", tokenUsage=" + tokenUsage()
                + ", finishReason=" + finishReason()
                + ", createdAt=" + createdAt
                + ", totalDuration=" + totalDuration
                + ", loadDuration=" + loadDuration
                + ", promptEvalCachedCount=" + promptEvalCachedCount
                + ", promptEvalDuration=" + promptEvalDuration
                + ", evalDuration=" + evalDuration
                + '}';
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder extends ChatResponseMetadata.Builder<Builder> {

        private String createdAt;
        private Duration totalDuration;
        private Duration loadDuration;
        private Integer promptEvalCachedCount;
        private Duration promptEvalDuration;
        private Duration evalDuration;

        public Builder createdAt(String createdAt) {
            this.createdAt = createdAt;
            return this;
        }

        public Builder totalDuration(Duration totalDuration) {
            this.totalDuration = totalDuration;
            return this;
        }

        public Builder loadDuration(Duration loadDuration) {
            this.loadDuration = loadDuration;
            return this;
        }

        public Builder promptEvalCachedCount(Integer promptEvalCachedCount) {
            this.promptEvalCachedCount = promptEvalCachedCount;
            return this;
        }

        public Builder promptEvalDuration(Duration promptEvalDuration) {
            this.promptEvalDuration = promptEvalDuration;
            return this;
        }

        public Builder evalDuration(Duration evalDuration) {
            this.evalDuration = evalDuration;
            return this;
        }

        @Override
        public OllamaChatResponseMetadata build() {
            return new OllamaChatResponseMetadata(this);
        }
    }
}
