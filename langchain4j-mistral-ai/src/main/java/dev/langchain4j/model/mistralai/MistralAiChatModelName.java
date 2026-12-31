package dev.langchain4j.model.mistralai;

/**
 * Represents the available chat completion models for Mistral AI.
 * <p>
 * The chat completion models are used to generate responses for chat-based applications.
 * Each model has a specific power and capability level.
 *
 * @see <a href="https://docs.mistral.ai/models/model-selection-guide/">Mistral Model Selection</a>
 */
public enum MistralAiChatModelName {
    /**
     * @deprecated Mistral AI retired this model on 2025-03-30. Use {@link #MINISTRAL_8B_LATEST} instead.
     * This constant will be removed in a later release.
     */
    @Deprecated(since = "1.25.0", forRemoval = true)
    OPEN_MISTRAL_7B("open-mistral-7b"),

    /**
     * @deprecated Mistral AI retired this model on 2025-03-30. Use {@link #MISTRAL_SMALL_LATEST} instead.
     * This constant will be removed in a later release.
     */
    @Deprecated(since = "1.25.0", forRemoval = true)
    OPEN_MIXTRAL_8x7B("open-mixtral-8x7b"),

    /**
     * @deprecated Mistral AI retired this model on 2025-03-30. Use {@link #MISTRAL_SMALL_LATEST} instead.
     * This constant will be removed in a later release.
     */
    @Deprecated(since = "1.25.0", forRemoval = true)
    OPEN_MIXTRAL_8X22B("open-mixtral-8x22b"),

    MISTRAL_SMALL_LATEST("mistral-small-latest"),

    MISTRAL_MEDIUM_LATEST("mistral-medium-latest"),

    MISTRAL_LARGE_LATEST("mistral-large-latest"),

    /**
     * @deprecated Mistral AI retired this model on 2026-07-31. Use {@link #MISTRAL_SMALL_LATEST} instead.
     * This constant will be removed in a later release.
     */
    @Deprecated(since = "1.25.0", forRemoval = true)
    MAGISTRAL_SMALL_LATEST("magistral-small-latest"),

    /**
     * @deprecated Mistral AI retired this model on 2026-07-31. Use {@link #MISTRAL_MEDIUM_LATEST} instead.
     * This constant will be removed in a later release.
     */
    @Deprecated(since = "1.25.0", forRemoval = true)
    MAGISTRAL_MEDIUM_LATEST("magistral-medium-latest"),

    MISTRAL_MODERATION_LATEST("mistral-moderation-latest"),

    /**
     * @deprecated Mistral AI retired this model on 2026-07-31. Use {@link #MINISTRAL_8B_LATEST} instead.
     * This constant will be removed in a later release.
     */
    @Deprecated(since = "1.25.0", forRemoval = true)
    OPEN_MISTRAL_NEMO("open-mistral-nemo"),

    CODESTRAL_LATEST("codestral-latest"),

    VOXTRAL_SMALL_LATEST("voxtral-small-latest"),

    MINISTRAL_8B_LATEST("ministral-8b-latest");

    private final String value;

    MistralAiChatModelName(String value) {
        this.value = value;
    }

    public String toString() {
        return this.value;
    }
}
