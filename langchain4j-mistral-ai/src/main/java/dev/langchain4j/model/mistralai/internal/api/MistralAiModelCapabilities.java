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
@JsonDeserialize(builder = MistralAiModelCapabilities.MistralAiModelCapabilitiesBuilder.class)
public class MistralAiModelCapabilities {

    private final Boolean completionChat;
    private final Boolean completionFim;
    private final Boolean functionCalling;
    private final Boolean fineTuning;
    private final Boolean vision;

    @JsonCreator
    private MistralAiModelCapabilities(MistralAiModelCapabilitiesBuilder builder) {
        this.completionChat = builder.completionChat;
        this.completionFim = builder.completionFim;
        this.functionCalling = builder.functionCalling;
        this.fineTuning = builder.fineTuning;
        this.vision = builder.vision;
    }

    public Boolean getCompletionChat() {
        return this.completionChat;
    }

    public Boolean getCompletionFim() {
        return this.completionFim;
    }

    public Boolean getFunctionCalling() {
        return this.functionCalling;
    }

    public Boolean getFineTuning() {
        return this.fineTuning;
    }

    public Boolean getVision() {
        return this.vision;
    }

    @Override
    public int hashCode() {
        return Objects.hash(completionChat, completionFim, functionCalling, fineTuning, vision);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (obj == null || getClass() != obj.getClass()) return false;
        final MistralAiModelCapabilities other = (MistralAiModelCapabilities) obj;
        return Objects.equals(this.completionChat, other.completionChat)
                && Objects.equals(this.completionFim, other.completionFim)
                && Objects.equals(this.functionCalling, other.functionCalling)
                && Objects.equals(this.fineTuning, other.fineTuning)
                && Objects.equals(this.vision, other.vision);
    }

    @Override
    public String toString() {
        return new StringJoiner(", ", "MistralAiModelCapabilities [", "]")
                .add("completionChat=" + this.getCompletionChat())
                .add("completionFim=" + this.getCompletionFim())
                .add("functionCalling=" + this.getFunctionCalling())
                .add("fineTuning=" + this.getFineTuning())
                .add("vision=" + this.getVision())
                .toString();
    }

    public static MistralAiModelCapabilitiesBuilder builder() {
        return new MistralAiModelCapabilitiesBuilder();
    }

    @JsonPOJOBuilder(withPrefix = "")
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    public static class MistralAiModelCapabilitiesBuilder {

        private Boolean completionChat;
        private Boolean completionFim;
        private Boolean functionCalling;
        private Boolean fineTuning;
        private Boolean vision;

        private MistralAiModelCapabilitiesBuilder() {}

        public MistralAiModelCapabilitiesBuilder completionChat(Boolean completionChat) {
            this.completionChat = completionChat;
            return this;
        }

        public MistralAiModelCapabilitiesBuilder completionFim(Boolean completionFim) {
            this.completionFim = completionFim;
            return this;
        }

        public MistralAiModelCapabilitiesBuilder functionCalling(Boolean functionCalling) {
            this.functionCalling = functionCalling;
            return this;
        }

        public MistralAiModelCapabilitiesBuilder fineTuning(Boolean fineTuning) {
            this.fineTuning = fineTuning;
            return this;
        }

        public MistralAiModelCapabilitiesBuilder vision(Boolean vision) {
            this.vision = vision;
            return this;
        }

        public MistralAiModelCapabilities build() {
            return new MistralAiModelCapabilities(this);
        }
    }
}
