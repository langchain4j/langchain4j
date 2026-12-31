package dev.langchain4j.model.output;

/**
 * The reason why a model call finished.
 */
public enum FinishReason {
    /**
     * The model call finished because the model decided the request was done.
     */
    STOP,

    /**
     * The call finished because the token length was reached.
     */
    LENGTH,

    /**
     * The call finished signalling a need for tool execution.
     */
    TOOL_EXECUTION,

    /**
     * The call finished signalling a need for content filtering.
     */
    CONTENT_FILTER,

    /**
     * The call finished because the provider could not keep the output to the requested JSON schema (a JSON response
     * format or a strict tool), for example Anthropic's {@code schema_enforcement_failed} stop reason.
     * <p>
     * The response must not be acted on: its content can be empty or cut short, and its tool calls can be incomplete.
     * Discard it, do not add it to the history, and send the request again.
     *
     * @since 1.26.0
     */
    SCHEMA_ENFORCEMENT_FAILED,

    /**
     * The call finished for some other reason.
     */
    OTHER
}
