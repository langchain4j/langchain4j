package dev.langchain4j.model.anthropic;

import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;

import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.DefaultChatRequestParameters;
import java.util.Objects;

/**
 * Anthropic-specific {@link ChatRequestParameters} that can be set per request (i.e., per {@code ChatRequest}),
 * overriding the values configured on the {@link AnthropicChatModel} / {@link AnthropicStreamingChatModel} builder.
 */
public class AnthropicChatRequestParameters extends DefaultChatRequestParameters {

    public static final AnthropicChatRequestParameters EMPTY =
            AnthropicChatRequestParameters.builder().build();

    /**
     * Cache TTL of 5 minutes. It is the default when no cache TTL is set.
     */
    public static final String CACHE_TTL_5M = "5m";

    /**
     * Cache TTL of 1 hour.
     */
    public static final String CACHE_TTL_1H = "1h";

    private final Boolean cacheSystemMessages;
    private final Boolean cacheTools;
    private final Boolean cacheAutomatically;
    private final String cacheTtl;
    private final String thinkingType;
    private final Integer thinkingBudgetTokens;
    private final String effort;
    private final Boolean sendThinking;
    private final Boolean midConversationSystemMessages;
    private final Boolean returnThinking;
    private final String toolChoiceName;
    private final Boolean disableParallelToolUse;
    private final String userId;
    private final Boolean returnCacheDiagnostics;
    private final String previousMessageId;

    private AnthropicChatRequestParameters(Builder builder) {
        super(builder);
        this.cacheSystemMessages = builder.cacheSystemMessages;
        this.cacheTools = builder.cacheTools;
        this.cacheAutomatically = builder.cacheAutomatically;
        this.cacheTtl = builder.cacheTtl == null ? null : ensureNotBlank(builder.cacheTtl, "cacheTtl");
        this.thinkingType = builder.thinkingType;
        this.thinkingBudgetTokens = builder.thinkingBudgetTokens;
        this.effort = builder.effort;
        this.sendThinking = builder.sendThinking;
        this.midConversationSystemMessages = builder.midConversationSystemMessages;
        this.returnThinking = builder.returnThinking;
        this.toolChoiceName = builder.toolChoiceName;
        this.disableParallelToolUse = builder.disableParallelToolUse;
        this.userId = builder.userId;
        this.returnCacheDiagnostics = builder.returnCacheDiagnostics;
        this.previousMessageId = builder.previousMessageId;
    }

    public Boolean cacheSystemMessages() {
        return cacheSystemMessages;
    }

    public Boolean cacheTools() {
        return cacheTools;
    }

    public Boolean cacheAutomatically() {
        return cacheAutomatically;
    }

    public String cacheTtl() {
        return cacheTtl;
    }

    public String thinkingType() {
        return thinkingType;
    }

    public Integer thinkingBudgetTokens() {
        return thinkingBudgetTokens;
    }

    /**
     * See {@link AnthropicChatModel.AnthropicChatModelBuilder#effort(String)}.
     */
    public String effort() {
        return effort;
    }

    public Boolean sendThinking() {
        return sendThinking;
    }

    public Boolean midConversationSystemMessages() {
        return midConversationSystemMessages;
    }

    public Boolean returnThinking() {
        return returnThinking;
    }

    public String toolChoiceName() {
        return toolChoiceName;
    }

    public Boolean disableParallelToolUse() {
        return disableParallelToolUse;
    }

    public String userId() {
        return userId;
    }

    /**
     * Whether to request a (beta) cache-diagnostics comparison for this request.
     *
     * @see AnthropicCacheDiagnostics
     */
    public Boolean returnCacheDiagnostics() {
        return returnCacheDiagnostics;
    }

    /**
     * The {@code id} of the previous response to compare against when {@link #returnCacheDiagnostics()}
     * is enabled. Pass {@code null} on the first turn of a conversation to opt in without a prior
     * message to compare, and the {@code id} of the previous {@link AnthropicChatResponseMetadata} on
     * every subsequent turn.
     * <p>
     * This is a per-request value: it changes on every turn and there is intentionally no model-level
     * setter for it. It can therefore be varied per request on its own, while
     * {@link #returnCacheDiagnostics()} is enabled once on the model builder — the per-request
     * {@code previousMessageId} is not paired with, or gated on, {@code returnCacheDiagnostics}.
     *
     * @see AnthropicCacheDiagnostics
     */
    public String previousMessageId() {
        return previousMessageId;
    }

    @Override
    public AnthropicChatRequestParameters overrideWith(ChatRequestParameters that) {
        return AnthropicChatRequestParameters.builder()
                .overrideWith(this)
                .overrideWith(that)
                .build();
    }

    @Override
    public AnthropicChatRequestParameters defaultedBy(ChatRequestParameters that) {
        return AnthropicChatRequestParameters.builder()
                .overrideWith(that)
                .overrideWith(this)
                .build();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        if (!super.equals(o)) return false;
        AnthropicChatRequestParameters that = (AnthropicChatRequestParameters) o;
        return Objects.equals(cacheSystemMessages, that.cacheSystemMessages)
                && Objects.equals(cacheTools, that.cacheTools)
                && Objects.equals(cacheAutomatically, that.cacheAutomatically)
                && Objects.equals(cacheTtl, that.cacheTtl)
                && Objects.equals(thinkingType, that.thinkingType)
                && Objects.equals(thinkingBudgetTokens, that.thinkingBudgetTokens)
                && Objects.equals(effort, that.effort)
                && Objects.equals(sendThinking, that.sendThinking)
                && Objects.equals(midConversationSystemMessages, that.midConversationSystemMessages)
                && Objects.equals(returnThinking, that.returnThinking)
                && Objects.equals(toolChoiceName, that.toolChoiceName)
                && Objects.equals(disableParallelToolUse, that.disableParallelToolUse)
                && Objects.equals(userId, that.userId)
                && Objects.equals(returnCacheDiagnostics, that.returnCacheDiagnostics)
                && Objects.equals(previousMessageId, that.previousMessageId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                super.hashCode(),
                cacheSystemMessages,
                cacheTools,
                cacheAutomatically,
                cacheTtl,
                thinkingType,
                thinkingBudgetTokens,
                effort,
                sendThinking,
                midConversationSystemMessages,
                returnThinking,
                toolChoiceName,
                disableParallelToolUse,
                userId,
                returnCacheDiagnostics,
                previousMessageId);
    }

    @Override
    public String toString() {
        return "AnthropicChatRequestParameters{"
                + "modelName=" + modelName()
                + ", temperature=" + temperature()
                + ", topP=" + topP()
                + ", topK=" + topK()
                + ", frequencyPenalty=" + frequencyPenalty()
                + ", presencePenalty=" + presencePenalty()
                + ", maxOutputTokens=" + maxOutputTokens()
                + ", stopSequences=" + stopSequences()
                + ", toolSpecifications=" + toolSpecifications()
                + ", toolChoice=" + toolChoice()
                + ", responseFormat=" + responseFormat()
                + ", cacheSystemMessages=" + cacheSystemMessages
                + ", cacheTools=" + cacheTools
                + ", cacheAutomatically=" + cacheAutomatically
                + ", cacheTtl=" + cacheTtl
                + ", thinkingType=" + thinkingType
                + ", thinkingBudgetTokens=" + thinkingBudgetTokens
                + ", effort=" + effort
                + ", sendThinking=" + sendThinking
                + ", midConversationSystemMessages=" + midConversationSystemMessages
                + ", returnThinking=" + returnThinking
                + ", toolChoiceName=" + toolChoiceName
                + ", disableParallelToolUse=" + disableParallelToolUse
                + ", userId=" + userId
                + ", returnCacheDiagnostics=" + returnCacheDiagnostics
                + ", previousMessageId=" + previousMessageId
                + '}';
    }

    public Builder toBuilder() {
        return builder().overrideWith(this);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder extends DefaultChatRequestParameters.Builder<Builder> {

        private Boolean cacheSystemMessages;
        private Boolean cacheTools;
        private Boolean cacheAutomatically;
        private String cacheTtl;
        private String thinkingType;
        private Integer thinkingBudgetTokens;
        private String effort;
        private Boolean sendThinking;
        private Boolean midConversationSystemMessages;
        private Boolean returnThinking;
        private String toolChoiceName;
        private Boolean disableParallelToolUse;
        private String userId;
        private Boolean returnCacheDiagnostics;
        private String previousMessageId;

        @Override
        public Builder overrideWith(ChatRequestParameters parameters) {
            super.overrideWith(parameters);
            if (parameters instanceof AnthropicChatRequestParameters anthropicParameters) {
                cacheSystemMessages(getOrDefault(anthropicParameters.cacheSystemMessages(), cacheSystemMessages));
                cacheTools(getOrDefault(anthropicParameters.cacheTools(), cacheTools));
                cacheAutomatically(getOrDefault(anthropicParameters.cacheAutomatically(), cacheAutomatically));
                cacheTtl(getOrDefault(anthropicParameters.cacheTtl(), cacheTtl));
                thinkingType(getOrDefault(anthropicParameters.thinkingType(), thinkingType));
                thinkingBudgetTokens(getOrDefault(anthropicParameters.thinkingBudgetTokens(), thinkingBudgetTokens));
                effort(getOrDefault(anthropicParameters.effort(), effort));
                sendThinking(getOrDefault(anthropicParameters.sendThinking(), sendThinking));
                midConversationSystemMessages(getOrDefault(
                        anthropicParameters.midConversationSystemMessages(), midConversationSystemMessages));
                returnThinking(getOrDefault(anthropicParameters.returnThinking(), returnThinking));
                toolChoiceName(getOrDefault(anthropicParameters.toolChoiceName(), toolChoiceName));
                disableParallelToolUse(
                        getOrDefault(anthropicParameters.disableParallelToolUse(), disableParallelToolUse));
                userId(getOrDefault(anthropicParameters.userId(), userId));
                returnCacheDiagnostics(
                        getOrDefault(anthropicParameters.returnCacheDiagnostics(), returnCacheDiagnostics));
                previousMessageId(getOrDefault(anthropicParameters.previousMessageId(), previousMessageId));
            }
            return this;
        }

        public Builder modelName(AnthropicChatModelName modelName) {
            return super.modelName(modelName == null ? null : modelName.toString());
        }

        public Builder cacheSystemMessages(Boolean cacheSystemMessages) {
            this.cacheSystemMessages = cacheSystemMessages;
            return this;
        }

        public Builder cacheTools(Boolean cacheTools) {
            this.cacheTools = cacheTools;
            return this;
        }

        /**
         * See {@link AnthropicChatModel.AnthropicChatModelBuilder#cacheAutomatically(Boolean)}.
         */
        public Builder cacheAutomatically(Boolean cacheAutomatically) {
            this.cacheAutomatically = cacheAutomatically;
            return this;
        }

        /**
         * See {@link AnthropicChatModel.AnthropicChatModelBuilder#cacheTtl(String)}.
         */
        public Builder cacheTtl(String cacheTtl) {
            this.cacheTtl = cacheTtl;
            return this;
        }

        public Builder thinkingType(String thinkingType) {
            this.thinkingType = thinkingType;
            return this;
        }

        public Builder thinkingBudgetTokens(Integer thinkingBudgetTokens) {
            this.thinkingBudgetTokens = thinkingBudgetTokens;
            return this;
        }

        /**
         * See {@link AnthropicChatModel.AnthropicChatModelBuilder#effort(String)}.
         */
        public Builder effort(String effort) {
            this.effort = effort;
            return this;
        }

        public Builder sendThinking(Boolean sendThinking) {
            this.sendThinking = sendThinking;
            return this;
        }

        public Builder midConversationSystemMessages(Boolean midConversationSystemMessages) {
            this.midConversationSystemMessages = midConversationSystemMessages;
            return this;
        }

        public Builder returnThinking(Boolean returnThinking) {
            this.returnThinking = returnThinking;
            return this;
        }

        public Builder toolChoiceName(String toolChoiceName) {
            this.toolChoiceName = toolChoiceName;
            return this;
        }

        public Builder disableParallelToolUse(Boolean disableParallelToolUse) {
            this.disableParallelToolUse = disableParallelToolUse;
            return this;
        }

        public Builder userId(String userId) {
            this.userId = userId;
            return this;
        }

        /**
         * Enables Anthropic's (beta) cache diagnostics for this request, requesting a comparison
         * against the request identified by {@link #previousMessageId(String)}.
         * Requires the {@code cache-diagnosis-2026-04-07} beta header to be set on the model
         * (see {@code beta(String)} on {@link AnthropicChatModel.AnthropicChatModelBuilder} /
         * {@link AnthropicStreamingChatModel.AnthropicStreamingChatModelBuilder}).
         *
         * @see AnthropicCacheDiagnostics
         */
        public Builder returnCacheDiagnostics(Boolean returnCacheDiagnostics) {
            this.returnCacheDiagnostics = returnCacheDiagnostics;
            return this;
        }

        /**
         * The {@code id} of the previous response to compare against; see
         * {@link AnthropicChatRequestParameters#previousMessageId()} for the full contract. Pass
         * {@code null} (the default) on the first turn of a conversation to opt in without a prior
         * message to compare, and the {@code id} of the previous {@link AnthropicChatResponseMetadata}
         * on every subsequent turn.
         *
         * @see AnthropicCacheDiagnostics
         */
        public Builder previousMessageId(String previousMessageId) {
            this.previousMessageId = previousMessageId;
            return this;
        }

        @Override
        public AnthropicChatRequestParameters build() {
            return new AnthropicChatRequestParameters(this);
        }
    }
}
