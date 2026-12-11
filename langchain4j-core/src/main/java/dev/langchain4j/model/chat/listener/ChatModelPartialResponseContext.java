package dev.langchain4j.model.chat.listener;

import dev.langchain4j.Experimental;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.ChatRequestOptions;
import dev.langchain4j.model.chat.request.ChatRequest;

import java.util.Map;
import java.util.UUID;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

/**
 * The context of the first chunk of a streamed response.
 * It contains the corresponding {@link ChatRequest}, {@link ModelProvider} and attributes.
 * The attributes can be used to pass data between methods of a {@link ChatModelListener}
 * or between multiple {@link ChatModelListener}s.
 * <p>
 * The listener gets the arrival time of the first chunk by reading the clock itself when
 * {@link ChatModelListener#onFirstPartialResponse(ChatModelPartialResponseContext)} is called,
 * as {@link ChatModelListener#onResponse(ChatModelResponseContext)} does today.
 *
 * @since 1.26.0
 */
public class ChatModelPartialResponseContext {

    private final ChatRequest chatRequest;
    private final ModelProvider modelProvider;
    private final Map<Object, Object> attributes;
    private final UUID invocationId;

    private ChatModelPartialResponseContext(Builder builder) {
        this.chatRequest = ensureNotNull(builder.chatRequest, "chatRequest");
        this.modelProvider = builder.modelProvider;
        this.attributes = ensureNotNull(builder.attributes, "attributes");
        this.invocationId = builder.invocationId;
    }

    public ChatRequest chatRequest() {
        return chatRequest;
    }

    public ModelProvider modelProvider() {
        return modelProvider;
    }

    /**
     * @return The attributes map. It can be used to pass data between methods of a {@link ChatModelListener}
     * or between multiple {@link ChatModelListener}s.
     */
    public Map<Object, Object> attributes() {
        return attributes;
    }

    /**
     * @return the id of the AI Service invocation in which this call is made: the one passed with
     * {@link ChatRequestOptions.Builder#invocationId(UUID)} if any, otherwise the invocation that makes the call (the
     * AI Service's own chat model calls, including those after tool executions, and the calls made by its tools,
     * guardrails, retrieval, chat memory, ...), otherwise {@code null}, for example when the model is called outside
     * of an AI Service. It is the {@link InvocationContext#invocationId()} of the AI Service invocation, not an id of
     * this model call.
     * @since 1.26.0
     */
    @Experimental
    public UUID invocationId() {
        return invocationId;
    }

    /**
     * @since 1.26.0
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * @since 1.26.0
     */
    public static final class Builder {

        private ChatRequest chatRequest;
        private ModelProvider modelProvider;
        private Map<Object, Object> attributes;
        private UUID invocationId;

        Builder() {}

        /**
         * Required: {@link #build()} fails if it is not set.
         */
        public Builder chatRequest(ChatRequest chatRequest) {
            this.chatRequest = chatRequest;
            return this;
        }

        public Builder modelProvider(ModelProvider modelProvider) {
            this.modelProvider = modelProvider;
            return this;
        }

        /**
         * Required: {@link #build()} fails if it is not set.
         */
        public Builder attributes(Map<Object, Object> attributes) {
            this.attributes = attributes;
            return this;
        }

        /**
         * Sets the id of the AI Service invocation in which the call is made, see {@link #invocationId()} of the
         * context. LangChain4j sets it for the listeners; set it yourself only when you create the context yourself.
         *
         * @since 1.26.0
         */
        @Experimental
        public Builder invocationId(UUID invocationId) {
            this.invocationId = invocationId;
            return this;
        }

        public ChatModelPartialResponseContext build() {
            return new ChatModelPartialResponseContext(this);
        }
    }
}
