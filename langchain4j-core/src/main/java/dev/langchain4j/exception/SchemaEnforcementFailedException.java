package dev.langchain4j.exception;

import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;

/**
 * Thrown when the provider could not keep a response of the model to the requested JSON schema
 * ({@link FinishReason#SCHEMA_ENFORCEMENT_FAILED}), so the response cannot be used safely.
 * <p>
 * Such a response can be empty or cut short, and its tool calls can be incomplete. AI Services throw this exception
 * instead of running its tool calls or returning it, and do not add it to the chat memory.
 * <p>
 * The request can be sent again. If it keeps failing, simplify the schema. The discarded response is available from
 * {@link #chatResponse()}.
 *
 * @since 1.26.0
 */
public class SchemaEnforcementFailedException extends ResponseTruncatedException {

    /**
     * Creates the exception.
     *
     * @param message      the detail message
     * @param chatResponse the discarded response
     */
    public SchemaEnforcementFailedException(String message, ChatResponse chatResponse) {
        super(message, chatResponse);
    }
}
