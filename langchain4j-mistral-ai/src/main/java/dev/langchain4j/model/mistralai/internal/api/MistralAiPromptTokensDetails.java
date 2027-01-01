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
@JsonDeserialize(builder = MistralAiPromptTokensDetails.MistralAiPromptTokensDetailsBuilder.class)
public class MistralAiPromptTokensDetails {

    private final Integer cachedTokens;

    @JsonCreator
    private MistralAiPromptTokensDetails(MistralAiPromptTokensDetailsBuilder builder) {
        this.cachedTokens = builder.cachedTokens;
    }

    public Integer getCachedTokens() {
        return this.cachedTokens;
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(this.cachedTokens);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (obj == null || getClass() != obj.getClass()) return false;
        final MistralAiPromptTokensDetails other = (MistralAiPromptTokensDetails) obj;
        return Objects.equals(this.cachedTokens, other.cachedTokens);
    }

    @Override
    public String toString() {
        return new StringJoiner(", ", "MistralAiPromptTokensDetails [", "]")
                .add("cachedTokens=" + this.getCachedTokens())
                .toString();
    }

    public static MistralAiPromptTokensDetailsBuilder builder() {
        return new MistralAiPromptTokensDetailsBuilder();
    }

    @JsonPOJOBuilder(withPrefix = "")
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    public static class MistralAiPromptTokensDetailsBuilder {

        private Integer cachedTokens;

        public MistralAiPromptTokensDetailsBuilder cachedTokens(Integer cachedTokens) {
            this.cachedTokens = cachedTokens;
            return this;
        }

        public MistralAiPromptTokensDetails build() {
            return new MistralAiPromptTokensDetails(this);
        }
    }
}
