package dev.langchain4j.exception;

import static dev.langchain4j.internal.Utils.copy;

import java.util.Map;

/**
 * Indicates that something went wrong while executing the tool.
 *
 * @since 1.4.0
 */
public class ToolExecutionException extends LangChain4jException {

    private final Integer errorCode;
    private final Map<String, Object> attributes;

    public ToolExecutionException(String message) {
        this(message, (Integer) null);
    }

    public ToolExecutionException(Throwable cause) {
        this(cause, null);
    }

    public ToolExecutionException(String message, Integer errorCode) {
        this(new RuntimeException(message), errorCode);
    }

    public ToolExecutionException(String message, Throwable cause) {
        this(message, cause, null);
    }

    public ToolExecutionException(Throwable cause, Integer errorCode) {
        super(cause);
        this.errorCode = errorCode;
        this.attributes = Map.of();
    }

    public ToolExecutionException(String message, Throwable cause, Integer errorCode) {
        this(message, cause, errorCode, Map.of());
    }

    /**
     * Creates a tool execution failure with application-specific attributes.
     *
     * @since 1.26.0
     */
    public ToolExecutionException(String message, Throwable cause, Integer errorCode, Map<String, Object> attributes) {
        super(message, cause);
        this.errorCode = errorCode;
        this.attributes = copy(attributes);
    }

    public Integer errorCode() {
        return errorCode;
    }

    /**
     * Returns an unmodifiable map of attributes associated with the failed tool execution,
     * or an empty map if none were set. These attributes are for the application, not the LLM.
     *
     * @since 1.26.0
     */
    public Map<String, Object> attributes() {
        return attributes;
    }
}
