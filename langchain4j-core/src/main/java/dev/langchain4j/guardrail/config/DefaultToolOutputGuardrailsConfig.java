package dev.langchain4j.guardrail.config;

import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.internal.JacocoIgnoreCoverageGenerated;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

final class DefaultToolOutputGuardrailsConfig implements ToolOutputGuardrailsConfig {

    private final boolean stopOnFirstFailure;

    DefaultToolOutputGuardrailsConfig(Builder builder) {
        ensureNotNull(builder, "builder");
        this.stopOnFirstFailure = getOrDefault(builder.stopOnFirstFailure, false);
    }

    @Override
    public boolean stopOnFirstFailure() {
        return stopOnFirstFailure;
    }

    @Override
    public boolean equals(Object o) {
        return (this == o)
                || ((o instanceof DefaultToolOutputGuardrailsConfig that)
                        && (stopOnFirstFailure == that.stopOnFirstFailure));
    }

    @Override
    public int hashCode() {
        return Objects.hash(stopOnFirstFailure);
    }

    @Override
    @JacocoIgnoreCoverageGenerated
    public String toString() {
        return "DefaultToolOutputGuardrailsConfig{stopOnFirstFailure=%s}".formatted(stopOnFirstFailure);
    }

    static Builder builder() {
        return new Builder();
    }

    static class Builder implements ToolOutputGuardrailsConfigBuilder {

        private @Nullable Boolean stopOnFirstFailure;

        @Override
        public Builder stopOnFirstFailure(boolean stopOnFirstFailure) {
            this.stopOnFirstFailure = stopOnFirstFailure;
            return this;
        }

        @Override
        public ToolOutputGuardrailsConfig build() {
            return new DefaultToolOutputGuardrailsConfig(this);
        }
    }
}
