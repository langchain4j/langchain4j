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
    private final boolean stopOnFirstFailure;

    DefaultToolInputGuardrailsConfig(Builder builder) {
        ensureNotNull(builder, "builder");
        this.isArgumentsRewriteNoteEnabled = getOrDefault(builder.isArgumentsRewriteNoteEnabled, true);
        this.argumentsRewriteNoteTemplate =
                getOrDefault(builder.argumentsRewriteNoteTemplate, DEFAULT_ARGUMENTS_REWRITE_NOTE_TEMPLATE);
        this.stopOnFirstFailure = getOrDefault(builder.stopOnFirstFailure, false);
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
    public boolean stopOnFirstFailure() {
        return stopOnFirstFailure;
    }

    @Override
    public boolean equals(Object o) {
        return (this == o)
                || ((o instanceof DefaultToolInputGuardrailsConfig that)
                        && (isArgumentsRewriteNoteEnabled == that.isArgumentsRewriteNoteEnabled)
                        && (stopOnFirstFailure == that.stopOnFirstFailure)
                        && argumentsRewriteNoteTemplate
                                .template()
                                .equals(that.argumentsRewriteNoteTemplate.template()));
    }

    @Override
    public int hashCode() {
        return Objects.hash(isArgumentsRewriteNoteEnabled, argumentsRewriteNoteTemplate.template(), stopOnFirstFailure);
    }

    @Override
    @JacocoIgnoreCoverageGenerated
    public String toString() {
        return "DefaultToolInputGuardrailsConfig{isArgumentsRewriteNoteEnabled=%s, argumentsRewriteNoteTemplate='%s', stopOnFirstFailure=%s}"
                .formatted(isArgumentsRewriteNoteEnabled, argumentsRewriteNoteTemplate.template(), stopOnFirstFailure);
    }

    static Builder builder() {
        return new Builder();
    }

    static class Builder implements ToolInputGuardrailsConfigBuilder {

        private @Nullable Boolean isArgumentsRewriteNoteEnabled;
        private @Nullable PromptTemplate argumentsRewriteNoteTemplate;
        private @Nullable Boolean stopOnFirstFailure;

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
        public Builder stopOnFirstFailure(boolean stopOnFirstFailure) {
            this.stopOnFirstFailure = stopOnFirstFailure;
            return this;
        }

        @Override
        public ToolInputGuardrailsConfig build() {
            return new DefaultToolInputGuardrailsConfig(this);
        }
    }
}
