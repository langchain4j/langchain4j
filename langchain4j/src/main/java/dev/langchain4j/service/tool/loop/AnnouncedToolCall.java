package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNegative;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;

/**
 * One complete tool call announced while the model is still streaming its response.
 *
 * @since 1.26.0
 */
@Experimental
public sealed interface AnnouncedToolCall permits DefaultAnnouncedToolCall {

    /**
     * Returns the zero-based position among the calls of this response.
     *
     * @since 1.26.0
     */
    int position();

    /**
     * Returns the announced tool call.
     *
     * @since 1.26.0
     */
    ToolExecutionRequest request();

    /**
     * Returns the one-based tool round within this run.
     *
     * @since 1.26.0
     */
    int round();

    /**
     * Returns the context of this invocation.
     *
     * @since 1.26.0
     */
    InvocationContext invocationContext();

    /**
     * Creates a builder for a new {@link AnnouncedToolCall}.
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
     * Builds a {@link AnnouncedToolCall}.
     *
     * @since 1.26.0
     */
    @Experimental
    final class Builder {

        Integer position;
        ToolExecutionRequest request;
        int round;
        InvocationContext invocationContext;

        private Builder() {}

        private Builder(AnnouncedToolCall source) {
            this.position = source.position();
            this.request = source.request();
            this.round = source.round();
            this.invocationContext = source.invocationContext();
        }

        /**
         * Sets the zero-based position among the calls of this response.
         *
         * @since 1.26.0
         */
        public Builder position(int position) {
            this.position = position;
            return this;
        }

        /**
         * Sets the announced tool call.
         *
         * @since 1.26.0
         */
        public Builder request(ToolExecutionRequest request) {
            this.request = request;
            return this;
        }

        /**
         * Sets the one-based tool round within this run.
         *
         * @since 1.26.0
         */
        public Builder round(int round) {
            this.round = round;
            return this;
        }

        /**
         * Sets the context of this invocation.
         *
         * @since 1.26.0
         */
        public Builder invocationContext(InvocationContext invocationContext) {
            this.invocationContext = invocationContext;
            return this;
        }

        /**
         * Validates the inputs and builds the value.
         *
         * @throws IllegalArgumentException if a required input is missing or invalid
         *
         * @since 1.26.0
         */
        public AnnouncedToolCall build() {
            return new DefaultAnnouncedToolCall(this);
        }
    }
}

record DefaultAnnouncedToolCall(
        int position, ToolExecutionRequest request, int round, InvocationContext invocationContext)
        implements AnnouncedToolCall {

    DefaultAnnouncedToolCall(AnnouncedToolCall.Builder builder) {
        this(
                ensureNotNegative(ensureNotNull(builder.position, "position"), "position"),
                ensureNotNull(builder.request, "request"),
                ensureGreaterThanZero(builder.round, "round"),
                ensureNotNull(builder.invocationContext, "invocationContext"));
    }
}
