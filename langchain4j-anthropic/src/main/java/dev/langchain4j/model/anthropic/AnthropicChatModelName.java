package dev.langchain4j.model.anthropic;

/**
 * See more details <a href="https://docs.anthropic.com/claude/docs/models-overview">here</a>.
 */
public enum AnthropicChatModelName {

    CLAUDE_OPUS_4_8("claude-opus-4-8"),

    CLAUDE_OPUS_4_7("claude-opus-4-7"),

    CLAUDE_OPUS_4_6("claude-opus-4-6"),
    CLAUDE_SONNET_4_6("claude-sonnet-4-6"),

    /**
     * @deprecated Anthropic retires this model on January 22, 2027, after which requests using it fail.
     * Use {@link #CLAUDE_OPUS_4_8} instead. This constant will be removed once the model is retired.
     */
    @Deprecated(since = "1.25.0", forRemoval = true)
    CLAUDE_OPUS_4_5_20251101("claude-opus-4-5-20251101"),
    CLAUDE_HAIKU_4_5_20251001("claude-haiku-4-5-20251001");

    private final String stringValue;

    AnthropicChatModelName(String stringValue) {
        this.stringValue = stringValue;
    }

    @Override
    public String toString() {
        return stringValue;
    }
}
