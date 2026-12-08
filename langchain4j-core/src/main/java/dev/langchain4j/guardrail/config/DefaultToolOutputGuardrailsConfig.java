package dev.langchain4j.guardrail.config;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

final class DefaultToolOutputGuardrailsConfig implements ToolOutputGuardrailsConfig {
    private final int maxAttempts;

    DefaultToolOutputGuardrailsConfig(Builder builder) {
        ensureNotNull(builder, "builder");
        this.maxAttempts = builder.maxAttempts;
    }

    static Builder builder() {
        return new Builder();
    }

    @Override
    public int maxAttempts() {
        return this.maxAttempts;
    }

    static class Builder implements ToolOutputGuardrailsConfigBuilder {
        private int maxAttempts = MAX_ATTEMPTS_DEFAULT;

        @Override
        public Builder maxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
            return this;
        }

        @Override
        public ToolOutputGuardrailsConfig build() {
            return new DefaultToolOutputGuardrailsConfig(this);
        }
    }
}
