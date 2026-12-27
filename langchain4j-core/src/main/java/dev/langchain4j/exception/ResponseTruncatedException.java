package dev.langchain4j.exception;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;

/**
 * Thrown when a response of the model was cut off by the output token limit ({@link FinishReason#LENGTH}) and
 * therefore cannot be used safely.
 * <p>
 * For example, AI Services throw it when such a response requests tool calls: the arguments of a cut-off tool call can
 * be missing or incomplete, and tool calls the model meant to make can be missing, so none of them is executed.
 * <p>
 * To avoid it, give the chat model a higher output token limit (for example {@code maxOutputTokens}) and try again.
 * The cut-off response is available from {@link #chatResponse()}.
 * <p>
 * The subclass {@link SchemaEnforcementFailedException} is thrown for a response the provider could not keep to the
 * requested JSON schema.
 *
 * @since 1.26.0
 */
public class ResponseTruncatedException extends LangChain4jException {

    private final ChatResponse chatResponse;

    /**
     * Creates the exception.
     *
     * @param message      the detail message
     * @param chatResponse the response that was cut off
     */
    public ResponseTruncatedException(String message, ChatResponse chatResponse) {
        super(message);
        this.chatResponse = ensureNotNull(chatResponse, "chatResponse");
    }

    /**
     * Returns the response that was cut off by the output token limit.
     *
     * @return the cut-off response, never {@code null}
     */
    public ChatResponse chatResponse() {
        return chatResponse;
    }
}
