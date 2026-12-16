package dev.langchain4j.service.tool;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.observability.api.event.CompensationReason;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * The outcome of attempting to undo a successful tool execution.
 * If compensation failed, the tool's effects may still be in place.
 *
 * @since 1.26.0
 */
@Experimental
public sealed interface CompensatedToolExecution permits DefaultCompensatedToolExecution {

    /**
     * Returns the execution before compensation. If cancellation interrupted output validation,
     * the result is a message explaining that the tool ran and validation did not finish.
     * The compensating action still receives the original output.
     *
     * @since 1.26.0
     */
    ToolExecution toolExecution();

    /**
     * Returns the reason for compensating this execution.
     *
     * @since 1.26.0
     */
    CompensationReason reason();

    /**
     * Returns the error from the compensating action, empty on success.
     *
     * @since 1.26.0
     */
    Optional<Throwable> compensationError();

    /**
     * Creates a builder for a new {@link CompensatedToolExecution}.
     *
     * @since 1.26.0
     */
    static Builder builder() {
        return new Builder();
    }

    /**
     * Creates an independent builder initialized with these values.
     *
     * @since 1.26.0
     */
    default Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * Builds a {@link CompensatedToolExecution}.
     *
     * @since 1.26.0
     */
    @Experimental
    final class Builder {

        ToolExecution toolExecution;
        CompensationReason reason;
        Throwable compensationError;

        private Builder() {}

        private Builder(CompensatedToolExecution source) {
            this.toolExecution = source.toolExecution();
            this.reason = source.reason();
            this.compensationError = source.compensationError().orElse(null);
        }

        /**
         * Sets the execution before compensation.
         *
         * @since 1.26.0
         */
        public Builder toolExecution(ToolExecution toolExecution) {
            this.toolExecution = toolExecution;
            return this;
        }

        /**
         * Sets the reason for compensating this execution.
         *
         * @since 1.26.0
         */
        public Builder reason(CompensationReason reason) {
            this.reason = reason;
            return this;
        }

        /**
         * Sets the failure of the compensating action, or {@code null} for success.
         *
         * @since 1.26.0
         */
        public Builder compensationError(@Nullable Throwable compensationError) {
            this.compensationError = compensationError;
            return this;
        }

        /**
         * Validates the inputs and builds the value.
         *
         * @throws IllegalArgumentException if a required input is missing or invalid
         *
         * @since 1.26.0
         */
        public CompensatedToolExecution build() {
            return new DefaultCompensatedToolExecution(this);
        }
    }
}

record DefaultCompensatedToolExecution(
        ToolExecution toolExecution, CompensationReason reason, Optional<Throwable> compensationError)
        implements CompensatedToolExecution {

    DefaultCompensatedToolExecution(CompensatedToolExecution.Builder builder) {
        this(
                ensureNotNull(builder.toolExecution, "toolExecution"),
                ensureNotNull(builder.reason, "reason"),
                Optional.ofNullable(builder.compensationError));
    }
}
