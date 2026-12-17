package dev.langchain4j.exception;

/**
 * Indicates that something went wrong while executing the tool.
 *
 * @since 1.4.0
 */
public class ToolExecutionException extends LangChain4jException {

    private final Long errorCode;

    public ToolExecutionException(String message) {
        this(message, (Integer) null);
    }

    public ToolExecutionException(Throwable cause) {
        this(cause, (Integer) null);
    }

    public ToolExecutionException(String message, Integer errorCode) {
        this(new RuntimeException(message), errorCode);
    }

    /**
     */
    public ToolExecutionException(String message, long errorCode) {
        this(new RuntimeException(message), errorCode);
    }

    public ToolExecutionException(String message, Throwable cause) {
        this(message, cause, (Integer) null);
    }

    public ToolExecutionException(Throwable cause, Integer errorCode) {
        super(cause);
        this.errorCode = errorCode == null ? null : errorCode.longValue();
    }

    /**
     */
    public ToolExecutionException(Throwable cause, long errorCode) {
        super(cause);
        this.errorCode = errorCode;
    }

    public ToolExecutionException(String message, Throwable cause, Integer errorCode) {
        super(message, cause);
        this.errorCode = errorCode == null ? null : errorCode.longValue();
    }

    /**
     */
    public ToolExecutionException(String message, Throwable cause, long errorCode) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public Long errorCode() {
        return errorCode;
    }
}
