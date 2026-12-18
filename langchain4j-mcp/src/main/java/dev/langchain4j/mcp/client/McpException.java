package dev.langchain4j.mcp.client;

import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.mcp.client.transport.McpJson;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * A business exception raised over the MCP protocol
 */
public class McpException extends LangChain4jException {

    private final long errorCode;
    private final String errorMessage;
    private final @Nullable String errorDataAsJson;

    public McpException(int errorCode, String errorMessage) {
        this((long) errorCode, errorMessage, (String) null);
    }

    /**
     * Creates an exception carrying the JSON-RPC error code. Prefer this overload when the server
     * may send a code outside the 32-bit signed range (beyond {@value Integer#MAX_VALUE}).
     */
    public McpException(long errorCode, String errorMessage) {
        this(errorCode, errorMessage, (String) null);
    }

    /**
     * Creates an exception carrying the JSON-RPC {@code error.data} member as JSON text, or no data
     * when {@code errorDataAsJson} is null.
     */
    public static McpException withErrorData(int errorCode, String errorMessage, @Nullable String errorDataAsJson) {
        return new McpException((long) errorCode, errorMessage, errorDataAsJson);
    }

    /**
     * Creates an exception carrying the JSON-RPC {@code error.data} member as JSON text, or no data
     * when {@code errorDataAsJson} is null. Prefer this overload when the server may send a code
     * outside the 32-bit signed range (beyond {@value Integer#MAX_VALUE}).
     */
    public static McpException withErrorData(long errorCode, String errorMessage, @Nullable String errorDataAsJson) {
        return new McpException(errorCode, errorMessage, errorDataAsJson);
    }

    private McpException(long errorCode, String errorMessage, @Nullable String errorDataAsJson) {
        super("Code: %d, message: %s".formatted(errorCode, errorMessage));
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
        this.errorDataAsJson = errorDataAsJson;
    }

    /**
     * Returns the JSON-RPC error code, truncated to its low 32 bits when the server sent a value
     * outside the 32-bit signed range (beyond {@value Integer#MAX_VALUE}), like
     * {@code BigInteger.intValue()}. Use {@link #errorCodeAsLong()} for the exact value.
     */
    public int errorCode() {
        return (int) errorCode;
    }

    /**
     * Returns the JSON-RPC error code exactly, even when the server sent a value outside the
     * 32-bit signed range (beyond {@value Integer#MAX_VALUE}).
     */
    public long errorCodeAsLong() {
        return errorCode;
    }

    public String errorMessage() {
        return errorMessage;
    }

    /**
     * Returns the JSON-RPC {@code error.data} member as JSON text.
     */
    public @Nullable String errorDataAsJson() {
        return errorDataAsJson;
    }

    /**
     * Returns the JSON-RPC {@code error.data} member as plain values, so callers do not need a
     * JSON library.
     *
     * @return null when there is no {@code error.data}, and also when it is not a JSON object -
     * JSON-RPC allows any value there. Use {@link #errorDataAsObject()} to read those.
     */
    public @Nullable Map<String, Object> errorDataAsMap() {
        Object data = errorDataAsObject();
        return data instanceof Map ? asMap(data) : null;
    }

    /**
     * Returns the JSON-RPC {@code error.data} member as a plain JDK value: a {@link Map}, a
     * {@link java.util.List}, a boxed primitive, or null. JSON-RPC allows {@code error.data} to be
     * any value, so this is the accessor that can represent all of them.
     */
    public @Nullable Object errorDataAsObject() {
        return errorDataAsJson == null ? null : McpJson.toValue(errorDataAsJson);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }
}
