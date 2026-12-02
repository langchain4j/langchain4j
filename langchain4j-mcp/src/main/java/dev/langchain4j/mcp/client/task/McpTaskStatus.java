package dev.langchain4j.mcp.client.task;


import dev.langchain4j.Experimental;

/**
 * Status of an MCP task.
 */
@Experimental
public enum McpTaskStatus {
    WORKING("working", false),
    INPUT_REQUIRED("input_required", false),
    COMPLETED("completed", true),
    FAILED("failed", true),
    CANCELLED("cancelled", true);


    private final String wireValue;
    private final boolean terminal;

    McpTaskStatus(String wireValue, boolean terminal) {
        this.wireValue = wireValue;
        this.terminal = terminal;
    }

    public String wireValue() {
        return wireValue;
    }

    public boolean isTerminal() {
        return terminal;
    }

    public static McpTaskStatus fromWireValue(String value) {
        for (McpTaskStatus status : values()) {
            if (status.wireValue.equals(value)) {
                return status;
            }
        }
        throw new IllegalArgumentException("Unknown MCP task status: " + value);
    }
}
