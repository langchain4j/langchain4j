package dev.langchain4j.model.openai;

public enum OpenAiImageModelName {

    /**
     * @deprecated OpenAI shut this model down on 2026-10-23. Use {@link #GPT_IMAGE_2_6_FLARE} or
     * {@link #GPT_IMAGE_2_6_SUNBURST} instead. This constant will be removed in a later release.
     */
    @Deprecated(since = "1.25.0", forRemoval = true)
    GPT_IMAGE_1("gpt-image-1"),

    /**
     * @deprecated OpenAI shut this model down on 2026-12-01. Use {@link #GPT_IMAGE_2_6_FLARE} or
     * {@link #GPT_IMAGE_2_6_SUNBURST} instead. This constant will be removed in a later release.
     */
    @Deprecated(since = "1.25.0", forRemoval = true)
    GPT_IMAGE_1_MINI("gpt-image-1-mini"),

    /**
     * @deprecated OpenAI shut this model down on 2026-12-01. Use {@link #GPT_IMAGE_2_6_FLARE} or
     * {@link #GPT_IMAGE_2_6_SUNBURST} instead. This constant will be removed in a later release.
     */
    @Deprecated(since = "1.25.0", forRemoval = true)
    GPT_IMAGE_1_5("gpt-image-1.5"),

    /**
     * @deprecated OpenAI shuts this model down on 2027-02-10. Use {@link #GPT_IMAGE_2_6_FLARE} or
     * {@link #GPT_IMAGE_2_6_SUNBURST} instead. This constant will be removed in a release after the shutdown.
     */
    @Deprecated(since = "1.25.0", forRemoval = true)
    GPT_IMAGE_2("gpt-image-2"),

    GPT_IMAGE_2_6_SUNBURST("gpt-image-2.6-sunburst"),
    GPT_IMAGE_2_6_FLARE("gpt-image-2.6-flare"),

    /**
     * @deprecated OpenAI shut this model down on 2026-12-01. Use {@link #GPT_IMAGE_2_6_FLARE} or
     * {@link #GPT_IMAGE_2_6_SUNBURST} instead. This constant will be removed in a later release.
     */
    @Deprecated(since = "1.25.0", forRemoval = true)
    CHATGPT_IMAGE_LATEST("chatgpt-image-latest"),

    /**
     * @deprecated OpenAI shut this model down on 2026-05-12. Use {@link #GPT_IMAGE_2_6_FLARE} or
     * {@link #GPT_IMAGE_2_6_SUNBURST} instead. This constant will be removed in a later release.
     */
    @Deprecated(since = "1.17.0", forRemoval = true)
    DALL_E_2("dall-e-2"),

    /**
     * @deprecated OpenAI shut this model down on 2026-05-12. Use {@link #GPT_IMAGE_2_6_FLARE} or
     * {@link #GPT_IMAGE_2_6_SUNBURST} instead. This constant will be removed in a later release.
     */
    @Deprecated(since = "1.17.0", forRemoval = true)
    DALL_E_3("dall-e-3");

    private final String stringValue;

    OpenAiImageModelName(String stringValue) {
        this.stringValue = stringValue;
    }

    @Override
    public String toString() {
        return stringValue;
    }
}
