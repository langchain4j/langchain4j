package dev.langchain4j.model.mistralai;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.getOrDefault;

import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.DefaultChatRequestParameters;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Mistral AI specific {@link ChatRequestParameters}.
 * <p>
 * In addition to the common {@link ChatRequestParameters}, this class exposes the Mistral AI specific
 * options ({@code safePrompt}, {@code randomSeed}, {@code sendThinking}, {@code returnThinking},
 * {@code reasoningEffort}, {@code customParameters}) so that
 * they can be overridden per {@link dev.langchain4j.model.chat.request.ChatRequest}, not only at model
 * build time.
 *
 * @see MistralAiChatModel
 * @see MistralAiStreamingChatModel
 */
public class MistralAiChatRequestParameters extends DefaultChatRequestParameters {

    public static final MistralAiChatRequestParameters EMPTY =
            MistralAiChatRequestParameters.builder().build();

    private final Boolean safePrompt;
    private final Integer randomSeed;
    private final Boolean sendThinking;
    private final Boolean returnThinking;
    private final String reasoningEffort;
    private final Map<String, Object> customParameters;

    private MistralAiChatRequestParameters(Builder builder) {
        super(builder);
        this.safePrompt = builder.safePrompt;
        this.randomSeed = builder.randomSeed;
        this.sendThinking = builder.sendThinking;
        this.returnThinking = builder.returnThinking;
        this.reasoningEffort = builder.reasoningEffort;
        this.customParameters = builder.customParameters == null ? null : copy(builder.customParameters);
    }

    /**
     * @return whether to inject a safety prompt before all conversations (Mistral {@code safe_prompt}).
     */
    public Boolean safePrompt() {
        return safePrompt;
    }

    /**
     * @return the seed to use for random sampling (Mistral {@code random_seed}).
     */
    public Integer randomSeed() {
        return randomSeed;
    }

    /**
     * @return whether to send thinking/reasoning text to the LLM in follow-up requests.
     */
    public Boolean sendThinking() {
        return sendThinking;
    }

    /**
     * @return whether to parse and return the thinking/reasoning text from the API response
     * inside {@link dev.langchain4j.data.message.AiMessage#thinking()}.
     */
    public Boolean returnThinking() {
        return returnThinking;
    }

    /**
     * @return the reasoning effort of the model (Mistral {@code reasoning_effort}), for example {@code "high"}.
     * Supported values depend on the model, see the
     * <a href="https://docs.mistral.ai/capabilities/reasoning">Mistral reasoning documentation</a>.
     * {@code null} means the parameter is not sent and the model uses its own default.
     */
    public @Nullable String reasoningEffort() {
        return reasoningEffort;
    }

    /**
     * @return custom parameters added to the JSON body of the chat completion request.
     * Use them for Mistral request parameters that LangChain4j does not support yet.
     * {@code null} means no custom parameters are sent.
     */
    public @Nullable Map<String, Object> customParameters() {
        return customParameters;
    }

    @Override
    public MistralAiChatRequestParameters overrideWith(ChatRequestParameters that) {
        return MistralAiChatRequestParameters.builder()
                .overrideWith(this)
                .overrideWith(that)
                .build();
    }

    @Override
    public MistralAiChatRequestParameters defaultedBy(ChatRequestParameters that) {
        return MistralAiChatRequestParameters.builder()
                .overrideWith(that)
                .overrideWith(this)
                .build();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        if (!super.equals(o)) return false;
        MistralAiChatRequestParameters that = (MistralAiChatRequestParameters) o;
        return Objects.equals(safePrompt, that.safePrompt)
                && Objects.equals(randomSeed, that.randomSeed)
                && Objects.equals(sendThinking, that.sendThinking)
                && Objects.equals(returnThinking, that.returnThinking)
                && Objects.equals(reasoningEffort, that.reasoningEffort)
                && Objects.equals(customParameters, that.customParameters);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                super.hashCode(),
                safePrompt,
                randomSeed,
                sendThinking,
                returnThinking,
                reasoningEffort,
                customParameters);
    }

    @Override
    public String toString() {
        return "MistralAiChatRequestParameters{" + "modelName="
                + modelName() + ", temperature="
                + temperature() + ", topP="
                + topP() + ", topK="
                + topK() + ", frequencyPenalty="
                + frequencyPenalty() + ", presencePenalty="
                + presencePenalty() + ", maxOutputTokens="
                + maxOutputTokens() + ", stopSequences="
                + stopSequences() + ", toolSpecifications="
                + toolSpecifications() + ", toolChoice="
                + toolChoice() + ", responseFormat="
                + responseFormat() + ", httpParameters="
                + httpParameters() + ", safePrompt="
                + safePrompt + ", randomSeed="
                + randomSeed + ", sendThinking="
                + sendThinking + ", returnThinking="
                + returnThinking + ", reasoningEffort="
                + reasoningEffort + ", customParameters="
                + customParameters + '}';
    }

    public Builder toBuilder() {
        return builder().overrideWith(this);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder extends DefaultChatRequestParameters.Builder<Builder> {

        private Boolean safePrompt;
        private Integer randomSeed;
        private Boolean sendThinking;
        private Boolean returnThinking;
        private String reasoningEffort;
        private Map<String, Object> customParameters;

        @Override
        public Builder overrideWith(ChatRequestParameters parameters) {
            super.overrideWith(parameters);
            if (parameters instanceof MistralAiChatRequestParameters mistralParameters) {
                safePrompt(getOrDefault(mistralParameters.safePrompt(), safePrompt));
                randomSeed(getOrDefault(mistralParameters.randomSeed(), randomSeed));
                sendThinking(getOrDefault(mistralParameters.sendThinking(), sendThinking));
                returnThinking(getOrDefault(mistralParameters.returnThinking(), returnThinking));
                reasoningEffort(getOrDefault(mistralParameters.reasoningEffort(), reasoningEffort));
                customParameters(getOrDefault(mistralParameters.customParameters(), customParameters));
            }
            return this;
        }

        public Builder modelName(MistralAiChatModelName modelName) {
            return super.modelName(modelName == null ? null : modelName.toString());
        }

        /**
         * @param safePrompt whether to inject a safety prompt before all conversations (Mistral {@code safe_prompt}).
         * @return {@code this}.
         */
        public Builder safePrompt(Boolean safePrompt) {
            this.safePrompt = safePrompt;
            return this;
        }

        /**
         * @param randomSeed the seed to use for random sampling (Mistral {@code random_seed}).
         * @return {@code this}.
         */
        public Builder randomSeed(Integer randomSeed) {
            this.randomSeed = randomSeed;
            return this;
        }

        /**
         * @param sendThinking whether to send thinking/reasoning text to the LLM in follow-up requests.
         * @return {@code this}.
         */
        public Builder sendThinking(Boolean sendThinking) {
            this.sendThinking = sendThinking;
            return this;
        }

        /**
         * @param returnThinking whether to parse and return the thinking/reasoning text from the API response.
         * @return {@code this}.
         */
        public Builder returnThinking(Boolean returnThinking) {
            this.returnThinking = returnThinking;
            return this;
        }

        /**
         * @param reasoningEffort the reasoning effort of the model (Mistral {@code reasoning_effort}), for example {@code "high"}.
         * Supported values depend on the model, see the
         * <a href="https://docs.mistral.ai/capabilities/reasoning">Mistral reasoning documentation</a>.
         * {@code null} means the parameter is not sent and the model uses its own default.
         * @return {@code this}.
         */
        public Builder reasoningEffort(@Nullable String reasoningEffort) {
            this.reasoningEffort = reasoningEffort;
            return this;
        }

        /**
         * @param customParameters custom parameters added to the JSON body of the chat completion request.
         * Use them for Mistral request parameters that LangChain4j does not support yet.
         * {@code null} means no custom parameters are sent.
         * @return {@code this}.
         */
        public Builder customParameters(@Nullable Map<String, Object> customParameters) {
            this.customParameters = customParameters;
            return this;
        }

        @Override
        public MistralAiChatRequestParameters build() {
            return new MistralAiChatRequestParameters(this);
        }
    }
}
