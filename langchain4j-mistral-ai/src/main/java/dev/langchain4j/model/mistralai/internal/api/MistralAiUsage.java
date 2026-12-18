package dev.langchain4j.model.mistralai.internal.api;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder;
import java.util.Objects;
import java.util.StringJoiner;

@JsonInclude(NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonDeserialize(builder = MistralAiUsage.MistralAiUsageBuilder.class)
public class MistralAiUsage {

    private final Integer promptTokens;
    private final Integer totalTokens;
    private final Integer completionTokens;
    private final MistralAiPromptTokensDetails promptTokensDetails;
    private final Integer numCachedTokens;

    @JsonCreator
    private MistralAiUsage(MistralAiUsageBuilder builder) {
        this.completionTokens = builder.completionTokens;
        this.promptTokens = builder.promptTokens;
        this.totalTokens = builder.totalTokens;
        this.promptTokensDetails = builder.promptTokensDetails;
        this.numCachedTokens = builder.numCachedTokens;
    }

    public Integer getPromptTokens() {
        return this.promptTokens;
    }

    public Integer getTotalTokens() {
        return this.totalTokens;
    }

    public Integer getCompletionTokens() {
        return this.completionTokens;
    }

    public MistralAiPromptTokensDetails getPromptTokensDetails() {
        return this.promptTokensDetails;
    }

    public Integer getNumCachedTokens() {
        return this.numCachedTokens;
    }

    @Override
    public int hashCode() {
        int hash = 3;
        hash = 89 * hash + Objects.hashCode(this.promptTokens);
        hash = 89 * hash + Objects.hashCode(this.totalTokens);
        hash = 89 * hash + Objects.hashCode(this.completionTokens);
        hash = 89 * hash + Objects.hashCode(this.promptTokensDetails);
        hash = 89 * hash + Objects.hashCode(this.numCachedTokens);
        return hash;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (obj == null || getClass() != obj.getClass()) return false;
        final MistralAiUsage other = (MistralAiUsage) obj;
        return Objects.equals(this.promptTokens, other.promptTokens)
                && Objects.equals(this.totalTokens, other.totalTokens)
                && Objects.equals(this.completionTokens, other.completionTokens)
                && Objects.equals(this.promptTokensDetails, other.promptTokensDetails)
                && Objects.equals(this.numCachedTokens, other.numCachedTokens);
    }

    @Override
    public String toString() {
        return new StringJoiner(", ", "MistralAiUsage [", "]")
                .add("promptTokens=" + this.getPromptTokens())
                .add("totalTokens=" + this.getTotalTokens())
                .add("completionTokens=" + this.getCompletionTokens())
                .add("promptTokensDetails=" + this.getPromptTokensDetails())
                .add("numCachedTokens=" + this.getNumCachedTokens())
                .toString();
    }

    public static MistralAiUsageBuilder builder() {
        return new MistralAiUsageBuilder();
    }

    @JsonPOJOBuilder(withPrefix = "")
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    public static class MistralAiUsageBuilder {

        private Integer promptTokens;
        private Integer totalTokens;
        private Integer completionTokens;
        private MistralAiPromptTokensDetails promptTokensDetails;
        private Integer numCachedTokens;

        public MistralAiUsageBuilder promptTokens(Integer promptTokens) {
            this.promptTokens = promptTokens;
            return this;
        }

        public MistralAiUsageBuilder totalTokens(Integer totalTokens) {
            this.totalTokens = totalTokens;
            return this;
        }

        public MistralAiUsageBuilder completionTokens(Integer completionTokens) {
            this.completionTokens = completionTokens;
            return this;
        }

        public MistralAiUsageBuilder promptTokensDetails(MistralAiPromptTokensDetails promptTokensDetails) {
            this.promptTokensDetails = promptTokensDetails;
            return this;
        }

        public MistralAiUsageBuilder numCachedTokens(Integer numCachedTokens) {
            this.numCachedTokens = numCachedTokens;
            return this;
        }

        public MistralAiUsage build() {
            return new MistralAiUsage(this);
        }
    }
}
