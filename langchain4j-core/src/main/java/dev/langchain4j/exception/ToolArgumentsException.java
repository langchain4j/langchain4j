package dev.langchain4j.exception;

/**
 * Indicates that something is wrong with the tool arguments.
 * For example, the JSON cannot be parsed, or an argument is of the wrong type.
 *
 * @since 1.4.0
 */
public class ToolArgumentsException extends LangChain4jException {

    private final Long errorCode;

    public ToolArgumentsException(String message) {
        this(message, (Integer) null);
    }

    public ToolArgumentsException(Throwable cause) {
        this(cause, (Integer) null);
    }

    public ToolArgumentsException(String message, Integer errorCode) {
        this(new RuntimeException(message), errorCode);
    }

    /**
     * Creates an exception with an error code that may exceed the 32-bit signed range (beyond
     * {@value Integer#MAX_VALUE}).
     */
    public ToolArgumentsException(String message, long errorCode) {
        this(new RuntimeException(message), errorCode);
    }

    public ToolArgumentsException(String message, Throwable cause) {
        this(message, cause, (Integer) null);
    }

    public ToolArgumentsException(Throwable cause, Integer errorCode) {
        super(cause);
        this.errorCode = errorCode == null ? null : errorCode.longValue();
    }

    /**
     * Creates an exception with an error code that may exceed the 32-bit signed range (beyond
     * {@value Integer#MAX_VALUE}).
     */
    public ToolArgumentsException(Throwable cause, long errorCode) {
        super(cause);
        this.errorCode = errorCode;
    }

    public ToolArgumentsException(String message, Throwable cause, Integer errorCode) {
        super(message, cause);
        this.errorCode = errorCode == null ? null : errorCode.longValue();
    }

    /**
     * Creates an exception with an error code that may exceed the 32-bit signed range (beyond
     * {@value Integer#MAX_VALUE}).
     */
    public ToolArgumentsException(String message, Throwable cause, long errorCode) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    /**
     * Returns the error code as an {@code Integer}: the exact code when it fits in the 32-bit
     * signed range, its low 32 bits (like {@code BigInteger.intValue()}) when a larger code was
     * set, or null when there is no code. Use {@link #errorCodeAsLong()} for the exact value.
     */
    public Integer errorCode() {
        return errorCode == null ? null : errorCode.intValue();
    }

    /**
     * Returns the error code exactly, including values outside the 32-bit signed range (beyond
     * {@value Integer#MAX_VALUE}), or null when there is no code.
     */
    public Long errorCodeAsLong() {
        return errorCode;
    }
}
