package dev.langchain4j.exception;

/**
 * Indicates that something went wrong while executing the tool.
 *
 * @since 1.4.0
 */
public class ToolExecutionException extends LangChain4jException {

    private final Integer errorCode;
    private final Long errorCodeLong;

    public ToolExecutionException(String message) {
        this(message, (Integer) null);
    }

    public ToolExecutionException(Throwable cause) {
        this(cause, null);
    }

    public ToolExecutionException(String message, Integer errorCode) {
        this(new RuntimeException(message), errorCode);
    }

    public ToolExecutionException(String message, long errorCode) {
        this(new RuntimeException(message), errorCode);
    }

    public ToolExecutionException(String message, Throwable cause) {
        this(message, cause, null);
    }

    public ToolExecutionException(Throwable cause, Integer errorCode) {
        super(cause);
        this.errorCode = errorCode;
        this.errorCodeLong = errorCode != null ? errorCode.longValue() : null;
    }

    public ToolExecutionException(Throwable cause, long errorCode) {
        super(cause);
        this.errorCode = toIntOrNull(errorCode);
        this.errorCodeLong = errorCode;
    }

    public ToolExecutionException(String message, Throwable cause, Integer errorCode) {
        super(message, cause);
        this.errorCode = errorCode;
        this.errorCodeLong = errorCode != null ? errorCode.longValue() : null;
    }

    public ToolExecutionException(String message, Throwable cause, long errorCode) {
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
