package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.chat.request.ChatRequest;
import java.util.function.BiFunction;

/**
 * Transforms each request the tool loop sends to the model, including the first request.
 *
 * @since 1.26.0
 */
@Experimental
@FunctionalInterface
public interface ChatRequestTransformer {

    /**
     * Transforms the request after the runner has applied the effective tools.
     *
     * @param request the prepared model request
     * @param memoryId the chat memory ID of the invocation
     * @return the request to send to the model
     * @since 1.26.0
     */
    ChatRequest transform(ChatRequest request, Object memoryId);

    /**
     * Adapts an existing AI Service request transformer.
     *
     * @param transformer the function that receives the request and memory ID
     * @return a transformer that delegates to the function
     * @throws IllegalArgumentException if the function is {@code null}
     * @since 1.26.0
     */
    static ChatRequestTransformer from(BiFunction<ChatRequest, Object, ChatRequest> transformer) {
        return ensureNotNull(transformer, "transformer")::apply;
    }
}
