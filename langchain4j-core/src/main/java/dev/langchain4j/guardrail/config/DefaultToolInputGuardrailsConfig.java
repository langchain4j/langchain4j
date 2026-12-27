package dev.langchain4j.guardrail.config;

import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.internal.ArgumentsRewriteNoteTemplates;
import dev.langchain4j.internal.JacocoIgnoreCoverageGenerated;
import dev.langchain4j.model.input.PromptTemplate;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

final class DefaultToolInputGuardrailsConfig implements ToolInputGuardrailsConfig {

    private final boolean isArgumentsRewriteNoteEnabled;
    private final PromptTemplate argumentsRewriteNoteTemplate;

    DefaultToolInputGuardrailsConfig(Builder builder) {
        ensureNotNull(builder, "builder");
        this.isArgumentsRewriteNoteEnabled = getOrDefault(builder.isArgumentsRewriteNoteEnabled, true);
        this.argumentsRewriteNoteTemplate =
                getOrDefault(builder.argumentsRewriteNoteTemplate, DEFAULT_ARGUMENTS_REWRITE_NOTE_TEMPLATE);
    }

    @Override
    public boolean isArgumentsRewriteNoteEnabled() {
        return isArgumentsRewriteNoteEnabled;
    }

    @Override
    public PromptTemplate argumentsRewriteNoteTemplate() {
        return argumentsRewriteNoteTemplate;
    }

    @Override
    public boolean equals(Object o) {
        return (this == o)
                || ((o instanceof DefaultToolInputGuardrailsConfig that)
                        && (isArgumentsRewriteNoteEnabled == that.isArgumentsRewriteNoteEnabled)
                        && argumentsRewriteNoteTemplate
                                .template()
                                .equals(that.argumentsRewriteNoteTemplate.template()));
    }

    @Override
    public int hashCode() {
        return Objects.hash(isArgumentsRewriteNoteEnabled, argumentsRewriteNoteTemplate.template());
    }

    @Override
    @JacocoIgnoreCoverageGenerated
    public String toString() {
        return "DefaultToolInputGuardrailsConfig{isArgumentsRewriteNoteEnabled=%s, argumentsRewriteNoteTemplate='%s'}"
                .formatted(isArgumentsRewriteNoteEnabled, argumentsRewriteNoteTemplate.template());
    }

    static Builder builder() {
        return new Builder();
    }

    static class Builder implements ToolInputGuardrailsConfigBuilder {

        private @Nullable Boolean isArgumentsRewriteNoteEnabled;
        private @Nullable PromptTemplate argumentsRewriteNoteTemplate;

        @Override
        public Builder argumentsRewriteNoteEnabled(boolean isEnabled) {
            this.isArgumentsRewriteNoteEnabled = isEnabled;
            return this;
        }

        @Override
        public Builder argumentsRewriteNoteTemplate(PromptTemplate template) {
            this.argumentsRewriteNoteTemplate = ArgumentsRewriteNoteTemplates.ensureValid(template);
            return this;
        }

        @Override
        public ToolInputGuardrailsConfig build() {
            return new DefaultToolInputGuardrailsConfig(this);
        }
    }
}
