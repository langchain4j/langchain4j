package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.internal.ValidationUtils.ensureTrue;

import dev.langchain4j.Experimental;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.response.ChatResponse;

/**
 * The full response, including metadata, of a model turn that requests tools.
 *
 * @since 1.26.0
 */
@Experimental
public sealed interface ToolCallResponse permits DefaultToolCallResponse {

    /**
     * Returns the model response containing tool calls.
     *
     * @since 1.26.0
     */
    ChatResponse response();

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
     * Creates a builder for a new {@link ToolCallResponse}.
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
     * Builds a {@link ToolCallResponse}.
     *
     * @since 1.26.0
     */
    @Experimental
    final class Builder {

        ChatResponse response;
        int round;
        InvocationContext invocationContext;

        private Builder() {}

        private Builder(ToolCallResponse source) {
            this.response = source.response();
            this.round = source.round();
            this.invocationContext = source.invocationContext();
        }

        /**
         * Sets the model response containing tool calls.
         *
         * @since 1.26.0
         */
        public Builder response(ChatResponse response) {
            this.response = response;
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
        public ToolCallResponse build() {
            ensureNotNull(response, "response");
            ensureTrue(response.aiMessage().hasToolExecutionRequests(), "response must request tools");
            return new DefaultToolCallResponse(this);
        }
    }
}

record DefaultToolCallResponse(ChatResponse response, int round, InvocationContext invocationContext)
        implements ToolCallResponse {

    DefaultToolCallResponse(ToolCallResponse.Builder builder) {
        this(
                builder.response,
                ensureGreaterThanZero(builder.round, "round"),
                ensureNotNull(builder.invocationContext, "invocationContext"));
    }
}
