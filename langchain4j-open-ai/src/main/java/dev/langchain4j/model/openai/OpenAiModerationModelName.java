package dev.langchain4j.model.openai;

public enum OpenAiModerationModelName {
    /**
     * @deprecated OpenAI shut this model down on 2025-10-27. Use {@link #OMNI_MODERATION_LATEST} instead.
     * This constant will be removed in a later release.
     */
    @Deprecated(since = "1.25.0", forRemoval = true)
    TEXT_MODERATION_STABLE("text-moderation-stable"),

    /**
     * @deprecated OpenAI shut this model down on 2025-10-27. Use {@link #OMNI_MODERATION_LATEST} instead.
     * This constant will be removed in a later release.
     */
    @Deprecated(since = "1.25.0", forRemoval = true)
    TEXT_MODERATION_LATEST("text-moderation-latest"),

    OMNI_MODERATION_LATEST("omni-moderation-latest"),
    OMNI_MODERATION_2024_09_26("omni-moderation-2024-09-26");

    private final String stringValue;

    OpenAiModerationModelName(String stringValue) {
        this.stringValue = stringValue;
    }

    @Override
    public String toString() {
        return stringValue;
    }
}
