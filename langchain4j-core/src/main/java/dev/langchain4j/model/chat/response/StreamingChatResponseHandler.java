package dev.langchain4j.model.chat.response;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.chat.StreamingChatModel;

/**
 * Represents a handler for a {@link StreamingChatModel} response.
 * <p>
 * To be able to cancel the streaming, implement the callbacks that accept a context,
 * such as {@link #onPartialResponse(PartialResponse, PartialResponseContext)},
 * and call {@code context.streamingHandle().cancel()}.
 * See {@link StreamingHandle} for details.
 *
 * @see StreamingChatModel
 * @see StreamingHandle
 */
public interface StreamingChatResponseHandler {

    /**
     * Invoked each time the model generates a partial textual response, usually a single token.
     * <p>
     * Please note that some LLM providers do not stream individual tokens, but send responses in batches.
     * In such cases, this callback may receive multiple tokens at once.
     * <p>
     * Either this or the {@link #onPartialResponse(PartialResponse, PartialResponseContext)} method
     * should be implemented if you want to consume tokens as soon as they become available.
     * <p>
     * This method does not provide a {@link StreamingHandle}, so the streaming cannot be cancelled from it.
     * Implement {@link #onPartialResponse(PartialResponse, PartialResponseContext)} instead if you need to cancel.
     *
     * @param partialResponse A partial textual response, usually a single token.
     * @see #onPartialResponse(PartialResponse, PartialResponseContext)
     */
    default void onPartialResponse(String partialResponse) {}

    /**
     * Invoked each time the model generates a partial textual response, usually a single token.
     * <p>
     * Please note that some LLM providers do not stream individual tokens, but send responses in batches.
     * In such cases, this callback may receive multiple tokens at once.
     * <p>
     * Either this or the {@link #onPartialResponse(String)} method
     * should be implemented if you want to consume tokens as soon as they become available.
     *
     * @param partialResponse A partial textual response, usually a single token.
     * @param context         A partial response context.
     *                        Contains a {@link StreamingHandle} that can be used to cancel streaming.
     * @see #onPartialResponse(String)
     * @since 1.8.0
     */
    @Experimental
    default void onPartialResponse(PartialResponse partialResponse, PartialResponseContext context) {
        onPartialResponse(partialResponse.text());
    }

    /**
     * Invoked each time the model generates a partial thinking/reasoning text, usually a single token.
     * <p>
     * Please note that some LLM providers do not stream individual tokens, but send thinking tokens in batches.
     * In such cases, this callback may receive multiple tokens at once.
     * <p>
     * Either this or the {@link #onPartialThinking(PartialThinking, PartialThinkingContext)} method
     * should be implemented if you want to consume thinking tokens as soon as they become available.
     * <p>
     * This method does not provide a {@link StreamingHandle}, so the streaming cannot be cancelled from it.
     * Implement {@link #onPartialThinking(PartialThinking, PartialThinkingContext)} instead if you need to cancel.
     *
     * @param partialThinking A partial thinking text, usually a single token.
     * @see #onPartialThinking(PartialThinking, PartialThinkingContext)
     * @since 1.2.0
     */
    @Experimental
    default void onPartialThinking(PartialThinking partialThinking) {}

    /**
     * Invoked each time the model generates a partial thinking/reasoning text, usually a single token.
     * <p>
     * Please note that some LLM providers do not stream individual tokens, but send thinking tokens in batches.
     * In such cases, this callback may receive multiple tokens at once.
     * <p>
     * Either this or the {@link #onPartialThinking(PartialThinking)} method
     * should be implemented if you want to consume thinking tokens as soon as they become available.
     *
     * @param partialThinking A partial thinking text, usually a single token.
     * @param context         A partial thinking context.
     *                        Contains a {@link StreamingHandle} that can be used to cancel streaming.
     * @see #onPartialThinking(PartialThinking)
     * @since 1.8.0
     */
    @Experimental
    default void onPartialThinking(PartialThinking partialThinking, PartialThinkingContext context) {
        onPartialThinking(partialThinking);
    }

    /**
     * This callback is invoked each time the model generates a partial tool call,
     * which contains a single token of the tool's arguments.
     * It is typically invoked multiple times for a single tool call
     * until {@link #onCompleteToolCall(CompleteToolCall)} is eventually invoked,
     * indicating that the streaming for that tool call is finished.
     * <p>
     * Here's an example of what streaming a single tool call might look like:
     * <pre>
     * 1. onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = "{\"")
     * 2. onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = "city")
     * 3. onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = ""\":\"")
     * 4. onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = "Mun")
     * 5. onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = "ich")
     * 6. onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = "\"}")
     * 7. onCompleteToolCall(index = 0, id = "call_abc", name = "get_weather", arguments = "{\"city\":\"Munich\"}")
     * </pre>
     * <p>
     * If the model decides to call multiple tools, the index will increment, allowing you to correlate.
     * <p>
     * Please note that not all LLM providers stream tool calls token by token.
     * Some providers (e.g., Bedrock, Google, Mistral, Ollama) return only complete tool calls.
     * In those cases, this callback won't be invoked - only {@link #onCompleteToolCall(CompleteToolCall)}
     * will be called.
     * <p>
     * Either this or the {@link #onPartialToolCall(PartialToolCall, PartialToolCallContext)} method
     * should be implemented if you want to consume partial tool calls as soon as they become available.
     * <p>
     * This method does not provide a {@link StreamingHandle}, so the streaming cannot be cancelled from it.
     * Implement {@link #onPartialToolCall(PartialToolCall, PartialToolCallContext)} instead if you need to cancel.
     *
     * @param partialToolCall A partial tool call that contains
     *                        the index, tool ID, tool name and partial arguments.
     * @see #onPartialToolCall(PartialToolCall, PartialToolCallContext)
     * @since 1.2.0
     */
    @Experimental
    default void onPartialToolCall(PartialToolCall partialToolCall) {}

    /**
     * This callback is invoked each time the model generates a partial tool call,
     * which contains a single token of the tool's arguments.
     * It is typically invoked multiple times for a single tool call
     * until {@link #onCompleteToolCall(CompleteToolCall)} is eventually invoked,
     * indicating that the streaming for that tool call is finished.
     * <p>
     * Here's an example of what streaming a single tool call might look like:
     * <pre>
     * 1. onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = "{\"")
     * 2. onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = "city")
     * 3. onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = ""\":\"")
     * 4. onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = "Mun")
     * 5. onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = "ich")
     * 6. onPartialToolCall(index = 0, id = "call_abc", name = "get_weather", partialArguments = "\"}")
     * 7. onCompleteToolCall(index = 0, id = "call_abc", name = "get_weather", arguments = "{\"city\":\"Munich\"}")
     * </pre>
     * <p>
     * If the model decides to call multiple tools, the index will increment, allowing you to correlate.
     * <p>
     * Please note that not all LLM providers stream tool calls token by token.
     * Some providers (e.g., Bedrock, Google, Mistral, Ollama) return only complete tool calls.
     * In those cases, this callback won't be invoked - only {@link #onCompleteToolCall(CompleteToolCall)}
     * will be called.
     * <p>
     * Either this or the {@link #onPartialToolCall(PartialToolCall)} method
     * should be implemented if you want to consume partial tool calls as soon as they become available.
     *
     * @param partialToolCall A partial tool call that contains
     *                        the index, tool ID, tool name and partial arguments.
     * @param context         A partial tool call context.
     *                        Contains a {@link StreamingHandle} that can be used to cancel streaming.
     * @see #onPartialToolCall(PartialToolCall)
     * @since 1.8.0
     */
    @Experimental
    default void onPartialToolCall(PartialToolCall partialToolCall, PartialToolCallContext context) {
        onPartialToolCall(partialToolCall);
    }

    /**
     * Invoked when the model has finished streaming a single tool call.
     *
     * @param completeToolCall A complete tool call that contains
     *                         the index, tool ID, tool name, and fully assembled arguments.
     * @since 1.2.0
     */
    @Experimental
    default void onCompleteToolCall(CompleteToolCall completeToolCall) {}

    /**
     * Invoked when a provider emits a raw streaming event that is <b>not</b> already exposed through one of the
     * typed callbacks (such as {@link #onPartialResponse(PartialResponse, PartialResponseContext)},
     * {@link #onPartialThinking(PartialThinking, PartialThinkingContext)},
     * {@link #onPartialToolCall(PartialToolCall, PartialToolCallContext)} or
     * {@link #onCompleteToolCall(CompleteToolCall)}).
     * <p>
     * This acts as an escape hatch for provider-specific events that langchain4j does not model, such as
     * server-tool lifecycle events (e.g., OpenAI's {@code response.web_search_call.in_progress}).
     * <p>
     * An event that causes a typed callback is not repeated here. This is decided for each event separately, so another
     * event can still contain data that a typed callback has already delivered: for example, OpenAI sends the complete
     * text and the complete tool call once more at the end. The events delivered here can also change between releases,
     * when more of them get a typed callback.
     * <p>
     * Raw events are unfiltered provider data. They can contain, for example, thinking that the model is configured
     * not to return.
     * <p>
     * Not all model integrations deliver raw events.
     * The event type depends on the provider implementation. Implementations using the
     * {@code dev.langchain4j.http.client.HttpClient} abstraction (e.g., OpenAI, Anthropic, Google AI Gemini)
     * typically expose {@code ServerSentEvent}; other implementations can expose provider-specific event objects
     * (e.g., the OpenAI official Responses model exposes the SDK's {@code ResponseStreamEvent}).
     *
     * @param rawEvent A raw provider streaming event.
     * @since 1.17.0
     */
    default void onUnmappedRawEvent(Object rawEvent) {}

    /**
     * Invoked when the model has finished streaming a response.
     *
     * @param completeResponse The complete response generated by the model,
     *                         containing all assembled partial text and tool calls.
     */
    void onCompleteResponse(ChatResponse completeResponse);

    /**
     * This method is invoked when the request fails, before or during streaming, including when the request is
     * invalid (for example when it has no messages, or a parameter the model does not support). It can be called on
     * the thread that called {@code chat(...)}, before {@code chat(...)} returns. If this method throws in that case,
     * the exception is thrown from {@code chat(...)}; if it throws on another thread, or after {@code chat(...)}
     * returned, the exception is logged.
     * <p>
     * This method is also invoked when one of the other methods of this handler throws, for example
     * {@link #onPartialResponse(String)} or {@link #onCompleteResponse(ChatResponse)}. So it can be invoked more than
     * once, and before or after {@link #onCompleteResponse(ChatResponse)}: do not treat it as the end of the stream.
     * If you wait for the outcome of a request, complete a {@code CompletableFuture} from both
     * {@link #onCompleteResponse(ChatResponse)} and this method: only the first completion counts.
     *
     * @param error The error that occurred
     */
    void onError(Throwable error);
}
