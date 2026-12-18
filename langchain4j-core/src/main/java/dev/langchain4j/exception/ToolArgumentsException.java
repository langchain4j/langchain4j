package dev.langchain4j.exception;

/**
 * Indicates that something is wrong with the tool arguments.
 * For example, the JSON cannot be parsed, or an argument is of the wrong type.
 *
 * @since 1.4.0
 */
public class ToolArgumentsException extends LangChain4jException {

    private final Integer errorCode;
    private final Long errorCodeLong;

    public ToolArgumentsException(String message) {
        this(message, (Integer) null);
    }

    public ToolArgumentsException(Throwable cause) {
        this(cause, null);
    }

    public ToolArgumentsException(String message, Integer errorCode) {
        this(new RuntimeException(message), errorCode);
    }

    public ToolArgumentsException(String message, long errorCode) {
        this(new RuntimeException(message), errorCode);
    }

    public ToolArgumentsException(String message, Throwable cause) {
        this(message, cause, null);
    }

    public ToolArgumentsException(Throwable cause, Integer errorCode) {
        super(cause);
        this.errorCode = errorCode;
        this.errorCodeLong = errorCode != null ? errorCode.longValue() : null;
    }

    public ToolArgumentsException(Throwable cause, long errorCode) {
        super(cause);
        this.errorCode = toIntOrNull(errorCode);
        this.errorCodeLong = errorCode;
    }

    public ToolArgumentsException(String message, Throwable cause, Integer errorCode) {
        super(message, cause);
        this.errorCode = errorCode;
        this.errorCodeLong = errorCode != null ? errorCode.longValue() : null;
    }

    public ToolArgumentsException(String message, Throwable cause, long errorCode) {
        super(message, cause);
        this.errorCode = toIntOrNull(errorCode);
        this.errorCodeLong = errorCode;
    }

    public Integer errorCode() {
        return errorCode;
    }

    public Long errorCodeAsLong() {
        return errorCodeLong;
    }

    private static Integer toIntOrNull(long errorCode) {
        return errorCode >= Integer.MIN_VALUE && errorCode <= Integer.MAX_VALUE ? (int) errorCode : null;
    }
}
