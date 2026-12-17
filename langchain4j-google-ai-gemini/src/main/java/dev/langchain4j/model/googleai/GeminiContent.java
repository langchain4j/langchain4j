package dev.langchain4j.model.googleai;

import static dev.langchain4j.internal.Utils.mutableCopy;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * @param parts    the parts, as typed values
 * @param role     the role
 * @param rawParts the parts exactly as they are in the JSON, with every field, also the ones {@link GeminiPart} does
 *                 not know; {@code null} when the content was not read from JSON or from stored parts. When present,
 *                 they are what is written to JSON.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
record GeminiContent(List<GeminiPart> parts, String role, @Nullable List<Map<String, Object>> rawParts) {

    GeminiContent {
        parts = mutableCopy(parts);
    }

    GeminiContent(List<GeminiPart> parts, String role) {
        this(parts, role, null);
    }

    @JsonCreator
    static GeminiContent fromRawParts(
            @JsonProperty("parts") @Nullable List<Map<String, Object>> rawParts, @JsonProperty("role") String role) {
        if (rawParts == null) {
            return new GeminiContent(null, role, null);
        }
        List<GeminiPart> parts = new ArrayList<>();
        for (Map<String, Object> rawPart : rawParts) {
            parts.add(Json.convertValue(rawPart, GeminiPart.class));
        }
        return new GeminiContent(parts, role, rawParts);
    }

    @JsonValue
    Map<String, Object> toJsonValue() {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("parts", rawParts != null ? rawParts : parts);
        if (role != null) {
            json.put("role", role);
        }
        return json;
    }

    void addPart(GeminiPart part) {
        parts.add(part);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record GeminiPart(
            @JsonProperty("text") String text,
            @JsonProperty("inlineData") GeminiBlob inlineData,
            @JsonProperty("functionCall") GeminiFunctionCall functionCall,
            @JsonProperty("functionResponse") GeminiFunctionResponse functionResponse,
            @JsonProperty("fileData") GeminiFileData fileData,
            @JsonProperty("executableCode") GeminiExecutableCode executableCode,
            @JsonProperty("codeExecutionResult") GeminiCodeExecutionResult codeExecutionResult,
            @JsonProperty("thought") Boolean thought,
            @JsonProperty("thoughtSignature") String thoughtSignature,
            @JsonProperty("mediaResolution") GeminiMediaResolution mediaResolution) {

        static GeminiPart ofText(String text) {
            return GeminiPart.builder().text(text).build();
        }

        static Builder builder() {
            return new Builder();
        }

        Boolean isThought() {
            return thought;
        }

        static class Builder {
            private String text;
            private GeminiBlob inlineData;
            private GeminiFunctionCall functionCall;
            private GeminiFunctionResponse functionResponse;
            private GeminiFileData fileData;
            private GeminiExecutableCode executableCode;
            private GeminiCodeExecutionResult codeExecutionResult;
            private Boolean thought;
            private String thoughtSignature;
            private GeminiMediaResolution mediaResolution;

            private Builder() {}

            Builder text(String text) {
                this.text = text;
                return this;
            }

            Builder inlineData(GeminiBlob inlineData) {
                this.inlineData = inlineData;
                return this;
            }

            Builder functionCall(GeminiFunctionCall functionCall) {
                this.functionCall = functionCall;
                return this;
            }

            Builder functionResponse(GeminiFunctionResponse functionResponse) {
                this.functionResponse = functionResponse;
                return this;
            }

            Builder fileData(GeminiFileData fileData) {
                this.fileData = fileData;
                return this;
            }

            Builder executableCode(GeminiExecutableCode executableCode) {
                this.executableCode = executableCode;
                return this;
            }

            Builder codeExecutionResult(GeminiCodeExecutionResult codeExecutionResult) {
                this.codeExecutionResult = codeExecutionResult;
                return this;
            }

            Builder thought(Boolean thought) {
                this.thought = thought;
                return this;
            }

            Builder thoughtSignature(String thoughtSignature) {
                this.thoughtSignature = thoughtSignature;
                return this;
            }

            Builder mediaResolution(GeminiMediaResolution mediaResolution) {
                this.mediaResolution = mediaResolution;
                return this;
            }

            GeminiPart build() {
                return new GeminiPart(
                        text,
                        inlineData,
                        functionCall,
                        functionResponse,
                        fileData,
                        executableCode,
                        codeExecutionResult,
                        thought,
                        thoughtSignature,
                        mediaResolution);
            }
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        record GeminiBlob(
                @JsonProperty("mimeType") String mimeType,
                @JsonProperty("data") String data) {}

        @JsonIgnoreProperties(ignoreUnknown = true)
        record GeminiFunctionCall(
                @JsonProperty("id") String id,
                @JsonProperty("name") String name,
                @JsonProperty("args") Map<String, Object> args) {}

        @JsonIgnoreProperties(ignoreUnknown = true)
        record GeminiFunctionResponse(
                @JsonProperty("id") String id,
                @JsonProperty("name") String name,
                @JsonProperty("response") Map<String, String> response) {}

        @JsonIgnoreProperties(ignoreUnknown = true)
        record GeminiFileData(
                @JsonProperty("mimeType") String mimeType,
                @JsonProperty("fileUri") String fileUri) {}

        @JsonIgnoreProperties(ignoreUnknown = true)
        record GeminiExecutableCode(
                @JsonProperty("programmingLanguage") GeminiLanguage programmingLanguage,
                @JsonProperty("code") String code) {
            enum GeminiLanguage {
                PYTHON,
                LANGUAGE_UNSPECIFIED;

                @Override
                public String toString() {
                    return name().toLowerCase(Locale.ROOT);
                }
            }

            GeminiExecutableCode {
                if (programmingLanguage == null) {
                    programmingLanguage = GeminiLanguage.PYTHON;
                }
            }
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        record GeminiCodeExecutionResult(
                @JsonProperty("outcome") GeminiOutcome outcome,
                @JsonProperty("output") String output) {
            // TODO how to deal with the non-OK outcomes?
            enum GeminiOutcome {
                OUTCOME_UNSPECIFIED,
                OUTCOME_OK,
                OUTCOME_FAILED,
                OUTCOME_DEADLINE_EXCEEDED;

                @Override
                public String toString() {
                    return this.name().toLowerCase(Locale.ROOT);
                }
            }
        }
    }
}
