package dev.langchain4j.guardrail.config;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

final class DefaultToolOutputGuardrailsConfig implements ToolOutputGuardrailsConfig {
    DefaultToolOutputGuardrailsConfig(Builder builder) {
        ensureNotNull(builder, "builder");
    }

    static Builder builder() {
        return new Builder();
    }

    static class Builder implements ToolOutputGuardrailsConfigBuilder {
        @Override
        public ToolOutputGuardrailsConfig build() {
            return new DefaultToolOutputGuardrailsConfig(this);
        }
    }
}
