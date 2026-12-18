package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNegative;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.model.chat.request.ChatRequest;
import java.util.concurrent.Executor;

/**
 * The prepared model request and the channel for announcing calls as they arrive.
 *
 * @since 1.26.0
 */
@Experimental
public sealed interface ToolLoopModelRequest permits DefaultToolLoopModelRequest {

    /**
     * Returns the request to send to the model after tool selection and transformation.
     *
     * @since 1.26.0
     */
    ChatRequest chatRequest();

    /**
     * Reports a complete call at its zero-based position in the response. The runner decides
     * whether to start it eagerly and starts each position at most once. The adapter still
     * delivers the announcement to its users regardless of that decision.
     * The execution profile must support eager starts and every gatekeeper must allow the call.
     * The latest eligible call waits for the next distinct position or the complete response.
     * A duplicate announcement does not release it. This prevents execution of a call cut off by
     * the output token limit.
     * A policy decision defers all calls of the round. An unmatched position fails the run
     * with an {@link IllegalStateException}. If the response includes unannounced calls, each
     * announced position must be the call's index in the final list. An offset can cause a
     * duplicate execution and assign the first result to the wrong call.
     *
     * @throws IllegalArgumentException if {@code position} is negative or {@code call} is {@code null}
     * @throws IllegalStateException if the invoker's response future has already completed
     *
     * @since 1.26.0
     */
    void announce(int position, ToolExecutionRequest call);

    /**
     * Creates a builder for a new {@link ToolLoopModelRequest}.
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
     * Builds a {@link ToolLoopModelRequest}.
     *
     * @since 1.26.0
     */
    @Experimental
    final class Builder {

        ChatRequest chatRequest;
        Executor afterRegistration = Runnable::run;
        ToolCallAnnouncer onAnnouncement = (position, call) -> {};

        private Builder() {}

        private Builder(ToolLoopModelRequest source) {
            this.chatRequest = source.chatRequest();
            var request = (DefaultToolLoopModelRequest) source;
            this.onAnnouncement = request.onAnnouncement();
            this.afterRegistration = request.afterRegistration();
        }

        /**
         * Sets the request to send to the model after tool selection and transformation.
         *
         * @since 1.26.0
         */
        public Builder chatRequest(ChatRequest chatRequest) {
            this.chatRequest = chatRequest;
            return this;
        }

        /**
         * Sets the announcer for complete tool calls. The default ignores announcements.
         * Use {@link ToolCallAnnouncer#from} to adapt an existing callback.
         *
         * @since 1.26.0
         */
        public Builder onAnnouncement(ToolCallAnnouncer onAnnouncement) {
            this.onAnnouncement = onAnnouncement;
            return this;
        }

        /**
         * Validates the inputs and builds the value.
         *
         * @throws IllegalArgumentException if a required input is missing or invalid
         *
         * @since 1.26.0
         */
        public ToolLoopModelRequest build() {
            return new DefaultToolLoopModelRequest(this);
        }
    }
}

record DefaultToolLoopModelRequest(
        ChatRequest chatRequest, ToolCallAnnouncer onAnnouncement, Executor afterRegistration)
        implements ToolLoopModelRequest {

    DefaultToolLoopModelRequest(ToolLoopModelRequest.Builder builder) {
        this(
                ensureNotNull(builder.chatRequest, "chatRequest"),
                ensureNotNull(builder.onAnnouncement, "onAnnouncement"),
                builder.afterRegistration);
    }

    @Override
    public void announce(int position, ToolExecutionRequest call) {
        onAnnouncement.announce(ensureNotNegative(position, "position"), ensureNotNull(call, "call"));
    }
}
