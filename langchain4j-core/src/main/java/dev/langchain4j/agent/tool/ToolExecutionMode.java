package dev.langchain4j.agent.tool;

import dev.langchain4j.Experimental;

/** Selects who executes a tool registered with an AI Service. */
@Experimental
public enum ToolExecutionMode {
    /** Invoke the annotated method. */
    SYSTEM,
    /** Ask the application to collect the result from a user instead of invoking the method. */
    USER
}
